package com.zytv.client

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 夸克网盘（网页版接口，凭登录 Cookie 访问）。
 *
 * 接口地址与参数参照两个开源项目里已在用的实现（只参考接口约定，代码是这里重写的）：
 *   · OpenList  drivers/quark_uc：列目录 /file/sort、原画直链 /file/download、转码 /file/v2/play/project，
 *     以及「每次响应里的 __puus / __pus 要写回 Cookie」的续期做法
 *   · quark-auto-save：分享页 token / detail、转存 save、任务查询 task、按路径建目录 / 取目录 ID
 *
 * 只操作当前登录账号自己的网盘；不涉及任何第三方「资源搜索」站点。
 */
class QuarkApi(
    /** 读当前 Cookie（存在 Prefs 里，手机 ⇄ 电视会同步） */
    private val cookieProvider: () -> String,
    /** Cookie 被服务端续期（__puus / __pus 更新）时写回 */
    private val cookieUpdater: (String) -> Unit,
) {
    companion object {
        private const val API = "https://drive-pc.quark.cn/1/clouddrive"
        const val REFERER = "https://pan.quark.cn/"

        /** PC 客户端的 UA：原画直链要求请求和取直链时用同一个 UA */
        const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "quark-cloud-drive/3.14.2 Chrome/112.0.5615.165 Electron/24.1.3.8 Safari/537.36 Channel/pckk_other_ch"

        private val JSON = "application/json; charset=utf-8".toMediaType()

        val VIDEO_EXT = setOf(
            "mp4", "mkv", "avi", "mov", "wmv", "flv", "ts", "m2ts", "mts", "rmvb", "rm", "webm", "m4v", "mpg", "mpeg", "iso",
        )
    }

    class QuarkException(message: String, val code: Int = 0) : IOException(message)

    /** 网盘里的一个文件 / 文件夹 */
    data class QFile(
        val fid: String,
        val name: String,
        val dir: Boolean,
        val size: Long,
        /** 1 = 视频（夸克的 category） */
        val category: Int,
        val updatedAt: Long,
        val thumbnail: String,
    ) {
        val isVideo: Boolean
            get() = !dir && (category == 1 || name.substringAfterLast('.', "").lowercase() in VIDEO_EXT)
    }

    /** 分享里的一个条目（转存时要带上它的 share_fid_token） */
    data class ShareFile(val fid: String, val name: String, val dir: Boolean, val token: String, val size: Long, val isVideo: Boolean)

    /** 分享链接解析结果：pwd_id、提取码、子目录 fid（链接里可能直接指到分享的某个子目录） */
    data class ShareLink(val pwdId: String, val passcode: String, val pdirFid: String)

    private val http = OkHttpClient.Builder().addInterceptor(RunLog.http("quark"))
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .build()

    /* ------------------------------------------------------------ 基础请求 */

    private fun call(method: String, url: String, body: JSONObject? = null): JSONObject {
        val cookie = cookieProvider()
        if (cookie.isBlank()) throw QuarkException("还没登录夸克网盘", 401)
        val builder = Request.Builder().url(url)
            .header("Cookie", cookie)
            .header("User-Agent", UA)
            .header("Referer", REFERER)
            .header("Accept", "application/json, text/plain, */*")
        if (method == "POST") builder.post((body ?: JSONObject()).toString().toRequestBody(JSON)) else builder.get()
        http.newCall(builder.build()).execute().use { res ->
            renewCookie(cookie, res)
            val text = res.body?.string().orEmpty()
            val o = runCatching { JSONObject(text) }.getOrNull()
                ?: throw QuarkException("夸克返回了无法识别的内容（HTTP ${res.code}）", res.code)
            val status = o.optInt("status", res.code)
            val code = o.optInt("code", 0)
            if (res.code == 401 || status == 401 || code == 31001) throw QuarkException("夸克登录已失效，请重新扫码登录", 401)
            if (status >= 400 || code != 0) throw QuarkException(o.optString("message", "夸克接口出错（$code）"), code)
            return o
        }
    }

    private fun q(path: String, params: Map<String, String> = emptyMap()): String {
        val sb = StringBuilder(API).append(path).append("?pr=ucpro&fr=pc&uc_param_str=")
        params.forEach { (k, v) -> sb.append('&').append(k).append('=').append(java.net.URLEncoder.encode(v, "UTF-8")) }
        return sb.toString()
    }

    /** 响应里的 __puus / __pus 是续期后的登录态，替换进已存的 Cookie（不然几天后就掉登录） */
    private fun renewCookie(old: String, res: Response) {
        val fresh = res.headers("Set-Cookie").mapNotNull { line ->
            val kv = line.substringBefore(';')
            val name = kv.substringBefore('=').trim()
            if (name == "__puus" || name == "__pus") name to kv.substringAfter('=') else null
        }
        if (fresh.isEmpty()) return
        val parts = LinkedHashMap<String, String>()
        old.split(';').forEach { p ->
            val n = p.substringBefore('=').trim()
            if (n.isNotEmpty()) parts[n] = p.substringAfter('=', "").trim()
        }
        fresh.forEach { (n, v) -> parts[n] = v }
        val merged = parts.entries.joinToString("; ") { "${it.key}=${it.value}" }
        if (merged != old) cookieUpdater(merged)
    }

    /* ------------------------------------------------------------ 账号 */

    /** 当前登录账号的昵称；Cookie 无效时抛 QuarkException */
    fun nickname(): String {
        val cookie = cookieProvider()
        if (cookie.isBlank()) throw QuarkException("还没登录夸克网盘", 401)
        val req = Request.Builder().url("https://pan.quark.cn/account/info?fr=pc&platform=pc")
            .header("Cookie", cookie).header("User-Agent", UA).header("Referer", REFERER).get().build()
        http.newCall(req).execute().use { res ->
            val o = runCatching { JSONObject(res.body?.string().orEmpty()) }.getOrNull()
            val data = o?.optJSONObject("data") ?: throw QuarkException("夸克登录已失效，请重新扫码登录", 401)
            return data.optString("nickname", "夸克用户")
        }
    }

    /* ------------------------------------------------------------ 目录 */

    fun list(pdirFid: String): List<QFile> {
        val out = ArrayList<QFile>()
        var page = 1
        while (page <= 50) {
            val o = call(
                "GET",
                q(
                    "/file/sort",
                    mapOf(
                        "pdir_fid" to pdirFid, "_page" to page.toString(), "_size" to "100", "_fetch_total" to "1",
                        "_fetch_sub_dirs" to "0", "_sort" to "file_type:asc,file_name:asc",
                        "fetch_all_file" to "1", "fetch_risk_file_name" to "1",
                    ),
                ),
            )
            val arr = o.optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val f = arr.optJSONObject(i) ?: continue
                out += QFile(
                    fid = f.optString("fid"),
                    name = android.text.Html.fromHtml(f.optString("file_name"), 0).toString(),
                    dir = f.optBoolean("dir", !f.optBoolean("file", true)),
                    size = f.optLong("size"),
                    category = f.optInt("category"),
                    updatedAt = f.optLong("updated_at"),
                    thumbnail = f.optString("thumbnail", f.optString("big_thumbnail", "")),
                )
            }
            val total = o.optJSONObject("metadata")?.optInt("_total", 0) ?: 0
            if (arr.length() == 0 || out.size >= total) break
            page++
        }
        return out
    }

    /** 按路径取目录 fid（不存在就建）：转存目标「/ZYTV/剧名」 */
    fun ensureDir(path: String): String {
        val clean = "/" + path.trim('/').replace(Regex("/+"), "/")
        val found = call("POST", q("/file/info/path_list"), JSONObject().put("file_path", JSONArray().put(clean)).put("namespace", "0"))
            .optJSONArray("data")?.optJSONObject(0)?.optString("fid").orEmpty()
        if (found.isNotEmpty()) return found
        val made = call(
            "POST", q("/file"),
            JSONObject().put("pdir_fid", "0").put("file_name", "").put("dir_path", clean).put("dir_init_lock", false),
        )
        return made.optJSONObject("data")?.optString("fid").orEmpty()
            .ifEmpty { throw QuarkException("在网盘里建目录失败：$clean") }
    }

    /* ------------------------------------------------------------ 播放地址 */

    /** 原画直链（会员不限速）。拉流时要带同一个 Cookie / UA / Referer */
    fun downloadUrl(fid: String): String {
        val o = call("POST", q("/file/download"), JSONObject().put("fids", JSONArray().put(fid)))
        return o.optJSONArray("data")?.optJSONObject(0)?.optString("download_url").orEmpty()
            .ifEmpty { throw QuarkException("夸克没有返回这个文件的播放地址") }
    }

    /** 夸克转码后的在线播放地址（m3u8 / fmp4），原画不行时的备选；返回 (地址, 是否 HLS) */
    fun transcodeUrl(fid: String): Pair<String, Boolean> {
        val o = call(
            "POST", q("/file/v2/play/project"),
            JSONObject().put("fid", fid).put("resolutions", "low,normal,high,super,2k,4k").put("supports", "fmp4_av,m3u8,dolby_vision"),
        )
        val list = o.optJSONObject("data")?.optJSONArray("video_list") ?: JSONArray()
        // 列表按清晰度从低到高，取最清晰的可用一档
        for (i in list.length() - 1 downTo 0) {
            val info = list.optJSONObject(i)?.optJSONObject("video_info") ?: continue
            val url = info.optString("url")
            if (url.isNotEmpty()) return url to (info.optString("format").contains("m3u8") || url.contains(".m3u8"))
        }
        throw QuarkException("夸克还没转码好这个视频")
    }

    /* ------------------------------------------------------------ 分享链接 */

    /** https://pan.quark.cn/s/abc123?pwd=xxxx#/list/share/<fid>-名字 */
    fun parseShare(url: String): ShareLink? {
        val pwdId = Regex("/s/(\\w+)").find(url)?.groupValues?.get(1) ?: return null
        val passcode = Regex("pwd=(\\w+)").find(url)?.groupValues?.get(1).orEmpty()
        val pdir = Regex("/(\\w{32})-?[^/]*").findAll(url).lastOrNull()?.groupValues?.get(1) ?: "0"
        return ShareLink(pwdId, passcode, pdir)
    }

    /** 分享页访问令牌 stoken；分享失效 / 提取码错时抛出原因 */
    fun shareToken(link: ShareLink): String {
        val o = call("POST", q("/share/sharepage/token"), JSONObject().put("pwd_id", link.pwdId).put("passcode", link.passcode))
        return o.optJSONObject("data")?.optString("stoken").orEmpty()
            .ifEmpty { throw QuarkException("分享链接打不开（可能已失效或提取码不对）") }
    }

    /** 分享里某个目录下的全部条目 */
    fun shareList(link: ShareLink, stoken: String, pdirFid: String): Pair<String, List<ShareFile>> {
        val out = ArrayList<ShareFile>()
        var title = ""
        var page = 1
        while (page <= 40) {
            val o = call(
                "GET",
                q(
                    "/share/sharepage/detail",
                    mapOf(
                        "pwd_id" to link.pwdId, "stoken" to stoken, "pdir_fid" to pdirFid, "force" to "0",
                        "_page" to page.toString(), "_size" to "50", "_fetch_banner" to "0",
                        "_fetch_share" to if (page == 1) "1" else "0", "_fetch_total" to "1",
                        "_sort" to "file_type:asc,file_name:asc", "ver" to "2",
                    ),
                ),
            )
            val data = o.optJSONObject("data")
            if (page == 1) title = data?.optJSONObject("share")?.optString("title").orEmpty()
            val arr = data?.optJSONArray("list") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val f = arr.optJSONObject(i) ?: continue
                val name = f.optString("file_name")
                val dir = f.optBoolean("dir", false)
                out += ShareFile(
                    fid = f.optString("fid"),
                    name = name,
                    dir = dir,
                    token = f.optString("share_fid_token"),
                    size = f.optLong("size"),
                    isVideo = !dir && (f.optInt("category") == 1 || f.optString("obj_category") == "video" ||
                        name.substringAfterLast('.', "").lowercase() in VIDEO_EXT),
                )
            }
            val total = o.optJSONObject("metadata")?.optInt("_total", 0) ?: 0
            if (arr.length() == 0 || out.size >= total) break
            page++
        }
        return title to out
    }

    /** 把分享里的若干条目转存到自己网盘的 toDirFid，等转存任务完成 */
    fun saveShare(link: ShareLink, stoken: String, files: List<ShareFile>, toDirFid: String) {
        // 一次最多转 100 个，分批
        files.chunked(100).forEach { batch ->
            val o = call(
                "POST", q("/share/sharepage/save", mapOf("app" to "clouddrive", "__t" to System.currentTimeMillis().toString())),
                JSONObject()
                    .put("fid_list", JSONArray(batch.map { it.fid }))
                    .put("fid_token_list", JSONArray(batch.map { it.token }))
                    .put("to_pdir_fid", toDirFid)
                    .put("pwd_id", link.pwdId)
                    .put("stoken", stoken)
                    .put("pdir_fid", "0")
                    .put("scene", "link"),
            )
            val taskId = o.optJSONObject("data")?.optString("task_id").orEmpty()
            if (taskId.isNotEmpty()) waitTask(taskId)
        }
    }

    private fun waitTask(taskId: String) {
        for (retry in 0 until 40) {
            val o = call("GET", q("/task", mapOf("task_id" to taskId, "retry_index" to retry.toString())))
            val data = o.optJSONObject("data")
            val status = data?.optInt("status", 0) ?: 0
            if (status == 2) return
            if (status == 3) {
                val msg = data?.optString("message").orEmpty()
                throw QuarkException(msg.ifEmpty { "转存失败（网盘空间不足或文件被限制）" })
            }
            Thread.sleep(500)
        }
        throw QuarkException("转存任务一直没完成，稍后到网盘里看看")
    }
}

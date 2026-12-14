package com.dpadtv.client

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 分享链接订阅：你从某个分享（A）里转存的剧，之后 A 更新了，自动把新集转存到同一个目录。
 *
 *   · 添加：解析链接 → 进分享（分享根目录只有一个文件夹时直接进去）→ 在自己网盘建 /ZYTV/<片名>
 *     → 把分享里的视频（和按季分的子文件夹）转存过去 → 刷新媒体库里这个目录，马上能播
 *   · 检查更新：重新列分享，按文件名对比自己目录里已有的，缺的就转存（子文件夹往下比一层）
 *
 * 订阅列表存在 Prefs（quark_subs），手机 ⇄ 电视会同步；检查更新 6 小时最多一轮，别频繁请求夸克。
 */
object QuarkShares {

    data class Sub(
        val id: String,
        val url: String,
        val title: String,
        val dirPath: String,
        val dirFid: String,
        val addedAt: Long,
        val lastCheck: Long = 0L,
        /** 上一次检查转存了几个新文件 */
        val lastNew: Int = 0,
        /** 上一次检查的错误（分享失效等），空 = 正常 */
        val error: String = "",
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id).put("url", url).put("title", title).put("dirPath", dirPath).put("dirFid", dirFid)
            .put("addedAt", addedAt).put("lastCheck", lastCheck).put("lastNew", lastNew).put("error", error)

        companion object {
            fun fromJson(o: JSONObject): Sub? {
                val url = o.optString("url")
                if (url.isEmpty()) return null
                return Sub(
                    o.optString("id").ifEmpty { url.hashCode().toString() }, url, o.optString("title"),
                    o.optString("dirPath"), o.optString("dirFid"), o.optLong("addedAt"),
                    o.optLong("lastCheck"), o.optInt("lastNew"), o.optString("error"),
                )
            }
        }
    }

    const val CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L

    fun list(prefs: Prefs): List<Sub> {
        val text = prefs.quarkSubs
        if (text.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(text)
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let { o -> Sub.fromJson(o) } }
        }.getOrDefault(emptyList())
    }

    private fun save(prefs: Prefs, list: List<Sub>) {
        prefs.quarkSubs = JSONArray().apply { list.forEach { put(it.toJson()) } }.toString()
    }

    fun remove(prefs: Prefs, id: String) = save(prefs, list(prefs).filterNot { it.id == id })

    /** 分享根目录：只有一个文件夹时进到里面（大多数剧的分享都是这样包了一层） */
    private fun shareRoot(quark: QuarkApi, link: QuarkApi.ShareLink, stoken: String): Triple<String, String, List<QuarkApi.ShareFile>> {
        val (title, top) = quark.shareList(link, stoken, link.pdirFid)
        if (top.size == 1 && top[0].dir) {
            val inner = quark.shareList(link, stoken, top[0].fid).second
            return Triple(top[0].name, top[0].fid, inner)
        }
        return Triple(title, link.pdirFid, top)
    }

    /**
     * 添加订阅并第一次转存（阻塞）。返回订阅和转存后在媒体库里能直接打开的条目。
     */
    fun add(ctx: Context, prefs: Prefs, quark: QuarkApi, url: String, progress: (String) -> Unit): Pair<Sub, List<QuarkLibrary.Entry>> {
        val link = quark.parseShare(url) ?: throw QuarkApi.QuarkException("这不是夸克分享链接（应该形如 https://pan.quark.cn/s/xxxx）")
        list(prefs).firstOrNull { quark.parseShare(it.url)?.pwdId == link.pwdId }?.let { existing ->
            progress("这个分享已经订阅过，检查更新…")
            check(ctx, prefs, quark, existing)
            val entries = QuarkLibrary.entries(ctx).filter { it.path.startsWith(existing.dirPath) }
            return existing to entries
        }
        progress("正在打开分享…")
        val stoken = quark.shareToken(link)
        val (rawTitle, _, items) = shareRoot(quark, link, stoken)
        val title = QuarkLibrary.cleanTitle(rawTitle).ifEmpty { rawTitle }.ifEmpty { "分享-${link.pwdId}" }
            .replace('/', ' ').take(60)
        val dirPath = "/ZYTV/$title"
        progress("正在网盘里建目录 $dirPath …")
        val dirFid = quark.ensureDir(dirPath)
        val existing = quark.list(dirFid).map { it.name }.toSet()
        val toSave = items.filter { (it.isVideo || it.dir) && it.name !in existing }
        if (toSave.isNotEmpty()) {
            progress("正在转存 ${toSave.size} 个文件…")
            quark.saveShare(link, stoken, toSave, dirFid)
        }
        val sub = Sub(
            id = link.pwdId, url = url.trim(), title = title, dirPath = dirPath, dirFid = dirFid,
            addedAt = System.currentTimeMillis(), lastCheck = System.currentTimeMillis(), lastNew = toSave.size,
        )
        save(prefs, list(prefs).filterNot { it.id == sub.id } + sub)
        progress("正在整理到媒体库…")
        val entries = QuarkLibrary.refreshDir(ctx, quark, dirFid, title, dirPath, "ZYTV")
        return sub to entries
    }

    /** 检查一个订阅有没有更新，有就转存；返回新转存的文件数（阻塞） */
    fun check(ctx: Context, prefs: Prefs, quark: QuarkApi, sub: Sub): Int {
        val now = System.currentTimeMillis()
        val result = runCatching {
            val link = quark.parseShare(sub.url) ?: throw QuarkApi.QuarkException("链接格式不对")
            val stoken = quark.shareToken(link)
            val (_, _, items) = shareRoot(quark, link, stoken)
            val mine = quark.list(sub.dirFid)
            val mineNames = mine.map { it.name }.toSet()
            var saved = 0
            val missing = items.filter { (it.isVideo || it.dir) && it.name !in mineNames }
            if (missing.isNotEmpty()) {
                quark.saveShare(link, stoken, missing, sub.dirFid)
                saved += missing.size
            }
            // 已有的子文件夹（按季分的）往下比一层
            items.filter { it.dir && it.name in mineNames }.forEach { shareDir ->
                val myDir = mine.firstOrNull { it.dir && it.name == shareDir.name } ?: return@forEach
                val inner = quark.shareList(link, stoken, shareDir.fid).second
                val myInner = quark.list(myDir.fid).map { it.name }.toSet()
                val innerMissing = inner.filter { it.isVideo && it.name !in myInner }
                if (innerMissing.isNotEmpty()) {
                    quark.saveShare(link, stoken, innerMissing, myDir.fid)
                    saved += innerMissing.size
                }
            }
            if (saved > 0) QuarkLibrary.refreshDir(ctx, quark, sub.dirFid, sub.title, sub.dirPath, "ZYTV")
            saved
        }
        val updated = sub.copy(
            lastCheck = now,
            lastNew = result.getOrDefault(0),
            error = result.exceptionOrNull()?.message.orEmpty(),
        )
        save(prefs, list(prefs).map { if (it.id == sub.id) updated else it })
        result.exceptionOrNull()?.let { if (it is QuarkApi.QuarkException && it.code == 401) throw it }
        return result.getOrDefault(0)
    }

    /** 检查全部到期的订阅（6 小时一轮）；返回总共新转存的文件数 */
    fun checkDue(ctx: Context, prefs: Prefs, quark: QuarkApi, force: Boolean = false): Int {
        val now = System.currentTimeMillis()
        return list(prefs).filter { force || now - it.lastCheck >= CHECK_INTERVAL_MS }
            .sumOf { runCatching { check(ctx, prefs, quark, it) }.getOrDefault(0) }
    }
}

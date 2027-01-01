package com.zytv.client

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.SystemClock
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * 哔哩哔哩（B 站）在 ZYTV 里的入口。接口用法参考开源 TV 客户端 BV（github.com/aaa1115910/bv，MIT），
 * 界面和播放复用 ZYTV 自己的那一套，所以「最近播放」、续播、片头片尾、选集都和其它片源一样。
 *
 *   · 分 P 地址：bili://v/<BV 号>/<cid>（进度 / 历史按这个地址记，长期不变）
 *   · 播放：HongguoDataSource 遇到 bili:// 在加载线程里取播放地址，生成一份 DASH 清单（MPD）交给 ExoPlayer；
 *     清单里的音视频分片写成 bilis:// / bilih://，再由 HongguoDataSource 换回 https / http 并带上 Referer 拉流
 *   · 详情条目：SearchItem(sourceUrl = "bilibili", vodId = BV 号)
 *   · 直播间：bililive://room/<房间号>（isLive 播放）。加载线程里换成 HLS 地址；HongguoDataSource 把
 *     getUri 报成 bilis:// 形式，清单里的相对分片地址也就照样带着 Referer 走
 *   · 登录：网页端扫码（手机 B 站 App 扫一扫），凭证存在本机；登录后清晰度按账号权限、推荐按账号个性化，
 *     播放进度每 15 秒上报一次（history/report），手机上能接着看
 *   · 未登录：用 try_look 拿游客清晰度（一般到 1080P）
 */
object Bili {
    const val SCHEME = "bili"
    const val LIVE_SCHEME = "bililive"
    private const val CDN_HTTPS = "bilis"
    private const val CDN_HTTP = "bilih"
    const val SOURCE_URL = "bilibili"
    const val SOURCE_NAME = "哔哩哔哩"
    const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/131.0.0.0 Safari/537.36"
    const val REFERER = "https://www.bilibili.com/"

    /** 播放地址大约 2 小时过期，清单保守缓存 90 分钟 */
    private const val MANIFEST_TTL_MS = 90 * 60 * 1000L

    class BiliException(val code: Int, message: String) : IOException(message)

    data class Video(
        val bvid: String,
        val title: String,
        val cover: String,
        val author: String,
        /** 秒 */
        val duration: Int,
        val views: Long,
        /** 分 P 数（不知道时为 0） */
        val parts: Int = 0,
        /** 直播间号（> 0 表示这是一个直播间，views 是人气） */
        val live: Long = 0,
        /** 附加说明：历史记录的「看到 12:34」、直播的分区名 */
        val note: String = "",
        /** UP 主 / 主播头像 */
        val face: String = "",
        /** 弹幕数 */
        val danmaku: Long = 0,
        /** 发布时间（秒） */
        val pubdate: Long = 0,
        /** 番剧 / 影视：season_id（> 0 表示这是一部剧，卡片用竖版海报） */
        val season: Long = 0,
        /** 番剧卡片的简介 / 影视类型地区 */
        val desc: String = "",
        /** 番剧：「全 13 话」「更新至第 5 话」 */
        val total: String = "",
        /** 角标：「会员专享」「独家」…… */
        val badge: String = "",
    )

    data class Page(val items: List<Video>, val hasMore: Boolean, val next: Int)

    data class Part(val cid: Long, val title: String, val duration: Int)

    data class ViewInfo(
        val bvid: String,
        val aid: Long,
        val title: String,
        val cover: String,
        val desc: String,
        val author: String,
        val views: Long,
        val pubdate: Long,
        val parts: List<Part>,
        val duration: Int = 0,
        val ownerMid: Long = 0,
        val ownerFace: String = "",
        val danmaku: Long = 0,
        val likes: Long = 0,
        val coins: Long = 0,
        val favorites: Long = 0,
        val replies: Long = 0,
    ) {
        val episodes: List<String> get() = parts.map { episodeUrl(bvid, it.cid) }
        val partTitles: List<String> get() = if (parts.size > 1) parts.map { it.title } else emptyList()
    }

    /** 页签：rid 不为空的走排行榜接口（分区排行） */
    data class Category(val id: String, val name: String, val group: String, val rid: Int? = null)

    val CATEGORIES = listOf(
        Category("rcmd", "推荐", "精选"),
        Category("popular", "热门", "精选"),
        Category("rank", "排行榜", "精选", 0),
        Category("r1", "动画", "分区", 1),
        Category("r4", "游戏", "分区", 4),
        Category("r36", "知识", "分区", 36),
        Category("r188", "科技", "分区", 188),
        Category("r3", "音乐", "分区", 3),
        Category("r129", "舞蹈", "分区", 129),
        Category("r181", "影视", "分区", 181),
        Category("r5", "娱乐", "分区", 5),
        Category("r160", "生活", "分区", 160),
        Category("r211", "美食", "分区", 211),
        Category("r217", "动物圈", "分区", 217),
        Category("r223", "汽车", "分区", 223),
        Category("r234", "运动", "分区", 234),
        Category("r155", "时尚", "分区", 155),
        Category("r119", "鬼畜", "分区", 119),
    )

    /** 直播：rid 是直播分区（parent_area_id） */
    val LIVE_CATEGORIES = listOf(
        Category("live", "推荐直播", "直播"),
        Category("livefollow", "关注的直播", "直播"),
        Category("la2", "网游", "直播", 2),
        Category("la3", "手游", "直播", 3),
        Category("la6", "单机游戏", "直播", 6),
        Category("la1", "娱乐", "直播", 1),
        Category("la9", "虚拟主播", "直播", 9),
        Category("la5", "电台", "直播", 5),
        Category("la10", "生活", "直播", 10),
        Category("la11", "知识", "直播", 11),
        Category("la13", "赛事", "直播", 13),
    )

    /** 登录后才有的页签 */
    val MY_CATEGORIES = listOf(
        Category("dyn", "关注动态", "我的"),
        Category("hist", "历史记录", "我的"),
        Category("toview", "稍后再看", "我的"),
    )

    data class FavFolder(val id: Long, val title: String, val count: Int)

    /** 收藏夹列表（登录后加载一次；null = 还没加载） */
    @Volatile
    var favFolders: List<FavFolder>? = null
        private set

    /** 页面上的全部页签：我的 / 收藏 / 精选 / 直播 / 分区（未登录时没有「我的」「收藏」「关注的直播」） */
    fun tabs(): List<Category> {
        val out = ArrayList<Category>()
        if (loggedIn) {
            out += MY_CATEGORIES
            favFolders?.forEach { f -> out += Category("fav:${f.id}", f.title, "收藏") }
        }
        out += CATEGORIES.filter { it.group == "精选" }
        out += LIVE_CATEGORIES.filter { loggedIn || it.id != "livefollow" }
        out += CATEGORIES.filter { it.group != "精选" }
        return out
    }

    fun category(id: String): Category? =
        tabs().firstOrNull { it.id == id } ?: (CATEGORIES + LIVE_CATEGORIES + MY_CATEGORIES + PGC_CATEGORIES).firstOrNull { it.id == id }

    /* ------------------------------------------------------------ 伪地址 */

    fun episodeUrl(bvid: String, cid: Long): String = "$SCHEME://v/$bvid/$cid"

    fun isBili(url: String): Boolean = url.startsWith("$SCHEME://")

    fun liveUrl(room: Long): String = "$LIVE_SCHEME://room/$room"

    fun isLive(url: String): Boolean = url.startsWith("$LIVE_SCHEME://")

    fun parseRoom(url: String): Long? =
        if (isLive(url)) url.removePrefix("$LIVE_SCHEME://room/").substringBefore('?').toLongOrNull() else null

    fun isBiliItem(item: SearchItem): Boolean = item.sourceUrl == SOURCE_URL

    fun seriesKey(bvid: String): String = "bili:$bvid"

    /** bili://v/<bvid>/<cid> → (bvid, cid) */
    fun parseEpisode(url: String): Pair<String, Long>? {
        if (!url.startsWith("$SCHEME://v/")) return null
        val parts = url.removePrefix("$SCHEME://v/").split('/')
        val bvid = parts.getOrNull(0).orEmpty()
        val cid = parts.getOrNull(1)?.substringBefore('?')?.toLongOrNull() ?: return null
        return if (bvid.isEmpty()) null else bvid to cid
    }

    /** 清单里的分片地址：bilis:// / bilih:// */
    fun isCdn(uri: Uri): Boolean = uri.scheme == CDN_HTTPS || uri.scheme == CDN_HTTP

    fun realCdnUrl(uri: Uri): Uri {
        val s = uri.toString()
        return Uri.parse(
            when (uri.scheme) {
                CDN_HTTPS -> "https" + s.removePrefix(CDN_HTTPS)
                CDN_HTTP -> "http" + s.removePrefix(CDN_HTTP)
                else -> s
            },
        )
    }

    private fun toCdn(url: String): String = when {
        url.startsWith("https://") -> CDN_HTTPS + url.removePrefix("https")
        url.startsWith("http://") -> CDN_HTTP + url.removePrefix("http")
        else -> url
    }

    fun headers(): Map<String, String> = mapOf("Referer" to REFERER, "Origin" to "https://www.bilibili.com")

    fun toSearchItem(v: Video): SearchItem = SearchItem(
        sourceName = SOURCE_NAME,
        vodId = v.bvid,
        name = v.title,
        pic = v.cover,
        typeName = "",
        year = "",
        remarks = v.author,
        sourceUrl = SOURCE_URL,
    )

    /** 卡片副标题：UP 主 · 播放量 · 时长 */
    fun subtitle(v: Video): String = if (v.live > 0) {
        listOf(
            v.author,
            if (v.views > 0) formatCount(v.views) + "人气" else "",
            v.note,
        ).filter { it.isNotEmpty() }.joinToString(" · ")
    } else listOf(
        v.note,
        v.author,
        if (v.views > 0) formatCount(v.views) + "播放" else "",
        if (v.duration > 0) formatDuration(v.duration) else "",
        if (v.parts > 1) "${v.parts}P" else "",
    ).filter { it.isNotEmpty() }.joinToString(" · ")

    fun formatCount(n: Long): String = when {
        n >= 100_000_000 -> String.format("%.1f亿", n / 100_000_000.0)
        n >= 10_000 -> String.format("%.1f万", n / 10_000.0)
        else -> n.toString()
    }

    fun formatDuration(sec: Int): String {
        val h = sec / 3600
        val m = sec % 3600 / 60
        val s = sec % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%d:%02d", m, s)
    }

    /** 封面统一成 https，并让图床按卡片尺寸缩小（省流量、解码快） */
    fun cover(raw: String, wide: Boolean = true): String {
        if (raw.isBlank()) return ""
        var u = raw.trim()
        if (u.startsWith("//")) u = "https:$u"
        if (u.startsWith("http://")) u = "https://" + u.removePrefix("http://")
        if (u.contains("hdslb.com") && !u.contains('@')) u += if (wide) "@480w_270h_1c.jpg" else "@400w.jpg"
        return u
    }

    /* ------------------------------------------------------------ 网络 */

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder().addInterceptor(RunLog.http("bili"))
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var guestCookie = ""

    /* ---- 登录态（存在本机 SharedPreferences「bili」里） ---- */

    @Volatile
    private var sp: SharedPreferences? = null

    fun init(ctx: Context) {
        if (sp == null) sp = ctx.applicationContext.getSharedPreferences("bili", Context.MODE_PRIVATE)
    }

    /* ---- 设置 ---- */

    /** 编码偏好：0 自动 / 1 AVC / 2 HEVC / 3 AV1 */
    var settingCodec: Int
        get() = sp?.getInt("set_codec", 0) ?: 0
        set(v) { sp?.edit()?.putInt("set_codec", v)?.apply(); manifests.clear() }

    /** 只加载最高清晰度 */
    var settingTopOnly: Boolean
        get() = sp?.getBoolean("set_top", false) ?: false
        set(v) { sp?.edit()?.putBoolean("set_top", v)?.apply(); manifests.clear() }

    /** 过滤超过 60 帧的视频 */
    var settingNo60: Boolean
        get() = sp?.getBoolean("set_no60", false) ?: false
        set(v) { sp?.edit()?.putBoolean("set_no60", v)?.apply(); manifests.clear() }

    /** 不用 PCDN / MCDN 节点（有主 CDN 时直接走主 CDN） */
    var settingNoPcdn: Boolean
        get() = sp?.getBoolean("set_nopcdn", false) ?: false
        set(v) { sp?.edit()?.putBoolean("set_nopcdn", v)?.apply(); manifests.clear() }

    /** 弹幕屏蔽等级 0~10：权重低于它的弹幕不显示（0 = 不屏蔽） */
    var danmakuLevel: Int
        get() = sp?.getInt("dm_level", 3) ?: 3
        set(v) { sp?.edit()?.putInt("dm_level", v.coerceIn(0, 10))?.apply() }

    /* ---- 多账号（最多 5 个）：accounts 存 JSON 数组，current 是当前账号的 mid ---- */

    const val MAX_ACCOUNTS = 5

    data class Account(
        val mid: Long,
        val name: String,
        val face: String,
        val cookie: String,
        val refresh: String,
        val vip: String,
        val level: Int,
        val coins: Double,
    )

    @Volatile
    private var accountsCache: List<Account>? = null

    fun accounts(): List<Account> {
        accountsCache?.let { return it }
        val prefs = sp ?: return emptyList()
        val raw = prefs.getString("accounts", "").orEmpty()
        val list = ArrayList<Account>()
        if (raw.isNotEmpty()) {
            runCatching {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    list += Account(
                        o.optLong("mid"), o.optString("name"), o.optString("face"), o.optString("cookie"),
                        o.optString("refresh"), o.optString("vip"), o.optInt("level"), o.optDouble("coins", 0.0),
                    )
                }
            }
        } else {
            // 老版本只存了一个账号：迁移过来
            val old = prefs.getString("cookie", "").orEmpty()
            if (old.contains("SESSDATA=")) {
                val mid = prefs.getLong("mid", 0L).takeIf { it > 0 }
                    ?: Regex("DedeUserID=(\\d+)").find(old)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                list += Account(mid, prefs.getString("name", "").orEmpty(), "", old, prefs.getString("refresh", "").orEmpty(), prefs.getString("vip", "").orEmpty(), 0, 0.0)
                saveAccounts(list, mid)
            }
        }
        accountsCache = list
        return list
    }

    private fun saveAccounts(list: List<Account>, current: Long) {
        val arr = JSONArray()
        list.forEach { a ->
            arr.put(
                JSONObject().put("mid", a.mid).put("name", a.name).put("face", a.face).put("cookie", a.cookie)
                    .put("refresh", a.refresh).put("vip", a.vip).put("level", a.level).put("coins", a.coins),
            )
        }
        sp?.edit()?.putString("accounts", arr.toString())?.putLong("current", current)
            ?.remove("cookie")?.remove("name")?.remove("mid")?.remove("vip")?.remove("refresh")?.apply()
        accountsCache = list.toList()
    }

    fun currentAccount(): Account? {
        val list = accounts()
        val cur = sp?.getLong("current", 0L) ?: 0L
        return list.firstOrNull { it.mid == cur } ?: list.firstOrNull()
    }

    fun switchAccount(mid: Long) {
        if (accounts().none { it.mid == mid }) return
        saveAccounts(accounts(), mid)
        onAccountChanged()
    }

    fun removeAccount(mid: Long) {
        val rest = accounts().filter { it.mid != mid }
        val cur = currentAccount()?.mid ?: 0L
        saveAccounts(rest, if (cur == mid) rest.firstOrNull()?.mid ?: 0L else cur)
        onAccountChanged()
    }

    private fun upsertAccount(a: Account, makeCurrent: Boolean) {
        val list = accounts().toMutableList()
        val idx = list.indexOfFirst { it.mid == a.mid }
        if (idx >= 0) list[idx] = a else {
            if (list.size >= MAX_ACCOUNTS) throw IOException("最多保存 $MAX_ACCOUNTS 个账号，先在「切换账号」里删掉一个")
            list += a
        }
        saveAccounts(list, if (makeCurrent) a.mid else (currentAccount()?.mid ?: a.mid))
    }

    private fun loginCookie(): String = currentAccount()?.cookie.orEmpty()

    val loggedIn: Boolean get() = loginCookie().contains("SESSDATA=")

    val userName: String get() = currentAccount()?.name.orEmpty()

    val userMid: Long get() = currentAccount()?.mid ?: 0L

    val userFace: String get() = currentAccount()?.face.orEmpty()

    val userLevel: Int get() = currentAccount()?.level ?: 0

    val userCoins: Double get() = currentAccount()?.coins ?: 0.0

    /** 「年度大会员」之类；不是会员为空 */
    val vipLabel: String get() = currentAccount()?.vip.orEmpty()

    data class UserStat(val following: Long, val follower: Long, val dynamics: Long)

    fun userStat(): UserStat {
        val d = api("/x/web-interface/nav/stat", emptyMap()).optJSONObject("data")
        return UserStat(d?.optLong("following") ?: 0L, d?.optLong("follower") ?: 0L, d?.optLong("dynamic_count") ?: 0L)
    }

    private fun csrf(): String =
        Regex("bili_jct=([^;]+)").find(loginCookie())?.groupValues?.get(1).orEmpty()

    /** 请求带的 Cookie：游客身份 + 登录凭证 */
    private fun cookie(): String {
        val guest = guestCookieValue()
        val login = loginCookie()
        return if (login.isEmpty()) guest else "$guest; $login"
    }

    /** 游客身份：buvid3 / buvid4（搜索等接口没有它会被 -412 拦下） */
    private fun guestCookieValue(): String {
        guestCookie.takeIf { it.isNotEmpty() }?.let { return it }
        synchronized(this) {
            guestCookie.takeIf { it.isNotEmpty() }?.let { return it }
            val nut = System.currentTimeMillis() / 1000
            val got = runCatching {
                val d = rawGet("https://api.bilibili.com/x/frontend/finger/spi", "").optJSONObject("data")
                (d?.optString("b_3").orEmpty()) to (d?.optString("b_4").orEmpty())
            }.getOrNull()
            val b3 = got?.first?.takeIf { it.isNotEmpty() }
                ?: (java.util.UUID.randomUUID().toString().uppercase() + (10000..99999).random() + "infoc")
            val b4 = got?.second.orEmpty()
            guestCookie = buildString {
                append("buvid3=").append(b3).append("; b_nut=").append(nut)
                if (b4.isNotEmpty()) append("; buvid4=").append(Uri.encode(b4))
            }
            return guestCookie
        }
    }

    private fun rawGet(url: String, cookieHeader: String): JSONObject {
        val req = Request.Builder().url(url)
            .header("User-Agent", UA)
            .header("Referer", REFERER)
            .header("Origin", "https://www.bilibili.com")
            .apply { if (cookieHeader.isNotEmpty()) header("Cookie", cookieHeader) }
            .build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw BiliException(resp.code, if (resp.code == 412) "请求被 B 站拦截（412），稍后再试" else "HTTP ${resp.code}")
            }
            return try {
                JSONObject(body)
            } catch (e: Exception) {
                throw IOException("B 站返回了无法解析的内容", e)
            }
        }
    }

    /** GET 一个接口，code != 0 抛错；wbi = true 时按网页端规则签名 */
    private fun api(
        path: String,
        params: Map<String, String>,
        wbi: Boolean = false,
        host: String = "https://api.bilibili.com",
    ): JSONObject {
        for (attempt in 0..1) {
            val query = if (wbi) signedQuery(params) else plainQuery(params)
            val url = host + path + if (query.isEmpty()) "" else "?$query"
            val json = rawGet(url, cookie())
            val code = json.optInt("code", 0)
            if (code == 0) return json
            // -352 / -412：风控。换一个游客身份、刷新签名密钥再试一次
            if (attempt == 0 && (code == -352 || code == -412)) {
                guestCookie = ""
                mixinAt = 0L
                continue
            }
            throw BiliException(code, json.optString("message").ifEmpty { "错误码 $code" })
        }
        throw BiliException(-352, "请求被 B 站风控拦截")
    }

    private fun post(url: String, form: Map<String, String>): JSONObject {
        val body = FormBody.Builder().apply { form.forEach { (k, v) -> add(k, v) } }.build()
        val req = Request.Builder().url(url).post(body)
            .header("User-Agent", UA)
            .header("Referer", REFERER)
            .header("Origin", "https://www.bilibili.com")
            .header("Cookie", cookie())
            .build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw BiliException(resp.code, "HTTP ${resp.code}")
            return runCatching { JSONObject(text) }.getOrElse { JSONObject() }
        }
    }

    /* ---- 扫码登录（网页端二维码：手机 B 站 App 扫一扫确认） ---- */

    data class LoginQr(val url: String, val key: String)

    const val QR_WAITING = 86101
    const val QR_SCANNED = 86090
    const val QR_EXPIRED = 86038

    fun loginQr(): LoginQr {
        val json = rawGet("https://passport.bilibili.com/x/passport-login/web/qrcode/generate", guestCookieValue())
        val d = json.optJSONObject("data")
        val url = d?.optString("url").orEmpty()
        val key = d?.optString("qrcode_key").orEmpty()
        if (url.isEmpty() || key.isEmpty()) throw BiliException(json.optInt("code"), json.optString("message").ifEmpty { "拿不到登录二维码" })
        return LoginQr(url, key)
    }

    /** 轮询一次扫码状态：0 = 登录成功（凭证已保存），其它见 QR_* */
    fun pollLogin(key: String): Int {
        val req = Request.Builder()
            .url("https://passport.bilibili.com/x/passport-login/web/qrcode/poll?qrcode_key=" + enc(key))
            .header("User-Agent", UA)
            .header("Referer", REFERER)
            .header("Cookie", guestCookieValue())
            .build()
        http.newCall(req).execute().use { resp ->
            val json = runCatching { JSONObject(resp.body?.string().orEmpty()) }.getOrElse { throw IOException("登录状态解析失败") }
            val d = json.optJSONObject("data") ?: throw BiliException(json.optInt("code"), json.optString("message"))
            val code = d.optInt("code", -1)
            if (code != 0) return code
            val keep = listOf("SESSDATA", "bili_jct", "DedeUserID", "DedeUserID__ckMd5", "sid")
            val pairs = LinkedHashMap<String, String>()
            resp.headers("Set-Cookie").forEach { h ->
                val kv = h.substringBefore(';')
                val k = kv.substringBefore('=').trim()
                val v = kv.substringAfter('=', "").trim()
                if (k in keep && v.isNotEmpty()) pairs[k] = v
            }
            // 兜底：成功时 data.url 的查询参数里也带着这几个值（保持原样编码，直接当 Cookie 用）
            d.optString("url").substringAfter('?', "").split('&').forEach { part ->
                val k = part.substringBefore('=')
                val v = part.substringAfter('=', "")
                if (k in keep && v.isNotEmpty() && !pairs.containsKey(k)) pairs[k] = v
            }
            if (!pairs.containsKey("SESSDATA")) throw IOException("登录成功但没拿到登录凭证，再扫一次试试")
            val ck = keep.mapNotNull { k -> pairs[k]?.let { "$k=$it" } }.joinToString("; ")
            val mid = pairs["DedeUserID"]?.toLongOrNull() ?: 0L
            upsertAccount(Account(mid, "", "", ck, d.optString("refresh_token"), "", 0, 0.0), makeCurrent = true)
            onAccountChanged()
            runCatching { refreshUser() }
            runCatching { loadFavFolders() }
            return 0
        }
    }

    /** 刷新账号信息；返回 false 表示登录已失效（凭证已清掉） */
    fun refreshUser(): Boolean {
        if (!loggedIn) return false
        val d = rawGet("https://api.bilibili.com/x/web-interface/nav", cookie()).optJSONObject("data")
            ?: throw IOException("拿不到账号信息")
        if (!d.optBoolean("isLogin")) {
            clearLogin()
            return false
        }
        val vip = d.optJSONObject("vip_label")?.optString("text").orEmpty()
            .ifEmpty { d.optJSONObject("vip")?.optJSONObject("label")?.optString("text").orEmpty() }
        val cur = currentAccount() ?: return false
        val updated = cur.copy(
            mid = d.optLong("mid").takeIf { it > 0 } ?: cur.mid,
            name = d.optString("uname").ifEmpty { cur.name },
            face = d.optString("face").ifEmpty { cur.face },
            vip = if (d.optInt("vipStatus") == 1) vip.ifEmpty { "大会员" } else "",
            level = d.optJSONObject("level_info")?.optInt("current_level") ?: cur.level,
            coins = d.optDouble("money", cur.coins),
        )
        // mid 变了（老数据迁移时没存 mid）：换掉旧条目
        val list = accounts().map { if (it.mid == cur.mid) updated else it }.distinctBy { it.mid }
        saveAccounts(list, updated.mid)
        return true
    }

    /** 退出登录（阻塞，放 IO 线程）：先通知 B 站注销，再清本机凭证 */
    fun logout() {
        val token = csrf()
        if (token.isNotEmpty()) {
            runCatching { post("https://passport.bilibili.com/login/exit/v2", mapOf("biliCSRF" to token)) }
        }
        clearLogin()
    }

    /** 当前账号失效 / 登出：只删掉当前账号，有别的账号就切过去 */
    private fun clearLogin() {
        val cur = currentAccount()
        if (cur != null) removeAccount(cur.mid) else onAccountChanged()
    }

    private fun onAccountChanged() {
        manifests.clear()
        liveStreams.clear()
        cursors.clear()
        favFolders = null
        mixinAt = 0L
    }

    /* ---- 播放进度上报（登录后，手机 / 网页上能接着看） ---- */

    private val reporter by lazy { java.util.concurrent.Executors.newSingleThreadExecutor() }
    private val lastReport = ConcurrentHashMap<String, Long>()

    /** 播放器每次存进度时调用：同一个分 P 15 秒最多报一次，[force] 用于退出播放页 */
    fun reportProgress(url: String, positionMs: Long, force: Boolean = false) {
        if (!loggedIn) return
        epMeta[url]?.let { meta ->
            val now = SystemClock.elapsedRealtime()
            if (!force && now - (lastReport[url] ?: 0L) < 15_000L) return
            lastReport[url] = now
            val token = csrf()
            if (token.isEmpty()) return
            val cid = parseEp(url)?.second ?: return
            reporter.execute {
                runCatching {
                    post(
                        "https://api.bilibili.com/x/v2/history/report",
                        mapOf(
                            "aid" to meta[0].toString(), "cid" to cid.toString(), "sid" to meta[1].toString(),
                            "epid" to meta[2].toString(), "type" to "4", "progress" to (positionMs / 1000).toString(),
                            "platform" to "android", "csrf" to token,
                        ),
                    )
                }
            }
            return
        }
        val (bvid, cid) = parseEpisode(url) ?: return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - (lastReport[url] ?: 0L) < 15_000L) return
        lastReport[url] = now
        val token = csrf()
        if (token.isEmpty()) return
        val aid = views[bvid]?.aid?.takeIf { it > 0 } ?: runCatching { bvToAv(bvid) }.getOrNull() ?: return
        reporter.execute {
            runCatching {
                post(
                    "https://api.bilibili.com/x/v2/history/report",
                    mapOf(
                        "aid" to aid.toString(), "cid" to cid.toString(),
                        "progress" to (positionMs / 1000).toString(), "platform" to "android", "csrf" to token,
                    ),
                )
            }
        }
    }

    private const val BV_ALPHABET = "FcwAPNKTMug3GV5Lj7EJnHpWsx4tb8haYeviqBz6rkCy12mUSDQX9RdoZf"

    /** BV 号 → av 号（B 站 2024 年起的新算法） */
    fun bvToAv(bvid: String): Long {
        val c = bvid.toCharArray()
        if (c.size < 12) throw IllegalArgumentException("BV 号格式不对")
        var t = c[3]; c[3] = c[9]; c[9] = t
        t = c[4]; c[4] = c[7]; c[7] = t
        var tmp = 0L
        for (i in 3 until c.size) tmp = tmp * 58 + BV_ALPHABET.indexOf(c[i])
        return (tmp and 2251799813685247L) xor 23442827791579L
    }

    private fun enc(s: String): String =
        URLEncoder.encode(s, "UTF-8").replace("+", "%20").replace("%7E", "~").replace("*", "%2A")

    private fun plainQuery(params: Map<String, String>): String =
        params.entries.joinToString("&") { enc(it.key) + "=" + enc(it.value) }

    /* ---- WBI 签名（网页端接口的 w_rid / wts） ---- */

    private val MIXIN_TAB = intArrayOf(
        46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35, 27, 43, 5, 49,
        33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13, 37, 48, 7, 16, 24, 55, 40,
        61, 26, 17, 0, 1, 60, 51, 30, 4, 22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11,
        36, 20, 34, 44, 52,
    )

    @Volatile
    private var mixinKey = ""

    @Volatile
    private var mixinAt = 0L

    private fun mixin(): String {
        val now = System.currentTimeMillis()
        if (mixinKey.isNotEmpty() && now - mixinAt < 6 * 3600 * 1000L) return mixinKey
        synchronized(this) {
            if (mixinKey.isNotEmpty() && now - mixinAt < 6 * 3600 * 1000L) return mixinKey
            // 未登录时 nav 返回 code -101，但 wbi_img 照样有
            val img = rawGet("https://api.bilibili.com/x/web-interface/nav", cookie())
                .optJSONObject("data")?.optJSONObject("wbi_img")
                ?: throw IOException("拿不到 B 站签名密钥")
            fun keyOf(u: String) = u.substringAfterLast('/').substringBefore('.')
            val raw = keyOf(img.optString("img_url")) + keyOf(img.optString("sub_url"))
            if (raw.length < 64) throw IOException("B 站签名密钥格式不对")
            mixinKey = MIXIN_TAB.map { raw[it] }.joinToString("").take(32)
            mixinAt = now
            return mixinKey
        }
    }

    private fun signedQuery(params: Map<String, String>): String {
        val key = mixin()
        val all = params.toMutableMap()
        all["wts"] = (System.currentTimeMillis() / 1000).toString()
        val query = all.toSortedMap().entries.joinToString("&") { (k, v) ->
            enc(k) + "=" + enc(v.filterNot { it in "!'()*" })
        }
        return "$query&w_rid=" + md5(query + key)
    }

    private fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    /* ------------------------------------------------------------ 列表 */

    private fun parseVideo(o: JSONObject): Video? {
        val bvid = o.optString("bvid")
        if (bvid.isEmpty()) return null
        val owner = o.optJSONObject("owner")
        val stat = o.optJSONObject("stat")
        return Video(
            bvid = bvid,
            title = o.optString("title"),
            cover = cover(o.optString("pic")),
            author = owner?.optString("name").orEmpty(),
            duration = o.optInt("duration"),
            views = stat?.optLong("view") ?: stat?.optLong("vv") ?: 0L,
            parts = o.optInt("videos"),
            face = owner?.optString("face").orEmpty(),
            danmaku = stat?.optLong("danmaku") ?: 0L,
            pubdate = o.optLong("pubdate"),
        )
    }

    private fun parseList(arr: JSONArray?): List<Video> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { parseVideo(it) } }
    }

    /** 分类页签的一页（阻塞，放 IO 线程） */
    fun browse(cat: Category, page: Int): Page {
        if (page == 0) cursors.remove(cat.id)
        return when {
            cat.id == "rcmd" -> recommend(page)
            cat.id == "popular" -> popular(page)
            cat.id == "dyn" -> dynamics(page)
            cat.id == "hist" -> history(page)
            cat.id == "toview" -> toView()
            cat.id == "pgcf1" -> pgcFollow(1, page)
            cat.id == "pgcf2" -> pgcFollow(2, page)
            cat.id.startsWith("pgc") && cat.rid != null -> pgcIndex(cat.rid, page)
            cat.id.startsWith("fav:") -> favorites(cat.id.removePrefix("fav:").toLongOrNull() ?: 0L, page)
            cat.id == "live" -> liveRecommend(page)
            cat.id == "livefollow" -> liveFollowing(page)
            cat.id.startsWith("la") && cat.rid != null -> liveArea(cat.rid, page)
            cat.rid != null -> ranking(cat.rid)
            else -> Page(emptyList(), false, page)
        }
    }

    /** 游标翻页的接口（动态 / 历史）：上一页给的游标 */
    private val cursors = ConcurrentHashMap<String, String>()

    /** "1.2万" / "3456" → 数字 */
    private fun parseCountText(s: String): Long {
        val t = s.trim()
        val n = t.filter { it.isDigit() || it == '.' }.toDoubleOrNull() ?: return 0L
        return when {
            t.contains("亿") -> (n * 100_000_000).toLong()
            t.contains("万") -> (n * 10_000).toLong()
            else -> n.toLong()
        }
    }

    /** 关注的 UP 主发的视频 */
    fun dynamics(page: Int): Page {
        val json = api(
            "/x/polymer/web-dynamic/v1/feed/all",
            mapOf(
                "type" to "video", "page" to (page + 1).toString(), "offset" to (cursors["dyn"] ?: ""),
                "features" to "itemOpusStyle", "timezone_offset" to "-480",
            ),
        )
        val d = json.optJSONObject("data")
        val arr = d?.optJSONArray("items")
        val items = ArrayList<Video>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val modules = arr.optJSONObject(i)?.optJSONObject("modules") ?: continue
                val archive = modules.optJSONObject("module_dynamic")?.optJSONObject("major")?.optJSONObject("archive") ?: continue
                val bvid = archive.optString("bvid")
                if (bvid.isEmpty()) continue
                items += Video(
                    bvid = bvid,
                    title = archive.optString("title"),
                    cover = cover(archive.optString("cover")),
                    author = modules.optJSONObject("module_author")?.optString("name").orEmpty(),
                    duration = parseClock(archive.optString("duration_text")),
                    views = parseCountText(archive.optJSONObject("stat")?.optString("play").orEmpty()),
                    face = modules.optJSONObject("module_author")?.optString("face").orEmpty(),
                    danmaku = parseCountText(archive.optJSONObject("stat")?.optString("danmaku").orEmpty()),
                    pubdate = modules.optJSONObject("module_author")?.optLong("pub_ts") ?: 0L,
                )
            }
        }
        d?.optString("offset")?.let { cursors["dyn"] = it }
        return Page(items, d?.optBoolean("has_more") == true, page + 1)
    }

    /** B 站账号里的观看历史（只要视频） */
    fun history(page: Int): Page {
        val cur = cursors["hist"].orEmpty()
        val json = api(
            "/x/web-interface/history/cursor",
            mapOf(
                "ps" to "30", "type" to "archive", "business" to "archive",
                "max" to cur.substringBefore(',', "0"), "view_at" to cur.substringAfter(',', "0"),
            ),
        )
        val d = json.optJSONObject("data")
        val arr = d?.optJSONArray("list")
        val items = ArrayList<Video>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val bvid = o.optJSONObject("history")?.optString("bvid").orEmpty()
                if (bvid.isEmpty()) continue
                val progress = o.optInt("progress")
                items += Video(
                    bvid = bvid,
                    title = o.optString("title"),
                    cover = cover(o.optString("cover")),
                    author = o.optString("author_name"),
                    duration = o.optInt("duration"),
                    views = 0L,
                    face = o.optString("author_face"),
                    pubdate = o.optLong("view_at"),
                    parts = o.optInt("videos"),
                    note = when {
                        progress < 0 -> "已看完"
                        progress > 0 -> "看到 " + formatDuration(progress)
                        else -> ""
                    },
                )
            }
        }
        val c = d?.optJSONObject("cursor")
        val max = c?.optLong("max") ?: 0L
        cursors["hist"] = "$max," + (c?.optLong("view_at") ?: 0L)
        return Page(items, items.isNotEmpty() && max > 0, page + 1)
    }

    fun toView(): Page {
        val json = api("/x/v2/history/toview", emptyMap())
        return Page(parseList(json.optJSONObject("data")?.optJSONArray("list")), false, 1)
    }

    fun invalidateFavFolders() {
        favFolders = null
    }

    /** 自己建的收藏夹（阻塞） */
    fun loadFavFolders(): List<FavFolder> {
        val mid = userMid.takeIf { it > 0 } ?: run {
            refreshUser()
            userMid
        }
        if (mid <= 0) return emptyList()
        val json = api("/x/v3/fav/folder/created/list-all", mapOf("up_mid" to mid.toString(), "type" to "2"))
        val arr = json.optJSONObject("data")?.optJSONArray("list")
        val out = ArrayList<FavFolder>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out += FavFolder(o.optLong("id"), o.optString("title").ifEmpty { "收藏夹" }, o.optInt("media_count"))
            }
        }
        favFolders = out
        return out
    }

    fun favorites(mediaId: Long, page: Int): Page {
        val json = api(
            "/x/v3/fav/resource/list",
            mapOf("media_id" to mediaId.toString(), "pn" to (page + 1).toString(), "ps" to "20", "platform" to "web", "order" to "mtime"),
        )
        val d = json.optJSONObject("data")
        val arr = d?.optJSONArray("medias")
        val items = ArrayList<Video>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val bvid = o.optString("bvid").ifEmpty { o.optString("bv_id") }
                // 只要视频（type 2）；失效视频标题是「已失效视频」，也跳过
                if (bvid.isEmpty() || o.optInt("type", 2) != 2 || o.optString("title") == "已失效视频") continue
                items += Video(
                    bvid = bvid,
                    title = o.optString("title"),
                    cover = cover(o.optString("cover")),
                    author = o.optJSONObject("upper")?.optString("name").orEmpty(),
                    duration = o.optInt("duration"),
                    views = o.optJSONObject("cnt_info")?.optLong("play") ?: 0L,
                    parts = o.optInt("page"),
                    face = o.optJSONObject("upper")?.optString("face").orEmpty(),
                    danmaku = o.optJSONObject("cnt_info")?.optLong("danmaku") ?: 0L,
                    pubdate = o.optLong("pubtime"),
                )
            }
        }
        return Page(items, d?.optBoolean("has_more") == true, page + 1)
    }

    /* ---- 直播列表 ---- */

    private const val LIVE_HOST = "https://api.live.bilibili.com"

    private fun roomOf(o: JSONObject, roomKey: String = "roomid"): Video? {
        val room = o.optLong(roomKey).takeIf { it > 0 } ?: o.optLong("room_id").takeIf { it > 0 } ?: return null
        val coverRaw = str(o, "user_cover", "cover", "room_cover", "keyframe", "face")
        return Video(
            bvid = "live:$room",
            title = o.optString("title"),
            cover = cover(coverRaw),
            author = o.optString("uname"),
            duration = 0,
            views = o.optLong("online"),
            live = room,
            note = str(o, "area_v2_name", "area_name_v2", "area_name"),
            face = str(o, "face", "uface"),
        )
    }

    private fun parseRooms(arr: JSONArray?): List<Video> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { roomOf(it) } }
    }

    fun liveRecommend(page: Int): Page {
        val json = api(
            "/xlive/web-interface/v1/second/getUserRecommend",
            mapOf("page" to (page + 1).toString(), "page_size" to "30", "platform" to "web"),
            wbi = true, host = LIVE_HOST,
        )
        val items = parseRooms(json.optJSONObject("data")?.optJSONArray("list"))
        return Page(items, items.isNotEmpty() && page < 20, page + 1)
    }

    fun liveArea(parentArea: Int, page: Int): Page {
        val json = api(
            "/xlive/web-interface/v1/second/getList",
            mapOf(
                "platform" to "web", "parent_area_id" to parentArea.toString(), "area_id" to "0",
                "sort_type" to "", "page" to (page + 1).toString(),
            ),
            wbi = true, host = LIVE_HOST,
        )
        val d = json.optJSONObject("data")
        val items = parseRooms(d?.optJSONArray("list"))
        return Page(items, items.isNotEmpty() && d?.optInt("has_more", 1) != 0, page + 1)
    }

    /** 关注的主播里正在直播的（一页里没人开播就往后多翻几页） */
    fun liveFollowing(page: Int): Page {
        var p = page
        val items = ArrayList<Video>()
        var more = true
        repeat(5) {
            if (items.isNotEmpty() || !more) return@repeat
            val json = api(
                "/xlive/web-ucenter/user/following",
                mapOf("page" to (p + 1).toString(), "page_size" to "29", "ignoreRecord" to "1", "hit_ab" to "true"),
                host = LIVE_HOST,
            )
            val d = json.optJSONObject("data")
            val arr = d?.optJSONArray("list")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optInt("live_status") != 1) continue
                    roomOf(o)?.let { items += it }
                }
            }
            val total = d?.optInt("totalPage") ?: 0
            p++
            more = (arr?.length() ?: 0) > 0 && p < total
        }
        return Page(items, more, p)
    }

    /* ---- 弹幕 ---- */

    /**
     * 视频弹幕（阻塞）：list.so 的 XML，原始 deflate 压缩。只要滚动 / 顶部 / 底部弹幕（模式 1~5），
     * 权重（第 9 个字段，0~10）低于 [minWeight] 的屏蔽掉（B 站自己的「弹幕屏蔽等级」）。
     */
    fun videoDanmaku(cid: Long, minWeight: Int): List<com.hongguo.android.danmaku.Danmaku> {
        val req = Request.Builder().url("https://api.bilibili.com/x/v1/dm/list.so?oid=$cid")
            .header("User-Agent", UA)
            .header("Referer", REFERER)
            .header("Cookie", cookie())
            .build()
        val raw = http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw BiliException(resp.code, "HTTP ${resp.code}")
            resp.body?.bytes() ?: ByteArray(0)
        }
        val xml = inflateAny(raw)
        val out = ArrayList<com.hongguo.android.danmaku.Danmaku>()
        val re = Regex("<d p=\"([^\"]*)\">([^<]*)</d>")
        for (m in re.findAll(xml)) {
            val p = m.groupValues[1].split(',')
            val mode = p.getOrNull(1)?.toIntOrNull() ?: 1
            if (mode !in 1..5) continue
            val weight = p.getOrNull(8)?.toIntOrNull() ?: 10
            if (minWeight > 0 && weight < minWeight) continue
            val sec = p.getOrNull(0)?.toDoubleOrNull() ?: continue
            val text = unescapeXml(m.groupValues[2]).trim()
            if (text.isEmpty()) continue
            out += com.hongguo.android.danmaku.Danmaku(
                p.getOrNull(7).orEmpty(), (sec * 1000).toLong(), text, 0,
                // 颜色 / 字号 / 模式原样带上：彩色、大小、顶部 / 底部固定弹幕都按 B 站的样子显示
                color = p.getOrNull(3)?.toLongOrNull()?.toInt() ?: 0xFFFFFF,
                size = p.getOrNull(2)?.toIntOrNull() ?: 25,
                mode = mode,
            )
        }
        out.sortBy { it.offsetMs }
        return out
    }

    private fun inflateAny(raw: ByteArray): String {
        for (nowrap in listOf(true, false)) {
            val text = runCatching {
                val inf = java.util.zip.Inflater(nowrap)
                inf.setInput(raw)
                val bos = java.io.ByteArrayOutputStream(raw.size * 4)
                val buf = ByteArray(16384)
                while (!inf.finished()) {
                    val n = inf.inflate(buf)
                    if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
                    bos.write(buf, 0, n)
                }
                inf.end()
                String(bos.toByteArray())
            }.getOrNull()
            if (!text.isNullOrEmpty() && text.contains("<d ")) return text
        }
        return String(raw)
    }

    private fun unescapeXml(s: String): String =
        s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

    data class DanmuInfo(val roomId: Long, val token: String, val url: String, val uid: Long, val buvid: String, val cookie: String)

    /** 直播弹幕服务器地址和令牌（阻塞） */
    fun liveDanmuInfo(room: Long): DanmuInfo {
        val real = runCatching {
            api("/room/v1/Room/room_init", mapOf("id" to room.toString()), host = LIVE_HOST).optJSONObject("data")?.optLong("room_id")
        }.getOrNull()?.takeIf { it > 0 } ?: room
        val json = api(
            "/xlive/web-room/v1/index/getDanmuInfo",
            mapOf("id" to real.toString(), "type" to "0", "web_location" to "444.8"),
            wbi = true, host = LIVE_HOST,
        )
        val d = json.optJSONObject("data") ?: throw IOException("拿不到直播弹幕服务器")
        val hosts = d.optJSONArray("host_list")
        val h = hosts?.optJSONObject(0)
        val url = if (h != null && h.optString("host").isNotEmpty()) {
            "wss://${h.optString("host")}:${h.optInt("wss_port", 443)}/sub"
        } else {
            "wss://broadcastlv.chat.bilibili.com/sub"
        }
        val ck = cookie()
        val buvid = Regex("buvid3=([^;]+)").find(ck)?.groupValues?.get(1).orEmpty()
        return DanmuInfo(real, d.optString("token"), url, userMid, buvid, ck)
    }

    /* ---- 直播播放地址 ---- */

    private class LiveCached(val url: String, val at: Long)

    private val liveStreams = ConcurrentHashMap<Long, LiveCached>()

    /** 直播间 → HLS 地址（bilis:// 形式，阻塞，Media3 加载线程里调用）。地址大约 1 小时过期，缓存 10 分钟 */
    fun liveStream(room: Long): String {
        val now = System.currentTimeMillis()
        liveStreams[room]?.takeIf { now - it.at < 10 * 60 * 1000L }?.let { return it.url }
        val json = api(
            "/xlive/web-room/v2/index/getRoomPlayInfo",
            mapOf(
                "room_id" to room.toString(), "protocol" to "0,1", "format" to "0,1,2", "codec" to "0,1",
                "qn" to "10000", "platform" to "web", "ptype" to "8", "dolby" to "5", "panorama" to "1",
            ),
            host = LIVE_HOST,
        )
        val d = json.optJSONObject("data") ?: throw IOException("直播间信息为空")
        if (d.optInt("live_status") != 1) throw BiliException(-1, "主播还没开播（或已下播）")
        val streams = d.optJSONObject("playurl_info")?.optJSONObject("playurl")?.optJSONArray("stream")
            ?: throw IOException("这个直播间没有可用的直播流")
        // 候选：(格式, 编码, 地址)，只要 HLS（ExoPlayer 原生支持，能跟随直播边缘）
        val cands = ArrayList<Triple<String, String, String>>()
        for (i in 0 until streams.length()) {
            val st = streams.optJSONObject(i) ?: continue
            if (st.optString("protocol_name") != "http_hls") continue
            val formats = st.optJSONArray("format") ?: continue
            for (j in 0 until formats.length()) {
                val f = formats.optJSONObject(j) ?: continue
                val codecs = f.optJSONArray("codec") ?: continue
                for (k in 0 until codecs.length()) {
                    val c = codecs.optJSONObject(k) ?: continue
                    val base = c.optString("base_url")
                    val infos = c.optJSONArray("url_info") ?: continue
                    for (m in 0 until infos.length()) {
                        val info = infos.optJSONObject(m) ?: continue
                        val host = info.optString("host")
                        if (host.isEmpty() || base.isEmpty()) continue
                        cands += Triple(f.optString("format_name"), c.optString("codec_name"), host + base + info.optString("extra"))
                    }
                }
            }
        }
        if (cands.isEmpty()) throw IOException("这个直播间没有 HLS 直播流")
        val hevcOk = decodable.contains("video/hevc")
        val best = cands
            .filter { it.second == "avc" || (it.second == "hevc" && hevcOk) }
            .ifEmpty { cands }
            .sortedWith(
                compareBy<Triple<String, String, String>> { if (it.second == "avc") 0 else 1 }
                    .thenBy { if (it.first == "fmp4") 0 else 1 }
                    .thenBy { if (Uri.parse(it.third).host.orEmpty().contains("mcdn")) 1 else 0 },
            )
            .first()
        val url = toCdn(best.third)
        liveStreams[room] = LiveCached(url, now)
        return url
    }

    /** 首页推荐（游客也有） */
    fun recommend(page: Int): Page {
        val n = (page + 1).toString()
        val json = api(
            "/x/web-interface/wbi/index/top/feed/rcmd",
            mapOf(
                "web_location" to "1430650", "fresh_type" to "4", "ps" to "30",
                "fresh_idx" to n, "fresh_idx_1h" to n, "brush" to n,
                "feed_version" to "V8", "homepage_ver" to "1", "y_num" to "5", "last_y_num" to "5",
            ),
            wbi = true,
        )
        val arr = json.optJSONObject("data")?.optJSONArray("item")
        val items = ArrayList<Video>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                // 只要普通视频：广告、直播、番剧卡片跳过
                if (o.optString("goto") != "av") continue
                parseVideo(o)?.let { items += it }
            }
        }
        return Page(items, items.isNotEmpty() && page < 30, page + 1)
    }

    fun popular(page: Int): Page {
        val json = api("/x/web-interface/popular", mapOf("ps" to "20", "pn" to (page + 1).toString()))
        val data = json.optJSONObject("data")
        val items = parseList(data?.optJSONArray("list"))
        return Page(items, items.isNotEmpty() && data?.optBoolean("no_more") != true, page + 1)
    }

    /** 排行榜（rid = 0 是全站，其它是分区），一次 100 条 */
    fun ranking(rid: Int): Page {
        val json = api(
            "/x/web-interface/ranking/v2",
            mapOf("rid" to rid.toString(), "type" to "all", "web_location" to "333.934"),
            wbi = true,
        )
        return Page(parseList(json.optJSONObject("data")?.optJSONArray("list")), false, 1)
    }

    fun search(keyword: String, page: Int): Page {
        val json = api(
            "/x/web-interface/wbi/search/type",
            mapOf("search_type" to "video", "keyword" to keyword, "page" to (page + 1).toString(), "page_size" to "30"),
            wbi = true,
        )
        val data = json.optJSONObject("data")
        val arr = data?.optJSONArray("result")
        val items = ArrayList<Video>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val bvid = o.optString("bvid")
                if (bvid.isEmpty()) continue
                items += Video(
                    bvid = bvid,
                    // 标题里带 <em class="keyword"> 高亮和 &quot; 之类的转义
                    title = android.text.Html.fromHtml(o.optString("title"), android.text.Html.FROM_HTML_MODE_LEGACY).toString(),
                    cover = cover(o.optString("pic")),
                    author = o.optString("author"),
                    duration = parseClock(o.optString("duration")),
                    views = o.optLong("play"),
                    face = o.optString("upic"),
                    danmaku = o.optLong("video_review"),
                    pubdate = o.optLong("pubdate"),
                )
            }
        }
        val pages = data?.optInt("numPages") ?: 0
        return Page(items, items.isNotEmpty() && page + 1 < pages, page + 1)
    }

    private fun plain(html: String): String =
        android.text.Html.fromHtml(html, android.text.Html.FROM_HTML_MODE_LEGACY).toString()

    /** 搜番剧 / 影视（kind = media_bangumi / media_ft） */
    fun searchMedia(keyword: String, page: Int, kind: String): Page {
        val json = api(
            "/x/web-interface/wbi/search/type",
            mapOf("search_type" to kind, "keyword" to keyword, "page" to (page + 1).toString()),
            wbi = true,
        )
        val data = json.optJSONObject("data")
        val arr = data?.optJSONArray("result")
        val items = ArrayList<Video>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val sid = o.optLong("season_id")
                if (sid <= 0) continue
                items += Video(
                    bvid = "ss$sid",
                    title = plain(o.optString("title")),
                    cover = cover(o.optString("cover"), wide = false),
                    author = o.optString("season_type_name"),
                    duration = 0,
                    views = 0L,
                    season = sid,
                    desc = o.optString("desc"),
                    total = o.optString("index_show"),
                    note = listOf(o.optString("season_type_name"), o.optString("areas"), o.optString("styles"))
                        .filter { it.isNotBlank() }.joinToString(" | "),
                    badge = o.optJSONArray("badges")?.optJSONObject(0)?.optString("text").orEmpty(),
                )
            }
        }
        val pages = data?.optInt("numPages") ?: 0
        return Page(items, items.isNotEmpty() && page + 1 < pages, page + 1)
    }

    fun searchLive(keyword: String, page: Int): Page {
        val json = api(
            "/x/web-interface/wbi/search/type",
            mapOf("search_type" to "live_room", "keyword" to keyword, "page" to (page + 1).toString()),
            wbi = true,
        )
        val data = json.optJSONObject("data")
        val arr = data?.optJSONArray("result")
        val items = ArrayList<Video>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val v = roomOf(o) ?: continue
                items += v.copy(title = plain(v.title), author = plain(v.author))
            }
        }
        val pages = data?.optInt("numPages") ?: 0
        return Page(items, items.isNotEmpty() && page + 1 < pages, page + 1)
    }

    /** 热搜词 */
    fun hotWords(): List<String> {
        val json = api("/x/web-interface/wbi/search/square", mapOf("limit" to "12"), wbi = true)
        val arr = json.optJSONObject("data")?.optJSONObject("trending")?.optJSONArray("list") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { o -> o.optString("show_name").ifEmpty { o.optString("keyword") } }?.takeIf { it.isNotBlank() }
        }
    }

    /** 本机搜索历史（最近 12 条） */
    fun searchHistory(): List<String> =
        sp?.getString("search_hist", "").orEmpty().split('\n').filter { it.isNotBlank() }

    fun addSearchHistory(q: String) {
        val list = (listOf(q) + searchHistory().filter { it != q }).take(12)
        sp?.edit()?.putString("search_hist", list.joinToString("\n"))?.apply()
    }

    fun clearSearchHistory() {
        sp?.edit()?.remove("search_hist")?.apply()
    }

    /* ------------------------------------------------------------ 番剧 / 影视 */

    /** 番剧页签：f1/f2 = 我的追番 / 追剧（登录），其它是各类型热门 */
    val PGC_CATEGORIES = listOf(
        Category("pgcf1", "我的追番", "番剧"),
        Category("pgcf2", "我的追剧", "番剧"),
        Category("pgc1", "番剧", "番剧", 1),
        Category("pgc4", "国创", "番剧", 4),
        Category("pgc5", "电视剧", "番剧", 5),
        Category("pgc2", "电影", "番剧", 2),
        Category("pgc3", "纪录片", "番剧", 3),
        Category("pgc7", "综艺", "番剧", 7),
    )

    private fun seasonOf(o: JSONObject): Video? {
        val sid = o.optLong("season_id")
        if (sid <= 0) return null
        val areas = o.optJSONArray("areas")
        val area = if (areas == null) "" else (0 until areas.length()).mapNotNull { areas.optJSONObject(it)?.optString("name") }.joinToString("/")
        val type = o.optString("season_type_name")
        val progress = o.optString("progress")
        val newEp = o.optJSONObject("new_ep")
        return Video(
            bvid = "ss$sid",
            title = o.optString("title"),
            cover = cover(o.optString("cover"), wide = false),
            author = type,
            duration = 0,
            views = 0L,
            season = sid,
            desc = o.optString("evaluate").ifEmpty { o.optString("subTitle") },
            total = newEp?.optString("index_show").orEmpty().ifEmpty { o.optString("index_show") },
            note = listOf(type, area).filter { it.isNotBlank() }.joinToString(" | ").let { meta ->
                listOf(if (progress.isNotBlank()) progress else "", meta).filter { it.isNotBlank() }.joinToString("  ·  ")
            }.ifEmpty { o.optString("order") },
            badge = o.optString("badge").ifEmpty { o.optJSONObject("badge_info")?.optString("text").orEmpty() },
        )
    }

    fun pgcFollow(type: Int, page: Int): Page {
        val mid = userMid.takeIf { it > 0 } ?: throw BiliException(-101, "先登录 B 站")
        val json = api(
            "/x/space/bangumi/follow/list",
            mapOf("type" to type.toString(), "follow_status" to "0", "pn" to (page + 1).toString(), "ps" to "30", "vmid" to mid.toString()),
        )
        val d = json.optJSONObject("data")
        val arr = d?.optJSONArray("list")
        val items = if (arr == null) emptyList() else (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::seasonOf) }
        val total = d?.optInt("total") ?: 0
        return Page(items, items.isNotEmpty() && (page + 1) * 30 < total, page + 1)
    }

    fun pgcIndex(seasonType: Int, page: Int): Page {
        val json = api(
            "/pgc/season/index/result",
            mapOf(
                "season_type" to seasonType.toString(), "st" to seasonType.toString(), "type" to "1",
                "order" to "3", "sort" to "0", "page" to (page + 1).toString(), "pagesize" to "30",
            ),
        )
        val d = json.optJSONObject("data")
        val arr = d?.optJSONArray("list")
        val items = if (arr == null) emptyList() else (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::seasonOf) }
        return Page(items, items.isNotEmpty() && d?.optInt("has_next", 0) == 1, page + 1)
    }

    data class Ep(val id: Long, val cid: Long, val aid: Long, val bvid: String, val title: String, val longTitle: String, val badge: String) {
        val label: String get() = (if (title.toIntOrNull() != null) "第${title}话" else title) + if (longTitle.isNotBlank()) " $longTitle" else ""
    }

    data class SeasonInfo(
        val id: Long,
        val title: String,
        val cover: String,
        val desc: String,
        val meta: String,
        val score: String,
        val total: String,
        val views: Long,
        val follows: Long,
        val danmaku: Long,
        val episodes: List<Ep>,
        val following: Boolean,
        /** 上次看到的那一集（ep_id），没看过为 0 */
        val lastEp: Long,
        val lastTimeSec: Long,
        val isDrama: Boolean,
    )

    /** 番剧详情（阻塞） */
    fun season(seasonId: Long): SeasonInfo {
        val json = api("/pgc/view/web/season", mapOf("season_id" to seasonId.toString()))
        val r = json.optJSONObject("result") ?: throw IOException("番剧信息为空")
        val eps = ArrayList<Ep>()
        val arr = r.optJSONArray("episodes")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val ep = Ep(
                    id = o.optLong("id").takeIf { it > 0 } ?: o.optLong("ep_id"),
                    cid = o.optLong("cid"),
                    aid = o.optLong("aid"),
                    bvid = o.optString("bvid"),
                    title = o.optString("title"),
                    longTitle = o.optString("long_title"),
                    badge = o.optString("badge"),
                )
                if (ep.id > 0 && ep.cid > 0) {
                    eps += ep
                    epMeta[epUrl(ep.id, ep.cid)] = longArrayOf(ep.aid, r.optLong("season_id"), ep.id)
                }
            }
        }
        val areas = r.optJSONArray("areas")
        val area = if (areas == null) "" else (0 until areas.length()).mapNotNull { areas.optJSONObject(it)?.optString("name") }.joinToString("/")
        val styles = r.optJSONArray("styles")
        val style = if (styles == null) "" else (0 until styles.length()).mapNotNull { styles.optString(it).takeIf { s -> s.isNotBlank() } }.joinToString("/")
        val st = r.optJSONObject("stat")
        val us = r.optJSONObject("user_status")
        val progress = us?.optJSONObject("progress")
        val type = r.optInt("type", 1)
        return SeasonInfo(
            id = r.optLong("season_id").takeIf { it > 0 } ?: seasonId,
            title = r.optString("title").ifEmpty { r.optString("season_title") },
            cover = cover(r.optString("cover"), wide = false),
            desc = r.optString("evaluate"),
            meta = listOf(
                r.optJSONObject("publish")?.optString("pub_time")?.take(4).orEmpty(),
                area, style,
            ).filter { it.isNotBlank() }.joinToString(" · "),
            score = r.optJSONObject("rating")?.optString("score").orEmpty(),
            total = r.optJSONObject("new_ep")?.optString("desc").orEmpty(),
            views = st?.optLong("views") ?: 0L,
            follows = st?.optLong("favorites") ?: 0L,
            danmaku = st?.optLong("danmakus") ?: 0L,
            episodes = eps,
            following = us?.optInt("follow") == 1,
            lastEp = progress?.optLong("last_ep_id") ?: 0L,
            lastTimeSec = progress?.optLong("last_time") ?: 0L,
            isDrama = type != 1 && type != 4,
        )
    }

    fun followSeason(seasonId: Long, follow: Boolean) {
        postApi(if (follow) "/pgc/web/follow/add" else "/pgc/web/follow/del", mapOf("season_id" to seasonId.toString()))
    }

    /** 番剧分集地址：bili://ep/<ep_id>/<cid> */
    fun epUrl(epId: Long, cid: Long): String = "$SCHEME://ep/$epId/$cid"

    fun parseEp(url: String): Pair<Long, Long>? {
        if (!url.startsWith("$SCHEME://ep/")) return null
        val parts = url.removePrefix("$SCHEME://ep/").split('/')
        val ep = parts.getOrNull(0)?.toLongOrNull() ?: return null
        val cid = parts.getOrNull(1)?.substringBefore('?')?.toLongOrNull() ?: return null
        return ep to cid
    }

    /** 番剧分集 → (aid, season_id, ep_id)，上报进度用 */
    private val epMeta = ConcurrentHashMap<String, LongArray>()

    fun seasonSeriesKey(seasonId: Long): String = seriesKey("ss$seasonId")

    /** "12:34" / "1:02:03" → 秒 */
    private fun parseClock(s: String): Int =
        s.split(':').mapNotNull { it.trim().toIntOrNull() }.fold(0) { acc, n -> acc * 60 + n }

    /* ------------------------------------------------------------ 详情 */

    private val views = ConcurrentHashMap<String, ViewInfo>()

    /** 视频信息和分 P（阻塞，放 IO 线程） */
    fun view(bvid: String): ViewInfo {
        val json = api("/x/web-interface/view", mapOf("bvid" to bvid))
        val d = json.optJSONObject("data") ?: throw IOException("视频信息为空")
        val pagesArr = d.optJSONArray("pages")
        val parts = ArrayList<Part>()
        if (pagesArr != null) {
            for (i in 0 until pagesArr.length()) {
                val p = pagesArr.optJSONObject(i) ?: continue
                val cid = p.optLong("cid")
                if (cid <= 0) continue
                parts += Part(cid, p.optString("part").ifEmpty { "P${i + 1}" }, p.optInt("duration"))
            }
        }
        if (parts.isEmpty() && d.optLong("cid") > 0) parts += Part(d.optLong("cid"), d.optString("title"), d.optInt("duration"))
        if (parts.isEmpty()) throw IOException("这个视频没有可播放的分 P")
        val v = ViewInfo(
            bvid = d.optString("bvid").ifEmpty { bvid },
            aid = d.optLong("aid"),
            title = d.optString("title"),
            cover = cover(d.optString("pic")),
            desc = d.optString("desc"),
            author = d.optJSONObject("owner")?.optString("name").orEmpty(),
            views = d.optJSONObject("stat")?.optLong("view") ?: 0L,
            pubdate = d.optLong("pubdate"),
            parts = parts,
        ).let { withStats(it, d) }
        views[bvid] = v
        return v
    }

    private fun withStats(v: ViewInfo, d: JSONObject): ViewInfo {
        val st = d.optJSONObject("stat")
        val owner = d.optJSONObject("owner")
        return v.copy(
            duration = d.optInt("duration"),
            ownerMid = owner?.optLong("mid") ?: 0L,
            ownerFace = owner?.optString("face").orEmpty(),
            danmaku = st?.optLong("danmaku") ?: 0L,
            likes = st?.optLong("like") ?: 0L,
            coins = st?.optLong("coin") ?: 0L,
            favorites = st?.optLong("favorite") ?: 0L,
            replies = st?.optLong("reply") ?: 0L,
        )
    }

    /* ---- 视频详情页：信息 + UP 主卡片 + 标签 + 相关推荐 + 我和它的关系 ---- */

    data class UpCard(val mid: Long, val name: String, val face: String, val fans: Long, val following: Boolean)

    data class VideoDetail(
        val view: ViewInfo,
        val up: UpCard,
        val tags: List<String>,
        val related: List<Video>,
    )

    /** 详情页一次拿全（阻塞） */
    fun videoDetail(bvid: String): VideoDetail {
        val json = runCatching { api("/x/web-interface/wbi/view/detail", mapOf("bvid" to bvid), wbi = true) }.getOrNull()
        val data = json?.optJSONObject("data")
        val viewObj = data?.optJSONObject("View")
        if (data == null || viewObj == null) {
            // detail 接口偶尔风控：退回普通 view，只是没有标签和推荐
            val v = view(bvid)
            return VideoDetail(v, UpCard(v.ownerMid, v.author, v.ownerFace, 0L, false), emptyList(), emptyList())
        }
        val pagesArr = viewObj.optJSONArray("pages")
        val parts = ArrayList<Part>()
        if (pagesArr != null) {
            for (i in 0 until pagesArr.length()) {
                val p = pagesArr.optJSONObject(i) ?: continue
                val cid = p.optLong("cid")
                if (cid > 0) parts += Part(cid, p.optString("part").ifEmpty { "P${i + 1}" }, p.optInt("duration"))
            }
        }
        if (parts.isEmpty() && viewObj.optLong("cid") > 0) parts += Part(viewObj.optLong("cid"), viewObj.optString("title"), viewObj.optInt("duration"))
        val v = withStats(
            ViewInfo(
                bvid = viewObj.optString("bvid").ifEmpty { bvid },
                aid = viewObj.optLong("aid"),
                title = viewObj.optString("title"),
                cover = cover(viewObj.optString("pic")),
                desc = viewObj.optString("desc"),
                author = viewObj.optJSONObject("owner")?.optString("name").orEmpty(),
                views = viewObj.optJSONObject("stat")?.optLong("view") ?: 0L,
                pubdate = viewObj.optLong("pubdate"),
                parts = parts,
            ),
            viewObj,
        )
        views[bvid] = v
        val card = data.optJSONObject("Card")
        val c = card?.optJSONObject("card")
        val up = UpCard(
            mid = c?.optString("mid")?.toLongOrNull() ?: v.ownerMid,
            name = c?.optString("name").orEmpty().ifEmpty { v.author },
            face = c?.optString("face").orEmpty().ifEmpty { v.ownerFace },
            fans = card?.optLong("follower") ?: c?.optLong("fans") ?: 0L,
            following = card?.optBoolean("following") == true,
        )
        val tagsArr = data.optJSONArray("Tags")
        val tags = if (tagsArr == null) emptyList() else (0 until tagsArr.length()).mapNotNull { tagsArr.optJSONObject(it)?.optString("tag_name")?.takeIf { t -> t.isNotBlank() } }
        val related = parseList(data.optJSONArray("Related"))
        return VideoDetail(v, up, tags, related)
    }

    data class Relation(val like: Boolean, val coins: Int, val favorite: Boolean, val following: Boolean)

    /** 我对这个视频点过赞 / 投过几个币 / 收藏没有（登录后） */
    fun relation(aid: Long): Relation {
        if (!loggedIn) return Relation(false, 0, false, false)
        val d = api("/x/web-interface/archive/relation", mapOf("aid" to aid.toString())).optJSONObject("data")
        return Relation(
            like = d?.optBoolean("like") == true,
            coins = d?.optInt("coin") ?: 0,
            favorite = d?.optBoolean("favorite") == true,
            following = d?.optBoolean("attention") == true,
        )
    }

    private fun postApi(path: String, form: Map<String, String>, host: String = "https://api.bilibili.com"): JSONObject {
        val token = csrf()
        if (token.isEmpty()) throw BiliException(-101, "先登录 B 站")
        val json = post(host + path, form + mapOf("csrf" to token))
        val code = json.optInt("code", 0)
        if (code != 0) throw BiliException(code, json.optString("message").ifEmpty { "错误码 $code" })
        return json
    }

    fun like(aid: Long, like: Boolean) {
        postApi("/x/web-interface/archive/like", mapOf("aid" to aid.toString(), "like" to if (like) "1" else "2"))
    }

    /** 投币（1 或 2 枚），[alsoLike] 顺手点赞 */
    fun coin(aid: Long, count: Int, alsoLike: Boolean) {
        postApi(
            "/x/web-interface/coin/add",
            mapOf("aid" to aid.toString(), "multiply" to count.coerceIn(1, 2).toString(), "select_like" to if (alsoLike) "1" else "0"),
        )
    }

    data class FavState(val folder: FavFolder, val contains: Boolean)

    /** 各收藏夹里有没有这个视频 */
    fun favStates(aid: Long): List<FavState> {
        val mid = userMid.takeIf { it > 0 } ?: return emptyList()
        val json = api("/x/v3/fav/folder/created/list-all", mapOf("up_mid" to mid.toString(), "rid" to aid.toString(), "type" to "2"))
        val arr = json.optJSONObject("data")?.optJSONArray("list") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            FavState(FavFolder(o.optLong("id"), o.optString("title").ifEmpty { "收藏夹" }, o.optInt("media_count")), o.optInt("fav_state") == 1)
        }
    }

    fun setFavorite(aid: Long, add: List<Long>, remove: List<Long>) {
        postApi(
            "/x/v3/fav/resource/deal",
            mapOf(
                "rid" to aid.toString(), "type" to "2",
                "add_media_ids" to add.joinToString(","), "del_media_ids" to remove.joinToString(","),
            ),
        )
    }

    fun follow(mid: Long, follow: Boolean) {
        postApi("/x/relation/modify", mapOf("fid" to mid.toString(), "act" to if (follow) "1" else "2", "re_src" to "11"))
    }

    fun addToView(aid: Long) {
        postApi("/x/v2/history/toview/add", mapOf("aid" to aid.toString()))
    }

    /** 详情页用（openDetail） */
    fun detail(item: SearchItem): Detail {
        if (item.vodId.startsWith("ss")) {
            val s = season(item.vodId.removePrefix("ss").toLongOrNull() ?: 0L)
            return Detail(
                episodes = s.episodes.map { epUrl(it.id, it.cid) },
                info = VideoInfo(s.title, s.cover, s.desc, s.total, s.meta.take(4), s.meta, ""),
            )
        }
        val v = view(item.vodId)
        val year = if (v.pubdate > 0) {
            java.text.SimpleDateFormat("yyyy", java.util.Locale.CHINA).format(java.util.Date(v.pubdate * 1000))
        } else {
            ""
        }
        return Detail(
            episodes = v.episodes,
            info = VideoInfo(
                title = v.title,
                cover = v.cover,
                desc = v.desc,
                remarks = listOf(
                    "UP 主：${v.author}",
                    if (v.views > 0) formatCount(v.views) + "播放" else "",
                    if (v.parts.size > 1) "共 ${v.parts.size} P" else "",
                ).filter { it.isNotEmpty() }.joinToString(" · "),
                year = year,
                area = "",
                actor = v.author,
            ),
        )
    }

    /* ------------------------------------------------------------ 播放 */

    private class Cached(val mpd: ByteArray, val at: Long)

    private val manifests = ConcurrentHashMap<String, Cached>()

    fun evict(url: String) {
        manifests.remove(url)
        parseRoom(url)?.let { liveStreams.remove(it) }
    }

    /** bili:// 地址 → DASH 清单（阻塞，Media3 加载线程里调用） */
    fun manifest(url: String): ByteArray {
        val now = System.currentTimeMillis()
        manifests[url]?.takeIf { now - it.at < MANIFEST_TTL_MS }?.let { return it.mpd }
        val ep = parseEp(url)
        val data = if (ep != null) {
            // 番剧 / 影视分集
            val json = api(
                "/pgc/player/web/playurl",
                mapOf(
                    "ep_id" to ep.first.toString(), "cid" to ep.second.toString(), "qn" to "127",
                    "fnval" to "4048", "fnver" to "0", "fourk" to "1",
                ),
            )
            json.optJSONObject("result") ?: json.optJSONObject("data") ?: throw IOException("播放地址为空")
        } else {
            val (bvid, cid) = parseEpisode(url) ?: throw IOException("B 站分 P 地址无效")
            val json = api(
                "/x/player/wbi/playurl",
                mapOf(
                    "bvid" to bvid, "cid" to cid.toString(), "qn" to "127", "fnval" to "4048",
                    "fnver" to "0", "fourk" to "1",
                ) + if (loggedIn) emptyMap() else mapOf("try_look" to "1"),
                wbi = true,
            )
            json.optJSONObject("data") ?: throw IOException("播放地址为空")
        }
        val dash = data.optJSONObject("dash")
            ?: throw IOException("这个视频没有 DASH 片源（可能是付费或互动视频）")
        val mpd = buildMpd(dash, data.optLong("timelength")).toByteArray()
        manifests[url] = Cached(mpd, now)
        if (manifests.size > 40) manifests.keys.take(10).forEach { manifests.remove(it) }
        return mpd
    }

    /** 本机能硬解哪些编码 */
    private val decodable: Set<String> by lazy {
        val out = HashSet<String>()
        runCatching {
            val list = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS)
            for (info in list.codecInfos) {
                if (info.isEncoder) continue
                info.supportedTypes.forEach { out += it.lowercase() }
            }
        }
        out
    }

    private fun mimeOfCodec(codecid: Int): String = when (codecid) {
        12 -> "video/hevc"
        13 -> "video/av01"
        else -> "video/avc"
    }

    private fun str(o: JSONObject, vararg keys: String): String {
        for (k in keys) {
            val v = o.optString(k)
            if (v.isNotEmpty() && v != "null") return v
        }
        return ""
    }

    private fun urlsOf(o: JSONObject): List<String> {
        val out = ArrayList<String>()
        str(o, "baseUrl", "base_url").takeIf { it.isNotEmpty() }?.let { out += it }
        val backups = o.optJSONArray("backupUrl") ?: o.optJSONArray("backup_url")
        if (backups != null) {
            for (i in 0 until backups.length()) {
                backups.optString(i).takeIf { it.isNotEmpty() }?.let { out += it }
            }
        }
        // PCDN / mcdn 节点经常连不上：放到最后；设置里打开「不用 PCDN」时有主 CDN 就直接丢掉
        fun isPcdn(u: String): Boolean {
            val host = Uri.parse(u).host.orEmpty()
            return host.contains("mcdn") || host.contains("szbdyd") || host.firstOrNull()?.isDigit() == true
        }
        val sorted = out.distinct().sortedBy { if (isPcdn(it)) 1 else 0 }
        return if (settingNoPcdn) sorted.filterNot(::isPcdn).ifEmpty { sorted } else sorted
    }

    private fun xml(s: String): String {
        val out = StringBuilder(s.length + 16)
        for (ch in s) {
            when (ch.code) {
                38 -> out.append("&amp;")
                60 -> out.append("&lt;")
                62 -> out.append("&gt;")
                34 -> out.append("&quot;")
                else -> out.append(ch)
            }
        }
        return out.toString()
    }

    private fun representation(sb: StringBuilder, o: JSONObject, id: String, video: Boolean) {
        val seg = o.optJSONObject("SegmentBase") ?: o.optJSONObject("segment_base") ?: return
        val init = str(seg, "Initialization", "initialization")
        val index = str(seg, "indexRange", "index_range")
        val urls = urlsOf(o)
        if (init.isEmpty() || index.isEmpty() || urls.isEmpty()) return
        sb.append("<Representation id=\"").append(id).append("\" bandwidth=\"").append(o.optLong("bandwidth", 1000_000))
            .append("\" codecs=\"").append(xml(o.optString("codecs"))).append('"')
        if (video) {
            sb.append(" width=\"").append(o.optInt("width")).append("\" height=\"").append(o.optInt("height")).append('"')
            str(o, "frameRate", "frame_rate").takeIf { it.isNotEmpty() }?.let { sb.append(" frameRate=\"").append(xml(it)).append('"') }
        }
        sb.append('>')
        urls.forEachIndexed { i, u ->
            sb.append("<BaseURL serviceLocation=\"s").append(i).append("\" dvb:priority=\"").append(i + 1)
                .append("\" dvb:weight=\"1\">").append(xml(toCdn(u))).append("</BaseURL>")
        }
        sb.append("<SegmentBase indexRange=\"").append(index).append("\"><Initialization range=\"").append(init)
            .append("\"/></SegmentBase></Representation>")
    }

    private fun buildMpd(dash: JSONObject, timelengthMs: Long): String {
        val videos = dash.optJSONArray("video") ?: JSONArray()
        val audios = dash.optJSONArray("audio") ?: JSONArray()
        val all = (0 until videos.length()).mapNotNull { videos.optJSONObject(it) }
        if (all.isEmpty()) throw IOException("没有可用的视频流")
        // 一个清单里只放一种编码（混编码不能无缝切清晰度）：选本机能解、清晰度最高的那种，同档优先 AVC
        // 设置：过滤超过 60 帧的视频（老电视解高帧率容易掉帧、音画不同步）
        val frameOk = { o: JSONObject -> !settingNo60 || (str(o, "frameRate", "frame_rate").toDoubleOrNull() ?: 0.0) <= 61.0 }
        val byCodec = all.filter(frameOk).ifEmpty { all }.groupBy { it.optInt("codecid", 7) }
        val usable = byCodec.filterKeys { c -> c == 7 || decodable.contains(mimeOfCodec(c)) }.ifEmpty { byCodec }
        // 设置：编码偏好（有这种编码就用它）
        val preferred = when (settingCodec) {
            1 -> 7
            2 -> 12
            3 -> 13
            else -> 0
        }
        val codec = if (preferred != 0 && usable.containsKey(preferred)) preferred else usable.keys.maxWithOrNull(
            compareBy<Int> { c -> usable[c].orEmpty().maxOf { it.optInt("id") } }
                .thenBy { c -> when (c) { 7 -> 3; 12 -> 2; else -> 1 } },
        ) ?: 7
        var chosen = usable[codec].orEmpty().sortedByDescending { it.optInt("id") }
        // 设置：只加载最高清晰度（不让播放器按网速自动降档）
        if (settingTopOnly && chosen.isNotEmpty()) chosen = chosen.take(1)

        val durSec = dash.optLong("duration").takeIf { it > 0 } ?: (timelengthMs / 1000)
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
            .append("<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" xmlns:dvb=\"urn:dvb:dash:dash-extensions:2014-1\"")
            .append(" profiles=\"urn:mpeg:dash:profile:isoff-on-demand:2011\" type=\"static\"")
            .append(" minBufferTime=\"PT1.5S\" mediaPresentationDuration=\"PT").append(durSec.coerceAtLeast(1)).append("S\">")
            .append("<Period id=\"0\" start=\"PT0S\">")
        sb.append("<AdaptationSet id=\"1\" contentType=\"video\" mimeType=\"video/mp4\" segmentAlignment=\"true\" startWithSAP=\"1\">")
        chosen.forEachIndexed { i, v -> representation(sb, v, "v${v.optInt("id")}_$i", video = true) }
        sb.append("</AdaptationSet>")
        val audioList = (0 until audios.length()).mapNotNull { audios.optJSONObject(it) }.sortedByDescending { it.optLong("bandwidth") }
        if (audioList.isNotEmpty()) {
            sb.append("<AdaptationSet id=\"2\" contentType=\"audio\" mimeType=\"audio/mp4\" segmentAlignment=\"true\" startWithSAP=\"1\" lang=\"zh\">")
            audioList.forEachIndexed { i, a -> representation(sb, a, "a${a.optInt("id")}_$i", video = false) }
            sb.append("</AdaptationSet>")
        }
        sb.append("</Period></MPD>")
        return sb.toString()
    }

    /* ------------------------------------------------------------ 出错提示 */

    fun readableFailure(error: Throwable, action: String): String {
        RunLog.w("bili", "${action}失败", error)
        val chain = generateSequence(error) { it.cause }.take(8).toList()
        val bili = chain.filterIsInstance<BiliException>().firstOrNull()
        return when {
            chain.any { it is UnknownHostException } -> "网络连接不可用"
            chain.any { it is SocketTimeoutException } -> "连接 B 站超时，请稍后重试"
            chain.any { it is SSLException } -> "安全连接失败，请检查网络和设备时间"
            bili != null -> when (bili.code) {
                -404, 62002, 62004 -> "视频不存在或已被删除"
                -403, 87008, -10403 -> "这个视频需要登录或大会员才能看"
                -352, -412, 412 -> "请求被 B 站风控拦截，稍后再试"
                else -> "${action}失败：${bili.message}"
            }
            else -> "${action}失败：" + (error.message ?: error.javaClass.simpleName)
        }
    }
}

package com.dpadtv.client

import android.net.Uri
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
 *   · 未登录：用 try_look 拿游客清晰度（一般到 1080P）
 */
object Bili {
    const val SCHEME = "bili"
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
    )

    data class Page(val items: List<Video>, val hasMore: Boolean, val next: Int)

    data class Part(val cid: Long, val title: String, val duration: Int)

    data class ViewInfo(
        val bvid: String,
        val title: String,
        val cover: String,
        val desc: String,
        val author: String,
        val views: Long,
        val pubdate: Long,
        val parts: List<Part>,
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

    fun category(id: String): Category? = CATEGORIES.firstOrNull { it.id == id }

    /* ------------------------------------------------------------ 伪地址 */

    fun episodeUrl(bvid: String, cid: Long): String = "$SCHEME://v/$bvid/$cid"

    fun isBili(url: String): Boolean = url.startsWith("$SCHEME://")

    fun isBiliItem(item: SearchItem): Boolean = item.sourceUrl == SOURCE_URL

    fun seriesKey(bvid: String): String = "bili:$bvid"

    /** bili://v/<bvid>/<cid> → (bvid, cid) */
    fun parseEpisode(url: String): Pair<String, Long>? {
        if (!isBili(url)) return null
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
    fun subtitle(v: Video): String = listOf(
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
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var cookie = ""

    /** 游客身份：buvid3 / buvid4（搜索等接口没有它会被 -412 拦下） */
    private fun cookie(): String {
        cookie.takeIf { it.isNotEmpty() }?.let { return it }
        synchronized(this) {
            cookie.takeIf { it.isNotEmpty() }?.let { return it }
            val nut = System.currentTimeMillis() / 1000
            val got = runCatching {
                val d = rawGet("https://api.bilibili.com/x/frontend/finger/spi", "").optJSONObject("data")
                (d?.optString("b_3").orEmpty()) to (d?.optString("b_4").orEmpty())
            }.getOrNull()
            val b3 = got?.first?.takeIf { it.isNotEmpty() }
                ?: (java.util.UUID.randomUUID().toString().uppercase() + (10000..99999).random() + "infoc")
            val b4 = got?.second.orEmpty()
            cookie = buildString {
                append("buvid3=").append(b3).append("; b_nut=").append(nut)
                if (b4.isNotEmpty()) append("; buvid4=").append(Uri.encode(b4))
            }
            return cookie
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
    private fun api(path: String, params: Map<String, String>, wbi: Boolean = false): JSONObject {
        for (attempt in 0..1) {
            val query = if (wbi) signedQuery(params) else plainQuery(params)
            val url = "https://api.bilibili.com$path" + if (query.isEmpty()) "" else "?$query"
            val json = rawGet(url, cookie())
            val code = json.optInt("code", 0)
            if (code == 0) return json
            // -352 / -412：风控。换一个游客身份、刷新签名密钥再试一次
            if (attempt == 0 && (code == -352 || code == -412)) {
                cookie = ""
                mixinAt = 0L
                continue
            }
            throw BiliException(code, json.optString("message").ifEmpty { "错误码 $code" })
        }
        throw BiliException(-352, "请求被 B 站风控拦截")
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
            views = stat?.optLong("view") ?: 0L,
            parts = o.optInt("videos"),
        )
    }

    private fun parseList(arr: JSONArray?): List<Video> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { parseVideo(it) } }
    }

    /** 分类页签的一页（阻塞，放 IO 线程） */
    fun browse(cat: Category, page: Int): Page = when {
        cat.id == "rcmd" -> recommend(page)
        cat.id == "popular" -> popular(page)
        cat.rid != null -> ranking(cat.rid)
        else -> Page(emptyList(), false, page)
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
                )
            }
        }
        val pages = data?.optInt("numPages") ?: 0
        return Page(items, items.isNotEmpty() && page + 1 < pages, page + 1)
    }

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
            title = d.optString("title"),
            cover = cover(d.optString("pic")),
            desc = d.optString("desc"),
            author = d.optJSONObject("owner")?.optString("name").orEmpty(),
            views = d.optJSONObject("stat")?.optLong("view") ?: 0L,
            pubdate = d.optLong("pubdate"),
            parts = parts,
        )
        views[bvid] = v
        return v
    }

    /** 详情页用（openDetail） */
    fun detail(item: SearchItem): Detail {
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
    }

    /** bili:// 地址 → DASH 清单（阻塞，Media3 加载线程里调用） */
    fun manifest(url: String): ByteArray {
        val now = System.currentTimeMillis()
        manifests[url]?.takeIf { now - it.at < MANIFEST_TTL_MS }?.let { return it.mpd }
        val (bvid, cid) = parseEpisode(url) ?: throw IOException("B 站分 P 地址无效")
        val json = api(
            "/x/player/wbi/playurl",
            mapOf(
                "bvid" to bvid, "cid" to cid.toString(), "qn" to "127", "fnval" to "4048",
                "fnver" to "0", "fourk" to "1", "try_look" to "1",
            ),
            wbi = true,
        )
        val data = json.optJSONObject("data") ?: throw IOException("播放地址为空")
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
        // PCDN / mcdn 节点经常连不上：放到最后
        return out.distinct().sortedBy { u ->
            val host = Uri.parse(u).host.orEmpty()
            if (host.contains("mcdn") || host.contains("szbdyd") || host.firstOrNull()?.isDigit() == true) 1 else 0
        }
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
        val byCodec = all.groupBy { it.optInt("codecid", 7) }
        val usable = byCodec.filterKeys { c -> c == 7 || decodable.contains(mimeOfCodec(c)) }.ifEmpty { byCodec }
        val codec = usable.keys.maxWithOrNull(
            compareBy<Int> { c -> usable[c].orEmpty().maxOf { it.optInt("id") } }
                .thenBy { c -> when (c) { 7 -> 3; 12 -> 2; else -> 1 } },
        ) ?: 7
        val chosen = usable[codec].orEmpty().sortedByDescending { it.optInt("id") }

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

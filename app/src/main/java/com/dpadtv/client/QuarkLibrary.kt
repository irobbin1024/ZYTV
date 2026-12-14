package com.dpadtv.client

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 夸克网盘媒体库：把整个网盘里的视频扫一遍，按目录归成「剧」或「电影」，再用豆瓣补上分类和海报。
 *
 * 归类规则（按目录看）：
 *   · 一个目录里有 2 个以上视频、且多数文件名带集数（S01E02 / EP02 / 第2集 / 02.mp4 …）→ 这个目录是一部剧
 *     目录名本身是「Season 2 / S02 / 第二季」这种时，剧名取上一级目录名 + 第 N 季
 *   · 否则目录里的每个视频各算一部电影（片名取文件名去掉画质、编码等后缀）
 * 结果存在 App 私有目录（quark_library.json）；重新扫描时保留已经查到的豆瓣信息。
 */
object QuarkLibrary {

    data class Episode(val fid: String, val name: String, val size: Long)

    data class Entry(
        /** 剧 = 所在目录的 fid；电影 = 文件 fid */
        val id: String,
        val title: String,
        val series: Boolean,
        val episodes: List<Episode>,
        val thumb: String,
        val updatedAt: Long,
        val path: String,
        val year: String = "",
        /** 电影 / 电视剧 / 美剧 / 英剧 / 日剧 / 韩剧 / 国产剧 / 港台剧 / 动漫 / 综艺 / 纪录片 */
        val category: String = "",
        val cover: String = "",
        val rating: String = "",
        val doubanId: String = "",
        /** 已经查过豆瓣（查不到也算，避免每次重扫都查） */
        val looked: Boolean = false,
    ) {
        val displayCategory: String get() = category.ifEmpty { if (series) "电视剧" else "电影" }
        val poster: String get() = cover.ifEmpty { thumb }

        fun toJson(): JSONObject = JSONObject()
            .put("id", id).put("title", title).put("series", series)
            .put("eps", JSONArray().apply { episodes.forEach { put(JSONObject().put("f", it.fid).put("n", it.name).put("s", it.size)) } })
            .put("thumb", thumb).put("updatedAt", updatedAt).put("path", path).put("year", year)
            .put("category", category).put("cover", cover).put("rating", rating).put("doubanId", doubanId).put("looked", looked)

        companion object {
            fun fromJson(o: JSONObject): Entry? {
                val id = o.optString("id")
                if (id.isEmpty()) return null
                val eps = o.optJSONArray("eps") ?: JSONArray()
                return Entry(
                    id = id,
                    title = o.optString("title"),
                    series = o.optBoolean("series"),
                    episodes = (0 until eps.length()).mapNotNull { i ->
                        eps.optJSONObject(i)?.let { Episode(it.optString("f"), it.optString("n"), it.optLong("s")) }
                    },
                    thumb = o.optString("thumb"),
                    updatedAt = o.optLong("updatedAt"),
                    path = o.optString("path"),
                    year = o.optString("year"),
                    category = o.optString("category"),
                    cover = o.optString("cover"),
                    rating = o.optString("rating"),
                    doubanId = o.optString("doubanId"),
                    looked = o.optBoolean("looked"),
                )
            }
        }
    }

    /** 分类页签的顺序（只显示有内容的） */
    val CATEGORY_ORDER = listOf("电影", "电视剧", "国产剧", "美剧", "英剧", "日剧", "韩剧", "港台剧", "动漫", "综艺", "纪录片")

    @Volatile
    private var cache: List<Entry>? = null

    @Volatile
    var scannedAt: Long = 0L
        private set

    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, "quark_library.json")

    fun entries(ctx: Context): List<Entry> {
        cache?.let { return it }
        val f = file(ctx)
        val list = runCatching {
            val o = JSONObject(f.readText())
            scannedAt = o.optLong("scannedAt")
            val arr = o.optJSONArray("entries") ?: JSONArray()
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let { e -> Entry.fromJson(e) } }
        }.getOrDefault(emptyList())
        cache = list
        return list
    }

    fun entry(ctx: Context, id: String): Entry? = entries(ctx).firstOrNull { it.id == id }

    @Synchronized
    private fun save(ctx: Context, list: List<Entry>, scanned: Long = scannedAt) {
        cache = list
        scannedAt = scanned
        val o = JSONObject().put("scannedAt", scanned).put("entries", JSONArray().apply { list.forEach { put(it.toJson()) } })
        runCatching { file(ctx).writeText(o.toString()) }
    }

    fun clear(ctx: Context) {
        cache = emptyList()
        scannedAt = 0L
        runCatching { file(ctx).delete() }
    }

    fun categories(list: List<Entry>): List<String> {
        val present = list.map { it.displayCategory }.toSet()
        return CATEGORY_ORDER.filter { it in present } + present.filter { it !in CATEGORY_ORDER }.sorted()
    }

    fun search(list: List<Entry>, query: String): List<Entry> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        return list.filter { it.title.lowercase().contains(q) || it.path.lowercase().contains(q) }
    }

    /* ------------------------------------------------------------ 扫描 */

    private const val MAX_DIRS = 2000
    private const val MAX_DEPTH = 8
    /** 太小的视频多半是花絮、预告、样片 */
    private const val MIN_VIDEO_BYTES = 30L * 1024 * 1024

    /**
     * 全盘扫描（阻塞，放 IO 线程）。[progress] 报告进度文案。
     * 已有条目的豆瓣信息按 id 保留。
     */
    fun scan(ctx: Context, quark: QuarkApi, progress: (String) -> Unit): List<Entry> {
        val old = entries(ctx).associateBy { it.id }
        val found = ArrayList<Entry>()
        data class Dir(val fid: String, val name: String, val path: String, val parentName: String, val depth: Int)
        val queue = ArrayDeque<Dir>()
        queue.add(Dir("0", "", "", "", 0))
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_DIRS) {
            if (Thread.currentThread().isInterrupted) break
            val d = queue.removeFirst()
            visited++
            if (visited % 10 == 0) progress("正在扫描网盘…已看 $visited 个目录，找到 ${found.size} 部")
            val files = runCatching { quark.list(d.fid) }.getOrElse {
                if (it is QuarkApi.QuarkException && it.code == 401) throw it
                emptyList()
            }
            found += groupDir(d.fid, d.name, d.path, d.parentName, d.depth, files)
            if (d.depth < MAX_DEPTH) {
                files.filter { it.dir }.forEach { sub ->
                    queue.add(Dir(sub.fid, sub.name, d.path + "/" + sub.name, d.name, d.depth + 1))
                }
            }
        }
        val merged = found.map { e -> old[e.id]?.let { o -> e.withMeta(o) } ?: e }
        save(ctx, merged, System.currentTimeMillis())
        return merged
    }

    /** 只重扫一个剧目录（追剧刷新、分享转存后调用），返回更新后的条目 */
    fun refreshDir(ctx: Context, quark: QuarkApi, dirFid: String, name: String, path: String, parentName: String): List<Entry> {
        val files = quark.list(dirFid)
        val fresh = groupDir(dirFid, name, path, parentName, 1, files).toMutableList()
        // 子目录（比如分享里按季分的文件夹）也看一层
        files.filter { it.dir }.forEach { sub ->
            runCatching { quark.list(sub.fid) }.getOrNull()?.let {
                fresh += groupDir(sub.fid, sub.name, "$path/${sub.name}", name, 2, it)
            }
        }
        val all = entries(ctx)
        val old = all.associateBy { it.id }
        val freshIds = fresh.map { it.id }.toSet()
        val updated = fresh.map { e -> old[e.id]?.let { o -> e.withMeta(o) } ?: e }
        save(ctx, updated + all.filter { it.id !in freshIds })
        return updated
    }

    /** 一部剧的最新集数（追剧刷新用）；拿不到返回 null */
    fun refreshEntry(ctx: Context, quark: QuarkApi, id: String): Entry? {
        val e = entry(ctx, id) ?: return null
        if (!e.series) return e
        val name = e.path.substringAfterLast('/')
        val parent = e.path.substringBeforeLast('/', "").substringAfterLast('/')
        return runCatching { refreshDir(ctx, quark, id, name, e.path, parent) }.getOrNull()?.firstOrNull { it.id == id }
    }

    private fun Entry.withMeta(o: Entry) = copy(
        year = year.ifEmpty { o.year }, category = o.category, cover = o.cover,
        rating = o.rating, doubanId = o.doubanId, looked = o.looked,
    )

    private fun groupDir(fid: String, name: String, path: String, parentName: String, depth: Int, files: List<QuarkApi.QFile>): List<Entry> {
        val videos = files.filter { it.isVideo && (it.size == 0L || it.size >= MIN_VIDEO_BYTES) }
            .sortedWith(compareBy({ episodeNumber(it.name) ?: Int.MAX_VALUE }, { it.name }))
        if (videos.isEmpty()) return emptyList()
        val epLike = videos.count { episodeNumber(it.name) != null }
        val isSeries = depth > 0 && videos.size >= 2 && epLike * 10 >= videos.size * 6
        if (isSeries) {
            val title = seriesTitle(name, parentName)
            return listOf(
                Entry(
                    id = fid,
                    title = title,
                    series = true,
                    episodes = videos.map { Episode(it.fid, it.name, it.size) },
                    thumb = videos.firstOrNull { it.thumbnail.isNotEmpty() }?.thumbnail.orEmpty(),
                    updatedAt = videos.maxOf { it.updatedAt },
                    path = path,
                    year = yearOf(name) ?: yearOf(videos.first().name).orEmpty(),
                ),
            )
        }
        return videos.map { v ->
            val fromFile = cleanTitle(v.name.substringBeforeLast('.'))
            // 文件名洗完没剩什么（比如「movie.mkv」「1080p.mp4」）→ 用目录名
            val title = if (fromFile.length >= 2 && !GENERIC.matches(fromFile)) fromFile else cleanTitle(name).ifEmpty { fromFile }
            Entry(
                id = v.fid,
                title = title.ifEmpty { v.name },
                series = false,
                episodes = listOf(Episode(v.fid, v.name, v.size)),
                thumb = v.thumbnail,
                updatedAt = v.updatedAt,
                path = "$path/${v.name}",
                year = yearOf(v.name) ?: yearOf(name).orEmpty(),
            )
        }
    }

    /* ------------------------------------------------------------ 文件名处理 */

    private val GENERIC = Regex("(?i)^(movie|video|film|sample|正片|电影|未命名|新建文件夹|\\d+)$")
    private val SEASON_DIR = Regex("(?i)^(?:season\\s*(\\d{1,2})|s(\\d{1,2})|第\\s*([0-9一二三四五六七八九十]{1,3})\\s*季)$")
    private val YEAR = Regex("(?<!\\d)(19[3-9]\\d|20[0-4]\\d)(?!\\d)")
    private val EP_PATTERNS = listOf(
        Regex("(?i)s\\d{1,2}\\s*e(\\d{1,4})"),
        Regex("(?i)(?<![a-z])ep?\\s*(\\d{1,4})(?!\\d)"),
        Regex("第\\s*(\\d{1,4})\\s*[集话話期]"),
        Regex("^\\s*\\[?(\\d{1,3})\\]?(?=[\\s._\\-\\]]|$)"),
        Regex("[\\s._\\-\\[【](\\d{1,3})[\\s._\\-\\]】]"),
    )
    private val NOISE = Regex(
        "(?i)(?<![a-z0-9])(2160p|1080p|720p|480p|4k|8k|uhd|hdr10\\+?|hdr|dv|dovi|web-?dl|webrip|bluray|blu-ray|bdrip|remux|hdtv|" +
            "x264|x265|h\\.?264|h\\.?265|hevc|avc|aac|ac3|dts(-hd)?|truehd|atmos|ddp?5\\.1|10bit|60fps)(?![a-z0-9])" +
            "|国语|粤语|中字|双语|中英|简繁|内封|内嵌|特效|无删减|完整版|高清|超清|蓝光|全集|未删减",
    )

    fun episodeNumber(name: String): Int? {
        val base = name.substringBeforeLast('.')
        for (p in EP_PATTERNS) {
            val n = p.find(base)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            // 年份不是集数
            if (n in 1900..2099) continue
            return n
        }
        return null
    }

    private fun yearOf(name: String): String? = YEAR.find(name)?.value

    fun cleanTitle(raw: String): String {
        var s = raw
        s = s.replace(Regex("【[^】]*】|\\[[^\\]]*\\]"), " ")
        s = s.replace('.', ' ').replace('_', ' ')
        // 在年份 / S01E01 / 画质这些位置截断
        val cut = listOfNotNull(
            YEAR.find(s)?.range?.first,
            Regex("(?i)\\bs\\d{1,2}(e\\d{1,3})?\\b").find(s)?.range?.first,
            Regex("(?i)\\bep?\\s*\\d{1,4}\\b").find(s)?.range?.first,
            Regex("第\\s*\\d{1,4}\\s*[集话話期]").find(s)?.range?.first,
            NOISE.find(s)?.range?.first,
        ).filter { it > 0 }.minOrNull()
        if (cut != null) s = s.substring(0, cut)
        s = s.replace(Regex("[(（][^)）]*[)）]"), " ")
        return s.replace(Regex("\\s+"), " ").trim().trim('-', '·', ' ', '(', '（', '[', '【', '_')
    }

    private fun seriesTitle(dirName: String, parentName: String): String {
        val m = SEASON_DIR.find(dirName.trim())
        if (m != null && parentName.isNotEmpty()) {
            val n = m.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty()
            val num = n.toIntOrNull()?.let { Hongguo.chineseNumber(it) } ?: n
            return cleanTitle(parentName) + " 第${num}季"
        }
        val clean = cleanTitle(dirName)
        // 剧集目录名里的「第二季」要保留（cleanTitle 不会去掉它）
        return clean.ifEmpty { dirName }
    }

    /* ------------------------------------------------------------ 豆瓣分类 */

    /**
     * 给还没查过的条目补豆瓣信息（阻塞，放 IO 线程）。走 LibreTV 已有的代理访问豆瓣：
     *   · subject_suggest 按片名搜到条目（有年份时优先年份对得上的）
     *   · subject_abstract 拿地区、类型、是不是剧集 → 归到电影 / 美剧 / 日剧 / 动漫……
     * 每条之间停一下，一次最多查 [limit] 条，避免被豆瓣限流。
     */
    fun pendingLookups(ctx: Context): Int = entries(ctx).count { !it.looked }

    fun classify(ctx: Context, api: Api, limit: Int = 150, progress: (String) -> Unit): Int {
        val list = entries(ctx).toMutableList()
        var done = 0
        for (i in list.indices) {
            if (done >= limit || Thread.currentThread().isInterrupted) break
            val e = list[i]
            if (e.looked) continue
            progress("正在查豆瓣分类…${done + 1}：${e.title}")
            try {
                list[i] = lookup(api, e)
            } catch (x: Exception) {
                // 网络 / LibreTV 没登录这类问题：先停下，下次再查；解析不了的条目记为查过
                if (x is HttpError || x is java.io.IOException) {
                    save(ctx, list)
                    throw x
                }
                list[i] = e.copy(looked = true)
            }
            done++
            if (done % 10 == 0) save(ctx, list)
            runCatching { Thread.sleep(700) }
        }
        save(ctx, list)
        return done
    }

    private fun lookup(api: Api, e: Entry): Entry {
        val query = e.title.replace(Regex("\\s*第[一二三四五六七八九十0-9]+季$"), "").trim()
        if (query.length < 2) return e.copy(looked = true)
        val suggest = JSONArray(api.proxyGet("https://movie.douban.com/j/subject_suggest?q=" + java.net.URLEncoder.encode(query, "UTF-8")))
        val candidates = (0 until suggest.length()).mapNotNull { suggest.optJSONObject(it) }
            .filter { it.optString("type") == "movie" || it.optString("type").isEmpty() }
        if (candidates.isEmpty()) return e.copy(looked = true)
        val pick = candidates.firstOrNull { e.year.isNotEmpty() && it.optString("year") == e.year }
            ?: candidates.firstOrNull { it.optString("episode").isNotEmpty() == e.series }
            ?: candidates.first()
        val id = pick.optString("id")
        var category = ""
        var rating = ""
        runCatching {
            val abs = JSONObject(api.proxyGet("https://movie.douban.com/j/subject_abstract?subject_id=$id")).optJSONObject("subject")
            if (abs != null) {
                rating = abs.optString("rate")
                val types = abs.optJSONArray("types")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()
                val region = abs.optString("region")
                val isTv = abs.optBoolean("is_tv", e.series)
                category = categoryOf(types, region, isTv)
            }
        }
        if (category.isEmpty()) category = if (pick.optString("episode").isNotEmpty() || e.series) "电视剧" else "电影"
        return e.copy(
            looked = true,
            doubanId = id,
            cover = pick.optString("img").replace("s_ratio_poster", "m_ratio_poster"),
            year = e.year.ifEmpty { pick.optString("year") },
            rating = rating,
            category = category,
        )
    }

    private fun categoryOf(types: List<String>, region: String, isTv: Boolean): String = when {
        types.any { it.contains("动画") } -> "动漫"
        types.any { it.contains("纪录") } -> "纪录片"
        types.any { it.contains("真人秀") || it.contains("脱口秀") } -> "综艺"
        !isTv -> "电影"
        region.contains("美国") || region.contains("加拿大") -> "美剧"
        region.contains("英国") -> "英剧"
        region.contains("日本") -> "日剧"
        region.contains("韩国") -> "韩剧"
        region.contains("香港") || region.contains("台湾") -> "港台剧"
        region.contains("中国") -> "国产剧"
        else -> "电视剧"
    }
}

package com.zytv.client

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * MCP 要动界面 / 用主界面状态的那部分，由 MainActivity 实现。
 * 除标明「阻塞」的以外都可以在任意线程调用（实现里自己切主线程）。
 */
interface McpHost {
    /** 当前在哪个页面、App 是否在前台、服务器连接状态 */
    fun appStatus(): JSONObject
    /** 在线搜索（阻塞，走启用的片源）；没有可用片源时抛异常 */
    fun searchOnline(keyword: String): SearchResult
    /** 拿分集（阻塞） */
    fun detailOf(item: SearchItem): Detail
    fun playItem(item: SearchItem, detail: Detail, index: Int, fromStart: Boolean)
    fun openDetail(item: SearchItem)
    fun showResults(keyword: String, items: List<SearchItem>)
    fun resume(h: HistoryEntry)
    /** 打开媒体库 / 夸克页；titleId 非空时打开详情，play = true 时直接播放 */
    fun openLibrary(scope: String, titleId: String, play: Boolean, season: Int, episode: Int, fromStart: Boolean)
    /** 切到某个页面；返回 null = 成功，否则是错误原因 */
    fun navigate(page: String, query: String): String?
    fun toast(text: String)
    fun key(code: String)
    fun input(text: String, done: Boolean): JSONObject
    /** 连接新服务器（阻塞） */
    fun connect(url: String, password: String): JSONObject
    fun reconnect()
    fun playLive(channels: List<Channel>, index: Int)
    fun api(): Api?
    fun promptUpdate(tag: String)
    fun startUpdate()
    fun syncNow(): String
    fun afterSettingsChanged()
}

class McpError(msg: String) : Exception(msg)

/** ZYTV 提供给 AI 助手的全部工具 */
class McpTools(private val prefs: Prefs, private val host: McpHost) {

    private class Tool(
        val name: String,
        val title: String,
        val description: String,
        val schema: JSONObject,
        val readOnly: Boolean,
        val destructive: Boolean,
        val config: Boolean,
        val openWorld: Boolean,
        val run: (JSONObject) -> JSONObject,
    )

    private val tools = LinkedHashMap<String, Tool>()

    /** 最近搜索 / 详情里见过的条目：AI 回传 source_url + vod_id 时补全片名和封面 */
    private val seen = ConcurrentHashMap<String, SearchItem>()

    fun has(name: String) = tools.containsKey(name)

    fun list(): JSONArray {
        val arr = JSONArray()
        tools.values.forEach { t ->
            arr.put(JSONObject()
                .put("name", t.name)
                .put("title", t.title)
                .put("description", t.description + if (t.config) "（需要在电视上打开「允许修改配置」）" else "")
                .put("inputSchema", t.schema)
                .put("annotations", JSONObject()
                    .put("title", t.title)
                    .put("readOnlyHint", t.readOnly)
                    .put("destructiveHint", t.destructive)
                    .put("idempotentHint", t.readOnly)
                    .put("openWorldHint", t.openWorld)))
        }
        return arr
    }

    fun call(name: String, args: JSONObject): JSONObject {
        val t = tools[name] ?: throw McpError("没有这个工具：$name")
        return try {
            if (t.config && !prefs.mcpAllowConfig) {
                throw McpError("电视上没有允许 AI 修改配置：请用户在「设置 → AI 助手（MCP）」里打开「允许修改配置」后再试")
            }
            val out = t.run(args)
            JSONObject()
                .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", out.toString(1))))
                .put("structuredContent", out)
                .put("isError", false)
        } catch (e: Exception) {
            val msg = if (e is McpError) e.message.orEmpty() else (e.message ?: e.javaClass.simpleName)
            JSONObject()
                .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "出错了：$msg")))
                .put("isError", true)
        }
    }

    fun resources(): JSONArray {
        val arr = JSONArray()
        listOf(
            Triple("zytv://status", "电视当前状态", "get_status"),
            Triple("zytv://playback", "正在播放", "get_playback"),
            Triple("zytv://history", "最近播放", "list_history"),
            Triple("zytv://settings", "当前设置", "get_settings"),
        ).forEach { (uri, title, _) ->
            arr.put(JSONObject().put("uri", uri).put("name", uri.substringAfter("://")).put("title", title).put("mimeType", "application/json"))
        }
        return arr
    }

    fun readResource(uri: String): String? {
        val tool = when (uri) {
            "zytv://status" -> "get_status"
            "zytv://playback" -> "get_playback"
            "zytv://history" -> "list_history"
            "zytv://settings" -> "get_settings"
            else -> return null
        }
        return tools[tool]?.run?.invoke(JSONObject())?.toString(1)
    }

    /* ================================================================ 参数和结构 */

    private fun obj(vararg props: Pair<String, JSONObject>, required: List<String> = emptyList()): JSONObject {
        val p = JSONObject()
        props.forEach { p.put(it.first, it.second) }
        val o = JSONObject().put("type", "object").put("properties", p)
        if (required.isNotEmpty()) o.put("required", JSONArray(required))
        return o
    }

    private fun str(desc: String) = JSONObject().put("type", "string").put("description", desc)
    private fun int(desc: String, min: Int? = null, max: Int? = null) = JSONObject().put("type", "integer").put("description", desc)
        .apply { min?.let { put("minimum", it) }; max?.let { put("maximum", it) } }
    private fun num(desc: String) = JSONObject().put("type", "number").put("description", desc)
    private fun bool(desc: String) = JSONObject().put("type", "boolean").put("description", desc)
    private fun choice(desc: String, vararg values: String) = JSONObject().put("type", "string").put("description", desc).put("enum", JSONArray(values.toList()))

    private fun reqStr(a: JSONObject, k: String): String =
        a.optString(k, "").trim().ifEmpty { throw McpError("缺少参数 $k") }

    private fun optInt(a: JSONObject, k: String): Int? = if (a.has(k) && !a.isNull(k)) a.optInt(k) else null

    private fun tool(
        name: String, title: String, description: String, schema: JSONObject = obj(),
        readOnly: Boolean = false, destructive: Boolean = false, config: Boolean = false, openWorld: Boolean = false,
        run: (JSONObject) -> JSONObject,
    ) {
        tools[name] = Tool(name, title, description, schema, readOnly, destructive, config, openWorld, run)
    }

    private fun ok(msg: String) = JSONObject().put("ok", true).put("message", msg)

    private val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)
    private fun time(ms: Long): String = if (ms <= 0) "" else timeFmt.format(Date(ms))

    private fun hms(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    private fun norm(s: String): String =
        s.replace(Regex("[（(\\[【][^）)\\]】]*[）)\\]】]"), "")
            .replace(Regex("[\\s·:：!！?？,，.。\\-—_~、|《》「」\"']+"), "")
            .lowercase()

    private fun key(sourceUrl: String, vodId: String) = "$sourceUrl#$vodId"

    private fun remember(item: SearchItem) { seen[key(item.sourceUrl, item.vodId)] = item }

    /** AI 回传的 source_url + vod_id → 完整条目（见过就用见过的，没见过就按片源配置拼一个） */
    private fun itemFrom(a: JSONObject): SearchItem {
        val url = reqStr(a, "source_url")
        val id = reqStr(a, "vod_id")
        seen[key(url, id)]?.let { return it }
        val title = a.optString("title", "")
        val srcName = when (url) {
            Hongguo.SOURCE_URL -> Hongguo.SOURCE_NAME
            else -> prefs.sources().firstOrNull { it.url == url }?.name ?: url.substringAfter("//").substringBefore('/')
        }
        return SearchItem(srcName, id, title, a.optString("cover", ""), "", "", "", url)
    }

    /** 续播应该从哪一集开始：看到一半的那集；最后看的那集已看完就下一集 */
    private fun resumeIndex(eps: List<String>): Int {
        val started = eps.indexOfLast { prefs.isStarted(it) }
        if (started < 0) return 0
        return if (prefs.isWatched(eps[started]) && started < eps.lastIndex) started + 1 else started
    }

    private fun itemJson(item: SearchItem) = JSONObject()
        .put("source_name", item.sourceName).put("source_url", item.sourceUrl).put("vod_id", item.vodId)

    private fun libScope(a: JSONObject, def: String = "library"): String =
        when (a.optString("scope", def)) { "quark" -> "quark"; "all" -> "all"; else -> "" }

    private fun libTitles(scope: String): List<LibTitle> =
        if (scope == "all") MediaLibrary.snapshot() else MediaLibrary.scoped(scope)

    private fun ensureLibrary() {
        // MainActivity 一启动就会 init；这里兜底（幂等）
        if (MediaLibrary.snapshot().isEmpty()) runCatching { MediaLibrary.init(appCtx ?: return) }
    }

    var appCtx: android.content.Context? = null

    private fun fileProgress(uri: String): JSONObject {
        val pos = prefs.progressOf(uri)
        val dur = prefs.durationOf(uri)
        return JSONObject().put("watched", prefs.isWatched(uri)).put("position", if (pos > 0) hms(pos) else "")
            .put("duration", if (dur > 0) hms(dur) else "")
    }

    private fun titleSummary(t: LibTitle): JSONObject {
        val o = JSONObject()
            .put("id", t.id)
            .put("kind", if (t.isTv) "tv" else "movie")
            .put("title", t.title)
            .put("year", t.year)
            .put("scope", if (MediaLibrary.inScope(t, "quark")) "quark" else "library")
        if (t.originalTitle.isNotEmpty() && t.originalTitle != t.title) o.put("original_title", t.originalTitle)
        if (t.rating > 0) o.put("rating", t.rating)
        if (t.genres.isNotEmpty()) o.put("genres", JSONArray(t.genres))
        if (t.isTv) {
            val eps = t.orderedEpisodes()
            o.put("seasons", t.seasons.size).put("episodes", eps.size)
                .put("watched_episodes", eps.count { prefs.isWatched(it.file.uri) })
        } else {
            val f = t.files.firstOrNull()
            if (f != null) {
                o.put("watched", prefs.isWatched(f.uri))
                if (f.badges.isNotEmpty()) o.put("badges", JSONArray(f.badges))
            }
        }
        if (t.favorite) o.put("favorite", true)
        return o
    }

    private fun findTitle(a: JSONObject): LibTitle {
        ensureLibrary()
        val id = reqStr(a, "id")
        return MediaLibrary.title(id) ?: throw McpError("媒体库里没有这个条目：$id（用 search_library 或 list_library 查 id）")
    }

    private fun matchLibrary(q: String, scope: String, year: Int = 0): List<LibTitle> {
        ensureLibrary()
        val n = norm(q)
        if (n.isEmpty()) return emptyList()
        val all = libTitles(scope)
        fun score(t: LibTitle): Int {
            val names = listOf(t.title, t.originalTitle).filter { it.isNotEmpty() }.map { norm(it) }
            var s = when {
                names.any { it == n } -> 100
                names.any { it.startsWith(n) } -> 70
                names.any { it.contains(n) } -> 50
                n.length >= 2 && names.any { n.contains(it) && it.length >= 2 } -> 30
                t.cast.any { norm(it.name) == n } || norm(t.director) == n -> 20
                t.episodes.any { norm(it.title).contains(n) } -> 10
                else -> 0
            }
            if (s > 0 && year > 0 && t.year == year) s += 15
            if (s > 0 && year > 0 && t.year != 0 && t.year != year) s -= 25
            return s
        }
        return all.map { it to score(it) }.filter { it.second > 0 }.sortedByDescending { it.second }.map { it.first }
    }

    /* ================================================================ 工具注册 */

    init {
        registerStatus()
        registerOnline()
        registerLibrary()
        registerHistory()
        registerPlayback()
        registerRemote()
        registerSettings()
    }

    /* ---------------------------------------------------------------- 状态 */

    private fun registerStatus() {
        tool("get_status", "电视当前状态",
            "电视上的 ZYTV 现在的整体状态：在哪个页面、App 是否在前台、LibreTV 服务器是否连上、是否在播放（片名 / 进度）、媒体库规模和扫描状态、是否有新版本。",
            readOnly = true) {
            val o = host.appStatus()
            val pb = PlayerBridge.current?.status()
            if (pb != null && pb.optBoolean("active")) {
                o.put("playback", JSONObject()
                    .put("title", pb.optString("title")).put("item", pb.optString("item"))
                    .put("position", pb.optString("position")).put("duration", pb.optString("duration"))
                    .put("playing", pb.optBoolean("playing")))
            } else {
                o.put("playback", JSONObject.NULL)
            }
            ensureLibrary()
            o.put("library", JSONObject()
                .put("titles", MediaLibrary.scoped("").size)
                .put("quark_titles", MediaLibrary.scoped("quark").size)
                .put("scanning", MediaLibrary.scanning)
                .put("scan_status", MediaLibrary.scanStatus)
                .put("last_scan", time(MediaLibrary.lastMediaScanAt)))
            o.put("version", BuildConfig.VERSION_NAME)
            val latest = prefs.latestTag
            o.put("update", JSONObject().put("latest", latest).put("available", UpdateChecker.isNewer(latest, BuildConfig.VERSION_NAME)))
            o.put("quark_logged_in", prefs.quarkCookie.isNotBlank())
            o.put("mcp_allow_config", prefs.mcpAllowConfig)
            o
        }
    }

    /* ---------------------------------------------------------------- 在线片源 */

    private fun registerOnline() {
        tool("search_videos", "搜索在线片源",
            "在 LibreTV 已启用的采集站里搜片（和电视上的搜索一样，耗时几秒到十几秒）。结果按片名分组，每组列出各个来源的 source_url + vod_id，" +
                "播放时把它们传给 play_video。show_on_tv = true 时电视同时跳到搜索结果页。",
            obj("keyword" to str("片名、演员等关键词"),
                "limit" to int("最多返回多少部（默认 15）", 1, 50),
                "show_on_tv" to bool("是否同时在电视上显示搜索结果（默认 false）"),
                required = listOf("keyword")),
            readOnly = true, openWorld = true) { a ->
            val kw = reqStr(a, "keyword")
            val r = host.searchOnline(kw)
            r.items.forEach { remember(it) }
            if (a.optBoolean("show_on_tv", false) && r.items.isNotEmpty()) host.showResults(kw, r.items)
            val limit = a.optInt("limit", 15).coerceIn(1, 50)
            val groups = r.items.groupBy { it.name }.entries
                .sortedByDescending { (name, _) -> if (norm(name) == norm(kw)) 2 else if (norm(name).contains(norm(kw))) 1 else 0 }
                .take(limit)
            val arr = JSONArray()
            groups.forEach { (name, items) ->
                val first = items.first()
                arr.put(JSONObject()
                    .put("title", name).put("year", first.year).put("type", first.typeName).put("remarks", first.remarks)
                    .put("sources", JSONArray(items.map { itemJson(it) })))
            }
            JSONObject().put("keyword", kw).put("total", r.items.groupBy { it.name }.size)
                .put("failed_sources", r.failures).put("results", arr)
        }

        tool("get_video_detail", "在线片子详情",
            "拿一部在线片子的简介和分集列表（含每集看过没有、看到哪），以及续播应该从第几集开始。",
            obj("source_url" to str("search_videos 返回的 source_url"), "vod_id" to str("search_videos 返回的 vod_id"),
                required = listOf("source_url", "vod_id")),
            readOnly = true, openWorld = true) { a ->
            val item = itemFrom(a)
            val d = host.detailOf(item)
            val eps = JSONArray()
            d.episodes.take(300).forEachIndexed { i, u ->
                eps.put(fileProgress(u).put("episode", i + 1))
            }
            JSONObject()
                .put("title", d.info.title.ifEmpty { item.name }).put("year", d.info.year).put("area", d.info.area)
                .put("actors", d.info.actor).put("remarks", d.info.remarks)
                .put("description", d.info.desc.replace(Regex("<[^>]{0,40}>"), " ").replace(Regex("\\s+"), " ").trim().take(500))
                .put("episode_count", d.episodes.size).put("resume_episode", resumeIndex(d.episodes) + 1)
                .put("episodes", eps).put("source", itemJson(item))
        }

        tool("play_video", "播放在线片子",
            "在电视上播放一部在线片子。不指定 episode 时从上次看到的地方续播；from_start = true 从头播放。",
            obj("source_url" to str("来源地址（search_videos 返回）"), "vod_id" to str("片子 id（search_videos 返回）"),
                "title" to str("片名（可选，用于显示）"), "episode" to int("第几集，从 1 开始（可选）", 1),
                "from_start" to bool("从头播放（默认 false）"),
                required = listOf("source_url", "vod_id")),
            openWorld = true) { a ->
            val item = itemFrom(a)
            if (Bili.isBiliItem(item)) throw McpError("B 站视频请用 open_detail 打开后在电视上选择")
            val d = host.detailOf(item)
            if (d.episodes.isEmpty()) throw McpError("这个来源没有可播放地址，换一个来源试试")
            val ep = optInt(a, "episode")
            val idx = ep?.let { (it - 1).coerceIn(0, d.episodes.lastIndex) } ?: resumeIndex(d.episodes)
            host.playItem(item, d, idx, a.optBoolean("from_start", false))
            val title = d.info.title.ifEmpty { item.name }
            ok("电视开始播放「$title」" + if (d.episodes.size > 1) " 第 ${idx + 1} 集（共 ${d.episodes.size} 集）" else "")
                .put("title", title).put("episode", idx + 1).put("episode_count", d.episodes.size)
        }

        tool("search_and_play", "找片并播放",
            "一步到位：按片名找片并在电视上播放。默认先找本地媒体库 / 夸克网盘，找不到再搜在线片源（优先片名完全一致、年份匹配的，" +
                "来源加载失败会自动换下一个）。可以指定季、集。",
            obj("title" to str("片名"), "season" to int("第几季（剧集，可选）", 1), "episode" to int("第几集（可选）", 1),
                "year" to int("年份（可选，用来区分同名片）"),
                "prefer" to choice("先找哪里（默认 auto = 媒体库优先）", "auto", "library", "online"),
                "from_start" to bool("从头播放（默认 false）"),
                required = listOf("title")),
            openWorld = true) { a ->
            val q = reqStr(a, "title")
            val prefer = a.optString("prefer", "auto")
            val season = optInt(a, "season") ?: 0
            val episode = optInt(a, "episode") ?: 0
            val year = optInt(a, "year") ?: 0
            val fromStart = a.optBoolean("from_start", false)
            if (prefer != "online") {
                val hit = matchLibrary(q, "all", year).firstOrNull()
                if (hit != null) {
                    val sc = if (MediaLibrary.inScope(hit, "quark")) "quark" else ""
                    host.openLibrary(sc, hit.id, true, season, episode, fromStart)
                    return@tool ok("在${if (sc == "quark") "夸克网盘" else "媒体库"}里找到「${hit.title}」${if (hit.year > 0) "（${hit.year}）" else ""}，电视开始播放" +
                        if (episode > 0) "（${if (season > 0) "第 $season 季 " else ""}第 $episode 集）" else "")
                        .put("from", if (sc == "quark") "quark" else "library").put("id", hit.id)
                }
                if (prefer == "library") throw McpError("媒体库和夸克网盘里都没有「$q」")
            }
            val kw = if (season > 1) "$q 第${season}季" else q
            var r = host.searchOnline(kw)
            if (r.items.isEmpty() && kw != q) r = host.searchOnline(q)
            r.items.forEach { remember(it) }
            if (r.items.isEmpty()) throw McpError("在线片源里也没搜到「$q」")
            val nq = norm(kw)
            val nq0 = norm(q)
            val ranked = r.items.sortedByDescending { it2 ->
                val n = norm(it2.name)
                var s = when {
                    n == nq -> 100
                    n == nq0 -> 90
                    n.startsWith(nq0) -> 60
                    n.contains(nq0) -> 40
                    else -> 0
                }
                if (year > 0 && it2.year == year.toString()) s += 20
                s
            }
            val bestName = ranked.first().name
            val candidates = ranked.filter { it.name == bestName }.take(5)
            var lastErr = ""
            for (item in candidates) {
                if (Bili.isBiliItem(item)) continue
                val d = try { host.detailOf(item) } catch (e: Exception) { lastErr = e.message ?: ""; continue }
                if (d.episodes.isEmpty()) continue
                val idx = if (episode > 0) (episode - 1).coerceIn(0, d.episodes.lastIndex) else resumeIndex(d.episodes)
                host.playItem(item, d, idx, fromStart)
                return@tool ok("电视开始播放「${d.info.title.ifEmpty { item.name }}」" +
                    (if (d.episodes.size > 1) " 第 ${idx + 1} 集（共 ${d.episodes.size} 集）" else "") + "，来源：${item.sourceName}")
                    .put("from", "online").put("source", itemJson(item)).put("episode", idx + 1)
            }
            throw McpError("搜到了「$bestName」，但 ${candidates.size} 个来源都打不开" + if (lastErr.isNotEmpty()) "（$lastErr）" else "")
        }

        tool("open_detail", "在电视上打开详情页",
            "在电视上打开一部在线片子的详情页（让用户自己在电视上选集 / 换源）。B 站视频也用这个。",
            obj("source_url" to str("来源地址"), "vod_id" to str("片子 id"), "title" to str("片名（可选）"),
                required = listOf("source_url", "vod_id"))) { a ->
            val item = itemFrom(a)
            host.openDetail(item)
            ok("电视已打开「${item.name.ifEmpty { item.vodId }}」的详情页")
        }
    }

    /* ---------------------------------------------------------------- 媒体库 / 夸克 */

    private fun registerLibrary() {
        val scopeArg = choice("范围：library = 局域网媒体库（默认），quark = 夸克网盘，all = 全部", "library", "quark", "all")

        tool("list_library", "浏览媒体库",
            "列出媒体库（或夸克网盘）里的电影 / 剧集，支持按类型、风格筛选和排序、分页。",
            obj("scope" to scopeArg,
                "kind" to choice("类型（默认 all）", "all", "movie", "tv"),
                "genre" to str("风格，例如 科幻、剧情（可选）"),
                "unwatched_only" to bool("只看没看完的（默认 false）"),
                "sort" to choice("排序（默认 added = 最近添加）", "added", "title", "year", "rating"),
                "limit" to int("每页条数（默认 30）", 1, 200), "offset" to int("跳过前多少条（默认 0）", 0)),
            readOnly = true) { a ->
            ensureLibrary()
            var list = libTitles(libScope(a))
            when (a.optString("kind", "all")) { "movie" -> list = list.filter { !it.isTv }; "tv" -> list = list.filter { it.isTv } }
            a.optString("genre", "").takeIf { it.isNotBlank() }?.let { g -> list = list.filter { t -> t.genres.any { it.contains(g) } } }
            if (a.optBoolean("unwatched_only", false)) {
                list = list.filter { t -> if (t.isTv) t.episodes.any { !prefs.isWatched(it.file.uri) } else t.files.none { prefs.isWatched(it.uri) } }
            }
            list = when (a.optString("sort", "added")) {
                "title" -> list.sortedBy { it.sortTitle }
                "year" -> list.sortedByDescending { it.year }
                "rating" -> list.sortedByDescending { it.rating }
                else -> list.sortedByDescending { it.addedAt }
            }
            val off = a.optInt("offset", 0).coerceAtLeast(0)
            val lim = a.optInt("limit", 30).coerceIn(1, 200)
            JSONObject().put("total", list.size).put("offset", off)
                .put("genres", JSONArray(MediaLibrary.genres(libTitles(libScope(a))).take(30)))
                .put("items", JSONArray(list.drop(off).take(lim).map { titleSummary(it) }))
        }

        tool("search_library", "搜索媒体库",
            "在媒体库 / 夸克网盘里按片名、原名、演员、导演、分集标题搜索。",
            obj("query" to str("关键词"), "scope" to choice("范围（默认 all）", "library", "quark", "all"),
                "year" to int("年份（可选）"), required = listOf("query")),
            readOnly = true) { a ->
            val hits = matchLibrary(reqStr(a, "query"), libScope(a, "all"), optInt(a, "year") ?: 0)
            JSONObject().put("total", hits.size).put("items", JSONArray(hits.take(30).map { titleSummary(it) }))
        }

        tool("get_library_title", "媒体库条目详情",
            "媒体库里一部片子的完整资料：简介、导演演员、文件（格式标签、字幕、原盘章节），剧集还有每一集的看过状态和进度。",
            obj("id" to str("条目 id（list_library / search_library 返回）"), required = listOf("id")),
            readOnly = true) { a ->
            val t = findTitle(a)
            val o = titleSummary(t)
                .put("overview", t.overview.take(800))
                .put("director", t.director)
                .put("cast", JSONArray(t.cast.take(12).map { c -> if (c.role.isNotEmpty()) "${c.name}（${c.role}）" else c.name }))
                .put("metadata_source", t.source)
            if (t.isTv) {
                val eps = JSONArray()
                t.orderedEpisodes().forEach { e ->
                    eps.put(fileProgress(e.file.uri).put("season", e.season).put("episode", e.episode).put("title", e.title))
                }
                o.put("episode_list", eps)
            } else {
                o.put("files", JSONArray(t.files.map { f ->
                    fileProgress(f.uri).put("name", f.name).put("size_gb", "%.1f".format(f.size / 1073741824.0))
                        .put("badges", JSONArray(f.badges)).put("disc", f.isDisc)
                        .put("subtitles", JSONArray(f.subs.map { it.label }))
                        .put("chapters", f.chapters.size)
                }))
            }
            o
        }

        tool("play_library_title", "播放媒体库里的片子",
            "在电视上播放媒体库 / 夸克网盘里的片子。剧集不指定集数时播放「下一集」（没看完的那一集）。",
            obj("id" to str("条目 id"), "season" to int("第几季（可选）", 0), "episode" to int("第几集（可选）", 1),
                "from_start" to bool("从头播放（默认 false）"), required = listOf("id"))) { a ->
            val t = findTitle(a)
            val sc = if (MediaLibrary.inScope(t, "quark")) "quark" else ""
            val season = optInt(a, "season") ?: 0
            val episode = optInt(a, "episode") ?: 0
            if (t.isTv && episode > 0 && t.episodes.none { it.episode == episode && (season == 0 || it.season == season) }) {
                throw McpError("「${t.title}」没有${if (season > 0) "第 $season 季" else ""}第 $episode 集")
            }
            host.openLibrary(sc, t.id, true, season, episode, a.optBoolean("from_start", false))
            ok("电视开始播放「${t.title}」" + if (episode > 0) "（${if (season > 0) "第 $season 季 " else ""}第 $episode 集）" else "")
        }

        tool("open_library", "打开媒体库页面",
            "在电视上打开媒体库或夸克网盘页面；给了 id 就打开那部片子的详情页（不播放）。",
            obj("scope" to choice("library 或 quark（默认 library）", "library", "quark"), "id" to str("条目 id（可选）"))) { a ->
            val id = a.optString("id", "")
            val t = if (id.isNotEmpty()) findTitle(a) else null
            val sc = if (t != null) (if (MediaLibrary.inScope(t, "quark")) "quark" else "") else libScope(a)
            host.openLibrary(sc, id, false, 0, 0, false)
            ok(if (t != null) "电视已打开「${t.title}」" else "电视已打开${if (sc == "quark") "夸克网盘" else "媒体库"}")
        }

        tool("mark_library_watched", "标记看过 / 没看",
            "把媒体库里一部片子（或剧集的某一集 / 某一季 / 全部）标记为看过或没看。",
            obj("id" to str("条目 id"), "watched" to bool("true = 看过（默认），false = 没看"),
                "season" to int("只标这一季（可选）", 0), "episode" to int("只标这一集（可选）", 1),
                required = listOf("id"))) { a ->
            val t = findTitle(a)
            val watched = a.optBoolean("watched", true)
            val season = optInt(a, "season")
            val episode = optInt(a, "episode")
            val uris = if (t.isTv) {
                t.orderedEpisodes().filter { (season == null || it.season == season) && (episode == null || it.episode == episode) }.map { it.file.uri }
            } else t.files.map { it.uri }
            if (uris.isEmpty()) throw McpError("没有匹配的集")
            uris.forEach { if (watched) prefs.markWatched(it) else prefs.unmarkWatched(it) }
            host.afterSettingsChanged()
            ok("已把「${t.title}」的 ${uris.size} 个文件标记为${if (watched) "看过" else "没看"}")
        }

        tool("set_library_favorite", "媒体库收藏",
            "收藏 / 取消收藏媒体库里的一部片子。",
            obj("id" to str("条目 id"), "favorite" to bool("true = 收藏（默认）"), required = listOf("id"))) { a ->
            val t = findTitle(a)
            t.favorite = a.optBoolean("favorite", true)
            MediaLibrary.update(t)
            ok((if (t.favorite) "已收藏" else "已取消收藏") + "「${t.title}」")
        }

        tool("list_media_sources", "媒体库的共享和文件夹",
            "列出已添加的局域网共享（SMB / WebDAV / FTP / SFTP，不含密码）、加入媒体库的文件夹，以及扫描状态。",
            readOnly = true) { _ ->
            ensureLibrary()
            val shares = JSONArray(NetFs.userShares().map { s ->
                JSONObject().put("id", s.id).put("name", s.name).put("protocol", s.protocol).put("host", s.host)
                    .put("port", s.port).put("share", s.share).put("user", s.user)
            })
            val all = MediaLibrary.snapshot()
            val folders = JSONArray((MediaLibrary.foldersOf("") + MediaLibrary.foldersOf("quark")).map { f ->
                JSONObject().put("id", f.id).put("name", f.name).put("share_id", f.shareId).put("path", f.path)
                    .put("kind", f.kind).put("titles", all.count { it.folderId == f.id })
            })
            JSONObject().put("shares", shares).put("folders", folders)
                .put("scanning", MediaLibrary.scanning).put("scan_status", MediaLibrary.scanStatus)
                .put("last_scan", time(MediaLibrary.lastMediaScanAt)).put("quark_last_scan", time(MediaLibrary.lastScanAt))
        }

        tool("scan_library", "重新扫描媒体库",
            "后台重新扫描媒体库或夸克网盘（增量，没变的文件不重读）。rescrape = true 时重新联网刮削资料。扫描进度用 get_status 看。",
            obj("scope" to choice("library（默认）或 quark", "library", "quark"),
                "rescrape" to bool("重新刮削全部资料（默认 false，较慢）"))) { a ->
            ensureLibrary()
            if (MediaLibrary.scanning) throw McpError("正在扫描：" + MediaLibrary.scanStatus)
            val sc = libScope(a)
            val folders = if (sc == "quark") listOf(MediaLibrary.ensureQuarkFolder().id) else MediaLibrary.foldersOf("").map { it.id }
            if (folders.isEmpty()) throw McpError("媒体库里还没有文件夹，先在电视上添加共享")
            MediaLibrary.scan(folders, a.optBoolean("rescrape", false), host.api())
            ok("开始扫描 ${folders.size} 个文件夹")
        }
    }

    /* ---------------------------------------------------------------- 历史 / 收藏 / 追剧 / 直播 */

    private fun registerHistory() {
        tool("list_history", "最近播放",
            "最近播放记录（新的在前）：片名、第几集、看到哪、来源。index 用于 resume_history / remove_history。",
            obj("limit" to int("条数（默认 20）", 1, 100)), readOnly = true) { a ->
            val list = prefs.history().take(a.optInt("limit", 20).coerceIn(1, 100))
            JSONObject().put("items", JSONArray(list.mapIndexed { i, h ->
                JSONObject().put("index", i + 1).put("title", h.title).put("episode", h.episodeLabel)
                    .put("position", hms(h.positionMs)).put("duration", if (h.durationMs > 0) hms(h.durationMs) else "")
                    .put("percent", if (h.durationMs > 0) (h.positionMs * 100 / h.durationMs).toInt() else 0)
                    .put("source", h.sourceName).put("updated_at", time(h.updatedAt))
            }))
        }

        tool("resume_history", "续播",
            "从最近播放里续播一条（按 index，或按片名模糊匹配最近的一条）。",
            obj("index" to int("list_history 里的序号，从 1 开始", 1), "title" to str("片名（不给 index 时用）"))) { a ->
            val list = prefs.history()
            val h = optInt(a, "index")?.let { list.getOrNull(it - 1) }
                ?: a.optString("title", "").takeIf { it.isNotBlank() }?.let { q -> list.firstOrNull { norm(it.title).contains(norm(q)) } }
                ?: throw McpError("最近播放里没有找到")
            host.resume(h)
            ok("电视开始续播「${h.title}」${h.episodeLabel}")
        }

        tool("remove_history", "删除播放记录",
            "从最近播放里删掉一条（不影响片子本身的进度标记以外的数据）。",
            obj("index" to int("list_history 里的序号", 1), required = listOf("index")),
            destructive = true) { a ->
            val h = prefs.history().getOrNull(a.optInt("index") - 1) ?: throw McpError("没有这一条")
            prefs.removeHistory(h.playUrl)
            host.afterSettingsChanged()
            ok("已删除「${h.title}」的播放记录")
        }

        tool("list_favorites", "收藏、追剧和直播收藏",
            "列出收藏的片子、追剧（含新增集数）和收藏的直播频道。",
            readOnly = true) { _ ->
            JSONObject()
                .put("favorites", JSONArray(prefs.favShows().map { f ->
                    JSONObject().put("title", f.title).put("source_name", f.sourceName).put("source_url", f.sourceUrl).put("vod_id", f.vodId)
                }))
                .put("follows", JSONArray(prefs.follows().map { f ->
                    JSONObject().put("title", f.title).put("episodes", f.episodeCount).put("seen", f.seenCount).put("new", f.newCount)
                        .put("source_name", f.sourceName).put("source_url", f.sourceUrl).put("vod_id", f.vodId)
                }))
                .put("live_channels", JSONArray(prefs.favorites().mapIndexed { i, c ->
                    JSONObject().put("index", i + 1).put("name", c.name).put("group", c.group)
                }))
        }

        tool("set_favorite", "收藏在线片子",
            "收藏 / 取消收藏一部在线片子。",
            obj("source_url" to str("来源地址"), "vod_id" to str("片子 id"), "title" to str("片名"),
                "favorite" to bool("true = 收藏（默认）"), required = listOf("source_url", "vod_id", "title"))) { a ->
            val item = itemFrom(a)
            val title = a.optString("title").ifEmpty { item.name }
            val want = a.optBoolean("favorite", true)
            if (prefs.isFavShow(item.sourceUrl, item.vodId) != want) prefs.toggleFavShow(FavShow.of(item, title, item.pic))
            host.afterSettingsChanged()
            ok((if (want) "已收藏" else "已取消收藏") + "「$title」")
        }

        tool("set_follow", "追剧",
            "追剧 / 取消追剧（追剧后电视会提醒有更新）。",
            obj("source_url" to str("来源地址"), "vod_id" to str("片子 id"), "title" to str("片名"),
                "follow" to bool("true = 追剧（默认）"), required = listOf("source_url", "vod_id", "title")),
            openWorld = true) { a ->
            val item = itemFrom(a)
            val title = a.optString("title").ifEmpty { item.name }
            val want = a.optBoolean("follow", true)
            val cur = prefs.followOf(item.sourceUrl, item.vodId)
            if (want && cur == null) {
                val d = host.detailOf(item)
                val seen = d.episodes.count { prefs.isWatched(it) }
                prefs.toggleFollow(FollowShow(title, d.info.cover.ifEmpty { item.pic }, item.vodId, item.sourceName, item.sourceUrl, d.episodes.size, seen))
            } else if (!want && cur != null) {
                prefs.removeFollow(cur.identity)
            }
            host.afterSettingsChanged()
            ok((if (want) "已追剧" else "已取消追剧") + "「$title」")
        }

        tool("play_live_channel", "播放直播频道",
            "播放收藏的直播频道（按名字模糊匹配或按序号）。频道列表见 list_favorites 的 live_channels。",
            obj("name" to str("频道名，例如 CCTV-1、湖南卫视"), "index" to int("live_channels 里的序号", 1))) { a ->
            val favs = prefs.favorites()
            if (favs.isEmpty()) throw McpError("还没有收藏的直播频道：先在电视的直播页收藏几个")
            val idx = optInt(a, "index")?.let { it - 1 }
                ?: a.optString("name", "").takeIf { it.isNotBlank() }?.let { q ->
                    val n = norm(q)
                    favs.indexOfFirst { norm(it.name) == n }.takeIf { it >= 0 } ?: favs.indexOfFirst { norm(it.name).contains(n) }
                }
                ?: 0
            if (idx !in favs.indices) throw McpError("收藏里没有这个频道")
            host.playLive(favs.map { Channel(it.name, it.url, it.group, "") }, idx)
            ok("电视开始播放直播：${favs[idx].name}")
        }
    }

    /* ---------------------------------------------------------------- 播放控制 */

    private fun registerPlayback() {
        tool("get_playback", "正在播放",
            "当前播放的详细状态：片名、第几集 / 共几集、进度、是否暂停、倍速、视频格式、可选的音轨 / 字幕（带序号和当前选中）、原盘章节。",
            readOnly = true) { _ ->
            PlayerBridge.current?.status() ?: JSONObject().put("active", false).put("message", "现在没有在播放")
        }

        tool("playback_control", "播放控制",
            "控制正在进行的播放：play / pause / toggle / stop（退出播放）/ next / previous（下一集上一集，直播是换台）/ " +
                "seek_forward / seek_back（seconds 秒，默认用设置里的步长）/ seek_to（跳到 seconds 秒处）/ restart（从头）/ episode（跳到第 episode 集）。",
            obj("action" to choice("动作", "play", "pause", "toggle", "stop", "next", "previous", "seek_forward", "seek_back", "seek_to", "restart", "episode"),
                "seconds" to num("seek_forward / seek_back 的秒数，或 seek_to 的目标位置（秒）"),
                "episode" to int("action = episode 时跳到第几集", 1),
                required = listOf("action"))) { a ->
            val c = PlayerBridge.current ?: throw McpError("现在没有在播放")
            val action = reqStr(a, "action")
            val args = JSONObject()
            if (a.has("seconds")) args.put("seconds", a.optDouble("seconds"))
            if (a.has("episode")) args.put("episode", a.optInt("episode"))
            val r = c.command(action, args)
            if (!r.optBoolean("ok")) throw McpError(r.optString("error", "失败"))
            r
        }

        tool("set_playback_options", "音轨 / 字幕 / 倍速 / 章节 / 弹幕",
            "调整正在播放的选项，可以一次给多个：speed 倍速（0.25 ~ 4）、audio_track 音轨序号、subtitle_track 字幕序号（0 = 关闭）、" +
                "chapter 跳到第几章（原盘）、danmaku 弹幕开关、audio_delay_ms 音画同步（正 = 声音推后，负 = 声音提前，±2000；" +
                "audio_delay_relative = true 时在当前值上加减；audio_delay_series_only = true 只对本剧生效）。序号见 get_playback。",
            obj("speed" to num("倍速，例如 1.5"), "audio_track" to int("音轨序号，从 1 开始", 1),
                "subtitle_track" to int("字幕序号，从 1 开始；0 = 关闭字幕", 0),
                "chapter" to int("章节序号，从 1 开始", 1), "danmaku" to bool("弹幕开 / 关"),
                "audio_delay_ms" to int("音画同步（毫秒）：正 = 声音推后，负 = 声音提前", -2000, 2000),
                "audio_delay_relative" to bool("audio_delay_ms 是在当前值上加减"),
                "audio_delay_series_only" to bool("音画同步只对本剧生效（默认跟随当前设置）"))) { a ->
            val c = PlayerBridge.current ?: throw McpError("现在没有在播放")
            val done = JSONArray()
            val errors = JSONArray()
            fun run(action: String, args: JSONObject) {
                val r = c.command(action, args)
                if (r.optBoolean("ok")) done.put(r.optString("message")) else errors.put(r.optString("error"))
            }
            if (a.has("speed")) run("speed", JSONObject().put("speed", a.optDouble("speed")))
            if (a.has("audio_track")) run("audio", JSONObject().put("index", a.optInt("audio_track")))
            if (a.has("subtitle_track")) run("subtitle", JSONObject().put("index", a.optInt("subtitle_track")))
            if (a.has("chapter")) run("chapter", JSONObject().put("chapter", a.optInt("chapter")))
            if (a.has("danmaku")) run("danmaku", JSONObject().put("on", a.optBoolean("danmaku")))
            if (a.has("audio_delay_ms")) run("audio_delay", JSONObject().put("ms", a.optInt("audio_delay_ms"))
                .put("relative", a.optBoolean("audio_delay_relative")).apply {
                    if (a.has("audio_delay_series_only")) put("series_only", a.optBoolean("audio_delay_series_only"))
                })
            if (done.length() == 0 && errors.length() == 0) throw McpError("没有给要改的选项")
            if (done.length() == 0) throw McpError(errors.join("；").replace("\"", ""))
            val msg = (0 until done.length()).joinToString("，") { done.optString(it) }
            JSONObject().put("ok", true).put("message", msg).put("done", done).put("errors", errors)
        }
    }

    /* ---------------------------------------------------------------- 界面 / 遥控 */

    private fun registerRemote() {
        tool("navigate", "切换页面",
            "让电视切到某个页面：home 首页、search 搜索（可带 query 直接搜）、library 媒体库、quark 夸克网盘、history 最近播放、" +
                "live 直播、hongguo 红果短剧、bili 哔哩哔哩、browse 片源浏览、sources 片源管理、settings 设置。",
            obj("page" to choice("页面", "home", "search", "library", "quark", "history", "live", "hongguo", "bili", "browse", "sources", "settings"),
                "query" to str("page = search 时的搜索词（可选）"), required = listOf("page"))) { a ->
            val page = reqStr(a, "page")
            val q = a.optString("query", "").trim()
            if (page == "search" && q.isNotEmpty()) {
                val r = host.searchOnline(q)
                r.items.forEach { remember(it) }
                if (r.items.isEmpty()) throw McpError("没有搜到「$q」")
                host.showResults(q, r.items)
                return@tool ok("电视上显示「$q」的搜索结果（${r.items.groupBy { it.name }.size} 部）")
            }
            if (page == "library" || page == "quark") {
                host.openLibrary(if (page == "quark") "quark" else "", "", false, 0, 0, false)
                return@tool ok("电视已打开${if (page == "quark") "夸克网盘" else "媒体库"}")
            }
            host.navigate(page, q)?.let { throw McpError(it) }
            val names = mapOf("home" to "首页", "search" to "搜索", "history" to "最近播放", "live" to "直播", "hongguo" to "红果短剧",
                "bili" to "哔哩哔哩", "browse" to "片源浏览", "sources" to "片源管理", "settings" to "设置")
            ok("已打开" + (names[page] ?: page))
        }

        tool("send_remote_key", "遥控器按键",
            "模拟遥控器按键（只在 ZYTV 在前台时有效）：up / down / left / right / ok / back / menu / playpause。times 连按几次。",
            obj("key" to choice("按键", "up", "down", "left", "right", "ok", "back", "menu", "playpause"),
                "times" to int("连按次数（默认 1，最多 20）", 1, 20), required = listOf("key"))) { a ->
            val k = reqStr(a, "key")
            val n = a.optInt("times", 1).coerceIn(1, 20)
            repeat(n) {
                host.key(k)
                if (n > 1) Thread.sleep(150)
            }
            ok("已按 $k ×$n")
        }

        tool("input_text", "输入文字",
            "往电视当前获得焦点的输入框里填文字（替换原内容）；submit = true 时相当于按「完成 / 搜索」。",
            obj("text" to str("要输入的文字"), "submit" to bool("填完后提交（默认 false）"), required = listOf("text"))) { a ->
            val r = host.input(a.optString("text"), a.optBoolean("submit", false))
            if (!r.optBoolean("ok", true)) throw McpError(r.optString("error", "电视上没有可输入的地方"))
            r.put("ok", true)
        }

        tool("show_message", "在电视上显示提示",
            "在电视屏幕上弹一条短提示（几秒后自动消失）。",
            obj("text" to str("提示内容（建议 30 字以内）"), required = listOf("text"))) { a ->
            host.toast(reqStr(a, "text").take(80))
            ok("已显示")
        }
    }

    /* ---------------------------------------------------------------- 设置 / 片源 / 服务器 / 更新 */

    private class Setting(
        val key: String,
        val type: String,
        val desc: String,
        val get: () -> Any,
        val set: (Any) -> Unit,
        val min: Int = 0,
        val max: Int = 0,
        val options: List<String> = emptyList(),
        val secret: Boolean = false,
    )

    private val settings: List<Setting> by lazy {
        val decode = listOf("auto", "software", "hardware")
        listOf(
            Setting("auto_next", "boolean", "一集放完自动播下一集", { prefs.autoNext }, { prefs.autoNext = it as Boolean }),
            Setting("resume_enabled", "boolean", "记住进度并续播", { prefs.resumeEnabled }, { prefs.resumeEnabled = it as Boolean }),
            Setting("resume_threshold_seconds", "integer", "进度超过多少秒才续播", { prefs.resumeThresholdSeconds }, { prefs.resumeThresholdSeconds = it as Int }, 0, 600),
            Setting("seek_step_seconds", "integer", "快进 / 快退步长（秒）", { prefs.seekStepSeconds }, { prefs.seekStepSeconds = it as Int }, 5, 120),
            Setting("skip_intro_outro", "boolean", "自动跳过片头片尾", { prefs.skipIntroOutro }, { prefs.skipIntroOutro = it as Boolean }),
            Setting("default_intro_seconds", "integer", "默认片头长度（秒）", { prefs.defaultIntroSec }, { prefs.defaultIntroSec = it as Int }, 0, 600),
            Setting("default_outro_seconds", "integer", "默认片尾长度（秒）", { prefs.defaultOutroSec }, { prefs.defaultOutroSec = it as Int }, 0, 600),
            Setting("decode_mode", "enum", "解码方式（下次打开播放器生效）", { decode[prefs.decodeMode.coerceIn(0, 2)] }, { prefs.decodeMode = decode.indexOf(it as String) }, options = decode),
            Setting("cache_limit_mb", "integer", "播放磁盘缓存上限（MB）", { prefs.cacheLimitMb }, { prefs.cacheLimitMb = it as Int }, 256, 16384),
            Setting("search_only_available", "boolean", "只搜测速可用的片源", { prefs.searchOnlyAvailable }, { prefs.searchOnlyAvailable = it as Boolean }),
            Setting("danmaku_enabled", "boolean", "弹幕", { prefs.danmakuEnabled }, { prefs.danmakuEnabled = it as Boolean }),
            Setting("update_banner", "boolean", "首页右上角显示更新提示", { prefs.updateBannerEnabled }, { prefs.updateBannerEnabled = it as Boolean }),
            Setting("tmdb_key", "string", "TMDB API Key（只写，读出来是打码的）", { MediaLibrary.tmdbKey }, { MediaLibrary.tmdbKey = it as String }, secret = true),
            Setting("tmdb_api", "string", "TMDB 接口地址（国内可填反代）", { MediaLibrary.tmdbApi }, { MediaLibrary.tmdbApi = it as String }),
            Setting("tmdb_image", "string", "TMDB 图片地址（国内可填反代）", { MediaLibrary.tmdbImage }, { MediaLibrary.tmdbImage = it as String }),
            Setting("fill_missing", "boolean", "有 nfo 时联网补齐缺的海报 / 简介", { MediaLibrary.fillMissing }, { MediaLibrary.fillMissing = it as Boolean }),
            Setting("opensubtitles_key", "string", "OpenSubtitles API Key（只写）", { MediaLibrary.osKey }, { MediaLibrary.osKey = it as String }, secret = true),
            Setting("subtitle_languages", "string", "在线字幕语言，逗号分隔，例如 zh-cn,zh-tw,en", { MediaLibrary.osLangs }, { MediaLibrary.osLangs = it as String }),
        )
    }

    private fun mask(v: String): String = when {
        v.isEmpty() -> ""
        v.length <= 8 -> "已填写"
        else -> v.take(3) + "…" + v.takeLast(3)
    }

    private fun registerSettings() {
        tool("test_tmdb", "测试 TMDB 连接",
            "测试 TMDB 接口地址、API Key 和图片地址能不能用（和电视设置里的「测试 TMDB 连接」一样），返回每一项的结果和耗时。刮削不出海报 / 简介时先用它排查。",
            readOnly = true, openWorld = true) { _ ->
            val checks = MediaLibrary.testTmdb()
            JSONObject().put("ok", checks.all { it.ok })
                .put("message", checks.joinToString("；") { (if (it.ok) "✓ " else "✗ ") + it.text })
                .put("checks", JSONArray(checks.map { JSONObject().put("ok", it.ok).put("result", it.text) }))
                .put("api", MediaLibrary.tmdbApi).put("image", MediaLibrary.tmdbImage)
                .put("key_configured", MediaLibrary.tmdbKey.isNotEmpty())
        }

        tool("get_logs", "读运行日志",
            "读 ZYTV 这次运行以来的日志（新的在后），分析卡顿、播放失败、加载失败、闪退前发生了什么时先用它。" +
                "分类：app 启动环境 / page 页面 / op 用户操作 / ctx 现场 / player 播放器 / net·server·hongguo·bili·quark·webdav·scrape·image 网络请求 / " +
                "lib 媒体库 / mcp / voice 语音 / remote 手机遥控 / update 更新 / perf 卡顿和内存 / crash 闪退。" +
                "地址里的口令、Key 已经打码。previous_session=true 读上一次进程最后 400 行（闪退 / 被系统杀掉后用）。",
            obj(
                "lines" to int("最多返回多少条（默认 200，最多 2000）", 1, 2000),
                "level" to choice("最低级别（默认 debug = 全部）", "debug", "info", "warn", "error"),
                "category" to str("只看这些分类，逗号分隔，例如 player,net"),
                "contains" to str("只看包含这个关键字的（不分大小写）"),
                "previous_session" to bool("读上一次进程最后的日志"),
            ), readOnly = true) { a ->
            if (a.optBoolean("previous_session")) {
                val tail = RunLog.previousTailBlocking()
                return@tool JSONObject().put("ok", true)
                    .put("message", if (tail.isEmpty()) "没有上一次的日志" else "上一次进程最后 ${tail.lines().size} 行")
                    .put("log", tail)
            }
            val n = (optInt(a, "lines") ?: 200).coerceIn(1, 2000)
            val lv = when (a.optString("level")) { "info" -> RunLog.I; "warn" -> RunLog.W; "error" -> RunLog.E; else -> RunLog.D }
            val rows = RunLog.query(n, lv, a.optString("category"), a.optString("contains"))
            val files = appCtx?.let { RunLog.files(it) }.orEmpty()
            JSONObject().put("ok", true)
                .put("message", "${rows.size} 条" + if (rows.size >= n) "（还有更早的，调大 lines 或加筛选条件）" else "")
                .put("log", rows.joinToString("\n"))
                .put("files", JSONArray(files.take(8).map { it.name + " · " + RunLog.size(it.length()) }))
        }

        tool("get_crash_reports", "读闪退报告",
            "列出电视上 ZYTV 的闪退报告（新的在前）；index 指定时返回那一份的全文（截到 60KB）。报告里有闪退现场、最近操作、调用栈、系统退出原因和闪退前的运行日志。",
            obj("index" to int("要读全文的报告序号（从 0 开始，0 = 最新）", 0, 20)), readOnly = true) { a ->
            val ctx = appCtx ?: return@tool JSONObject().put("ok", false).put("message", "ZYTV 还没准备好")
            val list = CrashLog.reports(ctx)
            val idx = optInt(a, "index")
            if (idx != null) {
                val f = list.getOrNull(idx) ?: return@tool JSONObject().put("ok", false).put("message", "没有第 $idx 份报告（一共 ${list.size} 份）")
                val text = runCatching { f.readText() }.getOrDefault("")
                return@tool JSONObject().put("ok", true).put("message", f.name)
                    .put("report", if (text.length > 60_000) text.take(60_000) + "\n…（截断）" else text)
            }
            JSONObject().put("ok", true).put("message", if (list.isEmpty()) "没有闪退报告" else "${list.size} 份报告")
                .put("reports", JSONArray(list.mapIndexed { i, f -> JSONObject().put("index", i).put("file", f.name).put("summary", CrashLog.summary(f)) }))
        }

        tool("get_settings", "查看设置",
            "列出可以通过 update_settings 修改的设置项：当前值、类型、取值范围和说明。密钥类只显示打码后的值。",
            readOnly = true) { _ ->
            val arr = JSONArray()
            settings.forEach { s ->
                val v = s.get()
                val o = JSONObject().put("key", s.key).put("type", s.type).put("description", s.desc)
                    .put("value", if (s.secret) mask(v.toString()) else v)
                if (s.type == "integer") o.put("min", s.min).put("max", s.max)
                if (s.options.isNotEmpty()) o.put("options", JSONArray(s.options))
                arr.put(o)
            }
            JSONObject().put("settings", arr)
                .put("server_url", prefs.serverUrl)
                .put("mcp_allow_config", prefs.mcpAllowConfig)
        }

        tool("update_settings", "修改设置",
            "修改一项或多项设置，传 {\"settings\": {\"auto_next\": false, \"seek_step_seconds\": 15}}。可用的 key 见 get_settings。",
            obj("settings" to JSONObject().put("type", "object").put("description", "key → 新值").put("additionalProperties", true),
                required = listOf("settings")),
            config = true, destructive = true) { a ->
            val input = a.optJSONObject("settings") ?: throw McpError("settings 要是一个对象")
            val applied = JSONObject()
            val errors = JSONObject()
            input.keys().forEach { k ->
                val s = settings.firstOrNull { it.key == k }
                if (s == null) { errors.put(k, "没有这个设置"); return@forEach }
                val raw = input.get(k)
                try {
                    val v: Any = when (s.type) {
                        "boolean" -> when (raw) { is Boolean -> raw; is String -> raw.toBooleanStrict(); else -> throw McpError("要 true / false") }
                        "integer" -> {
                            val n = when (raw) { is Number -> raw.toInt(); is String -> raw.trim().toInt(); else -> throw McpError("要整数") }
                            if (n < s.min || n > s.max) throw McpError("范围 ${s.min} ~ ${s.max}")
                            n
                        }
                        "enum" -> raw.toString().also { if (it !in s.options) throw McpError("可选值：" + s.options.joinToString(" / ")) }
                        else -> raw.toString().trim()
                    }
                    s.set(v)
                    applied.put(k, if (s.secret) mask(v.toString()) else v)
                } catch (e: Exception) {
                    errors.put(k, e.message ?: "格式不对")
                }
            }
            if (applied.length() > 0) host.afterSettingsChanged()
            JSONObject().put("ok", applied.length() > 0).put("applied", applied).put("errors", errors)
        }

        tool("list_sources", "片源列表",
            "列出采集站片源（启用状态、测速结果）、直播源，以及最近的搜索词。",
            readOnly = true) { _ ->
            JSONObject()
                .put("video_sources", JSONArray(prefs.sources().map { s ->
                    val t = prefs.sourceTest(s.url)
                    JSONObject().put("name", s.name).put("url", s.url).put("enabled", s.enabled).put("adult", s.isAdult)
                        .put("test", if (t == null) "未测速" else if (t.first) "可用 ${t.second}ms" else "不可用")
                }))
                .put("live_sources", JSONArray(prefs.liveSources().map { JSONObject().put("name", it.name).put("url", it.url) }))
                .put("recent_searches", JSONArray(prefs.searchHistory().take(10)))
        }

        tool("manage_source", "管理片源",
            "添加、删除、启用或停用一个采集站片源（按 url 识别）。",
            obj("action" to choice("动作", "add", "remove", "enable", "disable"),
                "url" to str("片源接口地址"), "name" to str("名字（add 时可选）"),
                required = listOf("action", "url")),
            config = true, destructive = true) { a ->
            val action = reqStr(a, "action")
            val url = reqStr(a, "url").trimEnd('/')
            val list = prefs.sources()
            val i = list.indexOfFirst { it.url.trimEnd('/') == url }
            val msg = when (action) {
                "add" -> {
                    if (i >= 0) throw McpError("已经有这个片源了：${list[i].name}")
                    if (!url.startsWith("http://") && !url.startsWith("https://")) throw McpError("地址要以 http:// 或 https:// 开头")
                    val name = a.optString("name", "").ifBlank { url.substringAfter("//").substringBefore('/') }
                    list += SourceConfig(name, url)
                    "已添加片源「$name」"
                }
                "remove" -> { if (i < 0) throw McpError("没有这个片源"); val n = list.removeAt(i).name; "已删除片源「$n」" }
                "enable", "disable" -> {
                    if (i < 0) throw McpError("没有这个片源")
                    list[i] = list[i].copy(enabled = action == "enable")
                    (if (action == "enable") "已启用" else "已停用") + "「${list[i].name}」"
                }
                else -> throw McpError("不支持的动作：$action")
            }
            prefs.saveSources(list)
            host.afterSettingsChanged()
            ok(msg)
        }

        tool("set_server", "更换 LibreTV 服务器",
            "让电视连接新的 LibreTV 服务器（会验证能否连上）。",
            obj("url" to str("服务器地址，例如 http://192.168.1.10:8080"), "password" to str("访问密码（没有就留空）"),
                required = listOf("url")),
            config = true, destructive = true, openWorld = true) { a ->
            val r = host.connect(reqStr(a, "url"), a.optString("password", ""))
            if (!r.optBoolean("ok")) throw McpError(r.optString("error", "连接失败"))
            r
        }

        tool("reconnect_server", "重新连接服务器",
            "让电视重新连接当前的 LibreTV 服务器（服务器刚重启、网络抖动后用）。结果用 get_status 看。",
            openWorld = true) { _ ->
            if (prefs.serverUrl.isEmpty()) throw McpError("还没有配置服务器")
            host.reconnect()
            ok("正在重新连接 ${prefs.serverUrl}")
        }

        tool("check_update", "检查更新",
            "去 GitHub 检查 ZYTV 有没有新版本，返回版本号和更新说明。有新版本时电视上也会弹出提示。",
            readOnly = true, openWorld = true) { _ ->
            val latch = CountDownLatch(1)
            var info: UpdateChecker.ReleaseInfo? = null
            UpdateChecker.check { info = it; latch.countDown() }
            if (!latch.await(20, TimeUnit.SECONDS)) throw McpError("检查超时")
            val i = info ?: throw McpError("连不上 GitHub（稍后再试）")
            prefs.lastUpdateCheck = System.currentTimeMillis()
            prefs.updateCheckFailed = false
            val newer = UpdateChecker.isNewer(i.tag, BuildConfig.VERSION_NAME)
            if (newer) {
                prefs.latestTag = i.tag
                prefs.latestNotes = i.notes
                prefs.latestUrl = i.url
                prefs.latestApkUrl = i.apkUrl
                prefs.latestApkSize = i.apkSize
                host.promptUpdate(i.tag)
            }
            JSONObject().put("current", BuildConfig.VERSION_NAME).put("latest", i.tag).put("update_available", newer)
                .put("notes", i.notes.take(1500))
        }

        tool("install_update", "安装更新",
            "在电视上开始下载并安装最新版（系统安装器会让用户在电视上确认）。先用 check_update 确认有新版本。",
            config = true) { _ ->
            if (!UpdateChecker.isNewer(prefs.latestTag, BuildConfig.VERSION_NAME)) throw McpError("已经是最新版本（或还没检查过，先调 check_update）")
            host.startUpdate()
            ok("电视开始下载 ${prefs.latestTag}，下载完会弹出系统安装确认")
        }

        tool("sync_with_phone", "和手机同步",
            "立刻和已配对的手机同步一次（播放进度、收藏、追剧、设置）。",
            openWorld = true) { _ ->
            ok(host.syncNow())
        }
    }
}

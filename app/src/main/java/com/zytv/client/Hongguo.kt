package com.zytv.client

import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.TransferListener
import com.hongguo.android.ProgressiveVideoDataSource
import com.hongguo.api.playback.AndroidPlaybackProfile
import com.hongguo.api.service.AppSource
import com.hongguo.api.service.Client
import com.hongguo.api.service.PlaybackDevice
import com.hongguo.api.service.ProgressiveMedia
import com.hongguo.api.service.PublicEpisodeSource
import com.hongguo.api.service.Stream
import com.hongguo.api.util.Config
import com.hongguo.api.util.Json
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.SecureRandom
import javax.net.ssl.SSLException

/**
 * 红果短剧作为 ZYTV 的一个「输入源」。
 *
 * 接口、签名、解密都在上游 com.hongguo.api（OOIUa/hongguo-android，原样引入），
 * 这里只做三件事：
 *   1. 把上游返回的数据映射成 ZYTV 已有的 SearchItem / Detail，详情页、选集、
 *      「继续观看」、收藏全部复用 ZYTV 原来的那一套；
 *   2. 每一集用一个伪地址 `hongguo://ep/<剧ID>/<分集vid>` 表示。ZYTV 的进度、看完标记、
 *      历史都按地址记，所以伪地址天然就能续播；
 *   3. 播放器读到这种地址时，由 [HongguoDataSource] 在加载线程里调用上游准备片源，
 *      再把解密后的 MP4 交给 Media3。
 */
object Hongguo {
    const val SOURCE_NAME = "红果短剧"
    /** 写进 SearchItem.sourceUrl / HistoryEntry.sourceUrl 的标记值，用来认出红果条目 */
    const val SOURCE_URL = "hongguo"
    const val SCHEME = "hongguo"
    private const val PAGE_SIZE = 18

    @Volatile
    private var initialized = false

    /** 上游核心的一次性初始化（与上游 HongguoApplication.onCreate 相同的调用），可重复调用 */
    fun init(context: Context) {
        HongguoAccount.init(context)
        HongguoCache.init(context)
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val app = context.applicationContext
            appContext = app
            val sp = app.getSharedPreferences("hongguo_installation", Context.MODE_PRIVATE)
            val deviceId = sp.getString("device_id", null) ?: run {
                val random = SecureRandom()
                val number = (random.nextLong().ushr(1) % 9_000_000_000_000_000L) + 1_000_000_000_000_000L
                number.toString().also { sp.edit().putString("device_id", it).apply() }
            }
            val hardware = AndroidPlaybackProfile.Hardware(Build.MODEL, Build.BRAND, Build.MANUFACTURER)
            AndroidPlaybackProfile.setCurrentHardware(hardware)
            val config = app.assets.open("upstream.json").bufferedReader().use { it.readText() }
            Config.initialize(config, File(app.cacheDir, "hongguo_media").absolutePath, deviceId, hardware)
            AppSource.initializePlaybackIdentityStorage(app.noBackupFilesDir, hardware)
            PlaybackDevice.initializeRecommendationIdentityStorage(app.noBackupFilesDir, hardware)
            initialized = true
        }
    }

    /* ------------------------------------------------------------ 地址约定 */

    fun isHongguo(url: String): Boolean = url.startsWith("$SCHEME://")

    fun isHongguoItem(item: SearchItem): Boolean = item.sourceUrl == SOURCE_URL

    fun episodeUrl(seriesId: String, vid: String): String = "$SCHEME://ep/$seriesId/$vid"

    /** 伪地址 → (剧ID, 分集vid)；不是红果地址返回 null */
    fun parseEpisodeUrl(url: String): Pair<String, String>? {
        if (!isHongguo(url)) return null
        val parts = url.substringAfter("://").split('/')
        if (parts.size < 3 || parts[0] != "ep") return null
        val sid = parts[1]
        val vid = parts[2].substringBefore('?')
        if (!vid.matches(Regex("[0-9]{1,30}"))) return null
        return sid to vid
    }

    fun seriesKey(seriesId: String): String = "hongguo:$seriesId"

    /* ------------------------------------------------------------ 浏览与搜索 */

    data class Card(
        val id: String,
        val title: String,
        val cover: String,
        val episodeCount: Int,
        val summary: String,
        /** 榜单名次（不在榜单里为 0） */
        val rank: Int = 0,
        /** 榜单热度文案：「7139万热度」 */
        val heat: String = "",
        /** 预约榜：还没上线，这里是预计上线时间文案（非空 = 不能播） */
        val upcoming: String = "",
        /** 评分，已经格式化成「8.4」；没有为空 */
        val score: String = "",
        /** 题材分类：「逆袭 / 年代 / 重生」（相关推荐按它找同题材的热门） */
        val category: String = "",
    )

    data class Page(val items: List<Card>, val hasMore: Boolean, val next: Int)

    /** 最热：按热度排序的短剧（上游首页「推荐」同一个接口） */
    fun hot(offset: Int, seen: List<String>): Page {
        val start = offset.coerceAtLeast(0)
        val page = Client.browsePage(
            "short_play",
            mapOf("sort" to "hot_score", "limit" to PAGE_SIZE.toString()),
            seenTail(seen),
            start,
        )
        return page(page.items, page.hasMore, page.nextSkip, start, seen)
    }

    /** 最新：新上架短剧 */
    fun latest(offset: Int, seen: List<String>): Page {
        val start = offset.coerceAtLeast(0)
        val page = Client.latestPage("short_play", false, PAGE_SIZE, start == 0, seenTail(seen), start)
        return page(page.items, page.hasMore, page.nextSkip, start, seen)
    }

    /* ------------------------------------------------------------ 分类 */

    /**
     * 红果页的一个分类页签。[opts] 原样交给上游 browsePage（sort / gender / status / theme / setting / background），
     * 题材类（[group] = 题材）的筛选位置由 [themeSlot] 在运行时按官方筛选面板确定。
     */
    data class Category(
        val id: String,
        val name: String,
        val group: String,
        val genre: String = "short_play",
        val opts: Map<String, String> = emptyMap(),
    )

    private val THEME_NAMES = listOf(
        "都市", "豪门", "总裁", "逆袭", "重生", "穿越", "古代", "玄幻", "奇幻", "年代", "民国", "乡村", "校园",
        "职场", "娱乐圈", "脑洞", "反转", "系统", "末世", "异能", "科幻", "冒险", "剧情", "架空", "异界",
    )

    /** 页签全集：榜单 → 精选 → 体裁 → 题材。最热 / 最新沿用原来的专用接口，榜单走官网，其余都走筛选浏览 */
    val CATEGORIES: List<Category> = listOf(
        // 官网榜单（hongguoduanju.com/rank/…），按页翻，每页约 20 部
        Category("rank:hot-drama", "热播榜", "榜单"),
        Category("rank:hot-real-drama", "热播 · 真人剧", "榜单"),
        Category("rank:hot-comic-drama", "热播 · 漫剧", "榜单"),
        Category("rank:hot-ai-drama", "热播 · AI 剧", "榜单"),
        Category("rank:new-drama", "新剧榜", "榜单"),
        Category("rank:hot-search-drama", "热搜榜", "榜单"),
        Category("rank:must-watch-drama", "必看榜", "榜单"),
        Category("rank:followed-drama", "收藏榜", "榜单"),
        Category("rank:prestige-drama", "臻果榜", "榜单"),
        Category("upcoming", "预约榜", "榜单"),
    ) + listOf(
        Category("hot", "最热", "精选"),
        Category("latest", "最新", "精选"),
        Category("guess", "猜你喜欢", "精选"),
        Category("c:collect", "最多收藏", "精选", opts = mapOf("sort" to "hot_collect")),
        Category("c:finished", "已完结", "精选", opts = mapOf("sort" to "hot_score", "status" to "已完结")),
        Category("c:male", "男频", "精选", opts = mapOf("sort" to "hot_score", "gender" to "男频")),
        Category("c:female", "女频", "精选", opts = mapOf("sort" to "hot_score", "gender" to "女频")),
        Category("c:comic", "漫剧", "体裁", genre = "comic_series", opts = mapOf("sort" to "hot_score")),
        Category("c:ai", "AI 短剧", "体裁", genre = "ai_series", opts = mapOf("sort" to "hot_score")),
    ) + THEME_NAMES.map { Category("t:$it", it, "题材", opts = mapOf("sort" to "hot_score")) }

    /** 登录红果账号后才有的页签 */
    val MY_CATEGORIES: List<Category> = listOf(
        Category("my:fav", "追剧", "我的"),
        Category("my:history", "观看记录", "我的"),
        Category("my:likes", "点赞", "我的"),
        Category("my:reserve", "预约", "我的"),
    )

    /** 红果页的全部页签：榜单 →（登录后）我的 → 精选 → 体裁 → 题材 */
    fun tabs(): List<Category> {
        if (!HongguoAccount.loggedIn) return CATEGORIES
        val ranks = CATEGORIES.filter { it.group == "榜单" }
        return ranks + MY_CATEGORIES + CATEGORIES.filter { it.group != "榜单" }
    }

    fun category(id: String): Category? = CATEGORIES.firstOrNull { it.id == id } ?: MY_CATEGORIES.firstOrNull { it.id == id }

    /**
     * 题材名 → (筛选位置, 分类 ID)。红果把题材分在「主题 / 角色设定 / 时代背景」三栏，
     * 放错栏会被忽略、等于没筛。所以第一次用时拉一次官方筛选面板，按它的分栏来放；
     * 面板拉不到时退回「主题」栏 + 上游内置的分类 ID 表。
     */
    @Volatile
    private var themeSlots: Map<String, Pair<String, String>>? = null

    private fun themeSlot(name: String): Pair<String, String> {
        val known = themeSlots ?: synchronized(this) {
            themeSlots ?: run {
                val disk = HongguoCache.themeSlots()
                val result = if (disk != null && HongguoCache.isFresh(disk.at, HongguoCache.THEME_TTL)) {
                    disk.slots
                } else {
                    val fetched = runCatching { loadThemeSlots() }.getOrDefault(emptyMap())
                    if (fetched.isNotEmpty()) {
                        HongguoCache.saveThemeSlots(fetched)
                        fetched
                    } else {
                        disk?.slots ?: emptyMap()
                    }
                }
                result.also { themeSlots = it }
            }
        }
        return known[name] ?: ("theme" to name)
    }

    private fun loadThemeSlots(): Map<String, Pair<String, String>> {
        val out = HashMap<String, Pair<String, String>>()
        for (rowObj in Client.filters("short_play")) {
            val row = Json.optObj(rowObj) ?: continue
            val type = Json.optStr(row["type"], "") + " " + Json.optStr(row["row_name"], "")
            val slot = when {
                type.contains("theme") || type.contains("主题") || type.contains("题材") -> "theme"
                type.contains("role") || type.contains("角色") || type.contains("设定") -> "setting"
                type.contains("epoch") || type.contains("背景") || type.contains("时代") -> "background"
                else -> continue
            }
            for (itObj in Json.optArr(row["items"])) {
                val item = Json.optObj(itObj) ?: continue
                val name = Json.optStr(item["name"], "").trim()
                val id = Json.optStr(item["id"], "").trim()
                if (name.isNotEmpty() && id.isNotEmpty()) out[name] = slot to id
            }
        }
        return out
    }

    /** 按分类浏览（最热 / 最新走原接口，其余走上游筛选浏览） */
    fun browse(cat: Category, offset: Int, seen: List<String>): Page {
        if (cat.id == "hot") return hot(offset, seen)
        if (cat.id == "latest") return latest(offset, seen)
        if (cat.id.startsWith("rank:")) return rank(cat.id.removePrefix("rank:"), offset)
        if (cat.id == "upcoming") return upcoming(offset)
        if (cat.id == "guess") return guess(offset, seen)
        if (cat.id.startsWith("my:")) {
            // 账号列表一次拉完，不分页
            if (offset > 0) return Page(emptyList(), false, offset)
            val items = when (cat.id) {
                "my:fav" -> HongguoAccount.favorites()
                "my:history" -> HongguoAccount.history()
                "my:likes" -> HongguoAccount.likes()
                else -> HongguoAccount.reservations()
            }
            return Page(items.distinctBy { it.id }, false, 1)
        }
        val start = offset.coerceAtLeast(0)
        val opts = LinkedHashMap(cat.opts)
        opts["limit"] = PAGE_SIZE.toString()
        if (cat.group == "题材") {
            val (slot, value) = themeSlot(cat.name)
            opts[slot] = value
        }
        val page = Client.browsePage(cat.genre, opts, seenTail(seen), start)
        return page(page.items, page.hasMore, page.nextSkip, start, seen)
    }

    /* ------------------------------------------------------------ 红果页（左侧导航版）用的列表 */

    /** 找剧 / 新剧的体裁：全部 / 漫剧 / AI 短剧 */
    val GENRE_OPTIONS = listOf("short_play" to "全部", "comic_series" to "漫剧", "ai_series" to "AI 剧")
    val SORT_OPTIONS = listOf("hot_score" to "最高热度", "hot_collect" to "最多收藏", "online_time" to "最新上线")
    val STATUS_OPTIONS = listOf("" to "全部", "已完结" to "已完结", "连载中" to "连载中")
    val GENDER_OPTIONS = listOf("" to "全部", "男频" to "男频", "女频" to "女频")
    val WINDOW_OPTIONS = listOf("today" to "今天", "days_7" to "7 天内", "days_14" to "14 天内", "days_30" to "30 天内")

    /** 题材名（找剧的筛选用） */
    fun themes(): List<String> = THEME_NAMES

    /**
     * 找剧 / 新剧：按条件浏览。[theme] 为空 = 不限题材；[days] = days_7 / days_14 / days_30 / days_90。
     */
    fun find(
        genre: String = "short_play",
        sort: String = "hot_score",
        theme: String = "",
        status: String = "",
        gender: String = "",
        days: String = "",
        offset: Int,
        seen: List<String>,
    ): Page {
        val start = offset.coerceAtLeast(0)
        val opts = LinkedHashMap<String, String>()
        opts["sort"] = sort
        opts["limit"] = PAGE_SIZE.toString()
        if (status.isNotEmpty()) opts["status"] = status
        if (gender.isNotEmpty()) opts["gender"] = gender
        if (days.isNotEmpty()) opts["days"] = days
        if (theme.isNotEmpty()) {
            val (slot, value) = themeSlot(theme)
            opts[slot] = value
        }
        val page = Client.browsePage(genre, opts, seenTail(seen), start)
        return page(page.items, page.hasMore, page.nextSkip, start, seen)
    }

    /** 新剧推荐：不分频道时用「最新」接口，分男频 / 女频时按上线时间浏览近 30 天 */
    fun newReleases(gender: String, offset: Int, seen: List<String>): Page =
        if (gender.isEmpty()) latest(offset, seen)
        else find(sort = "online_time", gender = gender, days = "days_30", offset = offset, seen = seen)

    /** 上新：今天 / 近 7 / 14 / 30 天上线的剧（接口没有具体上线日期，只能按时间窗口） */
    fun recent(window: String, gender: String, offset: Int, seen: List<String>): Page {
        if (window == "today" && gender.isEmpty()) {
            val start = offset.coerceAtLeast(0)
            val page = Client.latestPage("short_play", true, PAGE_SIZE, start == 0, seenTail(seen), start)
            return page(page.items, page.hasMore, page.nextSkip, start, seen)
        }
        return find(sort = "online_time", gender = gender, days = if (window == "today") "days_7" else window, offset = offset, seen = seen)
    }

    /** 搜索联想词（官网接口）；失败返回空 */
    fun suggestions(query: String): List<String> =
        if (query.isBlank()) emptyList() else runCatching { websiteClient.suggestions(query) }.getOrDefault(emptyList()).take(8)

    /**
     * 详情弹窗的「相关推荐」：官方「相关作品」（同 IP、不是当前这部的季）+ 同题材的热门，去重后最多 24 部。
     * 上游没有「看了这部的人还看了」那种推荐接口，这是能拿到的最接近的。
     */
    fun related(card: Card): List<Card> {
        val cached = HongguoCache.related(card.id)
        if (cached != null && HongguoCache.isFresh(cached.at, HongguoCache.RELATED_TTL)) return cached.cards
        val fresh = fetchRelated(card)
        if (fresh.isNotEmpty()) {
            HongguoCache.saveRelated(card.id, fresh)
            return fresh
        }
        return cached?.cards ?: emptyList()
    }

    private fun fetchRelated(card: Card): List<Card> {
        val out = LinkedHashMap<String, Card>()
        runCatching {
            relatedClient.related(card.id)
                .filter { !it.upcoming && it.episodeCount > 0 && it.seasonNumber == 0 && it.series.id != card.id }
                .forEach { w ->
                    out.putIfAbsent(w.series.id, Card(w.series.id, w.series.title, cleanUrl(w.series.cover), w.episodeCount, w.series.description))
                }
        }
        val theme = card.category.split('/', '、', ' ').map { it.trim() }.firstOrNull { it in THEME_NAMES }
        val more = runCatching {
            if (theme != null) find(theme = theme, offset = 0, seen = emptyList()).items else hot(0, emptyList()).items
        }.getOrDefault(emptyList())
        val base = baseTitle(card.title)
        more.filter { it.id != card.id && baseTitle(it.title) != base }.forEach { out.putIfAbsent(it.id, it) }
        return out.values.take(24)
    }

    /* ------------------------------------------------------------ 榜单 / 猜你喜欢 */

    private val websiteClient by lazy {
        com.hongguo.account.protocol.WebsiteCatalogClient(
            okhttp3.OkHttpClient.Builder().addInterceptor(RunLog.http("hongguo"))
                .callTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .followSslRedirects(false)
                .build(),
        )
    }

    /** 官网榜单的一页（[offset] 是已经翻过的页数，从 0 开始） */
    fun rank(route: String, offset: Int): Page {
        val board = com.hongguo.account.protocol.RankBoard.values().firstOrNull { it.route == route }
            ?: throw IOException("没有这个榜单")
        val pageNo = offset.coerceAtLeast(0) + 1
        val page = websiteClient.rank(board, pageNo)
        val items = page.entries.map { e ->
            Card(
                id = e.series.id,
                title = e.series.title,
                cover = e.series.cover,
                episodeCount = e.episodeCount,
                summary = e.series.description,
                rank = e.rank,
                heat = e.heat,
            )
        }
        return Page(items, items.isNotEmpty() && pageNo < page.totalPages, offset + 1)
    }

    /** 预约榜：还没上线的剧（只能看，不能播） */
    fun upcoming(offset: Int): Page {
        val pageNo = offset.coerceAtLeast(0) + 1
        val page = websiteClient.upcomingRank(pageNo)
        val items = page.entries.map { e ->
            Card(
                id = e.series.id,
                title = e.series.title,
                cover = e.series.cover,
                episodeCount = 0,
                summary = listOf(e.series.tags, e.subscribeText).filter { it.isNotBlank() }.joinToString(" · "),
                rank = e.rank,
                heat = e.subscribeText,
                upcoming = e.expectedPublishText.ifBlank { "即将上线" },
            )
        }
        return Page(items, items.isNotEmpty() && pageNo < page.totalPages, offset + 1)
    }

    private val guessClient by lazy {
        com.hongguo.account.protocol.GuessFeedClient(
            okhttp3.OkHttpClient.Builder().addInterceptor(RunLog.http("hongguo"))
                .callTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .build(),
        )
    }

    /** 猜你喜欢的服务端分页会话；从头刷新时换一个 */
    @Volatile
    private var guessCursor = com.hongguo.account.protocol.GuessCursor()

    /** 红果 App 首页「猜你喜欢」推荐流（匿名，按本机设备个性化） */
    fun guess(offset: Int, seen: List<String>): Page {
        if (offset <= 0) guessCursor = com.hongguo.account.protocol.GuessCursor()
        // 登录了就带上账号：推荐按账号个性化
        val batch = synchronized(this) { guessClient.page(HongguoAccount.credentials(), guessCursor) }
        val seenSet = seen.toHashSet()
        val items = batch.items.map { g ->
            Card(
                id = g.series.id,
                title = g.series.title,
                cover = cleanUrl(g.series.cover),
                episodeCount = g.episodeCount,
                summary = g.series.description,
            )
        }.filter { it.id.matches(Regex("[0-9]{1,30}")) && it.id !in seenSet }.distinctBy { it.id }
        return Page(items, batch.items.isNotEmpty(), offset + 1)
    }

    fun search(query: String, offset: Int): Page {
        val page = Client.searchPage(query, 20, offset.coerceAtLeast(0))
        return Page(cards(page.items), page.hasMore, page.nextSkip)
    }

    /**
     * 详情：转成 ZYTV 的 Detail，每一集都是一个伪地址。
     * 选集一般不会变：本地有缓存就直接用（一天内），过期了再请求；请求失败时退回旧缓存。
     */
    fun detail(item: SearchItem): Detail {
        val sid = item.vodId
        val cached = HongguoCache.detail(sid)
        if (cached != null && HongguoCache.isFresh(cached.at, HongguoCache.DETAIL_TTL)) return cached.detail
        return try {
            fetchDetail(item).also { HongguoCache.saveDetail(sid, it) }
        } catch (e: Exception) {
            if (cached != null) cached.detail else throw e
        }
    }

    private fun fetchDetail(item: SearchItem): Detail {
        val sid = item.vodId
        val result = Client.getEpisodes(sid)
        val meta = Json.optObj(result["meta"]) ?: emptyMap<String, Any>()
        val episodes = Json.optArr(result["episodes"]).mapNotNull { raw ->
            val row = Json.optObj(raw) ?: return@mapNotNull null
            val vid = Json.optStr(row["vid"], "")
            if (vid.isBlank()) return@mapNotNull null
            Json.optInt(row["index"], 0) to vid
        }.sortedBy { it.first }.map { episodeUrl(sid, it.second) }
        if (episodes.isEmpty()) throw IOException("EMPTY_EPISODES")
        val cast = Json.optArr(meta["celebrities"]).mapNotNull { raw ->
            val row = Json.optObj(raw) ?: return@mapNotNull null
            Json.optStr(row["nickname"], "").ifBlank { Json.optStr(row["演员"], "") }.trim().takeIf { it.isNotEmpty() }
        }.take(4).joinToString(" / ")
        val status = Json.optStr(meta["status"], "")
        val heat = Json.optStr(meta["heat_text"], "").trim()
        // 上游没有 series_title 时会拿剧 ID 当标题：这种「标题」不能用，退回卡片上的片名
        val metaTitle = Json.optStr(meta["title"], "").trim()
        val title = metaTitle.takeIf { it.isNotEmpty() && it != sid } ?: item.name
        return Detail(
            episodes = episodes,
            info = VideoInfo(
                title = title,
                cover = cleanUrl(Json.optStr(meta["cover"], item.pic)).ifBlank { item.pic },
                desc = Json.optStr(meta["abstract"], "").ifBlank { item.remarks },
                remarks = listOf(status, heat).filter { it.isNotBlank() }.joinToString(" · "),
                year = "",
                area = "",
                actor = cast,
            ),
        )
    }

    /**
     * 追剧刷新：批量拿最新集数（上游的追剧刷新接口，每批 20 部，比逐部请求省很多次调用）。
     * 某部剧这次没拿到就不在结果里，调用方保留它上次的集数。
     */
    fun episodeCounts(ids: List<String>): Map<String, Int> {
        val out = HashMap<String, Int>()
        ids.filter { it.matches(Regex("[0-9]{1,30}")) }.distinct()
            .chunked(Client.EPISODE_BATCH_SIZE)
            .forEach { batch ->
                Client.refreshEpisodesBatch(batch).forEach { (id, parsed) ->
                    out[id] = Json.optArr(parsed["episodes"]).size
                }
            }
        return out
    }

    /* ------------------------------------------------------------ 分季 */

    /** 同一部剧的一季。[number] 是第几季（片名里没写季数的当作第 1 季） */
    data class Season(
        val id: String,
        val title: String,
        val number: Int,
        val cover: String,
        val episodeCount: Int,
    ) {
        val label: String get() = "第${chineseNumber(number)}季"
        fun toSearchItem(): SearchItem = toSearchItem(Card(id, title, cover, episodeCount, ""))
    }

    private val SEASON_DIGITS = Regex("第\\s*(\\d{1,3})\\s*[季部]")
    private val SEASON_CHINESE = Regex("第\\s*([一二两三四五六七八九十]{1,4})\\s*[季部]")
    private val SEASON_TAIL = Regex("[\\s（(【\\[]*第\\s*[0-9一二两三四五六七八九十]{1,4}\\s*[季部][\\s）)】\\]]*")
    private val seasonCache = HashMap<String, Pair<Long, List<Season>>>()
    private val seasonLocks = HashMap<String, Any>()

    /** 片名里的季数：「第二季」「第2季」「第十一部」；没有返回 0 */
    fun seasonNumber(title: String): Int {
        SEASON_DIGITS.find(title)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }?.let { return it }
        val cn = SEASON_CHINESE.find(title)?.groupValues?.get(1) ?: return 0
        return parseChineseNumber(cn)
    }

    /** 去掉「第X季」之后的剧名，同一部剧的各季拿它来对 */
    fun baseTitle(title: String): String =
        title.replace(Regex("<[^>]+>"), "").replace(SEASON_TAIL, "").trim().trimEnd('·', '-', '_', ':', '：', ' ')

    /**
     * 这部剧的所有季（含当前这一季），按季数排好；只有一季时返回空列表。
     *
     * 红果把每一季当成独立的剧（各自的剧 ID）。取季的顺序：
     *   1. 官方「相关作品」接口（上游 RelatedWorksClient，详情页「更多」里的那一栏，带第 N 季标签）
     *   2. 接口失败时：用去掉「第X季」后的剧名搜索兜底（不如接口准）
     *   3. 都失败时：用本地记下的上一次结果
     * 成功拿到的结果按剧 ID 记在本地（同一部剧的每一季都记），内存里再缓存 10 分钟。
     */
    fun seasons(seriesId: String, title: String): List<Season> {
        if (seriesId.isEmpty()) return emptyList()
        fun freshMemory(): List<Season>? = synchronized(seasonCache) {
            seasonCache[seriesId]?.let { (at, list) ->
                if (list.isNotEmpty() && System.currentTimeMillis() - at < 10 * 60_000L) list else null
            }
        }
        freshMemory()?.let { return it }
        val lock = synchronized(seasonLocks) { seasonLocks.getOrPut(seriesId) { Any() } }
        synchronized(lock) {
            freshMemory()?.let { return it }
            val disk = HongguoCache.seasons(seriesId)
            if (disk != null && HongguoCache.isFresh(disk.at, HongguoCache.SEASON_TTL)) {
                cacheMemory(seriesId, disk.list)
                return disk.list
            }
            val fromApi = runCatching { seasonsFromRelated(seriesId, title) }.getOrNull()
            // 接口说没有别的季（或接口失败）时再用搜索兜一次；两边都失败才用本地记录
            val fromSearch = if (fromApi.isNullOrEmpty()) {
                runCatching { seasonsFromSearch(seriesId, title) }.getOrNull()
            } else null
            val list = fromApi?.takeIf { it.isNotEmpty() }
                ?: fromSearch?.takeIf { it.isNotEmpty() }
                ?: disk?.list?.takeIf { it.isNotEmpty() }
                ?: storedSeasons(seriesId)
            if (list.isEmpty()) return list
            remember(seriesId, list)
            return list
        }
    }

    private val relatedClient by lazy {
        com.hongguo.account.protocol.RelatedWorksClient(
            okhttp3.OkHttpClient.Builder().addInterceptor(RunLog.http("hongguo"))
                .callTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .followSslRedirects(false)
                .build(),
        )
    }

    /** 官方「相关作品」：列出除当前这部以外的各季（以及同 IP 作品，这里不要） */
    private fun seasonsFromRelated(seriesId: String, title: String): List<Season> {
        val works = relatedClient.related(seriesId)
            .filter { it.seasonNumber > 0 && !it.upcoming && it.episodeCount > 0 }
        if (works.isEmpty()) return emptyList()
        val byNumber = LinkedHashMap<Int, Season>()
        works.forEach { w ->
            byNumber.putIfAbsent(
                w.seasonNumber,
                Season(w.series.id, w.series.title, w.seasonNumber, cleanUrl(w.series.cover), w.episodeCount),
            )
        }
        // 当前这一季不在列表里：片名写了第几季就用它，否则取编号里唯一的空档，再不然排在最后
        val own = seasonNumber(title).takeIf { it > 0 && it !in byNumber }
            ?: (1..(byNumber.keys.maxOrNull() ?: 0) + 1).firstOrNull { it !in byNumber }
            ?: ((byNumber.keys.maxOrNull() ?: 0) + 1)
        byNumber[own] = Season(seriesId, title, own, "", 0)
        return byNumber.values.sortedBy { it.number }
    }

    /** 兜底：用去掉季数的剧名搜，片名对得上的当成同一部剧的其它季 */
    private fun seasonsFromSearch(seriesId: String, title: String): List<Season> {
        val base = baseTitle(title)
        if (base.length < 2) return emptyList()
        val found = LinkedHashMap<String, Card>()
        var offset = 0
        // 季多的剧（十几季）一页搜不全，最多翻 3 页
        for (round in 0 until 3) {
            val page = Client.searchPage(base, 40, offset)
            cards(page.items).forEach { found.putIfAbsent(it.id, it) }
            if (!page.hasMore || page.nextSkip <= offset) break
            offset = page.nextSkip
        }
        val byNumber = LinkedHashMap<Int, Season>()
        found.values
            .filter { baseTitle(it.title) == base && (it.episodeCount > 0 || it.id == seriesId) }
            .map { Season(it.id, plainTitle(it.title), seasonNumber(it.title).takeIf { n -> n > 0 } ?: 1, it.cover, it.episodeCount) }
            .forEach { season ->
                val existing = byNumber[season.number]
                // 同一季号撞车（比如「XX」和「XX第一季」都在）：当前这部优先，其次集数多的
                if (existing == null || season.id == seriesId ||
                    (existing.id != seriesId && season.episodeCount > existing.episodeCount)
                ) {
                    byNumber[season.number] = season
                }
            }
        if (byNumber.values.none { it.id == seriesId }) {
            val n = seasonNumber(title).takeIf { it > 0 } ?: 1
            // 同一季号撞车时当前这部优先：否则选集里会找不到正在看的这一季
            val mine = found.values.firstOrNull { it.id == seriesId }
            byNumber[n] = Season(seriesId, title, n, mine?.cover.orEmpty(), mine?.episodeCount ?: 0)
        }
        return byNumber.values.sortedBy { it.number }.takeIf { it.size >= 2 }.orEmpty()
    }

    /* ---- 季的本地记录：同一部剧的每一季都指向同一份列表，接口偶尔失败时还能显示 ---- */

    @Volatile
    private var appContext: Context? = null

    private fun seasonPrefs() = appContext?.getSharedPreferences("hongguo_seasons", Context.MODE_PRIVATE)

    private fun cacheMemory(seriesId: String, list: List<Season>) {
        val now = System.currentTimeMillis()
        synchronized(seasonCache) {
            seasonCache[seriesId] = now to list
            list.forEach { seasonCache[it.id] = now to list }
        }
    }

    private fun remember(seriesId: String, list: List<Season>) {
        cacheMemory(seriesId, list)
        if (list.isEmpty()) return
        val arr = org.json.JSONArray()
        list.forEach { s ->
            arr.put(
                org.json.JSONObject().put("id", s.id).put("title", s.title).put("number", s.number)
                    .put("cover", s.cover).put("episodes", s.episodeCount),
            )
        }
        val text = arr.toString()
        seasonPrefs()?.edit()?.apply { list.forEach { putString(it.id, text) } }?.apply()
        HongguoCache.saveSeasons(seriesId, list)
    }

    private fun storedSeasons(seriesId: String): List<Season> {
        val text = seasonPrefs()?.getString(seriesId, null) ?: return emptyList()
        return runCatching {
            val arr = org.json.JSONArray(text)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                Season(o.optString("id"), o.optString("title"), o.optInt("number"), o.optString("cover"), o.optInt("episodes"))
            }
        }.getOrDefault(emptyList())
    }

    /** 搜索结果的片名可能带高亮标签 */
    private fun plainTitle(title: String) = title.replace(Regex("<[^>]+>"), "").trim()

    /** 当前这一季之后的那一季；没有下一季返回 null */
    fun nextSeason(seriesId: String, title: String): Season? {
        val all = seasons(seriesId, title)
        val idx = all.indexOfFirst { it.id == seriesId }
        return if (idx >= 0) all.getOrNull(idx + 1) else null
    }

    private fun parseChineseNumber(text: String): Int {
        fun digit(c: Char): Int = when (c) {
            '一' -> 1; '二', '两' -> 2; '三' -> 3; '四' -> 4; '五' -> 5
            '六' -> 6; '七' -> 7; '八' -> 8; '九' -> 9; else -> -1
        }
        val ten = text.indexOf('十')
        if (ten < 0) return if (text.length == 1) digit(text[0]).coerceAtLeast(0) else 0
        val tens = when (ten) {
            0 -> 1
            1 -> digit(text[0]).takeIf { it > 0 } ?: return 0
            else -> return 0
        }
        val rest = text.substring(ten + 1)
        val ones = when (rest.length) {
            0 -> 0
            1 -> digit(rest[0]).takeIf { it > 0 } ?: return 0
            else -> return 0
        }
        return tens * 10 + ones
    }

    fun chineseNumber(n: Int): String {
        val digits = "零一二三四五六七八九"
        return when {
            n <= 0 -> n.toString()
            n < 10 -> digits[n].toString()
            n < 20 -> "十" + (if (n % 10 == 0) "" else digits[n % 10].toString())
            n < 100 -> digits[n / 10].toString() + "十" + (if (n % 10 == 0) "" else digits[n % 10].toString())
            else -> n.toString()
        }
    }

    fun toSearchItem(card: Card): SearchItem = SearchItem(
        sourceName = SOURCE_NAME,
        vodId = card.id,
        name = card.title,
        pic = card.cover,
        typeName = "短剧",
        year = "",
        remarks = if (card.episodeCount > 0) "全 ${card.episodeCount} 集" else "",
        sourceUrl = SOURCE_URL,
    )

    private fun cards(rows: List<*>): List<Card> = rows.mapNotNull { raw ->
        val row = Json.optObj(raw) ?: return@mapNotNull null
        val id = Json.optStr(row["series_id"], "")
        if (!id.matches(Regex("[0-9]{1,30}"))) return@mapNotNull null
        Card(
            id = id,
            title = Json.optStr(row["title"], "").ifBlank { "未命名短剧" },
            cover = cleanUrl(Json.optStr(row["cover"], "")),
            episodeCount = Json.optInt(row["episode_cnt"], 0),
            summary = Json.optStr(row["abstract"], ""),
            score = normScore(row["score"]),
            category = Json.optStr(row["category"], ""),
        )
    }.distinctBy { it.id }

    /** 评分统一成「8.4」：接口有时给 8.4，有时给 84 */
    private fun normScore(v: Any?): String {
        val d = when (v) {
            is Number -> v.toDouble()
            is String -> v.trim().toDoubleOrNull() ?: return ""
            else -> return ""
        }
        val x = if (d > 10 && d <= 100) d / 10 else d
        return if (x <= 0 || x > 10) "" else "%.1f".format(x)
    }

    private fun page(rows: List<*>, hasMore: Boolean, next: Int, offset: Int, seen: List<String>): Page {
        val seenSet = seenTail(seen).toHashSet()
        val items = cards(rows).filterNot { it.id in seenSet }
        val cursor = next.coerceAtLeast(offset)
        // 空页或游标不动时不再翻页，避免滚到底无限请求
        return Page(items, hasMore && items.isNotEmpty() && cursor > offset, cursor)
    }

    /** 已展示过的剧 ID（上游接口用它去重），只取最近 180 个 */
    private fun seenTail(ids: List<String>): List<String> = ids.asReversed().asSequence()
        .filter { it.matches(Regex("[0-9]{1,30}")) }.distinct().take(180).toList().asReversed()

    private fun cleanUrl(value: String) =
        value.replace("\\/", "/").replace("\\u002F", "/").replace("&amp;", "&")

    /* ------------------------------------------------------------ 错误文案 */

    /** 不把上游响应、签名地址、设备标识暴露给界面（文案取自上游 readableFailure） */
    fun readableFailure(error: Throwable, action: String): String {
        RunLog.w("hongguo", "${action}失败", error)
        val chain = generateSequence(error) { it.cause }.take(8).toList()
        val hint = chain.joinToString(" ") { it.message.orEmpty() }.lowercase()
        if (chain.any { it is PublicEpisodeSource.GuestUnavailableException }) {
            return "播放服务暂未返回本集片源，请稍后重试"
        }
        chain.filterIsInstance<PublicEpisodeSource.GuestPlaybackException>().firstOrNull()?.message?.let { return it }
        chain.firstNotNullOfOrNull { it as? AppSource.PlaybackRejectedException }?.let {
            return it.message ?: "播放服务拒绝请求，请稍后重试"
        }
        if (chain.any { it is AppSource.EmptyPlaybackResponseException }) {
            return "播放服务连续返回空响应，请稍后重试或换一集"
        }
        val registration = chain.filterIsInstance<PlaybackDevice.RegistrationException>().firstOrNull()?.message
        return when {
            chain.any { it is UnknownHostException } -> "网络连接不可用"
            chain.any { it is SocketTimeoutException } -> "连接超时，请稍后重试"
            chain.any { it is SSLException } -> "安全连接失败，请检查网络和设备时间"
            registration != null -> registration
            hint.contains("no space") || hint.contains("enospc") -> "设备存储空间不足"
            hint.contains("上游未返回数据") -> "内容服务暂未返回数据，请稍后重试"
            hint.contains("empty_episodes") -> "暂时没有获取到可播放剧集"
            hint.contains("风控") || hint.contains("risk") || hint.contains("429") -> "红果暂时限制访问，请稍后重试"
            hint.contains("bytevc2") -> "这一集只有本机无法解码的 ByteVC2 片源，请换一集"
            hint.contains("无直链") || hint.contains("video_model") || hint.contains("片源") -> "这一集片源暂时不可用，可重试或换一集"
            hint.contains("解密") || hint.contains("cenc") || hint.contains("decrypt") ||
                hint.contains("封装") || hint.contains("媒体") || hint.contains("密钥格式") -> "这一集媒体格式暂不支持，可重试或换一集"
            else -> "${action}失败，请检查网络后重试"
        }
    }
}

/**
 * 分集片源的准备与缓存（进程内）。
 *
 * 每一集第一次被播放器打开时，按上游 DramaRepository.prepare 的同一顺序调用上游：
 * 本地已解密缓存 → AppSource.fetch 解析片源 → ProgressiveMedia 边下边读；
 * 边下边读不支持的片源退回 Stream.prepare 整集下载。
 * 结果按 vid 缓存：播放器 seek、重新打开同一集时直接复用，不会重复解析。
 */
object HongguoPlayback {
    /** 一集准备好的结果：要么是本地文件，要么是边下边读的会话 */
    class Prepared(val path: String?, val session: ProgressiveMedia.Session?)

    /** 解析失败时抛这个，PlayerActivity 用它拿到给人看的文案 */
    class HongguoPlaybackException(message: String, cause: Throwable) : IOException(message, cause)

    private const val MAX_SESSIONS = 3
    /** 解析失败后这段时间内直接复用失败结果：Media3 会自动重试加载，别连着去敲红果的接口触发风控 */
    private const val FAILURE_HOLD_MS = 15_000L
    private val cache = LinkedHashMap<String, Prepared>(8, 0.75f, true)
    private val failures = HashMap<String, Pair<Long, HongguoPlaybackException>>()
    private val locks = HashMap<String, Any>()

    fun prepare(seriesId: String, vid: String): Prepared {
        synchronized(cache) {
            cache[vid]?.let { return it }
            failures[vid]?.let { (at, error) ->
                if (System.currentTimeMillis() - at < FAILURE_HOLD_MS) throw error
                failures.remove(vid)
            }
        }
        // 同一集并发打开（播放器预加载 + 正式加载）只解析一次
        val lock = synchronized(locks) { locks.getOrPut(vid) { Any() } }
        synchronized(lock) {
            synchronized(cache) { cache[vid]?.let { return it } }
            val prepared = try {
                resolve(seriesId, vid)
            } catch (e: InterruptedIOException) {
                throw e
            } catch (e: InterruptedException) {
                throw InterruptedIOException("cancelled")
            } catch (e: Exception) {
                val failure = HongguoPlaybackException(Hongguo.readableFailure(e, "获取片源"), e)
                synchronized(cache) { failures[vid] = System.currentTimeMillis() to failure }
                throw failure
            }
            synchronized(cache) {
                cache[vid] = prepared
                trim()
            }
            return prepared
        }
    }

    private fun resolve(seriesId: String, vid: String): Prepared {
        val quality = ""
        Stream.cachedPath(vid, quality)?.let { return Prepared(it, null) }
        val listener = object : Stream.Progress {
            override fun update(stage: String, done: Long, total: Long) = Unit
            override fun isCancelled(): Boolean = Thread.currentThread().isInterrupted
        }
        val track = try {
            AppSource.fetch(vid, quality, seriesId)
        } catch (failure: Exception) {
            Stream.cachedLegacyAutomaticPath(vid)?.let { return Prepared(it, null) }
            throw failure
        }
        track.publicDurationSeconds?.let { duration ->
            Stream.cachedPath(vid, quality, duration)?.let { return Prepared(it, null) }
        }
        return try {
            Prepared(null, ProgressiveMedia.open(track, listener))
        } catch (unsupported: ProgressiveMedia.UnsupportedException) {
            Prepared(Stream.prepare(vid, quality, track, listener), null)
        }
    }

    /** 播放出错时丢掉这一集的缓存结果，「刷新」就会重新解析（签名地址可能过期了） */
    fun evict(vid: String) {
        val removed = synchronized(cache) {
            failures.remove(vid)
            cache.remove(vid)
        }
        removed?.session?.let { runCatching { it.close() } }
    }

    /**
     * 播放器退出：只关掉这个播放器用到的那几集。自动进下一季时新播放器先起来、旧的后销毁，
     * 全部关掉会把新播放器刚打开的会话也关了。
     */
    fun release(vids: Collection<String>) {
        val removed = synchronized(cache) {
            vids.forEach { failures.remove(it) }
            vids.mapNotNull { cache.remove(it) }
        }
        removed.forEach { p -> p.session?.let { runCatching { it.close() } } }
    }

    /** 关掉所有边下边读的会话 */
    fun releaseAll() {
        val all = synchronized(cache) {
            failures.clear()
            cache.values.toList().also { cache.clear() }
        }
        all.forEach { p -> p.session?.let { runCatching { it.close() } } }
    }

    private fun trim() {
        // 只限制「会话」的数量（会话占着网络和磁盘），本地文件条目很轻
        while (cache.values.count { it.session != null } > MAX_SESSIONS) {
            val eldest = cache.entries.firstOrNull { it.value.session != null } ?: break
            cache.remove(eldest.key)
            runCatching { eldest.value.session?.close() }
        }
    }
}

/**
 * 播放器的数据源路由：`hongguo://` 地址交给红果片源，`nas://` 交给网络共享，其余地址照旧走 [fallback]
 * （HTTP + 磁盘缓存那一套）。在 Media3 的加载线程里打开，阻塞解析不会卡界面。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class HongguoDataSource(private val fallback: DataSource.Factory) : DataSource {

    class Factory(private val fallback: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = HongguoDataSource(fallback)
    }

    private val listeners = ArrayList<TransferListener>()
    private var delegate: DataSource? = null
    private var openedUri: Uri? = null

    override fun addTransferListener(transferListener: TransferListener) {
        listeners.add(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val uri = dataSpec.uri
        val source: DataSource
        var spec = dataSpec
        if (uri.scheme == Hongguo.SCHEME) {
            val (sid, vid) = Hongguo.parseEpisodeUrl(uri.toString())
                ?: throw IOException("红果分集地址无效")
            val prepared = HongguoPlayback.prepare(sid, vid)
            val session = prepared.session
            if (session != null) {
                source = ProgressiveVideoDataSource(session)
            } else {
                source = FileDataSource()
                spec = dataSpec.buildUpon().setUri(Uri.fromFile(File(prepared.path ?: throw IOException("片源为空")))).build()
            }
        } else if (uri.scheme == Quark.SCHEME) {
            // 夸克网盘：加载线程里换成原画直链；直链过期（403/410）时重新取一次
            val fid = Quark.parseFid(uri.toString()) ?: throw IOException("夸克文件地址无效")
            for (attempt in 0..1) {
                val real = try {
                    Quark.playUrl(fid)
                } catch (e: IOException) {
                    throw e
                } catch (e: Exception) {
                    throw IOException(Quark.readableFailure(e, "获取播放地址"), e)
                }
                val http = DefaultHttpDataSource.Factory()
                    .setUserAgent(QuarkApi.UA)
                    .setConnectTimeoutMs(15_000)
                    .setReadTimeoutMs(30_000)
                    .setAllowCrossProtocolRedirects(true)
                    .setDefaultRequestProperties(Quark.headers())
                    .createDataSource()
                listeners.forEach { http.addTransferListener(it) }
                val quarkSpec = dataSpec.buildUpon().setUri(Uri.parse(real)).build()
                try {
                    val len = http.open(quarkSpec)
                    delegate = http
                    openedUri = uri
                    return len
                } catch (e: HttpDataSource.InvalidResponseCodeException) {
                    runCatching { http.close() }
                    Quark.evict(fid)
                    if (attempt == 1 || e.responseCode !in setOf(401, 403, 404, 410)) throw e
                }
            }
            throw IOException("夸克播放地址失效")
        } else if (uri.scheme == Bili.SCHEME) {
            // B 站分 P：取播放地址，现场生成一份 DASH 清单交给 DashMediaSource
            val mpd = try {
                Bili.manifest(uri.toString())
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                throw IOException(Bili.readableFailure(e, "取播放地址"), e)
            }
            source = androidx.media3.datasource.ByteArrayDataSource(mpd)
        } else if (uri.scheme == Bili.LIVE_SCHEME) {
            // B 站直播间：换成 HLS 地址。getUri 报 bilis:// 形式，清单里的相对分片地址解析出来也是 bilis://，
            // 于是分片同样走下面那条带 Referer 的路
            val room = Bili.parseRoom(uri.toString()) ?: throw IOException("B 站直播间地址无效")
            val cdn = try {
                Bili.liveStream(room)
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                throw IOException(Bili.readableFailure(e, "取直播地址"), e)
            }
            val http = biliHttp()
            listeners.forEach { http.addTransferListener(it) }
            val len = http.open(dataSpec.buildUpon().setUri(Bili.realCdnUrl(Uri.parse(cdn))).build())
            delegate = http
            openedUri = Uri.parse(cdn)
            return len
        } else if (Bili.isCdn(uri)) {
            // 清单里的音视频分片：换回真实地址，带 B 站要求的 Referer / UA
            source = biliHttp()
            spec = dataSpec.buildUpon().setUri(Bili.realCdnUrl(uri)).build()
        } else if (uri.scheme == "file") {
            // 下载到本机的在线字幕
            source = androidx.media3.datasource.FileDataSource()
        } else if (uri.scheme == NetFs.SCHEME) {
            // 局域网 / 网络共享（SMB、WebDAV、FTP、SFTP）：按偏移直接读文件
            source = NasDataSource()
        } else {
            source = fallback.createDataSource()
        }
        listeners.forEach { source.addTransferListener(it) }
        delegate = source
        openedUri = uri
        return source.open(spec)
    }

    private fun biliHttp(): DataSource = DefaultHttpDataSource.Factory()
        .setUserAgent(Bili.UA)
        .setConnectTimeoutMs(15_000)
        .setReadTimeoutMs(20_000)
        .setAllowCrossProtocolRedirects(true)
        .setDefaultRequestProperties(Bili.headers())
        .createDataSource()

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val d = delegate ?: throw IOException("数据源未打开")
        return d.read(buffer, offset, length)
    }

    override fun getUri(): Uri? = if (delegate != null) openedUri else null

    override fun getResponseHeaders(): Map<String, List<String>> =
        delegate?.responseHeaders ?: emptyMap()

    override fun close() {
        val d = delegate
        delegate = null
        openedUri = null
        d?.close()
    }
}

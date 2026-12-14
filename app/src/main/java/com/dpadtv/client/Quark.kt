package com.dpadtv.client

import android.content.Context
import android.net.Uri
import java.util.concurrent.ConcurrentHashMap

/**
 * 夸克网盘在 ZYTV 里的入口：登录态、播放地址、和首页 / 详情 / 播放器之间约定的伪地址。
 *
 *   · 分集地址：quark://f/<fid>/<文件名>（文件名只用来让播放器认扩展名；进度 / 历史按整个地址记）
 *   · 详情条目：SearchItem(sourceUrl = "quark", vodId = 媒体库条目 id)
 *   · 播放：HongguoDataSource 遇到 quark:// 在加载线程里换成原画直链，带 Cookie / UA / Referer 拉流
 */
object Quark {
    const val SCHEME = "quark"
    const val SOURCE_URL = "quark"
    const val SOURCE_NAME = "夸克网盘"

    /** 原画直链有效期大约几小时；保守用 20 分钟 */
    private const val URL_TTL_MS = 20 * 60 * 1000L

    @Volatile
    private var prefs: Prefs? = null
    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var apiInstance: QuarkApi? = null

    fun init(ctx: Context) {
        if (prefs != null) return
        appContext = ctx.applicationContext
        prefs = Prefs(ctx.applicationContext)
    }

    private fun p(): Prefs = prefs ?: throw IllegalStateException("Quark.init 未调用")

    val api: QuarkApi
        get() = apiInstance ?: synchronized(this) {
            apiInstance ?: QuarkApi({ p().quarkCookie }, { p().renewQuarkCookie(it) }).also { apiInstance = it }
        }

    val loggedIn: Boolean get() = prefs?.quarkCookie?.isNotBlank() == true

    fun logout(ctx: Context) {
        val pr = p()
        pr.quarkCookie = ""
        pr.quarkName = ""
        pr.quarkScanAt = 0L
        QuarkLibrary.clear(ctx)
        playUrls.clear()
        runCatching { android.webkit.CookieManager.getInstance().removeAllCookies(null) }
    }

    /* ------------------------------------------------------------ 伪地址 */

    fun fileUrl(fid: String, name: String): String = "$SCHEME://f/$fid/" + Uri.encode(name)

    fun isQuark(url: String): Boolean = url.startsWith("$SCHEME://")

    fun isQuarkItem(item: SearchItem): Boolean = item.sourceUrl == SOURCE_URL

    fun parseFid(url: String): String? {
        if (!isQuark(url)) return null
        return url.removePrefix("$SCHEME://f/").substringBefore('/').ifEmpty { null }
    }

    /** 历史 / 收藏 / 追剧用的剧集 key：同一个条目 id 就是同一部 */
    fun seriesKey(entryId: String): String = "quark:$entryId"

    fun toSearchItem(e: QuarkLibrary.Entry): SearchItem = SearchItem(
        sourceName = SOURCE_NAME,
        vodId = e.id,
        name = e.title,
        pic = e.poster,
        typeName = e.displayCategory,
        year = e.year,
        remarks = listOf(
            if (e.series) "${e.episodes.size} 集" else "",
            if (e.rating.isNotEmpty()) "豆瓣 ${e.rating}" else "",
        ).filter { it.isNotEmpty() }.joinToString(" · "),
        sourceUrl = SOURCE_URL,
    )

    /** 详情页用：分集地址和集名 */
    fun episodes(e: QuarkLibrary.Entry): List<Pair<String, String>> = e.episodes.mapIndexed { i, ep ->
        val n = QuarkLibrary.episodeNumber(ep.name)
        val label = when {
            !e.series -> "正片"
            n != null -> "第${n}集"
            else -> ep.name.substringBeforeLast('.').take(16).ifEmpty { "第${i + 1}集" }
        }
        label to fileUrl(ep.fid, ep.name)
    }

    /**
     * 详情（阻塞，放 IO 线程）。剧集先按网盘里现在的样子刷新一次集数（追更、分享转存的新集马上能看到）。
     * 另一台设备同步过来的历史 / 收藏，本机媒体库里可能还没有这一条：按目录 fid 直接去网盘里列一次。
     */
    fun detail(ctx: Context, item: SearchItem): Detail {
        val cached: QuarkLibrary.Entry? = QuarkLibrary.entry(ctx, item.vodId)
        var found: QuarkLibrary.Entry? = cached
        if (cached == null || cached.series) {
            found = QuarkLibrary.refreshEntry(ctx, api, item.vodId)
                ?: runCatching {
                    QuarkLibrary.refreshDir(ctx, api, item.vodId, item.name, "/" + item.name, "")
                        .firstOrNull { it.id == item.vodId }
                }.getOrNull()
                ?: cached
        }
        val e: QuarkLibrary.Entry = found
            ?: throw QuarkApi.QuarkException("网盘里找不到这部了（可能已删除或移动），到「夸克网盘」页重新扫描")
        val eps = episodes(e)
        if (eps.isEmpty()) throw QuarkApi.QuarkException("这个目录里没有视频文件")
        return Detail(
            episodes = eps.map { it.second },
            info = VideoInfo(
                title = e.title,
                cover = e.poster,
                desc = "夸克网盘 · " + e.path.ifEmpty { "/" },
                remarks = listOfNotNull(
                    e.displayCategory,
                    e.rating.takeIf { it.isNotEmpty() }?.let { "豆瓣 $it" },
                    if (e.series) "${e.episodes.size} 集" else null,
                ).joinToString(" · "),
                year = e.year,
                area = "",
                actor = "",
            ),
        )
    }

    /** 追剧刷新：这些条目现在各有几集（阻塞） */
    fun episodeCounts(ctx: Context, ids: List<String>): Map<String, Int> {
        val out = HashMap<String, Int>()
        ids.forEach { id ->
            QuarkLibrary.refreshEntry(ctx, api, id)?.let { out[id] = it.episodes.size }
        }
        return out
    }

    /* ------------------------------------------------------------ 播放地址 */

    private val playUrls = ConcurrentHashMap<String, Pair<String, Long>>()

    /** 阻塞，放加载线程 */
    fun playUrl(fid: String): String {
        val now = System.currentTimeMillis()
        playUrls[fid]?.let { (url, at) -> if (now - at < URL_TTL_MS) return url }
        val url = api.downloadUrl(fid)
        playUrls[fid] = url to now
        return url
    }

    fun evict(fid: String) {
        playUrls.remove(fid)
    }

    fun headers(): Map<String, String> = mapOf(
        "Cookie" to (prefs?.quarkCookie ?: ""),
        "User-Agent" to QuarkApi.UA,
        "Referer" to QuarkApi.REFERER,
    )

    fun readableFailure(e: Throwable, action: String): String = when {
        e is QuarkApi.QuarkException && e.code == 401 -> "夸克登录已失效，请到「夸克网盘」页重新扫码登录"
        e is QuarkApi.QuarkException -> "${action}失败：${e.message}"
        e is java.net.UnknownHostException -> "${action}失败：网络不通"
        e is java.net.SocketTimeoutException -> "${action}失败：夸克响应超时"
        else -> "${action}失败：${e.message ?: e.javaClass.simpleName}"
    }
}

package com.dpadtv.client

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * App 本地观看历史条目。完全本地，不与网页版/其它设备同步。
 *
 * ZYTV 起历史按「整部剧」记一条（seriesKey），而不是按单集地址：
 * 「最近播放」里一部剧只出现一次，点开直接接着上次那一集、上次那个位置播，
 * 并且带着整季的集数列表进播放器 —— 自动下一集、跳片头片尾都能继续生效。
 * 老版本留下的记录没有 seriesKey，仍按单集地址播放。
 */
data class HistoryEntry(
    val title: String,
    val playUrl: String,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long,
    val cover: String = "",
    /** 整部剧的标识（片名 + 来源），空 = 老数据 / 单个地址 */
    val seriesKey: String = "",
    val episodeIndex: Int = 0,
    val episodeCount: Int = 1,
    val sourceName: String = "",
    val sourceUrl: String = "",
    val vodId: String = "",
) {
    /** 去重用的身份：有剧集标识就按剧，没有就按地址 */
    val identity: String get() = seriesKey.ifEmpty { playUrl }

    /** 「第 3 集」这种副标题；单集影片返回空 */
    val episodeLabel: String get() = if (episodeCount > 1) "第 ${episodeIndex + 1} 集" else ""

    fun toJson(): JSONObject = JSONObject().put("title", title)
        .put("playUrl", playUrl)
        .put("positionMs", positionMs)
        .put("durationMs", durationMs)
        .put("updatedAt", updatedAt)
        .put("cover", cover)
        .put("seriesKey", seriesKey)
        .put("episodeIndex", episodeIndex)
        .put("episodeCount", episodeCount)
        .put("sourceName", sourceName)
        .put("sourceUrl", sourceUrl)
        .put("vodId", vodId)

    companion object {
        fun fromJson(o: JSONObject): HistoryEntry? {
            val url = o.optString("playUrl", "")
            if (url.isEmpty()) return null
            return HistoryEntry(
                title = o.optString("title", ""),
                playUrl = url,
                positionMs = o.optLong("positionMs", 0),
                durationMs = o.optLong("durationMs", 0),
                updatedAt = o.optLong("updatedAt", 0),
                cover = o.optString("cover", ""),
                seriesKey = o.optString("seriesKey", ""),
                episodeIndex = o.optInt("episodeIndex", 0),
                episodeCount = o.optInt("episodeCount", 1),
                sourceName = o.optString("sourceName", ""),
                sourceUrl = o.optString("sourceUrl", ""),
                vodId = o.optString("vodId", ""),
            )
        }

        /** 剧集标识：同一部剧换一个来源就是另一份集数列表，所以来源也算进去 */
        fun seriesKeyOf(title: String, sourceUrl: String): String =
            if (title.isBlank()) "" else title.trim() + "@" + sourceUrl.trim()
    }
}

/** 本地配置：服务器、会话 Cookie、片源列表。全部存在应用私有 SharedPreferences。 */
class Prefs(ctx: Context) {

    private val sp = ctx.applicationContext.getSharedPreferences("dpadtv_native", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = sp.getString("server_url", "") ?: ""
        set(v) = sp.edit().putString("server_url", v.trim().trimEnd('/')).apply()

    var password: String
        get() = sp.getString("password", "") ?: ""
        set(v) = sp.edit().putString("password", v).apply()

    var cookie: String
        get() = sp.getString("cookie", "") ?: ""
        set(v) = sp.edit().putString("cookie", v).apply()

    fun sources(): MutableList<SourceConfig> {
        val text = sp.getString("sources", "[]") ?: "[]"
        val out = ArrayList<SourceConfig>()
        try {
            val arr = JSONArray(text)
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { o -> SourceConfig.fromJson(o)?.let { out.add(it) } }
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun saveSources(list: List<SourceConfig>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        sp.edit().putString("sources", arr.toString()).apply()
    }

    fun addSources(newOnes: List<SourceConfig>): Int {
        val current = sources()
        val urlSet = current.map { it.url }.toHashSet()
        var added = 0
        for (s in newOnes) {
            if (urlSet.add(s.url)) {
                current.add(s)
                added++
            }
        }
        saveSources(current)
        return added
    }

    /** 续播进度：按 m3u8 地址记（换线路就是另一条记录，符合预期）。 */
    fun progressOf(playUrl: String): Long = sp.getLong("pos:" + playUrl.hashCode(), 0L)

    fun saveProgress(playUrl: String, positionMs: Long) {
        if (positionMs <= 5_000L) return // 开头几秒不值得记
        sp.edit().putLong("pos:" + playUrl.hashCode(), positionMs).apply()
    }

    fun clearProgress(playUrl: String) {
        sp.edit().remove("pos:" + playUrl.hashCode()).apply()
    }

    /* --------------------------------------------------------------- 直播源 */

    /**
     * 直播源：既存地址也存名字。订阅里每条 liveSources 都带 name（★4K专区、zbds IPTV4…），
     * 只存 url 的话界面上只能看到一长串链接，根本分不清哪个是哪个。
     * 存储沿用 live_urls 这个键，每行「名字\t地址」；老数据只有地址也照常能读。
     */
    fun liveSources(): MutableList<LiveSource> {
        val text = sp.getString("live_urls", "") ?: ""
        if (text.isBlank()) return ArrayList()
        return text.split("\n").filter { it.isNotBlank() }.map { line ->
            val i = line.indexOf('\t')
            if (i > 0) LiveSource(line.substring(0, i), line.substring(i + 1)) else LiveSource("", line)
        }.toMutableList()
    }

    fun saveLiveSources(list: List<LiveSource>) {
        val text = list.joinToString("\n") { s ->
            if (s.name.isEmpty()) s.url else s.name + "\t" + s.url
        }
        sp.edit().putString("live_urls", text).apply()
    }

    fun liveUrls(): MutableList<String> = liveSources().map { it.url }.toMutableList()

    fun saveLiveUrls(list: List<String>) {
        saveLiveSources(list.map { LiveSource("", it) })
    }

    /** 收藏的频道（JSON 数组） */
    fun favorites(): MutableList<FavLive> {
        val text = sp.getString("live_favorites", "") ?: ""
        if (text.isBlank()) return ArrayList()
        return try {
            val arr = JSONArray(text)
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { FavLive.fromJson(it) } }
                .toMutableList()
        } catch (e: Exception) {
            ArrayList()
        }
    }

    fun saveFavorites(list: List<FavLive>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        sp.edit().putString("live_favorites", arr.toString()).apply()
    }

    fun isFavorite(url: String): Boolean = favorites().any { it.url == url }

    /** 收藏/取消收藏，返回操作后是否处于收藏状态 */
    fun toggleFavorite(ch: FavLive): Boolean {
        val list = favorites()
        val idx = list.indexOfFirst { it.url == ch.url }
        if (idx >= 0) {
            list.removeAt(idx)
            saveFavorites(list)
            return false
        }
        list.add(ch)
        saveFavorites(list)
        return true
    }

    var activeLiveUrl: String
        get() = sp.getString("active_live", "") ?: ""
        set(v) = sp.edit().putString("active_live", v).apply()

    /* ------------------------------------------------------------- 搜索历史 */

    fun searchHistory(): MutableList<String> {
        val text = sp.getString("search_history", "") ?: ""
        return if (text.isEmpty()) ArrayList() else text.split("\n").toMutableList()
    }

    fun addSearchHistory(keyword: String) {
        val kw = keyword.trim()
        if (kw.isEmpty()) return
        val list = searchHistory()
        list.remove(kw)
        list.add(0, kw)
        while (list.size > 12) list.removeAt(list.size - 1)
        sp.edit().putString("search_history", list.joinToString("\n")).apply()
    }

    fun clearSearchHistory() {
        sp.edit().remove("search_history").apply()
    }

    /* ------------------------------------------------------------- 观看历史 */

    fun history(): MutableList<HistoryEntry> {
        val text = sp.getString("history", "[]") ?: "[]"
        val out = ArrayList<HistoryEntry>()
        try {
            val arr = JSONArray(text)
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { o -> HistoryEntry.fromJson(o)?.let { out.add(it) } }
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun writeHistory(list: List<HistoryEntry>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        sp.edit().putString("history", arr.toString()).apply()
    }

    /**
     * 写入/更新一条历史：按剧去重（老数据按地址），最近观看排最前，最多 40 条。
     * 这个方法播放中每 5 秒调一次，所以集数列表不放这里（见 saveSeriesEpisodes）。
     */
    fun upsertHistory(entry: HistoryEntry) {
        val all = history()
        // 从历史页进入播放时可能拿不到封面，保留已有封面，避免「点一次历史，海报就没了」
        val existing = all.firstOrNull { it.identity == entry.identity || it.playUrl == entry.playUrl }
        val merged = if (existing != null) {
            entry.copy(
                cover = entry.cover.ifEmpty { existing.cover },
                title = entry.title.ifEmpty { existing.title },
                sourceName = entry.sourceName.ifEmpty { existing.sourceName },
                sourceUrl = entry.sourceUrl.ifEmpty { existing.sourceUrl },
                vodId = entry.vodId.ifEmpty { existing.vodId },
            )
        } else {
            entry
        }
        val list = all.filterNot { it.identity == merged.identity || it.playUrl == merged.playUrl }
            .toMutableList()
        list.add(0, merged)
        while (list.size > 40) list.removeAt(list.size - 1)
        writeHistory(list)
    }

    fun removeHistory(playUrl: String) {
        writeHistory(history().filterNot { it.playUrl == playUrl || it.identity == playUrl })
    }

    /* ------------------------------------------------------------- 整季集数 */

    /** 一部剧的完整集数地址：播放器启动时写一次，「最近播放」续播时取出来带进播放器 */
    fun seriesEpisodes(seriesKey: String): List<String> {
        if (seriesKey.isEmpty()) return emptyList()
        val text = sp.getString("eps:" + seriesKey.hashCode(), "") ?: ""
        if (text.isEmpty()) return emptyList()
        return try {
            val arr = JSONArray(text)
            (0 until arr.length()).map { arr.optString(it, "") }.filter { it.isNotEmpty() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveSeriesEpisodes(seriesKey: String, urls: List<String>) {
        if (seriesKey.isEmpty() || urls.isEmpty()) return
        val arr = JSONArray()
        urls.forEach { arr.put(it) }
        sp.edit().putString("eps:" + seriesKey.hashCode(), arr.toString()).apply()
    }

    /* ------------------------------------------------------------- 已看完标记 */

    /**
     * 看完的集单独打标。原先「看过」靠 progress > 0 判断，可一集放完 progress 会被清零，
     * 于是看完的集在选集里反而显示成没看过。
     */
    fun markWatched(playUrl: String) {
        if (playUrl.isEmpty()) return
        sp.edit().putBoolean("done:" + playUrl.hashCode(), true)
            .remove("pos:" + playUrl.hashCode()).apply()
    }

    fun isWatched(playUrl: String): Boolean = sp.getBoolean("done:" + playUrl.hashCode(), false)

    /** 选集里「看过」的口径：看完了，或者看到一半 */
    fun isStarted(playUrl: String): Boolean = isWatched(playUrl) || progressOf(playUrl) > 0

    /* ------------------------------------------------------------- 跳过片头片尾 */

    /** 总开关：关掉后任何剧都不跳 */
    var skipIntroOutro: Boolean
        get() = sp.getBoolean("skip_enabled", true)
        set(v) = sp.edit().putBoolean("skip_enabled", v).apply()

    /** 全局默认片头 / 片尾时长（秒），没有单独设置的剧用它；0 = 不跳 */
    var defaultIntroSec: Int
        get() = sp.getInt("skip_intro_default", 0)
        set(v) = sp.edit().putInt("skip_intro_default", v).apply()

    var defaultOutroSec: Int
        get() = sp.getInt("skip_outro_default", 0)
        set(v) = sp.edit().putInt("skip_outro_default", v).apply()

    /**
     * 某部剧的片头 / 片尾时长（毫秒）。同一部剧每集的片头片尾基本一样长，
     * 所以按剧存（片名为键，不带来源：换个来源片头还是那么长）。
     * 返回 null 表示这部剧没单独设置过，播放器退回全局默认值。
     */
    fun seriesSkip(title: String): Pair<Long, Long>? {
        val v = sp.getString("skip:" + title.trim().hashCode(), null) ?: return null
        val parts = v.split(',')
        if (parts.size != 2) return null
        return (parts[0].toLongOrNull() ?: 0L) to (parts[1].toLongOrNull() ?: 0L)
    }

    fun saveSeriesSkip(title: String, introMs: Long, outroMs: Long) {
        sp.edit().putString("skip:" + title.trim().hashCode(), "${introMs.coerceAtLeast(0)},${outroMs.coerceAtLeast(0)}").apply()
    }

    fun clearSeriesSkip(title: String) {
        sp.edit().remove("skip:" + title.trim().hashCode()).apply()
    }

    /* ------------------------------------------------------------- 手机遥控 */

    /**
     * 手机遥控页的访问口令：写进二维码地址里，局域网里别的设备猜不到就调不动电视。
     * 只生成一次并保存，App 重启后手机上开着的页面还能继续用。
     */
    val remoteToken: String
        get() {
            val cur = sp.getString("remote_token", "") ?: ""
            if (cur.isNotEmpty()) return cur
            val fresh = java.util.UUID.randomUUID().toString().replace("-", "").take(10)
            sp.edit().putString("remote_token", fresh).apply()
            return fresh
        }

    fun clearHistory() {
        sp.edit().remove("history").apply()
    }

    /* ------------------------------------------------------------- 播放设置 */

    /** 快进/快退步长（秒） */
    var seekStepSeconds: Int
        get() = sp.getInt("seek_step", 10)
        set(v) = sp.edit().putInt("seek_step", v).apply()

    /** 一集放完是否自动播下一集 */
    var autoNext: Boolean
        get() = sp.getBoolean("auto_next", true)
        set(v) = sp.edit().putBoolean("auto_next", v).apply()

    /** 是否记住播放进度并在下次续播 */
    var resumeEnabled: Boolean
        get() = sp.getBoolean("resume_enabled", true)
        set(v) = sp.edit().putBoolean("resume_enabled", v).apply()

    /** 进度超过这个秒数才续播（避免片头就被"续"到几秒处） */
    var resumeThresholdSeconds: Int
        get() = sp.getInt("resume_threshold", 5)
        set(v) = sp.edit().putInt("resume_threshold", v).apply()

    /** 播放倍速（1.0 = 原速） */
    var playbackSpeed: Float
        get() = sp.getFloat("playback_speed", 1f)
        set(v) = sp.edit().putFloat("playback_speed", v).apply()

    /** 解码方式：0 自动 / 1 强制软解 / 2 强制硬解（下次打开播放器生效） */
    var decodeMode: Int
        get() = sp.getInt("decode_mode", 0)
        set(v) = sp.edit().putInt("decode_mode", v).apply()

    /** 播放磁盘缓存上限（MB），默认 2048 */
    var cacheLimitMb: Int
        get() = sp.getInt("cache_limit_mb", 2048)
        set(v) = sp.edit().putInt("cache_limit_mb", v).apply()

    /** 首页右上角更新提示开关（关闭后只在设置页页脚显示红点） */
    var updateBannerEnabled: Boolean
        get() = sp.getBoolean("update_banner", true)
        set(v) = sp.edit().putBoolean("update_banner", v).apply()

    /** 已经看过详情的版本 tag，用于把胶囊从"未读"变成普通状态 */
    var updateBannerSeen: String
        get() = sp.getString("update_banner_seen", "") ?: ""
        set(v) = sp.edit().putString("update_banner_seen", v).apply()

    /** 最新版本的更新说明与页面地址（首页胶囊点开时展示） */
    var latestNotes: String
        get() = sp.getString("latest_notes", "") ?: ""
        set(v) = sp.edit().putString("latest_notes", v).apply()

    var latestUrl: String
        get() = sp.getString("latest_url", "") ?: ""
        set(v) = sp.edit().putString("latest_url", v).apply()
    /** 远端最新 tag（空表示已是最新或还没检查过） */
    var latestTag: String
        get() = sp.getString("latest_tag", "") ?: ""
        set(v) = sp.edit().putString("latest_tag", v).apply()

    /** 上次检查更新的时间戳，避免每次启动都请求 */
    var lastUpdateCheck: Long
        get() = sp.getLong("last_update_check", 0L)
        set(v) = sp.edit().putLong("last_update_check", v).apply()

    /** 上一次更新检测是不是失败了（断网/被墙/限流），失败时下次只等 10 分钟就重试 */
    var updateCheckFailed: Boolean
        get() = sp.getBoolean("update_check_failed", false)
        set(v) = sp.edit().putBoolean("update_check_failed", v).apply()
    /** 播放进度存在 pos:<hash> 键里，这里统计并整体清掉 */
    fun progressCount(): Int = sp.all.keys.count { it.startsWith("pos:") }

    fun clearAllProgress() {
        val editor = sp.edit()
        sp.all.keys.filter { it.startsWith("pos:") || it.startsWith("done:") }.forEach { editor.remove(it) }
        editor.apply()
    }
    /** 首页顶部按钮顺序（id 列表） */
    fun homeBarOrder(): MutableList<String> {
        val text = sp.getString("home_bar_order", "") ?: ""
        if (text.isEmpty()) return HomeBar.DEFAULT.toMutableList()
        return text.split(',').filter { it.isNotEmpty() }.toMutableList()
    }

    fun saveHomeBarOrder(list: List<String>) {
        sp.edit().putString("home_bar_order", list.joinToString(",")).apply()
    }

    /** 记录某个源最近一次连通性测试结果（列表直接展示，不用每次重测） */
    fun saveSourceTest(url: String, ok: Boolean, ms: Long) {
        val k = "st_ok:" + url.hashCode()
        sp.edit()
            .putBoolean(k, ok)
            .putLong("st_ms:" + url.hashCode(), ms)
            .putLong("st_at:" + url.hashCode(), System.currentTimeMillis())
            .apply()
    }

    /** 搜索时只用「测试可用且有结果条目」的源（片源管理 → 更多 里切换） */
    var searchOnlyAvailable: Boolean
        get() = sp.getBoolean("search_only_available", false)
        set(v) = sp.edit().putBoolean("search_only_available", v).apply()

    /** 最近一次测试结果：null 表示没测过 */
    fun sourceTest(url: String): Pair<Boolean, Long>? {
        val k = "st_ok:" + url.hashCode()
        if (!sp.contains(k)) return null
        return sp.getBoolean(k, false) to sp.getLong("st_ms:" + url.hashCode(), 0L)
    }
    /** 首页顶部被隐藏的按钮 id */
    fun homeBarHidden(): Set<String> {
        val text = sp.getString("home_bar_hidden", "") ?: ""
        return if (text.isEmpty()) emptySet() else text.split(',').filter { it.isNotEmpty() }.toSet()
    }

    fun saveHomeBarHidden(ids: Set<String>) {
        sp.edit().putString("home_bar_hidden", ids.joinToString(",")).apply()
    }

    /* ------------------------------------------------------------- 收藏的剧 */

    /** 收藏的剧（任意来源，红果短剧也在这里）：最新收藏排最前 */
    fun favShows(): MutableList<FavShow> {
        val text = sp.getString("fav_shows", "") ?: ""
        if (text.isBlank()) return ArrayList()
        return try {
            val arr = JSONArray(text)
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { FavShow.fromJson(it) } }
                .toMutableList()
        } catch (e: Exception) {
            ArrayList()
        }
    }

    private fun saveFavShows(list: List<FavShow>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        sp.edit().putString("fav_shows", arr.toString()).apply()
    }

    fun isFavShow(sourceUrl: String, vodId: String): Boolean =
        favShows().any { it.sourceUrl == sourceUrl && it.vodId == vodId }

    /** 收藏/取消收藏，返回操作后是否处于收藏状态 */
    fun toggleFavShow(show: FavShow): Boolean {
        val list = favShows()
        val idx = list.indexOfFirst { it.identity == show.identity }
        if (idx >= 0) {
            list.removeAt(idx)
            saveFavShows(list)
            return false
        }
        list.add(0, show)
        while (list.size > 200) list.removeAt(list.size - 1)
        saveFavShows(list)
        return true
    }

    fun removeFavShow(identity: String) {
        saveFavShows(favShows().filterNot { it.identity == identity })
    }

    /* ------------------------------------------------------------- 追剧 */

    /** 追的剧：有更新的排前面（按发现更新的时间），其余按加入时间 */
    fun follows(): MutableList<FollowShow> {
        val text = sp.getString("follows", "") ?: ""
        if (text.isBlank()) return ArrayList()
        return try {
            val arr = JSONArray(text)
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { FollowShow.fromJson(it) } }
                .toMutableList()
        } catch (e: Exception) {
            ArrayList()
        }
    }

    private fun saveFollows(list: List<FollowShow>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        sp.edit().putString("follows", arr.toString()).apply()
    }

    fun followOf(sourceUrl: String, vodId: String): FollowShow? =
        follows().firstOrNull { it.sourceUrl == sourceUrl && it.vodId == vodId }

    /** 追剧/取消追剧，返回操作后是否在追 */
    fun toggleFollow(show: FollowShow): Boolean {
        val list = follows()
        val idx = list.indexOfFirst { it.identity == show.identity }
        if (idx >= 0) {
            list.removeAt(idx)
            saveFollows(list)
            return false
        }
        list.add(0, show)
        while (list.size > 100) list.removeAt(list.size - 1)
        saveFollows(list)
        return true
    }

    fun removeFollow(identity: String) {
        saveFollows(follows().filterNot { it.identity == identity })
    }

    /**
     * 刷新回来的最新集数：比上次多就记下「发现更新」的时间。
     * 返回这次新发现有更新的剧数（之前已经标过更新的不重复算）。
     */
    fun applyFollowCounts(counts: Map<String, Int>): Int {
        if (counts.isEmpty()) return 0
        var fresh = 0
        val now = System.currentTimeMillis()
        val list = follows().map { f ->
            val latest = counts[f.identity] ?: return@map f
            when {
                latest > f.episodeCount -> {
                    if (f.newCount == 0) fresh++
                    f.copy(episodeCount = latest, updatedAt = now)
                }
                latest != f.episodeCount -> f.copy(episodeCount = latest, seenCount = minOf(f.seenCount, latest))
                else -> f
            }
        }
        saveFollows(list)
        return fresh
    }

    /** 打开了详情页（看到了最新的集数）：这部剧的「新 N 集」标记清掉 */
    fun ackFollow(sourceUrl: String, vodId: String, episodeCount: Int, cover: String = "") {
        val list = follows()
        val idx = list.indexOfFirst { it.sourceUrl == sourceUrl && it.vodId == vodId }
        if (idx < 0) return
        val f = list[idx]
        val count = maxOf(episodeCount, 0)
        if (f.seenCount == count && f.episodeCount == count && (cover.isEmpty() || f.cover == cover)) return
        list[idx] = f.copy(episodeCount = count, seenCount = count, cover = cover.ifEmpty { f.cover })
        saveFollows(list)
    }

    /** 上次后台刷新追剧的时间，用来节流 */
    var followsRefreshedAt: Long
        get() = sp.getLong("follows_refreshed_at", 0L)
        set(v) = sp.edit().putLong("follows_refreshed_at", v).apply()

    /* ------------------------------------------------------------- 弹幕（红果短剧） */

    var danmakuEnabled: Boolean
        get() = sp.getBoolean("danmaku_enabled", true)
        set(v) = sp.edit().putBoolean("danmaku_enabled", v).apply()

    /** 占屏档位，取值见 DanmakuPrefs.COVERAGE_LABELS */
    var danmakuCoverage: Int
        get() = sp.getInt("danmaku_coverage", com.hongguo.android.danmaku.DanmakuPrefs.COVERAGE_DEFAULT)
        set(v) = sp.edit().putInt("danmaku_coverage", v).apply()

    var danmakuFont: Int
        get() = sp.getInt("danmaku_font", com.hongguo.android.danmaku.DanmakuPrefs.FONT_DEFAULT)
        set(v) = sp.edit().putInt("danmaku_font", v).apply()

    /** 透明度百分比：25 / 50 / 75 / 100 */
    var danmakuOpacity: Int
        get() = sp.getInt("danmaku_opacity", com.hongguo.android.danmaku.DanmakuPrefs.OPACITY_DEFAULT)
        set(v) = sp.edit().putInt("danmaku_opacity", v).apply()

    var danmakuSpeed: Int
        get() = sp.getInt("danmaku_speed", com.hongguo.android.danmaku.DanmakuPrefs.SPEED_DEFAULT)
        set(v) = sp.edit().putInt("danmaku_speed", v).apply()

    /** 给某条历史补封面（历史页自动补图用） */
    fun updateHistoryCover(playUrl: String, cover: String) {
        val list = history()
        val idx = list.indexOfFirst { it.playUrl == playUrl }
        if (idx < 0) return
        list[idx] = list[idx].copy(cover = cover)
        writeHistory(list)
    }
}

object HomeBar {
    val DEFAULT = listOf("movie", "tv", "anime", "show", "hongguo", "search", "browse", "live", "history", "sources", "setup")

    /**
     * 把存下来的顺序和默认顺序合并。
     *
     * 老版本存过的顺序里没有后来新增的页签（1.3.0 加的「动漫」就是这种情况），
     * 如果直接补到末尾，升级上来的用户会看到「动漫」跑到「设置」后面去。
     * 这里按默认顺序找它前面最近的一个仍在列表里的按钮，插到那个按钮后面。
     */
    fun merge(saved: List<String>): MutableList<String> {
        val out = saved.filter { DEFAULT.contains(it) }.toMutableList()
        DEFAULT.forEachIndexed { idx, id ->
            if (out.contains(id)) return@forEachIndexed
            val anchor = DEFAULT.take(idx).lastOrNull { out.contains(it) }
            out.add(if (anchor == null) 0 else out.indexOf(anchor) + 1, id)
        }
        return out
    }

    fun label(id: String): String = when (id) {
        "movie" -> "电影"
        "tv" -> "剧集"
        "anime" -> "动漫"
        "show" -> "综艺"
        "hongguo" -> "红果短剧"
        "search" -> "搜索"
        "browse" -> "片源"
        "live" -> "直播"
        "history" -> "最近播放"
        "sources" -> "片源管理"
        "setup" -> "设置"
        else -> id
    }
}

/**
 * 收藏的一部剧：只记打开详情页需要的东西（来源 + 片源里的 ID + 片名封面），
 * 点开就是详情页，换来源/集数都在详情页里处理。
 */
data class FavShow(
    val title: String,
    val cover: String,
    val vodId: String,
    val sourceName: String,
    val sourceUrl: String,
    val addedAt: Long = System.currentTimeMillis(),
) {
    val identity: String get() = "$sourceUrl#$vodId"

    fun toSearchItem(): SearchItem = SearchItem(
        sourceName = sourceName,
        vodId = vodId,
        name = title,
        pic = cover,
        typeName = "",
        year = "",
        remarks = "",
        sourceUrl = sourceUrl,
    )

    fun toJson(): JSONObject = JSONObject()
        .put("title", title)
        .put("cover", cover)
        .put("vodId", vodId)
        .put("sourceName", sourceName)
        .put("sourceUrl", sourceUrl)
        .put("addedAt", addedAt)

    companion object {
        fun fromJson(o: JSONObject): FavShow? {
            val id = o.optString("vodId", "")
            val src = o.optString("sourceUrl", "")
            if (id.isEmpty() || src.isEmpty()) return null
            return FavShow(
                title = o.optString("title", ""),
                cover = o.optString("cover", ""),
                vodId = id,
                sourceName = o.optString("sourceName", ""),
                sourceUrl = src,
                addedAt = o.optLong("addedAt", 0L),
            )
        }

        fun of(item: SearchItem, title: String, cover: String) = FavShow(
            title = title.ifEmpty { item.name },
            cover = cover.ifEmpty { item.pic },
            vodId = item.vodId,
            sourceName = item.sourceName,
            sourceUrl = item.sourceUrl,
        )
    }
}

/**
 * 追的一部剧。[episodeCount] 是最近一次刷新到的集数，[seenCount] 是用户上次打开详情页时的集数，
 * 两者之差就是「新 N 集」。剧集（采集站）和红果短剧都用这一个结构。
 */
data class FollowShow(
    val title: String,
    val cover: String,
    val vodId: String,
    val sourceName: String,
    val sourceUrl: String,
    val episodeCount: Int,
    val seenCount: Int,
    val addedAt: Long = System.currentTimeMillis(),
    /** 最近一次发现更新的时间；0 = 加入后还没更新过 */
    val updatedAt: Long = 0L,
) {
    val identity: String get() = "$sourceUrl#$vodId"
    val newCount: Int get() = (episodeCount - seenCount).coerceAtLeast(0)

    fun toSearchItem(): SearchItem = SearchItem(
        sourceName = sourceName,
        vodId = vodId,
        name = title,
        pic = cover,
        typeName = "",
        year = "",
        remarks = "",
        sourceUrl = sourceUrl,
    )

    fun toJson(): JSONObject = JSONObject()
        .put("title", title)
        .put("cover", cover)
        .put("vodId", vodId)
        .put("sourceName", sourceName)
        .put("sourceUrl", sourceUrl)
        .put("episodeCount", episodeCount)
        .put("seenCount", seenCount)
        .put("addedAt", addedAt)
        .put("updatedAt", updatedAt)

    companion object {
        fun fromJson(o: JSONObject): FollowShow? {
            val id = o.optString("vodId", "")
            val src = o.optString("sourceUrl", "")
            if (id.isEmpty() || src.isEmpty()) return null
            return FollowShow(
                title = o.optString("title", ""),
                cover = o.optString("cover", ""),
                vodId = id,
                sourceName = o.optString("sourceName", ""),
                sourceUrl = src,
                episodeCount = o.optInt("episodeCount", 0),
                seenCount = o.optInt("seenCount", 0),
                addedAt = o.optLong("addedAt", 0L),
                updatedAt = o.optLong("updatedAt", 0L),
            )
        }
    }
}

/** 一个直播源：显示名 + M3U 地址。name 可能为空（老数据或手动填写时没给）。 */
data class LiveSource(val name: String, val url: String) {
    val label: String get() = name.ifEmpty { url.substringAfter("//").substringBefore('/') }
}

/** 收藏的直播频道：跨直播源保存，只记名字/地址/分组，不依赖当前源是否还活着。 */
data class FavLive(val name: String, val url: String, val group: String) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name); put("url", url); put("group", group)
    }

    companion object {
        fun fromJson(o: JSONObject): FavLive? {
            val u = o.optString("url", "")
            if (u.isEmpty()) return null
            return FavLive(o.optString("name", ""), u, o.optString("group", ""))
        }
    }
}

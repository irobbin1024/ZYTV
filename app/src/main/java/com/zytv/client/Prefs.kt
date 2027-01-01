package com.zytv.client

import android.content.Context
import android.content.SharedPreferences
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

    companion object {
        /**
         * 两端同步的设置项：键名 → 类型（S 字符串 / I 整数 / B 布尔 / F 浮点）。
         * 解码方式、缓存大小、更新检查这类跟设备有关的不在里面。
         */
        val SYNC_SETTINGS: Map<String, Char> = linkedMapOf(
            "server_url" to 'S', "password" to 'S',
            "sources" to 'S', "live_urls" to 'S', "live_favorites" to 'S', "active_live" to 'S',
            "search_only_available" to 'B',
            "seek_step" to 'I', "auto_next" to 'B', "resume_enabled" to 'B', "resume_threshold" to 'I',
            "playback_speed" to 'F',
            "skip_enabled" to 'B', "skip_intro_default" to 'I', "skip_outro_default" to 'I',
            "danmaku_enabled" to 'B', "danmaku_coverage" to 'I', "danmaku_font" to 'I',
            "danmaku_opacity" to 'I', "danmaku_speed" to 'I',
            "home_bar_order" to 'S', "home_bar_hidden" to 'S',
            "quark_cookie" to 'S', "quark_name" to 'S', "quark_subs" to 'S',
            // 媒体库：共享（密码本机加密，同步时解密传输）、加入库的文件夹、刮削设置、收藏 / 手动匹配
            "lib_shares" to 'S', "lib_folders" to 'S', "lib_conf" to 'S', "lib_marks" to 'S',
        )
    }

    private val sp = openPrefs(ctx.applicationContext)

    /** 设置存在 "zytv" 里；第一次启动时把旧版（DpadTV 时期的 "dpadtv_native"）原样搬过来，服务器、账号、进度都不丢 */
    private fun openPrefs(app: Context): android.content.SharedPreferences {
        val cur = app.getSharedPreferences("zytv", Context.MODE_PRIVATE)
        if (cur.all.isNotEmpty()) return cur
        val old = app.getSharedPreferences("dpadtv_native", Context.MODE_PRIVATE)
        val all = old.all
        if (all.isEmpty()) return cur
        val e = cur.edit()
        for ((k, v) in all) when (v) {
            is String -> e.putString(k, v)
            is Int -> e.putInt(k, v)
            is Long -> e.putLong(k, v)
            is Float -> e.putFloat(k, v)
            is Boolean -> e.putBoolean(k, v)
            is Set<*> -> e.putStringSet(k, v.filterIsInstance<String>().toSet())
        }
        if (e.commit()) old.edit().clear().commit()
        return cur
    }

    var serverUrl: String
        get() = sp.getString("server_url", "") ?: ""
        set(v) = sp.edit().putString("server_url", v.trim().trimEnd('/')).stamp("server_url").apply()

    var password: String
        get() = sp.getString("password", "") ?: ""
        set(v) = sp.edit().putString("password", v).stamp("password").apply()

    var cookie: String
        get() = sp.getString("cookie", "") ?: ""
        set(v) = sp.edit().putString("cookie", v).apply()

    /** 夸克网盘登录态（网页 Cookie）；手机 ⇄ 电视同步，一端扫码另一端也能用 */
    var quarkCookie: String
        get() = sp.getString("quark_cookie", "") ?: ""
        set(v) = sp.edit().putString("quark_cookie", v).stamp("quark_cookie").apply()

    /** 夸克接口续期时回写 Cookie：不打时间戳，避免每次续期都触发一轮同步覆盖另一端 */
    fun renewQuarkCookie(v: String) {
        if (v.isNotEmpty() && v != quarkCookie) sp.edit().putString("quark_cookie", v).apply()
    }

    var quarkName: String
        get() = sp.getString("quark_name", "") ?: ""
        set(v) = sp.edit().putString("quark_name", v).stamp("quark_name").apply()

    /** 分享链接订阅（JSON 数组，见 QuarkShares） */
    var quarkSubs: String
        get() = sp.getString("quark_subs", "") ?: ""
        set(v) = sp.edit().putString("quark_subs", v).stamp("quark_subs").apply()

    /** 上次全盘扫描时间（本机） */
    var quarkScanAt: Long
        get() = sp.getLong("quark_scan_at", 0L)
        set(v) = sp.edit().putLong("quark_scan_at", v).apply()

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
        sp.edit().putString("sources", arr.toString()).stamp("sources").apply()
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
        val h = playUrl.hashCode()
        // posu / post：同步用 —— 键里只有地址的哈希，另存原地址和修改时间，两端才能按地址对上、按时间取新
        sp.edit().putLong("pos:$h", positionMs).putString("posu:$h", playUrl).putLong("post:$h", now()).apply()
    }

    fun clearProgress(playUrl: String) {
        val h = playUrl.hashCode()
        sp.edit().remove("pos:$h").putString("posu:$h", playUrl).putLong("post:$h", now()).apply()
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
        sp.edit().putString("live_urls", text).stamp("live_urls").apply()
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
        sp.edit().putString("live_favorites", arr.toString()).stamp("live_favorites").apply()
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
        set(v) = sp.edit().putString("active_live", v).stamp("active_live").apply()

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
        val all = history()
        val gone = all.filter { it.playUrl == playUrl || it.identity == playUrl }
        writeHistory(all.filterNot { it.playUrl == playUrl || it.identity == playUrl })
        addTombstones("hist_del", gone.map { it.identity })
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
        val h = playUrl.hashCode()
        sp.edit().putBoolean("done:$h", true)
            .remove("pos:$h").putString("posu:$h", playUrl).putLong("post:$h", now()).apply()
    }

    fun isWatched(playUrl: String): Boolean = sp.getBoolean("done:" + playUrl.hashCode(), false)

    /** 取消「看过」：媒体库里手动标记未看 */
    fun unmarkWatched(playUrl: String) {
        if (playUrl.isEmpty()) return
        val h = playUrl.hashCode()
        sp.edit().remove("done:$h").remove("pos:$h").putString("posu:$h", playUrl).putLong("post:$h", now()).apply()
    }

    /** 片长：播放器拿到时记一下，媒体库画进度条用 */
    fun durationOf(playUrl: String): Long = sp.getLong("dur:" + playUrl.hashCode(), 0L)

    fun saveDuration(playUrl: String, ms: Long) {
        if (ms <= 0) return
        val k = "dur:" + playUrl.hashCode()
        if (sp.getLong(k, 0L) != ms) sp.edit().putLong(k, ms).apply()
    }

    /** 选集里「看过」的口径：看完了，或者看到一半 */
    fun isStarted(playUrl: String): Boolean = isWatched(playUrl) || progressOf(playUrl) > 0

    /* ------------------------------------------------------------- 跳过片头片尾 */

    /** 总开关：关掉后任何剧都不跳 */
    var skipIntroOutro: Boolean
        get() = sp.getBoolean("skip_enabled", true)
        set(v) = sp.edit().putBoolean("skip_enabled", v).stamp("skip_enabled").apply()

    /** 全局默认片头 / 片尾时长（秒），没有单独设置的剧用它；0 = 不跳 */
    var defaultIntroSec: Int
        get() = sp.getInt("skip_intro_default", 0)
        set(v) = sp.edit().putInt("skip_intro_default", v).stamp("skip_intro_default").apply()

    var defaultOutroSec: Int
        get() = sp.getInt("skip_outro_default", 0)
        set(v) = sp.edit().putInt("skip_outro_default", v).stamp("skip_outro_default").apply()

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
        val h = title.trim().hashCode()
        sp.edit().putString("skip:$h", "${introMs.coerceAtLeast(0)},${outroMs.coerceAtLeast(0)}")
            .putString("skipn:$h", title.trim()).putLong("skipt:$h", now()).apply()
    }

    fun clearSeriesSkip(title: String) {
        val h = title.trim().hashCode()
        sp.edit().remove("skip:$h").remove("skipoff:$h").putString("skipn:$h", title.trim()).putLong("skipt:$h", now()).apply()
    }

    /**
     * 这部剧是否自动跳过片头片尾。跳过只针对具体的剧：设置过片头 / 片尾的剧默认开，
     * 在播放菜单里可以单独关掉（时长保留，再打开就恢复）；没设置过的剧什么都不跳。
     */
    fun seriesSkipEnabled(title: String): Boolean =
        !sp.getBoolean("skipoff:" + title.trim().hashCode(), false)

    fun setSeriesSkipEnabled(title: String, enabled: Boolean) {
        val h = title.trim().hashCode()
        sp.edit().putBoolean("skipoff:$h", !enabled).putString("skipn:$h", title.trim()).putLong("skipt:$h", now()).apply()
    }

    /** 设置过片头片尾的剧：(片名, 片头毫秒, 片尾毫秒, 是否开着)，最近设置的在前 */
    fun skippedSeries(): List<SkipEntry> {
        val all = sp.all
        return all.keys.filter { it.startsWith("skip:") }.mapNotNull { key ->
            val h = key.removePrefix("skip:")
            val name = all["skipn:$h"] as? String ?: return@mapNotNull null
            val parts = (all[key] as? String)?.split(',') ?: return@mapNotNull null
            if (parts.size != 2) return@mapNotNull null
            SkipEntry(
                title = name,
                introMs = parts[0].toLongOrNull() ?: 0L,
                outroMs = parts[1].toLongOrNull() ?: 0L,
                enabled = all["skipoff:$h"] != true,
                updatedAt = all["skipt:$h"] as? Long ?: 0L,
            )
        }.sortedByDescending { it.updatedAt }
    }

    data class SkipEntry(val title: String, val introMs: Long, val outroMs: Long, val enabled: Boolean, val updatedAt: Long)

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

    /* ---- MCP 服务（让 AI 助手查询 / 控制 ZYTV）：默认关闭，只在本机局域网可用 ---- */

    var mcpEnabled: Boolean
        get() = sp.getBoolean("mcp_enabled", false)
        set(v) = sp.edit().putBoolean("mcp_enabled", v).apply()

    /** 允许 AI 改设置、增删片源、换服务器（不开时只能查询和控制播放） */
    var mcpAllowConfig: Boolean
        get() = sp.getBoolean("mcp_allow_config", false)
        set(v) = sp.edit().putBoolean("mcp_allow_config", v).apply()

    /** MCP 的访问口令（和手机遥控的口令分开，可以单独重置） */
    val mcpToken: String
        get() {
            val cur = sp.getString("mcp_token", "") ?: ""
            if (cur.isNotEmpty()) return cur
            return resetMcpToken()
        }

    fun resetMcpToken(): String {
        val fresh = java.util.UUID.randomUUID().toString().replace("-", "").take(24)
        sp.edit().putString("mcp_token", fresh).apply()
        return fresh
    }

    fun clearHistory() {
        addTombstones("hist_del", history().map { it.identity })
        sp.edit().remove("history").apply()
    }

    /* ------------------------------------------------------------- 播放设置 */

    /** 快进/快退步长（秒） */
    var seekStepSeconds: Int
        get() = sp.getInt("seek_step", 10)
        set(v) = sp.edit().putInt("seek_step", v).stamp("seek_step").apply()

    /** 一集放完是否自动播下一集 */
    var autoNext: Boolean
        get() = sp.getBoolean("auto_next", true)
        set(v) = sp.edit().putBoolean("auto_next", v).stamp("auto_next").apply()

    /** 是否记住播放进度并在下次续播 */
    var resumeEnabled: Boolean
        get() = sp.getBoolean("resume_enabled", true)
        set(v) = sp.edit().putBoolean("resume_enabled", v).stamp("resume_enabled").apply()

    /** 进度超过这个秒数才续播（避免片头就被"续"到几秒处） */
    var resumeThresholdSeconds: Int
        get() = sp.getInt("resume_threshold", 5)
        set(v) = sp.edit().putInt("resume_threshold", v).stamp("resume_threshold").apply()

    /**
     * 设备模式：auto 自动识别 / phone 手机界面 / tv 电视界面。
     * 少数电视盒子不报 Leanback 特性会被认成手机，平板想用电视界面，都靠这个手动指定
     */
    var deviceMode: String
        get() = sp.getString("device_mode", "auto") ?: "auto"
        set(v) = sp.edit().putString("device_mode", v).apply()

    /** 播放倍速（1.0 = 原速） */
    var playbackSpeed: Float
        get() = sp.getFloat("playback_speed", 1f)
        set(v) = sp.edit().putFloat("playback_speed", v).stamp("playback_speed").apply()

    /** 解码方式：0 自动 / 1 强制软解 / 2 强制硬解（下次打开播放器生效） */
    var decodeMode: Int
        get() = sp.getInt("decode_mode", 0)
        set(v) = sp.edit().putInt("decode_mode", v).apply()

    /** 播放磁盘缓存上限（MB），默认 2048 */
    var cacheLimitMb: Int
        get() = sp.getInt("cache_limit_mb", 2048)
        set(v) = sp.edit().putInt("cache_limit_mb", v).apply()

    /** 首页右上角更新提示开关（关闭后只在设置页页脚显示红点） */
    /** 音画同步：所有片子的默认值（毫秒，正 = 声音推后，负 = 声音提前），见 AvSync.kt */
    var audioDelayGlobal: Int
        get() = sp.getInt("avsync_global", 0)
        set(v) = sp.edit().putInt("avsync_global", v).apply()

    /** 某部剧单独记住的音画同步；null = 跟随默认值 */
    fun audioDelayFor(seriesKey: String): Int? =
        if (seriesKey.isNotEmpty() && sp.contains("avsync:$seriesKey")) sp.getInt("avsync:$seriesKey", 0) else null

    fun setAudioDelayFor(seriesKey: String, ms: Int?) {
        if (seriesKey.isEmpty()) return
        if (ms == null) sp.edit().remove("avsync:$seriesKey").apply() else sp.edit().putInt("avsync:$seriesKey", ms).apply()
    }

    var updateBannerEnabled: Boolean
        get() = sp.getBoolean("update_banner", true)
        set(v) = sp.edit().putBoolean("update_banner", v).apply()

    /** 启动时自动检查新版本（关掉后只能在设置页手动检查） */
    var autoCheckUpdate: Boolean
        get() = sp.getBoolean("auto_check_update", true)
        set(v) = sp.edit().putBoolean("auto_check_update", v).apply()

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
    /** 最新版本 APK 的下载地址与大小（Release 附件） */
    var latestApkUrl: String
        get() = sp.getString("latest_apk_url", "") ?: ""
        set(v) = sp.edit().putString("latest_apk_url", v).apply()

    var latestApkSize: Long
        get() = sp.getLong("latest_apk_size", 0L)
        set(v) = sp.edit().putLong("latest_apk_size", v).apply()

    /** 用户选了「跳过这个版本」的 tag：启动时不再弹窗（首页胶囊仍在） */
    var skippedUpdateTag: String
        get() = sp.getString("skipped_update_tag", "") ?: ""
        set(v) = sp.edit().putString("skipped_update_tag", v).apply()

    /* ------------------------------------------------------------ 媒体库（同步） */

    /** 网络共享列表（JSON 数组，password 字段已用 [Secrets] 加密） */
    var libShares: String
        get() = sp.getString("lib_shares", "") ?: ""
        set(v) {
            if (v != libShares) sp.edit().putString("lib_shares", v).stamp("lib_shares").apply()
        }

    /** 加入媒体库 / 夸克页的文件夹（JSON 数组） */
    var libFolders: String
        get() = sp.getString("lib_folders", "") ?: ""
        set(v) {
            if (v != libFolders) sp.edit().putString("lib_folders", v).stamp("lib_folders").apply()
        }

    /** 刮削设置（TMDB Key、反代地址、在线字幕 Key …，JSON 对象） */
    var libConf: String
        get() = sp.getString("lib_conf", "") ?: ""
        set(v) {
            if (v != libConf) sp.edit().putString("lib_conf", v).stamp("lib_conf").apply()
        }

    /** 每部片的收藏 / 锁定 / 手动匹配（JSON 对象，键是片的 id） */
    var libMarks: String
        get() = sp.getString("lib_marks", "") ?: ""
        set(v) {
            if (v != libMarks) sp.edit().putString("lib_marks", v).stamp("lib_marks").apply()
        }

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
        sp.edit().putString("home_bar_order", list.joinToString(",")).stamp("home_bar_order").apply()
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
        set(v) = sp.edit().putBoolean("search_only_available", v).stamp("search_only_available").apply()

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
        sp.edit().putString("home_bar_hidden", ids.joinToString(",")).stamp("home_bar_hidden").apply()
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
            addTombstones("fav_del", listOf(show.identity))
            return false
        }
        list.add(0, show.copy(addedAt = now()))
        while (list.size > 200) list.removeAt(list.size - 1)
        saveFavShows(list)
        return true
    }

    fun removeFavShow(identity: String) {
        saveFavShows(favShows().filterNot { it.identity == identity })
        addTombstones("fav_del", listOf(identity))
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
            addTombstones("follow_del", listOf(show.identity))
            return false
        }
        list.add(0, show.copy(addedAt = now(), modifiedAt = now()))
        while (list.size > 100) list.removeAt(list.size - 1)
        saveFollows(list)
        return true
    }

    fun removeFollow(identity: String) {
        saveFollows(follows().filterNot { it.identity == identity })
        addTombstones("follow_del", listOf(identity))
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
                    f.copy(episodeCount = latest, updatedAt = now, modifiedAt = now)
                }
                latest != f.episodeCount -> f.copy(episodeCount = latest, seenCount = minOf(f.seenCount, latest), modifiedAt = now)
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
        list[idx] = f.copy(episodeCount = count, seenCount = count, cover = cover.ifEmpty { f.cover }, modifiedAt = now())
        saveFollows(list)
    }

    /** 上次后台刷新追剧的时间，用来节流 */
    var followsRefreshedAt: Long
        get() = sp.getLong("follows_refreshed_at", 0L)
        set(v) = sp.edit().putLong("follows_refreshed_at", v).apply()

    /* ------------------------------------------------------------- 弹幕（红果短剧） */

    var danmakuEnabled: Boolean
        get() = sp.getBoolean("danmaku_enabled", true)
        set(v) = sp.edit().putBoolean("danmaku_enabled", v).stamp("danmaku_enabled").apply()

    /** 占屏档位，取值见 DanmakuPrefs.COVERAGE_LABELS */
    var danmakuCoverage: Int
        get() = sp.getInt("danmaku_coverage", com.hongguo.android.danmaku.DanmakuPrefs.COVERAGE_DEFAULT)
        set(v) = sp.edit().putInt("danmaku_coverage", v).stamp("danmaku_coverage").apply()

    var danmakuFont: Int
        get() = sp.getInt("danmaku_font", com.hongguo.android.danmaku.DanmakuPrefs.FONT_DEFAULT)
        set(v) = sp.edit().putInt("danmaku_font", v).stamp("danmaku_font").apply()

    /** 透明度百分比：25 / 50 / 75 / 100 */
    var danmakuOpacity: Int
        get() = sp.getInt("danmaku_opacity", com.hongguo.android.danmaku.DanmakuPrefs.OPACITY_DEFAULT)
        set(v) = sp.edit().putInt("danmaku_opacity", v).stamp("danmaku_opacity").apply()

    var danmakuSpeed: Int
        get() = sp.getInt("danmaku_speed", com.hongguo.android.danmaku.DanmakuPrefs.SPEED_DEFAULT)
        set(v) = sp.edit().putInt("danmaku_speed", v).stamp("danmaku_speed").apply()

    /** 弹幕位置：0 从顶部开始 / 1 从底部开始 */
    var danmakuPosition: Int
        get() = sp.getInt("danmaku_position", com.hongguo.android.danmaku.DanmakuPrefs.POSITION_DEFAULT)
        set(v) = sp.edit().putInt("danmaku_position", v).stamp("danmaku_position").apply()

    /** 同屏最多几条：档位见 DanmakuPrefs.MAX_LABELS */
    var danmakuMax: Int
        get() = sp.getInt("danmaku_max", com.hongguo.android.danmaku.DanmakuPrefs.MAX_DEFAULT)
        set(v) = sp.edit().putInt("danmaku_max", v).stamp("danmaku_max").apply()

    /** 弹幕密度：0 稀疏（行距、间距更大，同屏条数少，老电视更流畅）/ 1 标准 */
    var danmakuDensity: Int
        get() = sp.getInt("danmaku_density", com.hongguo.android.danmaku.DanmakuPrefs.DENSITY_DEFAULT)
        set(v) = sp.edit().putInt("danmaku_density", v).stamp("danmaku_density").apply()

    /* ------------------------------------------------------------- 手机 ⇄ 电视 同步 */

    private fun now() = System.currentTimeMillis()

    /** 同步设置项改动时顺手记一下修改时间（mt:键名），两端合并时按它取新 */
    private fun SharedPreferences.Editor.stamp(key: String): SharedPreferences.Editor =
        putLong("mt:$key", now())

    /** 删除记录（墓碑）：一端删了，另一端同步时也要删，而不是又被同步回来 */
    private fun tombstones(name: String): MutableMap<String, Long> {
        val out = HashMap<String, Long>()
        val text = sp.getString(name, "") ?: ""
        if (text.isBlank()) return out
        runCatching {
            val o = JSONObject(text)
            o.keys().forEach { k -> out[k] = o.optLong(k, 0L) }
        }
        return out
    }

    private fun saveTombstones(name: String, map: Map<String, Long>) {
        // 60 天前的删除记录不再需要
        val cutoff = now() - 60L * 24 * 3600 * 1000
        val o = JSONObject()
        map.filterValues { it > cutoff }.forEach { (k, v) -> o.put(k, v) }
        sp.edit().putString(name, o.toString()).apply()
    }

    private fun addTombstones(name: String, ids: List<String>) {
        if (ids.isEmpty()) return
        val map = tombstones(name)
        val t = now()
        ids.forEach { map[it] = t }
        saveTombstones(name, map)
    }

    /* ---- 配对信息（只在手机上有；不参与同步） ---- */

    var pairHost: String
        get() = sp.getString("pair_host", "") ?: ""
        set(v) = sp.edit().putString("pair_host", v).apply()

    var pairPort: Int
        get() = sp.getInt("pair_port", 0)
        set(v) = sp.edit().putInt("pair_port", v).apply()

    var pairToken: String
        get() = sp.getString("pair_token", "") ?: ""
        set(v) = sp.edit().putString("pair_token", v).apply()

    var pairName: String
        get() = sp.getString("pair_name", "") ?: ""
        set(v) = sp.edit().putString("pair_name", v).apply()

    var lastSyncAt: Long
        get() = sp.getLong("last_sync_at", 0L)
        set(v) = sp.edit().putLong("last_sync_at", v).apply()

    val isPaired: Boolean get() = pairHost.isNotEmpty() && pairPort > 0 && pairToken.isNotEmpty()

    fun clearPairing() {
        sp.edit().remove("pair_host").remove("pair_port").remove("pair_token").remove("pair_name").apply()
    }

    /**
     * 导出要同步的全部数据：设置项（带修改时间）、播放进度 / 看完标记、观看历史（含整季集数）、
     * 收藏、追剧、片头片尾，以及各自的删除记录。
     */
    fun exportSync(): JSONObject {
        val all = sp.all
        val settings = JSONObject()
        for ((key, type) in SYNC_SETTINGS) {
            if (!sp.contains(key)) continue
            val v: Any = when (type) {
                'B' -> sp.getBoolean(key, false)
                'I' -> sp.getInt(key, 0)
                'F' -> sp.getFloat(key, 0f).toDouble()
                else -> (sp.getString(key, "") ?: "").let { if (key == "lib_shares") Secrets.mapSharePasswords(it) { p -> Secrets.decrypt(p) } else it }
            }
            settings.put(key, JSONObject().put("v", v).put("t", sp.getLong("mt:$key", 0L)))
        }

        val progress = JSONArray()
        all.keys.filter { it.startsWith("posu:") }.forEach { k ->
            val h = k.removePrefix("posu:")
            val url = all[k] as? String ?: return@forEach
            progress.put(
                JSONObject().put("u", url)
                    .put("p", (all["pos:$h"] as? Long) ?: 0L)
                    .put("d", (all["done:$h"] as? Boolean) ?: false)
                    .put("t", (all["post:$h"] as? Long) ?: 0L),
            )
        }

        val history = JSONArray()
        history().forEach { h ->
            val o = h.toJson()
            if (h.seriesKey.isNotEmpty()) {
                val eps = seriesEpisodes(h.seriesKey)
                if (eps.isNotEmpty()) o.put("eps", JSONArray(eps))
            }
            history.put(o)
        }

        val skips = JSONArray()
        all.keys.filter { it.startsWith("skipn:") }.forEach { k ->
            val h = k.removePrefix("skipn:")
            skips.put(
                JSONObject().put("n", all[k] as? String ?: return@forEach)
                    .put("v", (all["skip:$h"] as? String) ?: "")
                    .put("t", (all["skipt:$h"] as? Long) ?: 0L),
            )
        }

        return JSONObject()
            .put("v", 1)
            .put("settings", settings)
            .put("progress", progress)
            .put("history", history)
            .put("hist_del", JSONObject(tombstones("hist_del") as Map<*, *>))
            .put("fav", JSONArray().apply { favShows().forEach { put(it.toJson()) } })
            .put("fav_del", JSONObject(tombstones("fav_del") as Map<*, *>))
            .put("follow", JSONArray().apply { follows().forEach { put(it.toJson()) } })
            .put("follow_del", JSONObject(tombstones("follow_del") as Map<*, *>))
            .put("skip", skips)
    }

    /**
     * 把另一端导出的数据合进本地：每一项各自按修改时间取较新的那份，删除记录也按时间生效。
     * 返回本地有没有变化（有变化时界面要刷新）。
     */
    fun mergeSync(remote: JSONObject): Boolean {
        var changed = false
        val e = sp.edit()

        /* 设置项 */
        remote.optJSONObject("settings")?.let { rs ->
            for ((key, type) in SYNC_SETTINGS) {
                val r = rs.optJSONObject(key) ?: continue
                val rt = r.optLong("t", 0L)
                val lt = sp.getLong("mt:$key", 0L)
                if (sp.contains(key) && rt <= lt) continue
                if (!sp.contains(key) || rt > lt) {
                    when (type) {
                        'B' -> e.putBoolean(key, r.optBoolean("v"))
                        'I' -> e.putInt(key, r.optInt("v"))
                        'F' -> e.putFloat(key, r.optDouble("v", 1.0).toFloat())
                        else -> e.putString(
                            key,
                            r.optString("v", "").let { if (key == "lib_shares") Secrets.mapSharePasswords(it) { p -> Secrets.encrypt(p) } else it },
                        )
                    }
                    e.putLong("mt:$key", rt)
                    changed = true
                }
            }
        }

        /* 进度 / 看完 */
        remote.optJSONArray("progress")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("u", "")
                if (url.isEmpty()) continue
                val h = url.hashCode()
                val rt = o.optLong("t", 0L)
                if (rt <= sp.getLong("post:$h", -1L)) continue
                val pos = o.optLong("p", 0L)
                if (pos > 0) e.putLong("pos:$h", pos) else e.remove("pos:$h")
                if (o.optBoolean("d", false)) e.putBoolean("done:$h", true) else e.remove("done:$h")
                e.putString("posu:$h", url).putLong("post:$h", rt)
                changed = true
            }
        }

        /* 片头片尾 */
        remote.optJSONArray("skip")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("n", "")
                if (name.isEmpty()) continue
                val h = name.hashCode()
                val rt = o.optLong("t", 0L)
                if (rt <= sp.getLong("skipt:$h", -1L)) continue
                val v = o.optString("v", "")
                if (v.isEmpty()) e.remove("skip:$h") else e.putString("skip:$h", v)
                e.putString("skipn:$h", name).putLong("skipt:$h", rt)
                changed = true
            }
        }
        e.apply()

        /* 观看历史 */
        val histDel = mergeTombstones("hist_del", remote.optJSONObject("hist_del"))
        run {
            val local = history()
            val byId = LinkedHashMap<String, HistoryEntry>()
            local.forEach { byId[it.identity] = it }
            val remoteEps = HashMap<String, List<String>>()
            remote.optJSONArray("history")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val h = HistoryEntry.fromJson(o) ?: continue
                    o.optJSONArray("eps")?.let { eps ->
                        remoteEps[h.seriesKey] = (0 until eps.length()).map { eps.optString(it, "") }.filter { it.isNotEmpty() }
                    }
                    val cur = byId[h.identity]
                    if (cur == null || h.updatedAt > cur.updatedAt) byId[h.identity] = h
                }
            }
            val merged = byId.values
                .filter { it.updatedAt > (histDel[it.identity] ?: 0L) }
                .sortedByDescending { it.updatedAt }
                .take(40)
            if (merged != local) {
                writeHistory(merged)
                changed = true
            }
            merged.forEach { h ->
                val eps = remoteEps[h.seriesKey] ?: return@forEach
                if (h.seriesKey.isNotEmpty() && eps.isNotEmpty() && seriesEpisodes(h.seriesKey) != eps) {
                    saveSeriesEpisodes(h.seriesKey, eps)
                }
            }
        }

        /* 收藏 */
        val favDel = mergeTombstones("fav_del", remote.optJSONObject("fav_del"))
        run {
            val local = favShows()
            val byId = LinkedHashMap<String, FavShow>()
            local.forEach { byId[it.identity] = it }
            remote.optJSONArray("fav")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val f = arr.optJSONObject(i)?.let { FavShow.fromJson(it) } ?: continue
                    val cur = byId[f.identity]
                    if (cur == null || f.addedAt > cur.addedAt) byId[f.identity] = f
                }
            }
            val merged = byId.values.filter { it.addedAt > (favDel[it.identity] ?: 0L) }
                .sortedByDescending { it.addedAt }.take(200)
            if (merged != local) {
                saveFavShows(merged)
                changed = true
            }
        }

        /* 追剧 */
        val followDel = mergeTombstones("follow_del", remote.optJSONObject("follow_del"))
        run {
            val local = follows()
            val byId = LinkedHashMap<String, FollowShow>()
            local.forEach { byId[it.identity] = it }
            remote.optJSONArray("follow")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val f = arr.optJSONObject(i)?.let { FollowShow.fromJson(it) } ?: continue
                    val cur = byId[f.identity]
                    if (cur == null || f.modifiedAt > cur.modifiedAt) byId[f.identity] = f
                }
            }
            val merged = byId.values.filter { it.modifiedAt > (followDel[it.identity] ?: 0L) }
                .sortedByDescending { it.addedAt }.take(100)
            if (merged != local) {
                saveFollows(merged)
                changed = true
            }
        }
        return changed
    }

    /** 合并两端的删除记录（同一条取较晚的时间），返回合并后的结果 */
    private fun mergeTombstones(name: String, remote: JSONObject?): Map<String, Long> {
        val map = tombstones(name)
        if (remote != null) {
            var dirty = false
            remote.keys().forEach { k ->
                val t = remote.optLong(k, 0L)
                if (t > (map[k] ?: 0L)) {
                    map[k] = t
                    dirty = true
                }
            }
            if (dirty) saveTombstones(name, map)
        }
        return map
    }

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
    // 「片源管理」不在首页顶栏：在 设置 → 内容 → 片源管理，以及「片源」浏览页里的「管理片源」按钮
    val DEFAULT = listOf("movie", "tv", "anime", "show", "library", "hongguo", "quark", "bili", "search", "browse", "live", "history", "setup")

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
        "library" -> "媒体库"
        "hongguo" -> "红果短剧"
        "quark" -> "夸克网盘"
        "bili" -> "哔哩哔哩"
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
    /** 这条记录最后一次被改动的时间（加入、集数变化、看过）：两端同步时取较新的那条 */
    val modifiedAt: Long = maxOf(addedAt, updatedAt),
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
        .put("modifiedAt", modifiedAt)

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
                modifiedAt = o.optLong("modifiedAt", maxOf(o.optLong("addedAt", 0L), o.optLong("updatedAt", 0L))),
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

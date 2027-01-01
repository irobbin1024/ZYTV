package com.zytv.client

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 本地媒体库（Infuse 式）：把网络共享里的文件夹加进来 → 扫描视频 → 归成「电影 / 剧集（季 / 集）」→ 配上海报和简介。
 *
 * 元数据来源，按优先级：
 *   1. 文件夹里 Emby / Jellyfin / Kodi 留下的 nfo 和图片（poster.jpg、fanart.jpg、tvshow.nfo …）—— 有就直接用，不联网
 *   2. TMDB（需要 API Key；可以填反代地址）
 *   3. 豆瓣（走 LibreTV 服务器的代理；只有海报、评分、类型、演员名）
 *
 * 数据全在本机：files/library.json。图片缓存在 cache/libimg。
 */

data class LibFolder(
    val id: String,
    val shareId: String,
    val path: String,
    /** movie / tv / auto */
    val kind: String,
    val name: String,
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("shareId", shareId).put("path", path).put("kind", kind).put("name", name)

    companion object {
        fun fromJson(o: JSONObject) = LibFolder(
            o.optString("id"), o.optString("shareId"), o.optString("path"), o.optString("kind", "auto"), o.optString("name"),
        )
    }
}

data class LibSub(val uri: String, val label: String, val lang: String, val mime: String) {
    fun toJson(): JSONObject = JSONObject().put("uri", uri).put("label", label).put("lang", lang).put("mime", mime)

    companion object {
        fun fromJson(o: JSONObject) = LibSub(o.optString("uri"), o.optString("label"), o.optString("lang"), o.optString("mime"))
    }
}

/** 原盘正片的一段 m2ts */
data class LibClip(val uri: String, val durationMs: Long) {
    fun toJson(): JSONObject = JSONObject().put("uri", uri).put("dur", durationMs)

    companion object {
        fun fromJson(o: JSONObject) = LibClip(o.optString("uri"), o.optLong("dur"))
    }
}

/** 原盘里一条音轨 / 字幕：PID → 语言、编码（播放器显示轨道名用） */
data class LibTrack(val pid: Int, val kind: String, val lang: String, val codec: String) {
    fun toJson(): JSONObject = JSONObject().put("pid", pid).put("kind", kind).put("lang", lang).put("codec", codec)

    companion object {
        fun fromJson(o: JSONObject) = LibTrack(o.optInt("pid"), o.optString("kind"), o.optString("lang"), o.optString("codec"))
    }
}

/** 一个视频文件（原盘时是整张盘的正片：uri 是 .mpls，[clips] 是要接起来播的几段 m2ts） */
data class LibFile(
    val uri: String,
    val name: String,
    val size: Long,
    val mtime: Long,
    val subs: List<LibSub> = emptyList(),
    val clips: List<LibClip> = emptyList(),
    val tracks: List<LibTrack> = emptyList(),
    val tags: List<String> = emptyList(),
    /** 原盘章节起点（毫秒） */
    val chapters: List<Long> = emptyList(),
) {
    val isDisc: Boolean get() = clips.isNotEmpty()

    /** 画质标签：文件名里的 4K / HDR / 杜比视界 / 5.1 …，原盘再加上播放列表里读到的 */
    val badges: List<String> get() = (tags + MediaLibrary.badgesOf(name)).distinct()

    fun toJson(): JSONObject = JSONObject().put("uri", uri).put("name", name).put("size", size).put("mtime", mtime)
        .put("subs", JSONArray().also { a -> subs.forEach { a.put(it.toJson()) } })
        .put("clips", JSONArray().also { a -> clips.forEach { a.put(it.toJson()) } })
        .put("tracks", JSONArray().also { a -> tracks.forEach { a.put(it.toJson()) } })
        .put("tags", JSONArray(tags))
        .put("chapters", JSONArray(chapters))

    companion object {
        fun fromJson(o: JSONObject) = LibFile(
            o.optString("uri"), o.optString("name"), o.optLong("size"), o.optLong("mtime"),
            o.optJSONArray("subs").objects().map(LibSub::fromJson),
            o.optJSONArray("clips").objects().map(LibClip::fromJson),
            o.optJSONArray("tracks").objects().map(LibTrack::fromJson),
            o.optJSONArray("tags").strings(),
            o.optJSONArray("chapters")?.let { a -> (0 until a.length()).map { a.optLong(it) } }.orEmpty(),
        )
    }
}

data class LibCast(val name: String, val role: String, val photo: String) {
    fun toJson(): JSONObject = JSONObject().put("name", name).put("role", role).put("photo", photo)

    companion object {
        fun fromJson(o: JSONObject) = LibCast(o.optString("name"), o.optString("role"), o.optString("photo"))
    }
}

data class LibEpisode(
    val season: Int,
    val episode: Int,
    var title: String,
    var overview: String = "",
    var still: String = "",
    var airDate: String = "",
    var runtime: Int = 0,
    val file: LibFile,
) {
    val code: String get() = "S%02dE%02d".format(season, episode)

    fun toJson(): JSONObject = JSONObject().put("season", season).put("episode", episode).put("title", title)
        .put("overview", overview).put("still", still).put("airDate", airDate).put("runtime", runtime).put("file", file.toJson())

    companion object {
        fun fromJson(o: JSONObject) = LibEpisode(
            o.optInt("season"), o.optInt("episode"), o.optString("title"), o.optString("overview"),
            o.optString("still"), o.optString("airDate"), o.optInt("runtime"),
            LibFile.fromJson(o.optJSONObject("file") ?: JSONObject()),
        )
    }
}

/** 一部电影或一部剧 */
data class LibTitle(
    val id: String,
    /** movie / tv */
    val kind: String,
    var title: String,
    var originalTitle: String = "",
    var year: Int = 0,
    var overview: String = "",
    var poster: String = "",
    var backdrop: String = "",
    var logo: String = "",
    var rating: Double = 0.0,
    var genres: List<String> = emptyList(),
    var runtime: Int = 0,
    var cast: List<LibCast> = emptyList(),
    var director: String = "",
    var tmdbId: Int = 0,
    var doubanId: String = "",
    /** nfo / tmdb / douban / none */
    var source: String = "none",
    val folderId: String = "",
    var addedAt: Long = System.currentTimeMillis(),
    /** 电影：一个或多个版本（不同画质）；剧集为空 */
    var files: List<LibFile> = emptyList(),
    /** 剧集：所有集 */
    var episodes: List<LibEpisode> = emptyList(),
    /** 剧集：季海报（季号 → 图） */
    var seasonPosters: Map<Int, String> = emptyMap(),
    /** 剧集所在的文件夹（读 tvshow.nfo、季海报用） */
    var dirUri: String = "",
    var favorite: Boolean = false,
    /** 用户手动改过匹配：重新刮削时不覆盖 */
    var locked: Boolean = false,
) {
    val isTv: Boolean get() = kind == "tv"
    val seasons: List<Int> get() = episodes.map { it.season }.distinct().sorted()
    val sortTitle: String get() = title.trim().lowercase()

    /** 播放列表：电影取第一个版本；剧集按季、集排序 */
    fun orderedEpisodes(): List<LibEpisode> = episodes.sortedWith(compareBy({ if (it.season == 0) 999 else it.season }, { it.episode }))

    fun toJson(): JSONObject = JSONObject().put("id", id).put("kind", kind).put("title", title)
        .put("originalTitle", originalTitle).put("year", year).put("overview", overview).put("poster", poster)
        .put("backdrop", backdrop).put("logo", logo).put("rating", rating)
        .put("genres", JSONArray(genres)).put("runtime", runtime)
        .put("cast", JSONArray().also { a -> cast.forEach { a.put(it.toJson()) } })
        .put("director", director).put("tmdbId", tmdbId).put("doubanId", doubanId).put("source", source)
        .put("folderId", folderId).put("addedAt", addedAt)
        .put("files", JSONArray().also { a -> files.forEach { a.put(it.toJson()) } })
        .put("episodes", JSONArray().also { a -> episodes.forEach { a.put(it.toJson()) } })
        .put("seasonPosters", JSONObject().also { o -> seasonPosters.forEach { (k, v) -> o.put(k.toString(), v) } })
        .put("dirUri", dirUri).put("favorite", favorite).put("locked", locked)

    companion object {
        fun fromJson(o: JSONObject): LibTitle {
            val sp = o.optJSONObject("seasonPosters")
            val seasonPosters = HashMap<Int, String>()
            sp?.keys()?.forEach { k -> k.toIntOrNull()?.let { seasonPosters[it] = sp.optString(k) } }
            return LibTitle(
                id = o.optString("id"),
                kind = o.optString("kind", "movie"),
                title = o.optString("title"),
                originalTitle = o.optString("originalTitle"),
                year = o.optInt("year"),
                overview = o.optString("overview"),
                poster = o.optString("poster"),
                backdrop = o.optString("backdrop"),
                logo = o.optString("logo"),
                rating = o.optDouble("rating", 0.0).let { if (it.isNaN()) 0.0 else it },
                genres = o.optJSONArray("genres").strings(),
                runtime = o.optInt("runtime"),
                cast = o.optJSONArray("cast").objects().map(LibCast::fromJson),
                director = o.optString("director"),
                tmdbId = o.optInt("tmdbId"),
                doubanId = o.optString("doubanId"),
                source = o.optString("source", "none"),
                folderId = o.optString("folderId"),
                addedAt = o.optLong("addedAt", System.currentTimeMillis()),
                files = o.optJSONArray("files").objects().map(LibFile::fromJson),
                episodes = o.optJSONArray("episodes").objects().map(LibEpisode::fromJson),
                seasonPosters = seasonPosters,
                dirUri = o.optString("dirUri"),
                favorite = o.optBoolean("favorite", false),
                locked = o.optBoolean("locked", false),
            )
        }
    }
}

internal fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

internal fun JSONArray?.strings(): List<String> =
    if (this == null) emptyList() else (0 until length()).map { optString(it) }.filter { it.isNotEmpty() }

object MediaLibrary {
    const val SOURCE_NAME = "媒体库"

    private lateinit var app: Context
    private lateinit var sp: android.content.SharedPreferences
    @Volatile
    private var loaded = false
    private val lock = Any()

    val folders = ArrayList<LibFolder>()
    val titles = ArrayList<LibTitle>()

    /** 扫描进度（界面轮询）：空 = 没在扫 */
    @Volatile
    var scanStatus: String = ""
        private set

    @Volatile
    var scanning = false
        private set

    /** 数据变了（扫描完成 / 刮削到一部）：界面刷新 */
    var onChanged: (() -> Unit)? = null

    /** 只读写刮削设置（App 设置页用），不加载片库 */
    fun initSettings(ctx: Context) {
        if (!::sp.isInitialized) sp = ctx.applicationContext.getSharedPreferences("library", Context.MODE_PRIVATE)
        if (prefs == null) {
            val p = Prefs(ctx.applicationContext)
            prefs = p
            // 旧版本刮削设置存在单独的 library 文件里：搬进会同步的主设置
            if (p.libConf.isEmpty() && sp.contains("tmdb_key")) {
                p.libConf = JSONObject()
                    .put("tmdb_key", sp.getString("tmdb_key", "").orEmpty())
                    .put("tmdb_api", sp.getString("tmdb_api", "").orEmpty())
                    .put("tmdb_image", sp.getString("tmdb_image", "").orEmpty())
                    .put("fill_missing", sp.getBoolean("fill_missing", true))
                    .toString()
            }
        }
    }

    /** 主设置（会在手机 ⇄ 电视间同步）：刮削设置、文件夹、收藏 / 手动匹配都存在这里 */
    private var prefs: Prefs? = null

    private fun conf(): JSONObject = runCatching { JSONObject(prefs?.libConf.orEmpty().ifEmpty { "{}" }) }.getOrDefault(JSONObject())

    private fun setConf(key: String, value: Any) {
        val o = conf()
        o.put(key, value)
        prefs?.libConf = o.toString()
    }

    fun init(ctx: Context) {
        if (::app.isInitialized && loaded) return
        app = ctx.applicationContext
        initSettings(app)
        NetFs.init(app)
        synchronized(lock) {
            if (loaded) return
            load()
            loaded = true
        }
    }

    /* ---------------------------------------------------------------- 设置 */

    var tmdbKey: String
        get() = conf().optString("tmdb_key").ifEmpty { BuildConfig.TMDB_KEY }
        set(v) = setConf("tmdb_key", v.trim())

    /** TMDB 接口地址：国内直连常被墙，可以填自己的反代 */
    var tmdbApi: String
        get() = conf().optString("tmdb_api").ifEmpty { "https://api.themoviedb.org/3" }
        set(v) = setConf("tmdb_api", v.trim().trimEnd('/'))

    var tmdbImage: String
        get() = conf().optString("tmdb_image").ifEmpty { "https://image.tmdb.org/t/p" }
        set(v) = setConf("tmdb_image", v.trim().trimEnd('/'))

    /** 有 nfo 也联网补齐缺的图 / 简介 */
    var fillMissing: Boolean
        get() = conf().optBoolean("fill_missing", true)
        set(v) = setConf("fill_missing", v)

    /** OpenSubtitles API Key（在线搜字幕） */
    var osKey: String
        get() = conf().optString("os_key").ifEmpty { BuildConfig.OS_KEY }
        set(v) = setConf("os_key", v.trim())

    /** 在线字幕优先的语言（OpenSubtitles 的语言代码，逗号分隔） */
    var osLangs: String
        get() = conf().optString("os_langs").ifEmpty { "zh-cn,zh-tw,en" }
        set(v) = setConf("os_langs", v.trim())

    /* ---------------------------------------------------------------- 存取 */

    private fun file() = File(app.filesDir, "library.json")

    private fun load() {
        folders.clear()
        titles.clear()
        val f = file()
        if (f.exists()) runCatching {
            val o = JSONObject(f.readText())
            o.optJSONArray("folders").objects().forEach { folders += LibFolder.fromJson(it) }
            o.optJSONArray("titles").objects().forEach { titles += LibTitle.fromJson(it) }
        }
        // 文件夹以主设置（会同步）为准；老数据第一次搬过去
        val synced = syncedFolders()
        if (synced != null) {
            folders.clear()
            folders += synced
            val ids = synced.map { it.id }.toSet()
            titles.removeAll { it.folderId !in ids }
        } else if (folders.isNotEmpty()) {
            saveFolders()
        }
        lastShares = prefs?.libShares.orEmpty()
        applyMarks()
    }

    private fun syncedFolders(): List<LibFolder>? {
        val s = prefs?.libFolders.orEmpty()
        if (s.isEmpty()) return null
        return runCatching { JSONArray(s).objects().map(LibFolder::fromJson) }.getOrNull()
    }

    private fun saveFolders() {
        val arr = JSONArray()
        synchronized(lock) { folders.forEach { arr.put(it.toJson()) } }
        prefs?.libFolders = arr.toString()
    }

    /* ---------------------------------------------------------------- 收藏 / 手动匹配（同步） */

    private fun marks(): JSONObject = runCatching { JSONObject(prefs?.libMarks.orEmpty().ifEmpty { "{}" }) }.getOrDefault(JSONObject())

    /** 把同步过来的收藏、锁定（手动改名 / 手动匹配）套到片上 */
    private fun applyMarks() {
        val m = marks()
        if (m.length() == 0) return
        synchronized(lock) {
            for (t in titles) {
                val o = m.optJSONObject(t.id) ?: continue
                t.favorite = o.optBoolean("f", false)
                t.locked = o.optBoolean("l", false)
                if (t.locked) {
                    o.optString("t").takeIf { it.isNotEmpty() }?.let { t.title = it }
                    o.optInt("m", 0).takeIf { it > 0 }?.let { t.tmdbId = it }
                }
            }
        }
    }

    private fun recordMark(t: LibTitle) {
        val m = marks()
        if (t.favorite || t.locked) {
            m.put(t.id, JSONObject()
                .put("f", t.favorite)
                .put("l", t.locked)
                .put("t", if (t.locked) t.title else "")
                .put("m", if (t.locked) t.tmdbId else 0))
        } else {
            if (!m.has(t.id)) return
            m.remove(t.id)
        }
        prefs?.libMarks = m.toString()
    }

    private var lastShares = ""

    /**
     * 另一台设备同步过来的变化：文件夹增删、共享改动、收藏 / 手动匹配。
     * 返回新出现（或类型改了）的文件夹 id，调用方去扫描。
     */
    fun syncFromPrefs(): List<String> {
        if (!loaded) return emptyList()
        val shares = prefs?.libShares.orEmpty()
        if (shares != lastShares) {
            lastShares = shares
            NetFs.dropAll()
        }
        val synced = syncedFolders() ?: return emptyList()
        val fresh = ArrayList<String>()
        var changed = false
        synchronized(lock) {
            for (f in synced) {
                val old = folders.firstOrNull { it.id == f.id }
                if (old == null || old.kind != f.kind || old.path != f.path) fresh += f.id
            }
            val ids = synced.map { it.id }.toSet()
            if (folders.any { it.id !in ids } || fresh.isNotEmpty()) changed = true
            folders.clear()
            folders += synced
            if (titles.removeAll { it.folderId !in ids }) changed = true
        }
        applyMarks()
        if (changed) save()
        return fresh
    }

    fun save() {
        saveFolders()
        val o = JSONObject()
        synchronized(lock) {
            o.put("folders", JSONArray().also { a -> folders.forEach { a.put(it.toJson()) } })
            o.put("titles", JSONArray().also { a -> titles.forEach { a.put(it.toJson()) } })
        }
        val tmp = File(app.filesDir, "library.json.tmp")
        tmp.writeText(o.toString())
        tmp.renameTo(file())
    }

    fun title(id: String): LibTitle? = synchronized(lock) { titles.firstOrNull { it.id == id } }

    fun snapshot(): List<LibTitle> = synchronized(lock) { titles.toList() }

    /* 两个「库」共用一套数据和界面：scope = "quark" 是夸克网盘页，其余是媒体库（局域网共享） */

    fun shareOfFolder(folderId: String): String? = synchronized(lock) { folders.firstOrNull { it.id == folderId }?.shareId }

    fun inScope(t: LibTitle, scope: String): Boolean = (shareOfFolder(t.folderId) == NetFs.QUARK_ID) == (scope == "quark")

    fun scoped(scope: String): List<LibTitle> = snapshot().filter { inScope(it, scope) }

    fun foldersOf(scope: String): List<LibFolder> = synchronized(lock) {
        folders.filter { (it.shareId == NetFs.QUARK_ID) == (scope == "quark") }
    }

    fun genres(list: List<LibTitle>): List<String> = list.flatMap { it.genres }.groupingBy { it }.eachCount()
        .entries.sortedByDescending { it.value }.map { it.key }

    /** 夸克页：整个网盘作为一个文件夹（自动识别电影 / 剧集），第一次进来自动加上 */
    fun ensureQuarkFolder(): LibFolder {
        synchronized(lock) { folders.firstOrNull { it.shareId == NetFs.QUARK_ID }?.let { return it } }
        NetFs.ensureQuarkShare()
        val f = LibFolder(NetFs.newId(), NetFs.QUARK_ID, "", "auto", "夸克网盘")
        synchronized(lock) { folders += f }
        save()
        return f
    }

    /** 媒体库（局域网）上次扫描时间：进媒体库时超过 6 小时自动后台重扫 */
    var lastMediaScanAt: Long
        get() = if (::sp.isInitialized) sp.getLong("scan_at_media", 0L) else 0L
        set(v) {
            if (::sp.isInitialized) sp.edit().putLong("scan_at_media", v).apply()
        }

    var lastScanAt: Long
        get() = if (::sp.isInitialized) sp.getLong("scan_at_quark", 0L) else 0L
        set(v) {
            if (::sp.isInitialized) sp.edit().putLong("scan_at_quark", v).apply()
        }

    /** 播放器：这个文件的外挂字幕 */
    fun subtitlesFor(uri: String): List<LibSub> {
        if (!loaded) return emptyList()
        synchronized(lock) {
            for (t in titles) {
                t.files.firstOrNull { it.uri == uri }?.let { return it.subs }
                t.episodes.firstOrNull { it.file.uri == uri }?.let { return it.file.subs }
            }
        }
        return emptyList()
    }

    private fun fileByUri(uri: String): LibFile? = synchronized(lock) {
        for (t in titles) {
            t.files.firstOrNull { it.uri == uri }?.let { return it }
            t.episodes.firstOrNull { it.file.uri == uri }?.let { return it.file }
        }
        null
    }

    /** 播放器：原盘正片由哪几段 m2ts 组成 */
    fun discClips(uri: String): List<LibClip> = if (!loaded) emptyList() else fileByUri(uri)?.clips.orEmpty()

    /** 播放器：原盘章节 */
    fun discChapters(uri: String): List<Long> = if (!loaded) emptyList() else fileByUri(uri)?.chapters.orEmpty()

    /** 播放器：原盘的音轨 / 字幕语言（按 PID） */
    fun discTracks(uri: String): List<LibTrack> = if (!loaded) emptyList() else fileByUri(uri)?.tracks.orEmpty()

    fun titleForFile(uri: String): LibTitle? = synchronized(lock) {
        titles.firstOrNull { t -> t.files.any { it.uri == uri } || t.episodes.any { it.file.uri == uri } }
    }

    fun addFolder(shareId: String, path: String, kind: String): LibFolder {
        val name = path.trim('/').substringAfterLast('/').ifEmpty { NetFs.share(shareId)?.name ?: "共享根目录" }
        val f = LibFolder(NetFs.newId(), shareId, path.trim('/'), kind, name)
        synchronized(lock) {
            folders.removeAll { it.shareId == shareId && it.path == f.path }
            folders += f
        }
        save()
        return f
    }

    fun removeFolder(id: String) {
        synchronized(lock) {
            folders.removeAll { it.id == id }
            titles.removeAll { it.folderId == id }
        }
        save()
        onChanged?.invoke()
    }

    fun removeShareData(shareId: String) {
        val ids = synchronized(lock) { folders.filter { it.shareId == shareId }.map { it.id } }
        ids.forEach { removeFolder(it) }
    }

    /** 清空一个「库」的片单（媒体库 / 夸克），文件夹和共享保留 */
    fun clearScope(scope: String) {
        val ids = foldersOf(scope).map { it.id }.toSet()
        synchronized(lock) { titles.removeAll { it.folderId in ids } }
        save()
        onChanged?.invoke()
    }

    fun clearAll() {
        synchronized(lock) {
            titles.clear()
        }
        save()
        onChanged?.invoke()
    }

    fun update(t: LibTitle) {
        synchronized(lock) {
            val i = titles.indexOfFirst { it.id == t.id }
            if (i >= 0) titles[i] = t else titles += t
        }
        recordMark(t)
        save()
    }

    fun remove(t: LibTitle) {
        synchronized(lock) { titles.removeAll { it.id == t.id } }
        save()
    }

    /* ---------------------------------------------------------------- 扫描 */

    private val scanExec = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    /** 后台扫描（全部或指定文件夹），扫完自动刮削没有元数据的条目 */
    fun scan(folderIds: List<String>? = null, rescrape: Boolean = false, api: Api? = null) {
        if (scanning) return
        scanning = true
        scanStatus = "准备扫描…"
        scanExec.execute {
            val t0 = android.os.SystemClock.elapsedRealtime()
            try {
                val targets = synchronized(lock) { folders.filter { folderIds == null || it.id in folderIds } }
                RunLog.i("lib", "开始扫描 ${targets.size} 个文件夹" + (if (rescrape) "（重新刮削）" else "") + "：" + targets.joinToString("、") { it.name })
                targets.forEachIndexed { i, f ->
                    scanStatus = "扫描 ${f.name}（${i + 1}/${targets.size}）…"
                    notifyChanged()
                    val tf = android.os.SystemClock.elapsedRealtime()
                    runCatching { scanFolder(f) }.onSuccess {
                        RunLog.i("lib", "扫描完 ${f.name}：${synchronized(lock) { titles.count { it.folderId == f.id } }} 部 · ${android.os.SystemClock.elapsedRealtime() - tf}ms")
                    }.onFailure { e ->
                        RunLog.w("lib", "扫描 ${f.name}（${RunLog.url(f.path)}）失败", e)
                        scanStatus = "${f.name} 扫描失败：" + NetFs.describe(e)
                        notifyChanged()
                        Thread.sleep(1500)
                    }
                }
                save()
                notifyChanged()
                if (targets.any { it.shareId == NetFs.QUARK_ID }) lastScanAt = System.currentTimeMillis()
                if (targets.any { it.shareId != NetFs.QUARK_ID }) lastMediaScanAt = System.currentTimeMillis()
                scrapeAll(rescrape, api)
                RunLog.i("lib", "扫描 + 刮削结束：一共 ${android.os.SystemClock.elapsedRealtime() - t0}ms，媒体库现有 ${synchronized(lock) { titles.size }} 部")
            } catch (e: Throwable) {
                RunLog.e("lib", "扫描中断", e)
                throw e
            } finally {
                scanning = false
                scanStatus = ""
                save()
                notifyChanged()
            }
        }
    }

    private fun notifyChanged() {
        main.post { onChanged?.invoke() }
    }

    private class Scan(val folder: LibFolder) {
        /** 夸克：视频 / 字幕用 quark:// 地址播放（直链过期重取、转码兜底都在那条路上） */
        val quark = folder.shareId == NetFs.QUARK_ID
        /** 上次扫描的结果：文件没变的片直接沿用，不再读 nfo / 找图（增量扫描） */
        var prev: Map<String, LibTitle> = emptyMap()
        val videos = ArrayList<NetEntry>()
        val subs = ArrayList<NetEntry>()
        val nfos = HashMap<String, NetEntry>()
        val images = ArrayList<NetEntry>()
        /** 蓝光原盘：盘根目录（BDMV 的上一级）→ 正片 */
        val discs = ArrayList<Disc>()
        /** 大于 1 GB 的 .iso：扫完目录后按蓝光镜像试着解析 */
        val isos = ArrayList<NetEntry>()
        /** 每个目录里有哪些文件名（小写） → 条目，找 poster.jpg 之类用 */
        val dirFiles = HashMap<String, MutableMap<String, NetEntry>>()
    }

    private class Disc(
        val root: String,
        val mplsPath: String,
        val playlist: Bluray.Playlist?,
        val clips: List<Pair<NetEntry, Long>>,
        /** 来自 ISO 镜像：镜像文件本身（路径都是镜像内的） */
        val iso: NetEntry? = null,
    )

    /**
     * BDMV 文件夹：读 PLAYLIST 里的播放列表挑正片；读不出来就退回 STREAM 里最大的 m2ts。
     * 夸克上每读一个文件都要换一次直链，播放列表最多读 80 个（大的优先）
     */
    /** 蓝光 ISO：读镜像里的 UDF 目录，里面有 BDMV 就按原盘处理 */
    private fun scanIso(fs: RemoteFs, iso: NetEntry, sc: Scan) {
        val udf = UdfIso.open(fs, iso.path)
        val ifs = udf.asFs()
        val top = ifs.list("")
        val bdmv = top.firstOrNull { it.isDir && it.name.equals("BDMV", true) } ?: return
        scanDisc(ifs, bdmv, NetFs.parentOf(iso.path), sc, iso)
    }

    private fun scanDisc(fs: RemoteFs, bdmv: NetEntry, root: String, sc: Scan, iso: NetEntry? = null) {
        val streams = runCatching { fs.list(NetFs.join(bdmv.path, "STREAM")) }.getOrDefault(emptyList())
            .filter { !it.isDir && (it.name.endsWith(".m2ts", true) || it.name.endsWith(".mts", true)) }
            .associateBy { it.name.substringBeforeLast('.').uppercase() }
        if (streams.isEmpty()) return
        val lists = runCatching { fs.list(NetFs.join(bdmv.path, "PLAYLIST")) }.getOrDefault(emptyList())
            .filter { !it.isDir && it.name.endsWith(".mpls", true) && it.size in 1..(2L shl 20) }
            .sortedByDescending { it.size }
            .take(80)
        val parsed = lists.mapNotNull { e ->
            val pl = fs.readBytes(e.path, 2 shl 20)?.let { Bluray.parseMpls(it, e.name) } ?: return@mapNotNull null
            // 播放列表引用的片段都得在 STREAM 里（有的盘把 3D / 花絮的片段放在别处）
            if (pl.clips.any { !streams.containsKey(it.name.uppercase()) }) null else e to pl
        }
        val main = Bluray.pickMain(parsed.map { it.second })
        if (main != null && main.durationMs > 0) {
            val mpls = parsed.first { it.second === main }.first
            sc.discs += Disc(root, mpls.path, main, main.clips.map { streams.getValue(it.name.uppercase()) to it.durationMs }, iso)
        } else {
            val big = streams.values.maxByOrNull { it.size } ?: return
            sc.discs += Disc(root, big.path, null, listOf(big to 0L), iso)
        }
    }

    private fun scanFolder(f: LibFolder) {
        val sc = Scan(f)
        NetFs.withFs(f.shareId) { fs ->
            walk(fs, f.path, sc, 0)
            // 蓝光 ISO：镜像里有 BDMV 的按原盘收进来（DVD 镜像不支持）
            for (iso in sc.isos) runCatching { scanIso(fs, iso, sc) }
        }
        val existing = synchronized(lock) { titles.filter { it.folderId == f.id } }
        sc.prev = existing.associateBy { it.id }
        val built = group(sc)
        // 合并：同一个 id（同一部片）保留已经刮到的元数据和收藏状态，只更新文件
        val merged = built.map { n ->
            val old = existing.firstOrNull { it.id == n.id }
            if (old == null) n else old.copy(
                files = n.files,
                episodes = mergeEpisodes(old.episodes, n.episodes),
                dirUri = n.dirUri,
            ).also { m ->
                if (old.source == "none" || (n.source == "nfo" && !old.locked)) {
                    // 新扫描读到了 nfo：用 nfo 的
                    if (n.source == "nfo") applyFrom(m, n)
                }
                if (m.poster.isEmpty()) m.poster = n.poster
                if (m.backdrop.isEmpty()) m.backdrop = n.backdrop
                if (m.logo.isEmpty()) m.logo = n.logo
                if (m.seasonPosters.isEmpty()) m.seasonPosters = n.seasonPosters
            }
        }
        // 下载过的在线字幕（file://）重扫时保留
        val byId = existing.associateBy { it.id }
        val kept = merged.map { m -> byId[m.id]?.let { keepLocalSubs(m, it) } ?: m }
        synchronized(lock) {
            titles.removeAll { it.folderId == f.id }
            titles += kept
        }
        applyMarks()
    }

    private fun applyFrom(dst: LibTitle, src: LibTitle) {
        dst.title = src.title
        if (src.originalTitle.isNotEmpty()) dst.originalTitle = src.originalTitle
        if (src.year > 0) dst.year = src.year
        if (src.overview.isNotEmpty()) dst.overview = src.overview
        if (src.rating > 0) dst.rating = src.rating
        if (src.genres.isNotEmpty()) dst.genres = src.genres
        if (src.runtime > 0) dst.runtime = src.runtime
        if (src.cast.isNotEmpty()) dst.cast = src.cast
        if (src.director.isNotEmpty()) dst.director = src.director
        if (src.tmdbId > 0) dst.tmdbId = src.tmdbId
        if (src.poster.isNotEmpty()) dst.poster = src.poster
        if (src.backdrop.isNotEmpty()) dst.backdrop = src.backdrop
        dst.source = "nfo"
    }

    private fun mergeEpisodes(old: List<LibEpisode>, fresh: List<LibEpisode>): List<LibEpisode> = fresh.map { n ->
        val o = old.firstOrNull { it.season == n.season && it.episode == n.episode } ?: return@map n
        n.copy(
            title = if (n.title.isNotEmpty() && !isGenericEpisodeTitle(n.title)) n.title else o.title,
            overview = n.overview.ifEmpty { o.overview },
            still = n.still.ifEmpty { o.still },
            airDate = n.airDate.ifEmpty { o.airDate },
            runtime = if (n.runtime > 0) n.runtime else o.runtime,
        )
    }

    private fun isGenericEpisodeTitle(t: String) = t.startsWith("第 ") && t.endsWith(" 集")

    private val SKIP_DIRS = setOf(
        "@eadir", "#recycle", "\$recycle.bin", "recycle", ".trash", "lost+found", "system volume information",
        "extrafanart", "extrathumbs", "metadata", ".actors", "behind the scenes", "featurettes", "samples", "sample",
        "trailers", "interviews", "deleted scenes", "@recycle", ".@__thumb", "certificate", "any!",
    )

    private fun walk(fs: RemoteFs, dir: String, sc: Scan, depth: Int) {
        if (depth > 7) return
        val entries = try {
            fs.list(dir)
        } catch (e: Exception) {
            if (depth == 0) throw e else return
        }
        val map = HashMap<String, NetEntry>()
        for (e in entries) {
            if (e.isDir) {
                if (e.name.lowercase() in SKIP_DIRS || e.name.startsWith(".") || e.name.startsWith("@")) continue
                // 蓝光原盘：按播放列表找正片（整张盘算一部片，nfo / 海报在盘根目录）
                if (e.name.equals("BDMV", true)) {
                    runCatching { scanDisc(fs, e, dir.trim('/'), sc) }
                    continue
                }
                // DVD 原盘：取最大的 vob
                if (e.name.equals("VIDEO_TS", true)) {
                    discMain(fs, e)?.let { sc.videos += it }
                    continue
                }
                walk(fs, e.path, sc, depth + 1)
                continue
            }
            map[e.name.lowercase()] = e
            val ext = e.name.substringAfterLast('.', "").lowercase()
            when {
                ext in VIDEO_EXT -> {
                    // 样片 / 预告不进库
                    val low = e.name.lowercase()
                    if (low.contains("sample") && e.size < 300L * 1024 * 1024) continue
                    if (Regex("[-._ ](trailer|预告)[-._ ]?\\d*\\.").containsMatchIn(low)) continue
                    sc.videos += e
                }
                ext in SUB_EXT -> sc.subs += e
                ext == "nfo" -> sc.nfos[e.path.lowercase()] = e
                ext == "iso" && e.size > (1L shl 30) -> sc.isos += e
                ext in IMG_EXT -> sc.images += e
            }
        }
        sc.dirFiles[dir.trim('/')] = map
    }

    private fun discMain(fs: RemoteFs, discDir: NetEntry): NetEntry? = runCatching {
        if (discDir.name.equals("BDMV", true)) {
            fs.list(NetFs.join(discDir.path, "STREAM")).filter { it.name.endsWith(".m2ts", true) }.maxByOrNull { it.size }
        } else {
            fs.list(discDir.path).filter { it.name.endsWith(".vob", true) }.maxByOrNull { it.size }
        }
    }.getOrNull()

    val VIDEO_EXT = setOf(
        "mkv", "mp4", "m4v", "avi", "mov", "wmv", "ts", "m2ts", "mts", "flv", "webm", "rmvb", "rm", "mpg", "mpeg",
        "vob", "3gp", "f4v", "ogm", "divx",
    )
    private val SUB_EXT = setOf("srt", "ass", "ssa", "vtt", "sub", "smi", "ttml")
    private val IMG_EXT = setOf("jpg", "jpeg", "png", "webp", "tbn")

    /* ---------------------------------------------------------------- 归类 */

    private val EP_PATTERNS = listOf(
        Regex("(?i)[Ss](\\d{1,2})[ ._-]*[Ee][Pp]?(\\d{1,4})"),
        Regex("(?i)(?<![0-9])(\\d{1,2})[xX](\\d{2,3})(?![0-9])"),
        Regex("第\\s*([0-9一二三四五六七八九十]+)\\s*季.*?第\\s*([0-9]+)\\s*[集话話]"),
    )
    private val EP_ONLY = listOf(
        Regex("第\\s*([0-9]{1,4})\\s*[集话話]"),
        Regex("(?i)(?:^|[ ._\\[\\-])(?:EP?|E)(\\d{1,4})(?:[ ._\\]\\-]|v\\d|$)"),
        Regex("^\\[?(\\d{1,3})\\]?[ ._\\-]"),
        Regex("[ ._\\-\\[](\\d{2,3})[ ._\\]\\-](?!.*\\d{2,3}[ ._\\]\\-])"),
    )
    private val SEASON_DIR = listOf(
        Regex("(?i)^(?:season|series|s)[ ._-]*(\\d{1,2})$"),
        Regex("^第\\s*([0-9一二三四五六七八九十]+)\\s*季$"),
        Regex("(?i)^specials?$"),
    )

    private fun cnNum(s: String): Int {
        s.toIntOrNull()?.let { return it }
        val map = mapOf('一' to 1, '二' to 2, '三' to 3, '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)
        if (s == "十") return 10
        if (s.startsWith("十")) return 10 + (map[s.getOrNull(1)] ?: 0)
        if (s.contains("十")) return (map[s[0]] ?: 1) * 10 + (map[s.getOrNull(2)] ?: 0)
        return map[s.firstOrNull()] ?: 0
    }

    private fun seasonOfDir(name: String): Int? {
        for ((i, r) in SEASON_DIR.withIndex()) {
            val m = r.find(name.trim()) ?: continue
            return if (i == 2) 0 else cnNum(m.groupValues[1])
        }
        return null
    }

    /** 文件名里的季 / 集；只认出集号时季号取所在文件夹（Season 2）或 1 */
    private fun episodeOf(e: NetEntry, forceTv: Boolean): Pair<Int, Int>? {
        val base = e.name.substringBeforeLast('.')
        for (r in EP_PATTERNS) {
            val m = r.find(base) ?: continue
            return cnNum(m.groupValues[1]) to m.groupValues[2].toInt()
        }
        val parentSeason = NetFs.parentOf(e.path).substringAfterLast('/').let { seasonOfDir(it) }
        if (forceTv || parentSeason != null) {
            val cleaned = base.replace(Regex("(?i)(19|20)\\d{2}|2160p|1080p|720p|480p|x26[45]|h\\.?26[45]|10bit|4k"), " ")
            for (r in EP_ONLY) {
                val m = r.find(cleaned) ?: continue
                val n = m.groupValues[1].toIntOrNull() ?: continue
                if (n in 1..2000) return (parentSeason ?: 1) to n
            }
        }
        return null
    }

    private fun group(sc: Scan): List<LibTitle> {
        val f = sc.folder
        val out = ArrayList<LibTitle>()
        val root = f.path.trim('/')

        // 1) 剧集：认得出季集的文件，按「剧目录」归组
        val tvFiles = HashMap<String, MutableList<Pair<NetEntry, Pair<Int, Int>>>>()
        val movieFiles = ArrayList<NetEntry>()
        for (v in sc.videos) {
            val ep = if (f.kind == "movie") null else episodeOf(v, f.kind == "tv")
            if (ep == null) {
                movieFiles += v
                continue
            }
            tvFiles.getOrPut(showDirOf(v.path, root, sc)) { ArrayList() } += v to ep
        }
        for ((showDir, eps) in tvFiles) {
            // 剧集库里只有一个文件、又认不出剧目录的，当电影
            out += buildShow(sc, showDir, eps)
        }

        // 2) 蓝光原盘：一张盘一部片
        for (d in sc.discs) out += buildDisc(sc, d)

        // 3) 电影：一个文件夹里只有一部片（多版本合并）；散放在一起的按文件名各算一部
        val byDir = movieFiles.groupBy { NetFs.parentOf(it.path) }
        for ((dir, files) in byDir) {
            val isOwnDir = dir != root && files.size <= 4 && sameMovie(files)
            if (isOwnDir) {
                out += buildMovie(sc, files, dir)
            } else {
                files.groupBy { parseName(it.name).let { p -> p.title.lowercase() + "|" + p.year } }
                    .values.forEach { group -> out += buildMovie(sc, group, null) }
            }
        }
        return out
    }

    private fun sameMovie(files: List<NetEntry>): Boolean {
        if (files.size == 1) return true
        val keys = files.map { parseName(it.name).title.lowercase().take(6) }.distinct()
        return keys.size == 1
    }

    /** 一集所属的「剧目录」：有 tvshow.nfo 的那层；否则 Season 目录的上一层；否则文件所在目录；库根目录下散放的按片名 */
    private fun showDirOf(path: String, root: String, sc: Scan): String {
        var dir = NetFs.parentOf(path)
        var d = dir
        while (d.length >= root.length && d.isNotEmpty()) {
            if (sc.dirFiles[d]?.containsKey("tvshow.nfo") == true) return d
            if (d == root) break
            d = NetFs.parentOf(d)
        }
        if (seasonOfDir(dir.substringAfterLast('/')) != null && dir != root) dir = NetFs.parentOf(dir)
        if (dir == root) {
            // 根目录下直接放了一堆 S01E01：按文件名里的剧名分组
            return root + "\u0000" + parseName(path.substringAfterLast('/')).title.lowercase()
        }
        return dir
    }

    private fun idOf(vararg parts: String): String {
        val md = MessageDigest.getInstance("MD5").digest(parts.joinToString("|").toByteArray())
        return md.joinToString("") { "%02x".format(it) }.take(16)
    }

    private fun subsFor(sc: Scan, video: NetEntry): List<LibSub> {
        val dir = NetFs.parentOf(video.path)
        val base = video.name.substringBeforeLast('.').lowercase()
        val list = sc.subs.filter { s ->
            val sdir = NetFs.parentOf(s.path)
            val sname = s.name.lowercase()
            (sdir == dir && sname.startsWith(base)) ||
                // Subs/ 子目录（Emby 也认）
                (sdir.substringAfterLast('/').lowercase() in setOf("subs", "subtitles", "字幕") &&
                    NetFs.parentOf(sdir) == dir && (sname.startsWith(base) || sc.videos.count { NetFs.parentOf(it.path) == dir } == 1))
        }
        return list.map { s ->
            val ext = s.name.substringAfterLast('.').lowercase()
            val tag = s.name.substringBeforeLast('.').lowercase().removePrefix(base).trim('.', '_', '-', ' ')
            val lang = when {
                Regex("chs|sc|zh-?cn|zh-?hans|简|gb").containsMatchIn(tag) -> "zh-Hans"
                Regex("cht|tc|zh-?tw|zh-?hk|zh-?hant|繁|big5").containsMatchIn(tag) -> "zh-Hant"
                Regex("zh|chi|chn|中").containsMatchIn(tag) -> "zh"
                Regex("en|eng").containsMatchIn(tag) -> "en"
                Regex("ja|jpn|jp").containsMatchIn(tag) -> "ja"
                Regex("ko|kor").containsMatchIn(tag) -> "ko"
                else -> ""
            }
            val label = when (lang) {
                "zh-Hans" -> "简体中文"
                "zh-Hant" -> "繁体中文"
                "zh" -> "中文"
                "en" -> "英文"
                "ja" -> "日文"
                "ko" -> "韩文"
                else -> tag.ifEmpty { "外挂字幕" }
            } + (if (Regex("双语|chs.?eng|eng.?chs|bilingual").containsMatchIn(tag)) "（双语）" else "") + " · " + ext.uppercase()
            val mime = when (ext) {
                "srt" -> "application/x-subrip"
                "ass", "ssa" -> "text/x-ssa"
                "vtt" -> "text/vtt"
                "ttml" -> "application/ttml+xml"
                else -> "application/x-subrip"
            }
            LibSub(mediaUri(sc, s), label, lang, mime)
        }.filter { it.mime != "" && !it.uri.endsWith(".sub") && !it.uri.endsWith(".smi") }
    }

    private fun mediaUri(sc: Scan, e: NetEntry): String =
        if (sc.quark && e.id.isNotEmpty()) Quark.fileUrl(e.id, e.name) else NetFs.uri(sc.folder.shareId, e.path)

    private fun fileOf(sc: Scan, e: NetEntry) =
        LibFile(mediaUri(sc, e), e.name, e.size, e.mtime, subsFor(sc, e))

    /** 同目录里按名字找图：先找「文件名-poster.jpg」，再找通用的 poster.jpg / folder.jpg … */
    private fun findImage(sc: Scan, dir: String, base: String?, vararg names: String): String {
        val files = sc.dirFiles[dir.trim('/')] ?: return ""
        val bases = listOfNotNull(base?.lowercase())
        for (n in names) {
            for (b in bases) {
                for (ext in listOf("jpg", "png", "jpeg", "webp")) {
                    files["$b-$n.$ext"]?.let { return NetFs.uri(sc.folder.shareId, it.path) }
                }
            }
        }
        for (n in names) {
            for (ext in listOf("jpg", "png", "jpeg", "webp", "tbn")) {
                files["$n.$ext"]?.let { return NetFs.uri(sc.folder.shareId, it.path) }
            }
        }
        return ""
    }

    private fun buildMovie(sc: Scan, files: List<NetEntry>, ownDir: String?): LibTitle {
        val main = files.maxByOrNull { it.size } ?: files.first()
        val dir = NetFs.parentOf(main.path)
        val base = main.name.substringBeforeLast('.')
        val parsed = parseName(if (ownDir != null && parseName(main.name).title.length < 2) dir.substringAfterLast('/') else main.name)
            .let { p ->
                // 文件名信息太少（比如 movie.mkv）：用文件夹名
                if (ownDir != null && (p.title.length < 2 || p.year == 0)) {
                    val d = parseName(dir.substringAfterLast('/'))
                    if (d.title.length >= 2) Parsed(d.title, if (p.year > 0) p.year else d.year, d.alt) else p
                } else p
            }
        val id = idOf(sc.folder.id, "movie", ownDir ?: (parsed.title.lowercase() + "|" + parsed.year))
        val t = LibTitle(
            id = id,
            kind = "movie",
            title = parsed.title,
            originalTitle = parsed.alt,
            year = parsed.year,
            folderId = sc.folder.id,
            files = files.sortedByDescending { it.size }.map { fileOf(sc, it) },
            dirUri = NetFs.uri(sc.folder.shareId, dir),
            addedAt = files.maxOf { it.mtime }.takeIf { it > 0 } ?: System.currentTimeMillis(),
        )
        reuse(sc, t)?.let { return it }
        // nfo：同名.nfo > movie.nfo（只有自己一部片的文件夹）
        val nfo = sc.nfos["${dir}/${base}.nfo".trim('/').lowercase()]
            ?: if (ownDir != null) sc.nfos[NetFs.join(dir, "movie.nfo").lowercase()] else null
        if (nfo != null) {
            NetFs.withFs(sc.folder.shareId) { it.readBytes(nfo.path, 4 * 1024 * 1024) }?.let { readMovieNfo(NetFs.decodeText(it), t) }
        }
        val b = base
        t.poster = t.poster.ifEmpty {
            findImage(sc, dir, b, "poster", "cover").ifEmpty { if (ownDir != null) findImage(sc, dir, null, "poster", "folder", "cover", "movie") else "" }
        }
        t.backdrop = t.backdrop.ifEmpty {
            findImage(sc, dir, b, "fanart", "backdrop", "landscape").ifEmpty {
                if (ownDir != null) findImage(sc, dir, null, "fanart", "backdrop", "background", "landscape", "thumb") else ""
            }
        }
        t.logo = findImage(sc, dir, b, "clearlogo", "logo").ifEmpty { if (ownDir != null) findImage(sc, dir, null, "clearlogo", "logo") else "" }
        return t
    }

    private fun buildDisc(sc: Scan, d: Disc): LibTitle {
        val root = d.root
        val iso = d.iso
        // 镜像：片名优先取镜像文件名（同一个文件夹里可能放了好几个 ISO）
        val isoBase = iso?.name?.substringBeforeLast('.')
        val rootName = isoBase?.takeIf { parseName(it).title.length >= 2 } ?: root.substringAfterLast('/').ifEmpty { sc.folder.name }
        val parsed = parseName(rootName)
        fun clipUri(e: NetEntry) = if (iso != null) UdfIso.uri(sc.folder.shareId, iso.path, e.path) else mediaUri(sc, e)
        val pl = d.playlist
        val tags = ArrayList<String>()
        tags += if (iso != null) "ISO" else "原盘"
        when (pl?.videoFormat) {
            8 -> tags += "4K"
            6, 4 -> tags += "1080P"
        }
        pl?.streams?.firstOrNull { it.kind == "audio" }?.let { a -> Bluray.codecName(a.coding).takeIf { it.isNotEmpty() }?.let { tags += it } }
        val file = LibFile(
            uri = when {
                pl != null && iso != null -> UdfIso.uri(sc.folder.shareId, iso.path, d.mplsPath)
                pl != null -> NetFs.uri(sc.folder.shareId, d.mplsPath)
                else -> clipUri(d.clips.first().first)
            },
            name = (iso?.name ?: "$rootName（BDMV") + (pl?.let { " · " + it.file } ?: "") + (if (iso == null) "）" else ""),
            size = iso?.size ?: d.clips.distinctBy { it.first.path }.sumOf { it.first.size },
            mtime = iso?.mtime ?: d.clips.maxOf { it.first.mtime },
            clips = if (pl != null) d.clips.map { (e, dur) -> LibClip(clipUri(e), dur) } else emptyList(),
            tracks = pl?.streams?.map { LibTrack(it.pid, it.kind, it.lang, Bluray.codecName(it.coding)) }.orEmpty(),
            tags = tags,
            chapters = pl?.chapters.orEmpty(),
        )
        val t = LibTitle(
            id = idOf(sc.folder.id, "movie", iso?.path ?: root),
            kind = "movie",
            title = parsed.title.ifEmpty { rootName },
            originalTitle = parsed.alt,
            year = parsed.year,
            folderId = sc.folder.id,
            files = listOf(file),
            dirUri = NetFs.uri(sc.folder.shareId, root),
            addedAt = file.mtime.takeIf { it > 0 } ?: System.currentTimeMillis(),
            runtime = ((pl?.durationMs ?: 0L) / 60_000L).toInt(),
        )
        reuse(sc, t)?.let { return it }
        val nfo = (if (isoBase != null) sc.nfos[NetFs.join(root, "$isoBase.nfo").lowercase()] else null)
            ?: sc.nfos[NetFs.join(root, "movie.nfo").lowercase()]
            ?: sc.nfos[NetFs.join(root, "$rootName.nfo").lowercase()]
        if (nfo != null) {
            NetFs.withFs(sc.folder.shareId) { it.readBytes(nfo.path, 4 * 1024 * 1024) }?.let { readMovieNfo(NetFs.decodeText(it), t) }
        }
        t.poster = t.poster.ifEmpty { findImage(sc, root, rootName, "poster").ifEmpty { findImage(sc, root, null, "poster", "folder", "cover", "movie") } }
        t.backdrop = t.backdrop.ifEmpty { findImage(sc, root, rootName, "fanart").ifEmpty { findImage(sc, root, null, "fanart", "backdrop", "background", "landscape") } }
        t.logo = findImage(sc, root, null, "clearlogo", "logo")
        return t
    }

    private fun mergeSubs(now: LibFile, old: LibFile?): LibFile {
        val extra = old?.subs.orEmpty().filter { s -> s.uri.startsWith("file:") && now.subs.none { it.uri == s.uri } }
        return if (extra.isEmpty()) now else now.copy(subs = now.subs + extra)
    }

    private fun keepLocalSubs(m: LibTitle, old: LibTitle): LibTitle {
        m.files = m.files.map { f -> mergeSubs(f, old.files.firstOrNull { it.uri == f.uri }) }
        m.episodes = m.episodes.map { e ->
            val oe = old.episodes.firstOrNull { it.file.uri == e.file.uri }
            if (oe == null) e else e.copy(file = mergeSubs(e.file, oe.file))
        }
        return m
    }

    /** 在线下载的字幕记到这个文件上，下次播放自动挂上 */
    fun addSub(uri: String, sub: LibSub) {
        var hit = false
        synchronized(lock) {
            for (t in titles) {
                val fi = t.files.indexOfFirst { it.uri == uri }
                if (fi >= 0) {
                    val f = t.files[fi]
                    t.files = t.files.toMutableList().also { it[fi] = f.copy(subs = f.subs.filter { s -> s.uri != sub.uri } + sub) }
                    hit = true
                    break
                }
                val ei = t.episodes.indexOfFirst { it.file.uri == uri }
                if (ei >= 0) {
                    val e = t.episodes[ei]
                    t.episodes = t.episodes.toMutableList().also {
                        it[ei] = e.copy(file = e.file.copy(subs = e.file.subs.filter { s -> s.uri != sub.uri } + sub))
                    }
                    hit = true
                    break
                }
            }
        }
        if (hit) save()
    }

    /** 增量扫描：同一部片、文件（地址 / 大小 / 修改时间）都没变，而且上次已经有资料 → 沿用上次的 */
    private fun reuse(sc: Scan, t: LibTitle): LibTitle? {
        val old = sc.prev[t.id] ?: return null
        if (old.source == "none") return null
        fun sig(l: List<LibFile>) = l.map { it.uri + "|" + it.size + "|" + it.mtime }.toSet()
        return if (sig(old.files) == sig(t.files)) old.copy(files = t.files) else null
    }

    private fun buildShow(sc: Scan, showDirKey: String, eps: List<Pair<NetEntry, Pair<Int, Int>>>): LibTitle {
        val showDir = showDirKey.substringBefore('\u0000')
        val looseName = showDirKey.substringAfter('\u0000', "")
        val name = if (looseName.isNotEmpty()) parseName(eps.first().first.name) else parseName(showDir.substringAfterLast('/'))
        val id = idOf(sc.folder.id, "tv", showDirKey)
        // 增量：这部剧的文件一个没变，沿用上次的结果（不再逐集读 nfo）
        sc.prev[id]?.let { old ->
            if (old.source != "none") {
                val now = eps.map { mediaUri(sc, it.first) + "|" + it.first.size + "|" + it.first.mtime }.toSet()
                val before = old.episodes.map { it.file.uri + "|" + it.file.size + "|" + it.file.mtime }.toSet()
                if (now == before) return old
            }
        }
        val t = LibTitle(
            id = id,
            kind = "tv",
            title = name.title.ifEmpty { showDir.substringAfterLast('/') },
            originalTitle = name.alt,
            year = name.year,
            folderId = sc.folder.id,
            dirUri = NetFs.uri(sc.folder.shareId, showDir),
            addedAt = eps.maxOf { it.first.mtime }.takeIf { it > 0 } ?: System.currentTimeMillis(),
        )
        if (looseName.isEmpty()) {
            sc.nfos[NetFs.join(showDir, "tvshow.nfo").lowercase()]?.let { nfo ->
                NetFs.withFs(sc.folder.shareId) { it.readBytes(nfo.path, 4 * 1024 * 1024) }?.let { readShowNfo(NetFs.decodeText(it), t) }
            }
            t.poster = t.poster.ifEmpty { findImage(sc, showDir, null, "poster", "folder", "cover", "show") }
            t.backdrop = t.backdrop.ifEmpty { findImage(sc, showDir, null, "fanart", "backdrop", "background", "landscape") }
            t.logo = findImage(sc, showDir, null, "clearlogo", "logo")
        }
        val seasonPosters = HashMap<Int, String>()
        val list = eps
            // 同一集多个文件（不同画质）：取最大的
            .groupBy { it.second }
            .map { (se, files) -> files.maxByOrNull { it.first.size }!!.first to se }
            .map { (e, se) ->
                val dir = NetFs.parentOf(e.path)
                val base = e.name.substringBeforeLast('.')
                val ep = LibEpisode(
                    season = se.first,
                    episode = se.second,
                    title = "第 ${se.second} 集",
                    file = fileOf(sc, e),
                )
                sc.nfos["$dir/$base.nfo".trim('/').lowercase()]?.let { nfo ->
                    NetFs.withFs(sc.folder.shareId) { it.readBytes(nfo.path, 1024 * 1024) }?.let { readEpisodeNfo(NetFs.decodeText(it), ep) }
                }
                if (ep.still.isEmpty()) ep.still = findImage(sc, dir, base, "thumb", "landscape")
                if (!seasonPosters.containsKey(se.first)) {
                    val sn = "%02d".format(se.first)
                    val sp = findImage(sc, showDir, null, "season$sn-poster", "season${se.first}-poster", if (se.first == 0) "season-specials-poster" else "-")
                        .ifEmpty { if (dir != showDir) findImage(sc, dir, null, "poster", "folder") else "" }
                    if (sp.isNotEmpty()) seasonPosters[se.first] = sp
                }
                ep
            }
        t.episodes = list
        t.seasonPosters = seasonPosters
        return t
    }

    /* ---------------------------------------------------------------- 文件名解析 */

    data class Parsed(val title: String, val year: Int, val alt: String)

    private val NOISE = Regex(
        "(?i)\\b(2160p|1080[pi]|720p|480p|4k|uhd|hdr10\\+?|hdr|dv|dovi|dolby[ .]?vision|sdr|bluray|blu-ray|bdrip|brrip|" +
            "web-?dl|webrip|web|hdtv|dvdrip|remux|x26[45]|h\\.?26[45]|hevc|avc|aac|ac3|eac3|dts(-hd)?|truehd|atmos|ddp?\\d?\\.?\\d?|" +
            "flac|10bit|8bit|60fps|proper|repack|extended|unrated|imax|complete|internal|limited|multi|chs|cht|eng|" +
            "中英字幕|中字|国语|粤语|双语|内封|内嵌|特效字幕|简繁|1080|720)\\b.*$",
    )

    fun parseName(fileName: String): Parsed {
        var s = fileName
        if (s.contains('.') && s.substringAfterLast('.').lowercase() in VIDEO_EXT) s = s.substringBeforeLast('.')
        // 【】[] 里的字幕组 / 站点名
        s = s.replace(Regex("^(\\[[^\\]]*\\]|【[^】]*】)\\s*"), "")
        s = s.replace(Regex("\\[[^\\]]*(字幕|压制|发布|www\\.|\\.com|\\.cn|@)[^\\]]*\\]"), " ")
        s = s.replace(Regex("[._]"), " ").replace(Regex("\\s+"), " ").trim()
        var year = 0
        val ym = Regex("(?<![0-9])(19[2-9]\\d|20[0-4]\\d)(?![0-9])").findAll(s).lastOrNull { it.range.first > 0 }
            ?: Regex("[(（\\[](19[2-9]\\d|20[0-4]\\d)[)）\\]]").find(s)
        if (ym != null) {
            year = ym.groupValues[1].toInt()
            s = s.substring(0, ym.range.first)
        }
        s = s.replace(Regex("(?i)[Ss]\\d{1,2}[ ._-]*[Ee]\\d{1,4}.*$"), "")
            .replace(Regex("第\\s*[0-9一二三四五六七八九十]+\\s*[季集].*$"), "")
            .replace(NOISE, "")
            .replace(Regex("[\\[\\]()（）【】{}]"), " ")
            .replace(Regex("[-–—_]+$"), "")
            .replace(Regex("\\s+"), " ").trim()
        // 「流浪地球2 The Wandering Earth II」：中文在前就拆成中文名 + 外文名
        val cjk = Regex("^([\\u3400-\\u9fff\\u3040-\\u30ff\\uf900-\\ufaff0-9：:·！!，,、\\s]*[\\u3400-\\u9fff\\u3040-\\u30ff\\uf900-\\ufaff][\\u3400-\\u9fff\\u3040-\\u30ff\\uf900-\\ufaff0-9：:·！!]*)\\s+([A-Za-z].*)$")
        val m = cjk.find(s)
        if (m != null) return Parsed(m.groupValues[1].trim(), year, m.groupValues[2].trim())
        return Parsed(s, year, "")
    }

    fun badgesOf(name: String): List<String> {
        val n = name.lowercase()
        val out = ArrayList<String>()
        when {
            Regex("2160p|4k|uhd").containsMatchIn(n) -> out += "4K"
            n.contains("1080") -> out += "1080P"
            n.contains("720p") -> out += "720P"
        }
        when {
            Regex("\\bdv\\b|dovi|dolby.?vision|杜比视界").containsMatchIn(n) -> out += "杜比视界"
            n.contains("hdr10+") -> out += "HDR10+"
            n.contains("hdr") -> out += "HDR"
        }
        when {
            n.contains("atmos") -> out += "Atmos"
            Regex("7\\.1").containsMatchIn(n) -> out += "7.1"
            Regex("5\\.1|ddp5|dd5|ac3").containsMatchIn(n) -> out += "5.1"
        }
        if (n.contains("remux")) out += "REMUX"
        return out
    }

    /* ---------------------------------------------------------------- nfo */

    private fun xmlTags(xml: String): XmlNode? = runCatching {
        val p = android.util.Xml.newPullParser()
        p.setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        // 有的 nfo 末尾还跟着一行网址（Kodi 允许）：截到最后一个 > 为止
        p.setInput(java.io.StringReader(xml.substring(0, xml.lastIndexOf('>') + 1)))
        val stack = ArrayDeque<XmlNode>()
        var root: XmlNode? = null
        var ev = p.eventType
        while (ev != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            when (ev) {
                org.xmlpull.v1.XmlPullParser.START_TAG -> {
                    val n = XmlNode(p.name.lowercase())
                    for (i in 0 until p.attributeCount) n.attrs[p.getAttributeName(i).lowercase()] = p.getAttributeValue(i)
                    stack.lastOrNull()?.children?.add(n)
                    if (root == null) root = n
                    stack.addLast(n)
                }
                org.xmlpull.v1.XmlPullParser.TEXT -> stack.lastOrNull()?.let { it.text += p.text }
                org.xmlpull.v1.XmlPullParser.END_TAG -> stack.removeLastOrNull()
            }
            ev = p.next()
        }
        root
    }.getOrNull()

    class XmlNode(val name: String) {
        val attrs = HashMap<String, String>()
        val children = ArrayList<XmlNode>()
        var text = ""
        fun child(n: String): XmlNode? = children.firstOrNull { it.name == n }
        fun all(n: String): List<XmlNode> = children.filter { it.name == n }
        fun str(n: String): String = child(n)?.text?.trim().orEmpty()
    }

    private fun commonNfo(r: XmlNode, t: LibTitle) {
        r.str("title").takeIf { it.isNotEmpty() }?.let { t.title = it }
        r.str("originaltitle").takeIf { it.isNotEmpty() && it != t.title }?.let { t.originalTitle = it }
        (r.str("year").toIntOrNull() ?: r.str("premiered").take(4).toIntOrNull() ?: r.str("releasedate").take(4).toIntOrNull())
            ?.let { if (it > 1800) t.year = it }
        (r.str("plot").ifEmpty { r.str("outline") }).takeIf { it.isNotEmpty() }?.let { t.overview = it }
        val rating = r.child("ratings")?.all("rating")?.let { rs ->
            (rs.firstOrNull { it.attrs["default"] == "true" } ?: rs.firstOrNull())?.str("value")?.toDoubleOrNull()
        } ?: r.str("rating").toDoubleOrNull()
        if (rating != null && rating > 0) t.rating = rating
        r.all("genre").map { it.text.trim() }.filter { it.isNotEmpty() }.flatMap { it.split('/', '|') }.map { it.trim() }
            .filter { it.isNotEmpty() }.distinct().takeIf { it.isNotEmpty() }?.let { t.genres = it }
        r.str("runtime").toIntOrNull()?.let { if (it > 0) t.runtime = it }
        r.all("director").firstOrNull()?.text?.trim()?.takeIf { it.isNotEmpty() }?.let { t.director = it }
        val cast = r.all("actor").mapNotNull { a ->
            val name = a.str("name").ifEmpty { return@mapNotNull null }
            LibCast(name, a.str("role"), a.str("thumb").takeIf { it.startsWith("http") }.orEmpty())
        }
        if (cast.isNotEmpty()) t.cast = cast.take(30)
        val tmdb = r.all("uniqueid").firstOrNull { it.attrs["type"].equals("tmdb", true) }?.text?.trim()?.toIntOrNull()
            ?: r.str("tmdbid").toIntOrNull()
        if (tmdb != null && tmdb > 0) t.tmdbId = tmdb
        // nfo 里的远程图（Kodi 刮削器写的 <thumb aspect="poster">）
        if (t.poster.isEmpty()) {
            r.all("thumb").firstOrNull { (it.attrs["aspect"] == "poster" || it.attrs["aspect"] == null) && it.text.trim().startsWith("http") }
                ?.let { t.poster = it.text.trim() }
        }
        if (t.backdrop.isEmpty()) {
            r.child("fanart")?.all("thumb")?.firstOrNull { it.text.trim().startsWith("http") }?.let { t.backdrop = it.text.trim() }
        }
        t.source = "nfo"
    }

    private fun readMovieNfo(xml: String, t: LibTitle) {
        val r = xmlTags(xml) ?: return
        if (r.name != "movie") return
        commonNfo(r, t)
    }

    private fun readShowNfo(xml: String, t: LibTitle) {
        val r = xmlTags(xml) ?: return
        if (r.name != "tvshow") return
        commonNfo(r, t)
    }

    private fun readEpisodeNfo(xml: String, ep: LibEpisode) {
        val r = xmlTags(xml) ?: return
        val node = if (r.name == "episodedetails") r else r.child("episodedetails") ?: return
        node.str("title").takeIf { it.isNotEmpty() }?.let { ep.title = it }
        node.str("plot").takeIf { it.isNotEmpty() }?.let { ep.overview = it }
        node.str("aired").takeIf { it.isNotEmpty() }?.let { ep.airDate = it }
        node.str("runtime").toIntOrNull()?.let { ep.runtime = it }
        node.str("thumb").takeIf { it.startsWith("http") }?.let { ep.still = it }
    }

    /* ---------------------------------------------------------------- 刮削 */

    private val http = OkHttpClient.Builder().addInterceptor(RunLog.http("scrape"))
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private fun needsScrape(t: LibTitle, force: Boolean): Boolean {
        // 手动匹配 / 改过名的：批量重新获取时也不动（单部「重新获取资料」走 scrape() 不经过这里）
        if (t.locked) return false
        if (force) return true
        if (t.source == "none") return true
        if (t.source == "nfo" && fillMissing) {
            if (t.poster.isEmpty() || t.backdrop.isEmpty() || t.overview.isEmpty()) return true
            if (t.isTv && t.episodes.any { it.still.isEmpty() || isGenericEpisodeTitle(it.title) }) return true
        }
        return false
    }

    private fun scrapeAll(force: Boolean, api: Api?) {
        val todo = snapshot().filter { needsScrape(it, force) }
        if (todo.isEmpty()) return
        RunLog.i("lib", "开始刮削 ${todo.size} 部（TMDB ${if (tmdbKey.isEmpty()) "没填 Key" else "可用"} · 豆瓣兜底 ${if (api != null) "可用" else "不可用"}）")
        var found = 0
        todo.forEachIndexed { i, t ->
            scanStatus = "刮削 ${i + 1}/${todo.size}：${t.title}"
            notifyChanged()
            runCatching { scrape(t, api, force) }
                .onSuccess { ok -> if (ok) found++ else RunLog.d("lib", "没刮到：${t.title}（${t.year}）") }
                .onFailure { e -> RunLog.w("lib", "刮削出错：${t.title}", e) }
            update(t)
            if (i % 5 == 4) notifyChanged()
        }
        RunLog.i("lib", "刮削结束：${found}/${todo.size} 部找到资料")
    }

    /** 刮削一部（TMDB 优先，失败用豆瓣）。返回是否找到了 */
    fun scrape(t: LibTitle, api: Api?, force: Boolean = false, tmdbOverride: Int = 0): Boolean {
        val keepNfo = t.source == "nfo" && !force
        if (tmdbKey.isNotEmpty()) {
            val ok = runCatching { tmdb(t, keepNfo, tmdbOverride) }
                .onFailure { e -> RunLog.w("scrape", "TMDB 刮削《${t.title}》出错：" + RunLog.brief(e)) }.getOrDefault(false)
            if (ok) return true
        }
        if (api != null && tmdbOverride == 0) {
            val ok = runCatching { douban(t, api, keepNfo) }
                .onFailure { e -> RunLog.w("scrape", "豆瓣刮削《${t.title}》出错：" + RunLog.brief(e)) }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    private fun tmdbGet(path: String, params: Map<String, String> = emptyMap()): JSONObject {
        val key = tmdbKey
        val bearer = key.startsWith("eyJ")
        val q = StringBuilder(tmdbApi).append(path).append("?language=zh-CN")
        if (!bearer) q.append("&api_key=").append(enc(key))
        params.forEach { (k, v) -> q.append('&').append(k).append('=').append(enc(v)) }
        val r = Request.Builder().url(q.toString()).apply {
            if (bearer) header("Authorization", "Bearer $key")
            header("Accept", "application/json")
        }.build()
        http.newCall(r).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("TMDB ${resp.code}")
            return JSONObject(body)
        }
    }

    /** 测试结果的一行：ok = 这项是否通过 */
    data class TmdbCheck(val ok: Boolean, val text: String)

    /**
     * 设置页「测试 TMDB 连接」：
     *  ① 接口地址 + 密钥：请求 /configuration（必须带有效密钥）
     *  ② 图片地址：通过接口拿一张真实海报的路径，再下载它，确认返回的是图片
     * 阻塞，在后台线程调用。
     */
    fun testTmdb(): List<TmdbCheck> {
        val out = ArrayList<TmdbCheck>()
        val key = tmdbKey
        val official = tmdbApi.contains("api.themoviedb.org")
        fun ms(t0: Long) = "${(System.nanoTime() - t0) / 1_000_000} ms"
        fun reason(e: Exception): String = when (e) {
            is java.net.UnknownHostException -> "域名解析失败"
            is java.net.SocketTimeoutException -> "超时"
            is java.net.ConnectException -> "连接被拒绝"
            is javax.net.ssl.SSLException -> "HTTPS 握手失败"
            else -> e.message ?: e.javaClass.simpleName
        }
        var posterPath = ""
        if (key.isEmpty()) {
            out += TmdbCheck(false, "接口：还没填 API Key（themoviedb.org → 设置 → API，免费申请）")
        } else {
            val bearer = key.startsWith("eyJ")
            fun get(path: String): Pair<Int, String> {
                val url = tmdbApi.trimEnd('/') + path + if (bearer) "" else (if (path.contains('?')) "&" else "?") + "api_key=" + enc(key)
                val r = Request.Builder().url(url).apply {
                    if (bearer) header("Authorization", "Bearer $key")
                    header("Accept", "application/json")
                }.build()
                http.newCall(r).execute().use { return it.code to (it.body?.string().orEmpty()) }
            }
            val t0 = System.nanoTime()
            try {
                val (code, _) = get("/configuration")
                out += when (code) {
                    200 -> TmdbCheck(true, "接口：可用，密钥有效（${ms(t0)}）")
                    401 -> TmdbCheck(false, "接口：连上了，但密钥无效（401），检查 API Key 有没有填错")
                    404 -> TmdbCheck(false, "接口：地址不对（404），一般要以 /3 结尾，例如 https://api.themoviedb.org/3")
                    429 -> TmdbCheck(false, "接口：请求太频繁被限流（429），过一会儿再试")
                    else -> TmdbCheck(false, "接口：返回 HTTP $code（${ms(t0)}）")
                }
                // 拿一张真实海报路径给下一步用（550 是 TMDB 文档里常用的示例电影）
                if (code == 200) posterPath = runCatching { JSONObject(get("/movie/550").second).optString("poster_path") }.getOrDefault("")
            } catch (e: Exception) {
                out += TmdbCheck(false, "接口：连不上（${reason(e)}）" + if (official) "。国内网络常连不上 api.themoviedb.org，可以填一个反代地址" else "")
            }
        }
        val t1 = System.nanoTime()
        val imgUrl = tmdbImage.trimEnd('/') + if (posterPath.startsWith("/")) "/w92$posterPath" else "/w92/"
        try {
            http.newCall(Request.Builder().url(imgUrl).build()).execute().use { resp ->
                val type = resp.header("Content-Type").orEmpty()
                out += when {
                    posterPath.isEmpty() -> TmdbCheck(resp.code < 500, "图片：地址能连上（HTTP ${resp.code}，${ms(t1)}）；接口没通，没法用真实海报验证")
                    resp.isSuccessful && type.startsWith("image/") -> TmdbCheck(true, "图片：可用（下载了一张海报，${ms(t1)}）")
                    resp.isSuccessful -> TmdbCheck(false, "图片：连上了，但返回的不是图片（$type），检查图片地址是不是写错了")
                    else -> TmdbCheck(false, "图片：返回 HTTP ${resp.code}，图片地址一般以 /t/p 结尾，例如 https://image.tmdb.org/t/p")
                }
            }
        } catch (e: Exception) {
            out += TmdbCheck(false, "图片：连不上（${reason(e)}）" + if (tmdbImage.contains("image.tmdb.org")) "。可以填一个图片反代地址" else "")
        }
        return out
    }

    private fun img(path: String, size: String): String =
        if (path.isEmpty() || path == "null") "" else "tmdb:$size$path"

    /** 存的是 tmdb:w500/xxx.jpg，显示时再拼图片地址：换了图片反代不用重新刮削 */
    fun resolveImage(s: String): String = if (s.startsWith("tmdb:")) {
        val rest = s.removePrefix("tmdb:")
        "$tmdbImage/$rest"
    } else s

    private fun tmdbSearch(kind: String, query: String, year: Int): JSONObject? {
        if (query.isBlank()) return null
        val yearKey = if (kind == "movie") "year" else "first_air_date_year"
        val withYear = if (year > 0) tmdbGet("/search/$kind", mapOf("query" to query, yearKey to year.toString()))
            .optJSONArray("results").objects() else emptyList()
        val list = withYear.ifEmpty { tmdbGet("/search/$kind", mapOf("query" to query)).optJSONArray("results").objects() }
        if (list.isEmpty()) return null
        if (year > 0) {
            val dateKey = if (kind == "movie") "release_date" else "first_air_date"
            list.firstOrNull { it.optString(dateKey).take(4).toIntOrNull()?.let { y -> kotlin.math.abs(y - year) <= 1 } == true }
                ?.let { return it }
        }
        return list.first()
    }

    /** 给「手动匹配」用：按关键词列候选 */
    fun tmdbCandidates(kind: String, query: String): List<Triple<Int, String, String>> =
        tmdbGet("/search/$kind", mapOf("query" to query)).optJSONArray("results").objects().take(12).map {
            val name = it.optString(if (kind == "movie") "title" else "name")
            val date = it.optString(if (kind == "movie") "release_date" else "first_air_date").take(4)
            Triple(it.optInt("id"), name, date)
        }

    private fun tmdb(t: LibTitle, keepNfo: Boolean, forceId: Int): Boolean {
        val kind = if (t.isTv) "tv" else "movie"
        val id = when {
            forceId > 0 -> forceId
            t.tmdbId > 0 -> t.tmdbId
            else -> (tmdbSearch(kind, t.title, t.year) ?: tmdbSearch(kind, t.originalTitle, t.year))?.optInt("id") ?: 0
        }
        if (id <= 0) return false
        val d = tmdbGet("/$kind/$id", mapOf("append_to_response" to "credits,images", "include_image_language" to "zh,en,null"))
        t.tmdbId = id
        val title = d.optString(if (t.isTv) "name" else "title")
        val orig = d.optString(if (t.isTv) "original_name" else "original_title")
        val date = d.optString(if (t.isTv) "first_air_date" else "release_date")
        if (!keepNfo || t.title.isEmpty()) {
            if (title.isNotEmpty()) t.title = title
            if (orig.isNotEmpty() && orig != t.title) t.originalTitle = orig
            date.take(4).toIntOrNull()?.let { t.year = it }
        }
        if (!keepNfo || t.overview.isEmpty()) d.optString("overview").takeIf { it.isNotEmpty() }?.let { t.overview = it }
        if (!keepNfo || t.rating <= 0) d.optDouble("vote_average", 0.0).takeIf { it > 0 }?.let { t.rating = it }
        if (!keepNfo || t.genres.isEmpty()) d.optJSONArray("genres").objects().map { it.optString("name") }
            .filter { it.isNotEmpty() }.takeIf { it.isNotEmpty() }?.let { t.genres = it }
        val runtime = if (t.isTv) d.optJSONArray("episode_run_time")?.optInt(0, 0) ?: 0 else d.optInt("runtime")
        if (runtime > 0 && (!keepNfo || t.runtime <= 0)) t.runtime = runtime
        if (t.poster.isEmpty() || !keepNfo) img(d.optString("poster_path"), "w500").takeIf { it.isNotEmpty() }?.let { t.poster = it }
        if (t.backdrop.isEmpty() || !keepNfo) img(d.optString("backdrop_path"), "w1280").takeIf { it.isNotEmpty() }?.let { t.backdrop = it }
        if (t.logo.isEmpty()) {
            val logos = d.optJSONObject("images")?.optJSONArray("logos").objects()
            val logo = logos.firstOrNull { it.optString("iso_639_1") == "zh" } ?: logos.firstOrNull { it.optString("iso_639_1") == "en" }
            logo?.let { t.logo = img(it.optString("file_path"), "w500") }
        }
        val credits = d.optJSONObject("credits")
        if (t.cast.isEmpty() || !keepNfo || t.cast.all { it.photo.isEmpty() }) {
            val cast = credits?.optJSONArray("cast").objects().take(20).map {
                LibCast(it.optString("name"), it.optString("character"), img(it.optString("profile_path"), "w185"))
            }
            if (cast.isNotEmpty()) t.cast = cast
        }
        if (t.director.isEmpty()) {
            credits?.optJSONArray("crew").objects().firstOrNull { it.optString("job") == "Director" }?.let { t.director = it.optString("name") }
            if (t.isTv && t.director.isEmpty()) {
                d.optJSONArray("created_by").objects().firstOrNull()?.let { t.director = it.optString("name") }
            }
        }
        if (t.isTv) {
            for (s in t.seasons) {
                val sd = runCatching { tmdbGet("/tv/$id/season/$s") }.getOrNull() ?: continue
                if (!t.seasonPosters.containsKey(s)) {
                    img(sd.optString("poster_path"), "w500").takeIf { it.isNotEmpty() }?.let {
                        t.seasonPosters = t.seasonPosters + (s to it)
                    }
                }
                val eps = sd.optJSONArray("episodes").objects()
                t.episodes.filter { it.season == s }.forEach { ep ->
                    val e = eps.firstOrNull { it.optInt("episode_number") == ep.episode } ?: return@forEach
                    if (isGenericEpisodeTitle(ep.title) || !keepNfo) e.optString("name").takeIf { it.isNotEmpty() }?.let { ep.title = it }
                    if (ep.overview.isEmpty() || !keepNfo) e.optString("overview").takeIf { it.isNotEmpty() }?.let { ep.overview = it }
                    if (ep.still.isEmpty() || !keepNfo) img(e.optString("still_path"), "w500").takeIf { it.isNotEmpty() }?.let { ep.still = it }
                    if (ep.airDate.isEmpty()) ep.airDate = e.optString("air_date")
                    if (ep.runtime <= 0) ep.runtime = e.optInt("runtime")
                }
            }
        }
        if (t.source != "nfo" || !keepNfo) t.source = "tmdb"
        return true
    }

    private fun douban(t: LibTitle, api: Api, keepNfo: Boolean): Boolean {
        val q = t.title.ifEmpty { t.originalTitle }
        if (q.isBlank()) return false
        val text = api.proxyGet("https://movie.douban.com/j/subject_suggest?q=" + enc(q))
        val list = JSONArray(text).objects().filter { it.optString("type").let { ty -> ty == "movie" || ty.isEmpty() } }
        if (list.isEmpty()) return false
        val hit = list.firstOrNull { t.year > 0 && it.optString("year").toIntOrNull()?.let { y -> kotlin.math.abs(y - t.year) <= 1 } == true }
            ?: list.first()
        val id = hit.optString("id")
        t.doubanId = id
        if (!keepNfo) {
            hit.optString("title").takeIf { it.isNotEmpty() }?.let { t.title = it }
            hit.optString("sub_title").takeIf { it.isNotEmpty() && it != t.title }?.let { t.originalTitle = it }
            hit.optString("year").toIntOrNull()?.let { t.year = it }
        }
        if (t.poster.isEmpty()) {
            hit.optString("img").takeIf { it.startsWith("http") }?.let {
                // 小图换大图
                t.poster = "douban:" + it.replace("/s_ratio_poster/", "/l_ratio_poster/").replace("/small/", "/large/")
            }
        }
        runCatching {
            val abs = JSONObject(api.proxyGet("https://movie.douban.com/j/subject_abstract?subject_id=$id")).optJSONObject("subject")
            if (abs != null) {
                abs.optString("rate").toDoubleOrNull()?.let { if (t.rating <= 0) t.rating = it }
                if (t.genres.isEmpty()) t.genres = abs.optJSONArray("types").strings()
                if (t.cast.isEmpty()) t.cast = abs.optJSONArray("actors").strings().take(12).map { LibCast(it, "", "") }
                if (t.director.isEmpty()) t.director = abs.optJSONArray("directors").strings().firstOrNull().orEmpty()
                if (t.runtime <= 0) Regex("(\\d+)").find(abs.optString("duration"))?.let { t.runtime = it.groupValues[1].toInt() }
            }
        }
        if (t.source != "nfo") t.source = "douban"
        return true
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}

/**
 * 媒体库的图片：nas:// 从共享读、tmdb: 拼 TMDB 图片地址、douban: 走 LibreTV 服务器代理（防盗链）、http 直连。
 * 原图落到 cache/libimg（NAS 读一次就行），内存里按字节数 LRU。
 */
object LibImages {
    private lateinit var dir: File
    @Volatile
    var api: Api? = null
    private val pool = Executors.newFixedThreadPool(4)
    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder().addInterceptor(RunLog.http("image", quiet = true)).connectTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
    private val mem = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 6).toInt().coerceAtLeast(8 shl 20)) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun init(ctx: Context) {
        if (!::dir.isInitialized) dir = File(ctx.cacheDir, "libimg").apply { mkdirs() }
    }

    fun load(src: String, w: Int, h: Int, cb: (Bitmap?) -> Unit) {
        if (src.isEmpty()) {
            cb(null)
            return
        }
        val key = "$src@${w}x$h"
        mem.get(key)?.let {
            cb(it)
            return
        }
        pool.execute {
            val bmp = runCatching { decode(bytes(src), w, h) }.getOrNull()
            if (bmp != null) mem.put(key, bmp)
            main.post { cb(bmp) }
        }
    }

    /** 阻塞取原始字节（带磁盘缓存） */
    fun bytes(src: String): ByteArray? {
        val name = MessageDigest.getInstance("MD5").digest(src.toByteArray()).joinToString("") { "%02x".format(it) }
        val f = if (::dir.isInitialized) File(dir, name) else null
        if (f != null && f.exists() && f.length() > 0) return f.readBytes()
        val data = when {
            NetFs.isNas(src) -> NetFs.readBytes(src, 15 shl 20)
            src.startsWith("douban:") -> api?.imageBytes(src.removePrefix("douban:"))
            else -> {
                val url = MediaLibrary.resolveImage(src)
                if (!url.startsWith("http")) null else http.newCall(Request.Builder().url(url).header("User-Agent", "ZYTV-Android").build())
                    .execute().use { r -> if (r.isSuccessful) r.body?.bytes() else null }
            }
        } ?: return null
        if (f != null) runCatching { f.writeBytes(data) }
        return data
    }

    private fun decode(b: ByteArray?, w: Int, h: Int): Bitmap? {
        if (b == null || b.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(b, 0, b.size, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= w && bounds.outHeight / (sample * 2) >= h) sample *= 2
        return try {
            BitmapFactory.decodeByteArray(b, 0, b.size, BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            })
        } catch (e: OutOfMemoryError) {
            null
        }
    }

    fun clearDisk() {
        if (::dir.isInitialized) dir.listFiles()?.forEach { it.delete() }
        mem.evictAll()
    }
}

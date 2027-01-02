package com.zytv.client

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * 红果短剧的本地磁盘缓存（JSON）。
 *
 * 分类、列表、剧集详情（选集）、分季、相关推荐、题材筛选位置这些信息平时很少变化，
 * 缓存下来后再次进入立刻出内容，不必每次都重新请求；过期后仍可先显示旧数据，再在后台刷新。
 * 封面图片本身由 [LibImages] 单独缓存到 cache/libimg。
 */
object HongguoCache {

    /** 列表缓存多久算「新鲜」（新鲜的直接用，不再请求） */
    const val LIST_TTL = 30 * 60_000L
    /** 剧集详情 / 选集 */
    const val DETAIL_TTL = 24 * 3600_000L
    /** 分季结果 */
    const val SEASON_TTL = 24 * 3600_000L
    /** 相关推荐 */
    const val RELATED_TTL = 6 * 3600_000L
    /** 题材筛选位置 */
    const val THEME_TTL = 7 * 24 * 3600_000L

    data class CachedList(val items: List<Hongguo.Card>, val next: Int, val hasMore: Boolean, val at: Long)
    data class CachedDetail(val detail: Detail, val at: Long)
    data class CachedSeasons(val list: List<Hongguo.Season>, val at: Long)
    data class CachedCards(val cards: List<Hongguo.Card>, val at: Long)
    data class CachedThemeSlots(val slots: Map<String, Pair<String, String>>, val at: Long)

    private var dir: File? = null

    fun init(ctx: Context) {
        if (dir == null) {
            synchronized(this) {
                if (dir == null) dir = File(ctx.applicationContext.filesDir, "hongguo_cache").apply { mkdirs() }
            }
        }
    }

    fun isFresh(at: Long, ttl: Long): Boolean = at > 0 && System.currentTimeMillis() - at < ttl

    /* ------------------------------------------------------------ 列表 */

    fun list(key: String): CachedList? {
        val o = read("list-" + md5(key) + ".json") ?: return null
        val items = cardsFrom(o.optJSONArray("items"))
        if (items.isEmpty()) return null
        return CachedList(items, o.optInt("next"), o.optBoolean("hasMore"), o.optLong("at"))
    }

    fun saveList(key: String, items: List<Hongguo.Card>, next: Int, hasMore: Boolean) {
        if (items.isEmpty()) return
        write(
            "list-" + md5(key) + ".json",
            JSONObject()
                .put("at", System.currentTimeMillis())
                .put("next", next)
                .put("hasMore", hasMore)
                .put("items", cardsTo(items)),
        )
    }

    /** 删掉某个页签的列表缓存（本地追剧 / 收藏变更后需要重新拉） */
    fun removeList(key: String) {
        runCatching { file("list-" + md5(key) + ".json")?.delete() }
    }

    /** 登录 / 退出 / 清缓存时把所有页签列表缓存清掉，避免显示别的账号的内容 */
    fun clearLists() {
        runCatching { dir?.listFiles { f -> f.name.startsWith("list-") }?.forEach { it.delete() } }
    }

    /* ------------------------------------------------------------ 剧集详情 */

    fun detail(seriesId: String): CachedDetail? {
        val o = read("detail-" + safeId(seriesId) + ".json") ?: return null
        val info = o.optJSONObject("info") ?: return null
        val arr = o.optJSONArray("episodes") ?: return null
        val episodes = (0 until arr.length()).mapNotNull { i ->
            arr.optString(i, "").takeIf { it.isNotEmpty() }
        }
        if (episodes.isEmpty()) return null
        val detail = Detail(
            episodes = episodes,
            info = VideoInfo(
                title = info.optString("title"),
                cover = info.optString("cover"),
                desc = info.optString("desc"),
                remarks = info.optString("remarks"),
                year = info.optString("year"),
                area = info.optString("area"),
                actor = info.optString("actor"),
            ),
        )
        return CachedDetail(detail, o.optLong("at"))
    }

    fun saveDetail(seriesId: String, d: Detail) {
        if (d.episodes.isEmpty()) return
        val eps = JSONArray()
        d.episodes.forEach { eps.put(it) }
        val info = JSONObject()
            .put("title", d.info.title)
            .put("cover", d.info.cover)
            .put("desc", d.info.desc)
            .put("remarks", d.info.remarks)
            .put("year", d.info.year)
            .put("area", d.info.area)
            .put("actor", d.info.actor)
        write(
            "detail-" + safeId(seriesId) + ".json",
            JSONObject()
                .put("at", System.currentTimeMillis())
                .put("episodes", eps)
                .put("info", info),
        )
    }

    /* ------------------------------------------------------------ 分季 */

    fun seasons(seriesId: String): CachedSeasons? {
        val o = read("seasons-" + safeId(seriesId) + ".json") ?: return null
        val arr = o.optJSONArray("list") ?: return null
        val list = (0 until arr.length()).mapNotNull { i ->
            val item = arr.optJSONObject(i) ?: return@mapNotNull null
            Hongguo.Season(
                id = item.optString("id"),
                title = item.optString("title"),
                number = item.optInt("number"),
                cover = item.optString("cover"),
                episodeCount = item.optInt("episodes"),
            )
        }
        if (list.isEmpty()) return null
        return CachedSeasons(list, o.optLong("at"))
    }

    fun saveSeasons(seriesId: String, list: List<Hongguo.Season>) {
        if (list.isEmpty()) return
        val arr = JSONArray()
        list.forEach { s ->
            arr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("title", s.title)
                    .put("number", s.number)
                    .put("cover", s.cover)
                    .put("episodes", s.episodeCount),
            )
        }
        val text = JSONObject()
            .put("at", System.currentTimeMillis())
            .put("list", arr)
            .toString()
        // 同一部剧的每一季都记一份：从任意一季点进来都能拿到同一份列表
        val ids = (list.map { it.id } + seriesId).filter { it.isNotEmpty() }.distinct()
        ids.forEach { id ->
            runCatching { write("seasons-" + safeId(id) + ".json", JSONObject(text)) }
        }
    }

    /* ------------------------------------------------------------ 相关推荐 */

    fun related(seriesId: String): CachedCards? {
        val o = read("related-" + safeId(seriesId) + ".json") ?: return null
        val cards = cardsFrom(o.optJSONArray("items"))
        if (cards.isEmpty()) return null
        return CachedCards(cards, o.optLong("at"))
    }

    fun saveRelated(seriesId: String, cards: List<Hongguo.Card>) {
        if (cards.isEmpty()) return
        write(
            "related-" + safeId(seriesId) + ".json",
            JSONObject()
                .put("at", System.currentTimeMillis())
                .put("items", cardsTo(cards)),
        )
    }

    /* ------------------------------------------------------------ 题材筛选位置 */

    fun themeSlots(): CachedThemeSlots? {
        val o = read("theme_slots.json") ?: return null
        val slots = o.optJSONObject("slots") ?: return null
        val out = LinkedHashMap<String, Pair<String, String>>()
        slots.keys().forEach { name ->
            val arr = slots.optJSONArray(name) ?: return@forEach
            val slot = arr.optString(0, "")
            val id = arr.optString(1, "")
            if (slot.isNotEmpty() && id.isNotEmpty()) out[name] = slot to id
        }
        if (out.isEmpty()) return null
        return CachedThemeSlots(out, o.optLong("at"))
    }

    fun saveThemeSlots(slots: Map<String, Pair<String, String>>) {
        if (slots.isEmpty()) return
        val obj = JSONObject()
        slots.forEach { (name, pair) ->
            obj.put(name, JSONArray().put(pair.first).put(pair.second))
        }
        write(
            "theme_slots.json",
            JSONObject().put("at", System.currentTimeMillis()).put("slots", obj),
        )
    }

    /* ------------------------------------------------------------ 文件读写 */

    private fun cardTo(c: Hongguo.Card): JSONObject = JSONObject()
        .put("id", c.id)
        .put("title", c.title)
        .put("cover", c.cover)
        .put("episodeCount", c.episodeCount)
        .put("summary", c.summary)
        .put("rank", c.rank)
        .put("heat", c.heat)
        .put("upcoming", c.upcoming)
        .put("score", c.score)
        .put("category", c.category)

    private fun cardFrom(o: JSONObject): Hongguo.Card = Hongguo.Card(
        id = o.optString("id"),
        title = o.optString("title"),
        cover = o.optString("cover"),
        episodeCount = o.optInt("episodeCount"),
        summary = o.optString("summary"),
        rank = o.optInt("rank"),
        heat = o.optString("heat"),
        upcoming = o.optString("upcoming"),
        score = o.optString("score"),
        category = o.optString("category"),
    )

    private fun cardsTo(list: List<Hongguo.Card>): JSONArray {
        val arr = JSONArray()
        list.forEach { arr.put(cardTo(it)) }
        return arr
    }

    private fun cardsFrom(arr: JSONArray?): List<Hongguo.Card> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { cardFrom(it) }
        }.filter { it.id.isNotEmpty() }
    }

    private fun file(name: String): File? {
        val d = dir ?: return null
        if (!d.exists()) d.mkdirs()
        return File(d, name)
    }

    private fun read(name: String): JSONObject? {
        val f = file(name) ?: return null
        return runCatching {
            if (!f.exists() || f.length() == 0L) null else JSONObject(f.readText())
        }.getOrNull()
    }

    private fun write(name: String, obj: JSONObject) {
        val f = file(name) ?: return
        runCatching {
            synchronized(this) {
                val tmp = File(f.parentFile, f.name + ".tmp")
                tmp.writeText(obj.toString())
                if (!tmp.renameTo(f)) {
                    f.writeText(obj.toString())
                    tmp.delete()
                }
            }
        }
    }

    private fun safeId(id: String): String =
        if (id.matches(Regex("[0-9A-Za-z_-]{1,40}"))) id else md5(id)

    private fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}

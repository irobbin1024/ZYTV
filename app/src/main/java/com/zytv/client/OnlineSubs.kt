package com.zytv.client

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 在线字幕：OpenSubtitles（opensubtitles.com 的 REST API，需要免费申请一个 API Key）。
 *   · 媒体库里刮削过的片按 TMDB id 搜（剧集带季 / 集号），最准；否则按片名 + 年份
 *   · 下载后存在 App 里，记到媒体库这个文件上，下次播放自动挂上
 */
object OnlineSubs {

    data class Hit(val fileId: Int, val fileName: String, val lang: String, val release: String, val downloads: Int)

    private const val API = "https://api.opensubtitles.com/api/v1"
    private val http = OkHttpClient.Builder().addInterceptor(RunLog.http("subs"))
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    private fun req(url: String, key: String): Request.Builder = Request.Builder().url(url)
        .header("Api-Key", key)
        .header("User-Agent", "ZYTV v" + BuildConfig.VERSION_NAME)
        .header("Accept", "application/json")

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    fun langLabel(code: String): String = when (code.lowercase()) {
        "zh-cn", "zh", "chi", "zho" -> "简体中文"
        "zh-tw", "ze" -> "繁体中文"
        "en" -> "英文"
        "ja" -> "日文"
        "ko" -> "韩文"
        else -> code
    }

    /** 阻塞 */
    fun search(
        key: String,
        query: String,
        year: Int = 0,
        tmdbId: Int = 0,
        isEpisode: Boolean = false,
        season: Int = 0,
        episode: Int = 0,
        langs: String = "zh-cn,zh-tw,en",
    ): List<Hit> {
        val q = StringBuilder("$API/subtitles?languages=").append(enc(langs))
        when {
            tmdbId > 0 && isEpisode -> q.append("&parent_tmdb_id=").append(tmdbId)
            tmdbId > 0 -> q.append("&tmdb_id=").append(tmdbId)
            else -> {
                q.append("&query=").append(enc(query))
                if (year > 0) q.append("&year=").append(year)
            }
        }
        if (isEpisode && season > 0) q.append("&season_number=").append(season)
        if (isEpisode && episode > 0) q.append("&episode_number=").append(episode)
        http.newCall(req(q.toString(), key).build()).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (resp.code == 401 || resp.code == 403) throw IOException("API Key 无效")
            if (!resp.isSuccessful) throw IOException("OpenSubtitles ${resp.code}")
            val data = JSONObject(body).optJSONArray("data").objects()
            return data.mapNotNull { d ->
                val a = d.optJSONObject("attributes") ?: return@mapNotNull null
                val f = a.optJSONArray("files").objects().firstOrNull() ?: return@mapNotNull null
                Hit(
                    fileId = f.optInt("file_id"),
                    fileName = f.optString("file_name"),
                    lang = a.optString("language"),
                    release = a.optString("release"),
                    downloads = a.optInt("download_count"),
                )
            }.filter { it.fileId > 0 }
                // 中文优先、下载多的在前
                .sortedWith(compareBy<Hit>({ if (it.lang.startsWith("zh")) 0 else 1 }, { -it.downloads }))
        }
    }

    /** 下载到 files/subs/，返回本地文件。阻塞 */
    fun download(ctx: Context, key: String, hit: Hit): File {
        val body = JSONObject().put("file_id", hit.fileId).toString()
            .toRequestBody("application/json".toMediaType())
        val link = http.newCall(req("$API/download", key).post(body).build()).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val o = runCatching { JSONObject(text) }.getOrNull()
            if (!resp.isSuccessful) {
                val msg = o?.optString("message").orEmpty()
                throw IOException(if (resp.code == 406 || msg.contains("quota", true)) "今天的下载次数用完了" else "下载失败（${resp.code}）$msg")
            }
            o?.optString("link").orEmpty().ifEmpty { throw IOException("没拿到下载地址") }
        }
        val ext = hit.fileName.substringAfterLast('.', "srt").lowercase().let { if (it in setOf("srt", "ass", "ssa", "vtt")) it else "srt" }
        val dir = File(ctx.filesDir, "subs").apply { mkdirs() }
        val out = File(dir, "os-${hit.fileId}.$ext")
        http.newCall(Request.Builder().url(link).build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("下载失败（${resp.code}）")
            val bytes = resp.body?.bytes() ?: throw IOException("空文件")
            // 统一转成 UTF-8（老字幕常是 GBK）
            out.writeText(NetFs.decodeText(bytes), Charsets.UTF_8)
        }
        return out
    }

    fun mimeOf(file: File): String = when (file.extension.lowercase()) {
        "ass", "ssa" -> "text/x-ssa"
        "vtt" -> "text/vtt"
        else -> "application/x-subrip"
    }
}

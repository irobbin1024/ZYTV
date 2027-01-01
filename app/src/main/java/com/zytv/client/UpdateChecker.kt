package com.zytv.client

import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 检查 ZYTV 自己仓库（github.com/irobbin1024/ZYTV）Releases 的最新版本，顺带拿到 APK 的下载地址。
 *
 * 只请求 `/releases/latest`（一次），拿 tag 名、更新说明和页面地址；
 * 失败（断网、被墙、限流、仓库没发 Release）静默返回 null，不影响使用。
 */
object UpdateChecker {

    const val REPO = "irobbin1024/ZYTV"
    const val RELEASES_PAGE = "https://github.com/$REPO/releases"
    private const val API = "https://api.github.com/repos/$REPO/releases/latest"

    /**
     * 国内电视经常连不上 api.github.com：发布脚本同时在仓库里写一份 release/latest.json，
     * 走 jsDelivr 的 CDN 读（国内一般能访问）
     */
    private val FALLBACKS = listOf(
        "https://cdn.jsdelivr.net/gh/$REPO@main/release/latest.json",
        "https://fastly.jsdelivr.net/gh/$REPO@main/release/latest.json",
    )

    data class ReleaseInfo(
        val tag: String,
        val notes: String,
        val url: String,
        /** Release 附件里的 .apk（没有就为空，只能扫码去网页下） */
        val apkUrl: String = "",
        val apkSize: Long = 0L,
    )

    fun check(onResult: (ReleaseInfo?) -> Unit) {
        Thread {
            val info = try {
                val conn = URL(API).openConnection() as HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.setRequestProperty("User-Agent", "ZYTV-Android")
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                if (conn.responseCode == 200) {
                    val body = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                    val o = JSONObject(body)
                    val tag = o.optString("tag_name", "")
                    if (tag.isEmpty()) {
                        null
                    } else {
                        val assets = o.optJSONArray("assets")
                        var apkUrl = ""
                        var apkSize = 0L
                        if (assets != null) {
                            for (i in 0 until assets.length()) {
                                val a = assets.optJSONObject(i) ?: continue
                                if (a.optString("name").endsWith(".apk", true)) {
                                    apkUrl = a.optString("browser_download_url")
                                    apkSize = a.optLong("size")
                                    break
                                }
                            }
                        }
                        ReleaseInfo(
                            tag = tag,
                            notes = o.optString("body", ""),
                            url = o.optString("html_url", ""),
                            apkUrl = apkUrl,
                            apkSize = apkSize,
                        )
                    }
                } else {
                    null
                }
            } catch (e: Exception) {
                RunLog.w("update", "GitHub 检查更新失败：" + RunLog.brief(e))
                null
            } ?: fallback()
            RunLog.i("update", "检查更新：" + if (info == null) "失败（GitHub 和备用地址都没拿到）" else
                "最新 ${info.tag}（当前 ${BuildConfig.VERSION_NAME}）" + if (info.apkUrl.isEmpty()) " · 没有 APK 附件" else " · APK ${RunLog.size(info.apkSize)}")
            Handler(Looper.getMainLooper()).post { onResult(info) }
        }.start()
    }

    /** GitHub API 不通时读 jsDelivr 上的 release/latest.json */
    private fun fallback(): ReleaseInfo? {
        for (u in FALLBACKS) {
            try {
                val conn = URL(u + "?t=" + System.currentTimeMillis() / 600_000).openConnection() as HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.setRequestProperty("User-Agent", "ZYTV-Android")
                if (conn.responseCode != 200) continue
                val o = JSONObject(conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) })
                val tag = o.optString("tag")
                if (tag.isEmpty()) continue
                return ReleaseInfo(
                    tag = tag,
                    notes = o.optString("notes"),
                    url = o.optString("url", "$RELEASES_PAGE/tag/$tag"),
                    apkUrl = o.optString("apk"),
                    apkSize = o.optLong("size"),
                )
            } catch (e: Exception) {
                RunLog.d("update", "备用地址失败：${RunLog.url(u)} · ${RunLog.brief(e)}")
            }
        }
        return null
    }

    /** 比较版本号：远端形如 v1.1.0，本地形如 1.0.0 */
    fun isNewer(tag: String?, current: String): Boolean {
        if (tag.isNullOrBlank()) return false
        val remote = parse(tag)
        val local = parse(current)
        for (i in 0 until maxOf(remote.size, local.size)) {
            val a = remote.getOrElse(i) { 0 }
            val b = local.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    private fun parse(v: String): List<Int> =
        v.trim().removePrefix("v").removePrefix("V")
            .substringBefore('-')          // 忽略 -beta / -rc 之类的预发布后缀
            .split('.')
            .mapNotNull { it.toIntOrNull() }
}

package com.dpadtv.client

import android.net.Uri
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 手机端访问电视的那一侧：配对二维码解析、数据同步、遥控按键。
 *
 * 电视上的 RemoteServer（局域网 HTTP，端口 + 口令都在二维码里）提供：
 *   POST /api/sync?t=口令   请求体 {"data": 手机导出的数据}，返回 {"ok", "name", "data": 电视合并后的数据}
 *   GET  /api/key?t=口令&k=up|down|left|right|ok|back|menu|playpause
 *   GET  /api/status?t=口令
 * 两端都调用 Prefs.mergeSync 按修改时间合并，所以一次往返之后两边就一致了。
 */
object SyncClient {

    data class Pair(val host: String, val port: Int, val token: String, val name: String)

    class Result(val ok: Boolean, val changed: Boolean, val message: String, val name: String = "")

    /** zytv://pair?h=192.168.1.20&p=8766&t=xxxx&n=电视型号 */
    fun parsePair(text: String): Pair? {
        val uri = runCatching { Uri.parse(text.trim()) }.getOrNull() ?: return null
        if (uri.scheme != "zytv" || uri.host != "pair") return null
        val host = uri.getQueryParameter("h").orEmpty()
        val port = uri.getQueryParameter("p")?.toIntOrNull() ?: 0
        val token = uri.getQueryParameter("t").orEmpty()
        if (host.isEmpty() || port <= 0 || token.isEmpty()) return null
        return Pair(host, port, token, uri.getQueryParameter("n").orEmpty())
    }

    private fun base(prefs: Prefs) = "http://${prefs.pairHost}:${prefs.pairPort}"

    private fun tokenParam(prefs: Prefs) = "t=" + URLEncoder.encode(prefs.pairToken, "UTF-8")

    /** 一次完整的双向同步（阻塞，放 IO 线程调） */
    fun sync(prefs: Prefs): Result {
        if (!prefs.isPaired) return Result(false, false, "还没有配对电视")
        return try {
            val body = JSONObject().put("data", prefs.exportSync()).toString().toByteArray(Charsets.UTF_8)
            val conn = URL(base(prefs) + "/api/sync?" + tokenParam(prefs)).openConnection() as HttpURLConnection
            val text = try {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.connectTimeout = 6_000
                conn.readTimeout = 20_000
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setFixedLengthStreamingMode(body.size)
                conn.outputStream.use { it.write(body) }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val t = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (code == 403) return Result(false, false, "口令不对，请重新扫电视上的二维码")
                if (code !in 200..299) return Result(false, false, "电视返回 HTTP $code")
                t
            } finally {
                conn.disconnect()
            }
            val o = JSONObject(text)
            if (!o.optBoolean("ok", false)) return Result(false, false, o.optString("error", "电视拒绝了同步"))
            val remote = o.optJSONObject("data") ?: return Result(false, false, "电视返回的数据不完整")
            val changed = prefs.mergeSync(remote)
            Result(true, changed, "", o.optString("name", ""))
        } catch (e: java.net.SocketTimeoutException) {
            Result(false, false, "连接电视超时")
        } catch (e: java.io.IOException) {
            Result(false, false, "连不上电视：确认电视上 ZYTV 开着、两边连同一个路由器")
        } catch (e: Exception) {
            Result(false, false, e.message ?: e.javaClass.simpleName)
        }
    }

    /** 遥控按键（阻塞，放 IO 线程调）；失败静默 */
    fun key(prefs: Prefs, k: String) {
        if (!prefs.isPaired) return
        runCatching {
            val conn = URL(base(prefs) + "/api/key?" + tokenParam(prefs) + "&k=" + URLEncoder.encode(k, "UTF-8"))
                .openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 3_000
                conn.readTimeout = 5_000
                conn.responseCode
            } finally {
                conn.disconnect()
            }
        }
    }

    /**
     * 接管电视当前的输入框（阻塞，放 IO 线程调）：text 整段替换，done = 在电视上按「完成 / 搜索」。
     * 返回错误说明；成功返回 null。
     */
    fun input(prefs: Prefs, text: String, done: Boolean): String? {
        if (!prefs.isPaired) return "还没有配对电视"
        return try {
            val conn = URL(base(prefs) + "/api/input?" + tokenParam(prefs) +
                "&text=" + URLEncoder.encode(text, "UTF-8") + "&done=" + (if (done) "1" else "0"))
                .openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 3_000
                conn.readTimeout = 8_000
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() }.orEmpty()
                val o = runCatching { JSONObject(body) }.getOrNull()
                if (o?.optBoolean("ok") == true) null else (o?.optString("error")?.ifEmpty { null } ?: "电视返回 HTTP $code")
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            "连不上电视"
        }
    }

    /** 电视当前在哪一页（阻塞）；连不上返回 null */
    fun status(prefs: Prefs): JSONObject? {
        if (!prefs.isPaired) return null
        return runCatching {
            val conn = URL(base(prefs) + "/api/status?" + tokenParam(prefs)).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 3_000
                conn.readTimeout = 8_000
                if (conn.responseCode !in 200..299) return@runCatching null
                JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }
}

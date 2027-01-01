package com.zytv.client

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import kotlin.concurrent.thread

/**
 * 手机遥控：电视在局域网里起一个小 HTTP 服务，搜索页上显示二维码，
 * 手机扫码打开网页后可以 ——
 *   · 在手机上打字搜索（输入框内容实时同步到电视的搜索框）
 *   · 在手机上点选结果 → 电视打开详情；点选集数 → 电视开始播放
 *   · 「最近播放」一键在电视上续播
 *   · 一个方向键遥控器（上下左右 / OK / 返回 / 菜单 / 播放暂停）
 *
 * 实现要点：
 *   · 只用 ServerSocket，不引第三方库；每个连接一个守护线程，处理完就关（Connection: close）
 *   · 按字节读请求体（Content-Length 是字节数，按字符读遇到中文会读不全卡住）
 *   · 所有接口都要带 t=口令（口令在二维码地址里），同网段的其他设备调不动
 *   · 业务逻辑全部交给 [Handler]，由 MainActivity 实现（需要切主线程、改界面）
 */
class RemoteServer(
    private val port: Int,
    private val token: String,
    private val handler: Handler,
) {
    interface Handler {
        fun state(): JSONObject
        fun search(keyword: String): JSONObject
        fun open(index: Int): JSONObject
        fun switchSource(index: Int): JSONObject
        /** episode = -1 表示「继续播放」（从上次那一集、上次的位置） */
        fun play(episode: Int): JSONObject
        fun history(): JSONArray
        fun resume(index: Int): JSONObject
        /** 手机上填好的服务器地址和密码：电视填入并连接，返回成功或失败原因 */
        fun server(url: String, password: String): JSONObject
        fun draft(text: String)
        fun key(code: String)
        fun image(url: String): ByteArray?
        /** 手机端同步：body 是手机导出的数据（JSON），返回合并后电视这边的数据 */
        fun sync(body: String): JSONObject
        /** 手机端「遥控器」页顶部显示的电视当前状态（在哪一页 / 正在播什么） */
        fun remoteStatus(): JSONObject
        /** 手机接管电视当前的输入框：text 整段替换；done = 按「完成 / 搜索」 */
        fun input(text: String, done: Boolean): JSONObject
    }

    /** AI 助手的 MCP 接口（POST /mcp），自己校验口令；null = 不提供 */
    @Volatile
    var mcp: McpServer? = null

    private var serverSocket: ServerSocket? = null

    @Volatile
    private var running = false

    fun start(): Boolean {
        if (running) return true
        return try {
            serverSocket = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
            }
            running = true
            thread(isDaemon = true, name = "zytv-remote") { acceptLoop() }
            RunLog.i("remote", "手机遥控服务已启动：端口 $port")
            true
        } catch (e: Exception) {
            RunLog.w("remote", "手机遥控服务启动失败：端口 $port", e)
            false
        }
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun acceptLoop() {
        while (running) {
            val client = try {
                serverSocket?.accept() ?: break
            } catch (e: Exception) {
                break
            }
            thread(isDaemon = true) { runCatching { handle(client) } }
        }
    }

    /* ------------------------------------------------------------ HTTP 解析 */

    private class Request(
        val method: String,
        val path: String,
        val params: Map<String, String>,
        val body: String,
        /** 请求头，名字统一小写 */
        val headers: Map<String, String> = emptyMap(),
    )

    private fun readRequest(input: InputStream): Request? {
        // 头部：逐字节读到 \r\n\r\n（上限 16 KB，防止被灌垃圾）
        val head = ByteArrayOutputStream()
        var last4 = 0
        while (head.size() < 16 * 1024) {
            val b = input.read()
            if (b < 0) return null
            head.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) break
        }
        val lines = head.toString("UTF-8").split("\r\n")
        val parts = lines.firstOrNull()?.split(' ') ?: return null
        if (parts.size < 2) return null
        var length = 0
        val headers = HashMap<String, String>()
        for (line in lines.drop(1)) {
            val i = line.indexOf(':')
            if (i <= 0) continue
            val name = line.substring(0, i).trim().lowercase()
            val value = line.substring(i + 1).trim()
            headers[name] = value
            if (name == "content-length") length = value.toIntOrNull() ?: 0
        }
        val target = parts[1]
        val path = target.substringBefore('?')
        val params = HashMap<String, String>()
        if (target.contains('?')) parseForm(target.substringAfter('?'), params)
        var text = ""
        // 同步接口的请求体是整份数据（历史、进度、收藏……），放宽到 8 MB；其它接口还是 256 KB
        val limit = if (path == "/api/sync") 8 * 1024 * 1024 else 256 * 1024
        if (length in 1..limit) {
            val body = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(body, read, length - read)
                if (n <= 0) break
                read += n
            }
            text = String(body, 0, read, Charsets.UTF_8)
            if (path != "/api/sync" && path != "/mcp") parseForm(text, params)
        }
        return Request(parts[0], path, params, text, headers)
    }

    private fun parseForm(text: String, out: MutableMap<String, String>) {
        text.split('&').forEach { kv ->
            if (kv.isEmpty()) return@forEach
            val k = kv.substringBefore('=')
            val v = kv.substringAfter('=', "")
            out[decode(k)] = decode(v)
        }
    }

    private fun decode(s: String): String = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

    private fun handle(client: Socket) {
        client.use { socket ->
            socket.soTimeout = 60_000
            val req = readRequest(socket.getInputStream()) ?: return
            val out = socket.getOutputStream()
            val t0 = android.os.SystemClock.elapsedRealtime()
            val peer = socket.inetAddress?.hostAddress.orEmpty()
            // 轮询 / 图片 / 边打字边同步的请求太多，不记；其余记一行（口令会打码）
            val noisy = req.path in setOf("/api/state", "/api/status", "/img", "/api/draft", "/", "/index.html") ||
                (req.path == "/api/input" && req.params["done"] != "1")
            if (!noisy && req.path != "/mcp") RunLog.d("remote", "$peer ${req.method} ${req.path}" +
                req.params.filterKeys { it != "t" && it != "pwd" && it != "text" }.entries.joinToString("") { " ${it.key}=${it.value.take(60)}" })
            if (req.path == "/mcp") {
                val m = mcp
                if (m == null) {
                    sendJson(out, JSONObject().put("ok", false).put("error", "MCP 未启用"), 404)
                } else {
                    val r = try {
                        m.handle(req.method, req.headers, req.body, req.params["t"])
                    } catch (e: Exception) {
                        McpServer.Response(500, "application/json; charset=utf-8",
                            JSONObject().put("jsonrpc", "2.0").put("id", JSONObject.NULL)
                                .put("error", JSONObject().put("code", -32603).put("message", e.message ?: "内部错误")).toString())
                    }
                    send(out, r.status, r.type, r.body.toByteArray(Charsets.UTF_8), extra = r.headers)
                }
                return
            }
            if (req.path == "/" || req.path == "/index.html") {
                send(out, 200, "text/html; charset=utf-8", RemotePage.html().toByteArray(Charsets.UTF_8))
                return
            }
            if (req.params["t"] != token) {
                RunLog.w("remote", "$peer ${req.path}：口令不对（403）")
                sendJson(out, JSONObject().put("ok", false).put("error", "口令不对：请重新扫描电视上的二维码"), 403)
                return
            }
            TvKeyboard.phoneSeenAt = android.os.SystemClock.uptimeMillis()
            try {
                when (req.path) {
                    "/api/state" -> sendJson(out, handler.state())
                    "/api/search" -> sendJson(out, handler.search(req.params["kw"].orEmpty()))
                    "/api/open" -> sendJson(out, handler.open(req.params["i"]?.toIntOrNull() ?: 0))
                    "/api/source" -> sendJson(out, handler.switchSource(req.params["i"]?.toIntOrNull() ?: 0))
                    "/api/play" -> sendJson(out, handler.play(req.params["ep"]?.toIntOrNull() ?: -1))
                    "/api/history" -> sendJson(out, JSONObject().put("ok", true).put("items", handler.history()))
                    "/api/resume" -> sendJson(out, handler.resume(req.params["i"]?.toIntOrNull() ?: 0))
                    "/api/server" -> sendJson(out, handler.server(req.params["url"].orEmpty(), req.params["pwd"].orEmpty()))
                    "/api/draft" -> {
                        handler.draft(req.params["text"].orEmpty())
                        sendJson(out, JSONObject().put("ok", true))
                    }
                    "/api/sync" -> sendJson(out, handler.sync(req.body))
                    "/api/status" -> sendJson(out, handler.remoteStatus())
                    "/api/input" -> sendJson(out, handler.input(req.params["text"].orEmpty(), req.params["done"] == "1"))
                    "/api/key" -> {
                        handler.key(req.params["k"].orEmpty())
                        sendJson(out, JSONObject().put("ok", true))
                    }
                    "/img" -> {
                        val bytes = handler.image(req.params["u"].orEmpty())
                        if (bytes == null) {
                            send(out, 404, "text/plain", ByteArray(0))
                        } else {
                            send(out, 200, sniffImage(bytes), bytes, cache = true)
                        }
                    }
                    else -> sendJson(out, JSONObject().put("ok", false).put("error", "not found"), 404)
                }
            } catch (e: Exception) {
                RunLog.w("remote", "$peer ${req.path} 处理出错（${android.os.SystemClock.elapsedRealtime() - t0}ms）", e)
                sendJson(out, JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName), 500)
            }
        }
    }

    private fun sniffImage(b: ByteArray): String = when {
        b.size > 3 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() -> "image/png"
        b.size > 3 && b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() -> "image/gif"
        b.size > 11 && b[8] == 'W'.code.toByte() && b[9] == 'E'.code.toByte() -> "image/webp"
        else -> "image/jpeg"
    }

    private fun sendJson(out: OutputStream, obj: JSONObject, status: Int = 200) {
        send(out, status, "application/json; charset=utf-8", obj.toString().toByteArray(Charsets.UTF_8))
    }

    private fun send(
        out: OutputStream, status: Int, type: String, body: ByteArray,
        cache: Boolean = false, extra: Map<String, String> = emptyMap(),
    ) {
        val reason = when (status) {
            200 -> "OK"
            202 -> "Accepted"
            204 -> "No Content"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            else -> "Error"
        }
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $status $reason\r\n")
        sb.append("Content-Type: $type\r\n")
        sb.append("Content-Length: ${body.size}\r\n")
        sb.append(if (cache) "Cache-Control: max-age=86400\r\n" else "Cache-Control: no-store\r\n")
        // 头部值里不允许换行（防止拼出别的头）
        extra.forEach { (k, v) -> sb.append(k).append(": ").append(v.replace("\r", "").replace("\n", "")).append("\r\n") }
        sb.append("Connection: close\r\n\r\n")
        val header = sb.toString()
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(body)
        out.flush()
    }
}

package com.zytv.client

import org.json.JSONArray
import org.json.JSONObject

/**
 * MCP（Model Context Protocol）服务端：让 Claude Code、Cursor、豆包 Work 这类 AI 助手查询和控制 ZYTV。
 *
 * 传输：Streamable HTTP（无状态、只用普通 JSON 响应，不开 SSE 流），挂在手机遥控那个小 HTTP 服务上：
 *   POST http://<电视IP>:8766/mcp
 *   Authorization: Bearer <口令>        （也接受 ?t=<口令>，方便不能加请求头的客户端）
 *
 * 安全：
 *   · 默认关闭，在「设置 → AI 助手（MCP）」里打开；口令和手机遥控的分开，可以单独重置
 *   · 改设置 / 增删片源 / 换服务器这类操作另有开关，默认不允许
 *   · 校验 Origin：浏览器里别的网站拿不到口令，也不能借 DNS rebinding 调电视
 */
class McpServer(ctx: android.content.Context, private val prefs: Prefs, host: McpHost) {

    class Response(
        val status: Int,
        val type: String,
        val body: String,
        val headers: Map<String, String> = emptyMap(),
    )

    private val tools = McpTools(prefs, host).also { it.appCtx = ctx.applicationContext }

    companion object {
        val PROTOCOLS = listOf("2025-06-18", "2025-03-26", "2024-11-05")

        private const val INSTRUCTIONS = "ZYTV 是一个安卓电视上的影视客户端（LibreTV 采集站 + 局域网媒体库 + 夸克网盘 + 直播）。" +
            "找片播放：优先用 search_and_play（先查本地媒体库，再搜在线片源）；想先看候选再决定，用 search_library / search_videos，" +
            "再用 play_library_title / play_video 播放。播放中用 get_playback 看进度、音轨、字幕，用 playback_control / " +
            "set_playback_options 控制。界面上的其他操作可以用 navigate 或 send_remote_key（只在 ZYTV 在前台时有效）。" +
            "集数、季数、音轨、字幕、章节编号都从 1 开始。修改设置、片源、服务器需要用户在电视上打开「允许修改配置」。"
    }

    /**
     * 本机直接调用一个工具（遥控器语音用）：不走 HTTP、不校验口令和 MCP 开关，
     * 但「修改配置」类工具仍然要电视上允许。返回（是否成功，给用户看的一句话）。
     */
    fun callTool(name: String, args: JSONObject): Pair<Boolean, String> {
        if (!tools.has(name)) return false to "不支持的操作：$name"
        val r = timedCall("本机", name, args)
        val sc = r.optJSONObject("structuredContent")
        val msg = sc?.optString("message").orEmpty().ifEmpty {
            r.optJSONArray("content")?.optJSONObject(0)?.optString("text").orEmpty()
        }
        return !r.optBoolean("isError") to msg.removePrefix("出错了：")
    }

    fun handle(method: String, headers: Map<String, String>, body: String, queryToken: String?): Response {
        val origin = headers["origin"]
        val cors = corsHeaders(origin)
        if (origin != null && !originAllowed(origin, headers["host"])) {
            return json(403, rpcError(null, -32000, "不允许的来源：$origin"), cors)
        }
        if (method == "OPTIONS") return Response(204, "text/plain", "", cors + mapOf(
            "Access-Control-Allow-Methods" to "POST, GET, DELETE, OPTIONS",
            "Access-Control-Allow-Headers" to "Content-Type, Authorization, Mcp-Session-Id, Mcp-Protocol-Version, Accept",
            "Access-Control-Max-Age" to "600",
        ))
        if (!prefs.mcpEnabled) {
            return json(403, rpcError(null, -32000, "ZYTV 的 MCP 服务没有开启：在电视上打开「设置 → AI 助手（MCP）」"), cors)
        }
        val auth = headers["authorization"].orEmpty()
        val given = when {
            auth.startsWith("Bearer ", ignoreCase = true) -> auth.substring(7).trim()
            headers["x-zytv-token"] != null -> headers["x-zytv-token"].orEmpty().trim()
            else -> queryToken.orEmpty()
        }
        if (!same(given, prefs.mcpToken)) {
            RunLog.w("mcp", "口令不对，拒绝（401）" + if (given.isEmpty()) "：没带口令" else "")
            return json(401, rpcError(null, -32001, "口令不对：在电视的「设置 → AI 助手（MCP）」里查看口令"),
                cors + mapOf("WWW-Authenticate" to "Bearer realm=\"zytv\""))
        }
        when (method) {
            "GET" -> return Response(405, "text/plain", "ZYTV MCP 只支持 POST（不提供 SSE 流）", cors + mapOf("Allow" to "POST, DELETE"))
            "DELETE" -> return Response(200, "text/plain", "", cors)
            "POST" -> Unit
            else -> return Response(405, "text/plain", "", cors + mapOf("Allow" to "POST, DELETE"))
        }
        val parsed: Any = try {
            val t = body.trim()
            if (t.startsWith("[")) JSONArray(t) else JSONObject(t)
        } catch (e: Exception) {
            return json(400, rpcError(null, -32700, "JSON 解析失败"), cors)
        }
        var sessionHeader: Map<String, String> = emptyMap()
        val replies = ArrayList<JSONObject>()
        val messages = if (parsed is JSONArray) (0 until parsed.length()).mapNotNull { parsed.optJSONObject(it) } else listOf(parsed as JSONObject)
        if (messages.isEmpty()) return json(400, rpcError(null, -32600, "空请求"), cors)
        for (m in messages) {
            val r = dispatch(m)
            if (r != null) {
                replies += r
                if (m.optString("method") == "initialize" && r.has("result")) {
                    sessionHeader = mapOf("Mcp-Session-Id" to java.util.UUID.randomUUID().toString())
                }
            }
        }
        if (replies.isEmpty()) return Response(202, "text/plain", "", cors)
        val out = if (parsed is JSONArray) JSONArray(replies).toString() else replies[0].toString()
        return Response(200, "application/json; charset=utf-8", out, cors + sessionHeader)
    }

    /** 返回 null = 通知或客户端发来的响应，不需要回 */
    private fun dispatch(m: JSONObject): JSONObject? {
        if (!m.has("method")) return null
        val method = m.optString("method")
        val hasId = m.has("id") && !m.isNull("id")
        val id: Any? = if (hasId) m.get("id") else null
        if (!hasId) return null
        val params = m.optJSONObject("params") ?: JSONObject()
        return try {
            val result: JSONObject = when (method) {
                "initialize" -> initialize(params)
                "ping" -> JSONObject()
                "tools/list" -> JSONObject().put("tools", tools.list())
                "tools/call" -> {
                    val name = params.optString("name")
                    if (!tools.has(name)) {
                        RunLog.w("mcp", "调用了不存在的工具：$name")
                        return rpcError(id, -32602, "没有这个工具：$name")
                    }
                    timedCall("AI", name, params.optJSONObject("arguments") ?: JSONObject())
                }
                "resources/list" -> JSONObject().put("resources", tools.resources())
                "resources/templates/list" -> JSONObject().put("resourceTemplates", JSONArray())
                "resources/read" -> {
                    val uri = params.optString("uri")
                    val text = tools.readResource(uri) ?: return rpcError(id, -32002, "没有这个资源：$uri")
                    JSONObject().put("contents", JSONArray().put(JSONObject()
                        .put("uri", uri).put("mimeType", "application/json").put("text", text)))
                }
                "prompts/list" -> JSONObject().put("prompts", prompts())
                "prompts/get" -> promptGet(params) ?: return rpcError(id, -32602, "没有这个提示词")
                "logging/setLevel" -> JSONObject()
                else -> return rpcError(id, -32601, "不支持的方法：$method")
            }
            JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result)
        } catch (e: Exception) {
            RunLog.w("mcp", "处理 $method 出错", e)
            rpcError(id, -32603, e.message ?: e.javaClass.simpleName)
        }
    }

    /** 调一次工具并记日志：谁调的、参数（打码）、结果、耗时 */
    private fun timedCall(who: String, name: String, args: JSONObject): JSONObject {
        val t0 = android.os.SystemClock.elapsedRealtime()
        val r = try {
            tools.call(name, args)
        } catch (e: Exception) {
            RunLog.w("mcp", "$who 调用 $name 抛异常（${android.os.SystemClock.elapsedRealtime() - t0}ms）参数 ${args.toString().take(300)}", e)
            throw e
        }
        val ms = android.os.SystemClock.elapsedRealtime() - t0
        val err = r.optBoolean("isError")
        val text = r.optJSONArray("content")?.optJSONObject(0)?.optString("text").orEmpty()
        RunLog.log(if (err) RunLog.W else RunLog.I, "mcp",
            "$who 调用 $name ${args.toString().take(300)} → ${if (err) "失败" else "成功"}（${ms}ms）${text.take(200).replace('\n', ' ')}", null)
        return r
    }

    private fun initialize(params: JSONObject): JSONObject {
        val asked = params.optString("protocolVersion")
        val version = if (asked in PROTOCOLS) asked else PROTOCOLS[0]
        val client = params.optJSONObject("clientInfo")
        RunLog.i("mcp", "AI 助手连上：${client?.optString("name").orEmpty().ifEmpty { "未知客户端" }} ${client?.optString("version").orEmpty()} · 协议 $asked → $version")
        return JSONObject()
            .put("protocolVersion", version)
            .put("capabilities", JSONObject()
                .put("tools", JSONObject().put("listChanged", false))
                .put("resources", JSONObject().put("listChanged", false).put("subscribe", false))
                .put("prompts", JSONObject().put("listChanged", false)))
            .put("serverInfo", JSONObject()
                .put("name", "zytv")
                .put("title", "ZYTV 电视")
                .put("version", BuildConfig.VERSION_NAME))
            .put("instructions", INSTRUCTIONS)
    }

    private fun prompts(): JSONArray = JSONArray()
        .put(JSONObject().put("name", "watch").put("title", "在电视上播放")
            .put("description", "找到一部片子并在电视上播放（先查媒体库，再搜在线片源）")
            .put("arguments", JSONArray().put(JSONObject().put("name", "title").put("description", "片名，可以带「第几季第几集」").put("required", true))))
        .put(JSONObject().put("name", "whats_on").put("title", "电视在播什么")
            .put("description", "汇报电视当前的状态和播放进度"))

    private fun promptGet(params: JSONObject): JSONObject? {
        val args = params.optJSONObject("arguments") ?: JSONObject()
        val text = when (params.optString("name")) {
            "watch" -> "在电视上播放「${args.optString("title")}」。用 search_and_play；如果有多个候选或不确定是哪一部，" +
                "先用 search_library 和 search_videos 列出来问我。播放后用 get_playback 确认已经开始播放。"
            "whats_on" -> "用 get_status 和 get_playback 看一下电视现在在干什么：在哪个页面、在播什么、播到哪了、用的什么音轨和字幕，简短告诉我。"
            else -> return null
        }
        return JSONObject().put("messages", JSONArray().put(JSONObject().put("role", "user")
            .put("content", JSONObject().put("type", "text").put("text", text))))
    }

    /* ------------------------------------------------------------ 工具函数 */

    private fun originAllowed(origin: String, host: String?): Boolean {
        val o = origin.lowercase()
        if (o == "null") return false
        val oh = o.substringAfter("://").substringBefore('/')
        val ohName = oh.substringBefore(':')
        if (ohName == "localhost" || ohName == "127.0.0.1" || ohName == "[::1]") return true
        return host != null && oh == host.lowercase()
    }

    private fun corsHeaders(origin: String?): Map<String, String> =
        if (origin == null) emptyMap() else mapOf(
            "Access-Control-Allow-Origin" to origin,
            "Access-Control-Expose-Headers" to "Mcp-Session-Id",
            "Vary" to "Origin",
        )

    /** 比较口令时不因为前缀相同就提前返回 */
    private fun same(a: String, b: String): Boolean {
        if (a.isEmpty() || a.length != b.length) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
        return diff == 0
    }

    private fun rpcError(id: Any?, code: Int, msg: String): JSONObject =
        JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL)
            .put("error", JSONObject().put("code", code).put("message", msg))

    private fun json(status: Int, obj: JSONObject, headers: Map<String, String>) =
        Response(status, "application/json; charset=utf-8", obj.toString(), headers)
}

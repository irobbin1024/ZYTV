package com.zytv.client

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.hongguo.android.danmaku.Danmaku
import com.hongguo.android.danmaku.DanmakuSource
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.zip.Inflater

/**
 * B 站视频弹幕：整个分 P 的 XML 弹幕（list.so）一次拉下来，按权重屏蔽低质量弹幕后按时间排好。
 * 拉取在后台线程（[load]），[between] 在界面线程二分查找。
 */
internal class BiliVideoDanmaku(private val cid: Long, private val minWeight: Int) : DanmakuSource {
    @Volatile
    private var items: List<Danmaku> = emptyList()

    @Volatile
    var loaded = false
        private set

    /** 阻塞：拉取并解析（失败就没有弹幕，不影响播放） */
    fun load() {
        if (loaded) return
        items = runCatching { Bili.videoDanmaku(cid, minWeight) }.getOrDefault(emptyList())
        loaded = true
    }

    override fun between(fromMs: Long, toMs: Long): List<Danmaku> {
        val list = items
        if (fromMs >= toMs || list.isEmpty()) return emptyList()
        var lo = 0
        var hi = list.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (list[mid].offsetMs < fromMs) lo = mid + 1 else hi = mid
        }
        val out = ArrayList<Danmaku>()
        var i = lo
        while (i < list.size && list[i].offsetMs < toMs) {
            out += list[i]
            i++
        }
        return out
    }
}

/**
 * B 站直播弹幕：连上直播间的弹幕 WebSocket，收到的弹幕放进队列，DanmakuView 每帧取走；
 * 醒目留言（SC）通过 [onSuperChat] 交给界面显示。
 *
 * 协议：每个包 16 字节头（总长 4 / 头长 2 / 版本 2 / 操作码 4 / 序号 4）+ 正文。
 * 操作码 7 = 认证，2 = 心跳（30 秒一次），5 = 消息（版本 2 是 zlib 压缩的多个包）。
 */
internal class BiliLiveDanmaku(
    private val room: Long,
    /** 直播弹幕的「时间」：用单调时钟，和播放器的直播位置无关 */
    private val clock: () -> Long,
    private val onSuperChat: (SuperChat) -> Unit,
) : DanmakuSource {

    data class SuperChat(val user: String, val price: Int, val message: String, val color: Int, val seconds: Int)

    private val queue = ArrayList<Danmaku>()
    private val main = Handler(Looper.getMainLooper())
    private var socket: WebSocket? = null
    @Volatile
    private var closed = false
    private var seq = 1
    private var counter = 0L

    private val heartbeat = object : Runnable {
        override fun run() {
            if (closed) return
            socket?.send(packet(2, "[object Object]".toByteArray()))
            main.postDelayed(this, 30_000L)
        }
    }

    /** 阻塞：取弹幕服务器地址和令牌后连接（放后台线程） */
    fun start() {
        if (closed) return
        val info = runCatching { Bili.liveDanmuInfo(room) }.getOrNull() ?: return
        if (closed) return
        val auth = JSONObject()
            .put("uid", info.uid)
            .put("roomid", info.roomId)
            .put("protover", 2)
            .put("platform", "web")
            .put("type", 2)
            .put("key", info.token)
            .apply { if (info.buvid.isNotEmpty()) put("buvid", info.buvid) }
        val req = Request.Builder().url(info.url)
            .header("User-Agent", Bili.UA)
            .header("Origin", "https://live.bilibili.com")
            .header("Cookie", info.cookie)
            .build()
        socket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(packet(7, auth.toString().toByteArray()))
                main.post(heartbeat)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                runCatching { handle(bytes.toByteArray()) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                // 断了就 5 秒后重连（直播间可能很久）
                if (!closed) main.postDelayed({ if (!closed) Thread { start() }.start() }, 5_000L)
            }
        })
    }

    fun stop() {
        closed = true
        main.removeCallbacks(heartbeat)
        runCatching { socket?.close(1000, null) }
        socket = null
    }

    private fun packet(op: Int, body: ByteArray): ByteString {
        val buf = ByteBuffer.allocate(16 + body.size)
        buf.putInt(16 + body.size)
        buf.putShort(16)
        buf.putShort(1)
        buf.putInt(op)
        buf.putInt(seq++)
        buf.put(body)
        return buf.array().toByteString()
    }

    private fun handle(data: ByteArray) {
        var offset = 0
        while (offset + 16 <= data.size) {
            val buf = ByteBuffer.wrap(data, offset, data.size - offset)
            val len = buf.int
            val headLen = buf.short.toInt()
            val ver = buf.short.toInt()
            val op = buf.int
            if (len < 16 || offset + len > data.size) return
            val body = data.copyOfRange(offset + headLen, offset + len)
            if (op == 5) {
                when (ver) {
                    2 -> handle(inflate(body))
                    0, 1 -> message(String(body))
                }
            }
            offset += len
        }
    }

    private fun inflate(body: ByteArray): ByteArray {
        val inf = Inflater()
        inf.setInput(body)
        val out = ByteArrayOutputStream(body.size * 4)
        val buf = ByteArray(8192)
        while (!inf.finished()) {
            val n = inf.inflate(buf)
            if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
            out.write(buf, 0, n)
        }
        inf.end()
        return out.toByteArray()
    }

    private fun message(text: String) {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return
        val cmd = o.optString("cmd")
        when {
            cmd.startsWith("DANMU_MSG") -> {
                val info: JSONArray = o.optJSONArray("info") ?: return
                val content = info.optString(1)
                if (content.isBlank()) return
                val now = clock()
                synchronized(queue) {
                    // info[0] = [?, 模式, 字号, 颜色, …]
                    val meta = info.optJSONArray(0)
                    queue += Danmaku(
                        "live${counter++}", now, content, 0,
                        color = meta?.optInt(3, 0xFFFFFF) ?: 0xFFFFFF,
                        size = meta?.optInt(2, 25) ?: 25,
                        mode = meta?.optInt(1, 1) ?: 1,
                    )
                    // 刷屏时只留最新的 200 条
                    if (queue.size > 200) queue.subList(0, queue.size - 200).clear()
                }
            }
            cmd == "SUPER_CHAT_MESSAGE" -> {
                val d = o.optJSONObject("data") ?: return
                val color = runCatching { android.graphics.Color.parseColor(d.optString("background_bottom_color")) }.getOrDefault(0xFF2A60B2.toInt())
                val sc = SuperChat(
                    user = d.optJSONObject("user_info")?.optString("uname").orEmpty(),
                    price = d.optInt("price"),
                    message = d.optString("message"),
                    color = color,
                    seconds = d.optInt("time", 60),
                )
                main.post { if (!closed) onSuperChat(sc) }
            }
        }
    }

    /** 直播没有「偏移」：把队列里攒的弹幕全部交出去，锚在当前时间 */
    override fun between(fromMs: Long, toMs: Long): List<Danmaku> = synchronized(queue) {
        if (queue.isEmpty()) return emptyList()
        val out = queue.map { it.copy(offsetMs = toMs) }
        queue.clear()
        out
    }

    companion object {
        private val client: OkHttpClient by lazy {
            OkHttpClient.Builder().addInterceptor(RunLog.http("bili"))
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .build()
        }

        /** 直播弹幕的时钟：开机以来的毫秒数 */
        fun monotonicMs(): Long = SystemClock.elapsedRealtime()
    }
}

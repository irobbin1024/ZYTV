package com.zytv.client

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.EnumSet
import java.util.concurrent.TimeUnit

/**
 * 局域网发现：
 *   · 找设备：mDNS / Bonjour 的 _smb._tcp（群晖、威联通、极空间、macOS 文件共享都会广播；Windows 默认不广播）
 *   · 列共享：SMB 登录后走 IPC$ 上的 srvsvc 管道调 NetShareEnum（自己拼 DCE/RPC 包，不引额外依赖）
 */
object NetDiscovery {

    data class Host(val name: String, val host: String, val port: Int)

    /** 扫 [timeoutMs] 毫秒：每发现并解析出一台就回调一次（主线程），结束时回调 [onDone] */
    fun discover(ctx: Context, timeoutMs: Long, onFound: (Host) -> Unit, onDone: () -> Unit) {
        val main = Handler(Looper.getMainLooper())
        val nsd = ctx.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (nsd == null) {
            main.post(onDone)
            return
        }
        val queue = ArrayDeque<NsdServiceInfo>()
        val seen = HashSet<String>()
        var resolving = false
        var finished = false

        fun next() {
            if (resolving || finished) return
            val s = queue.removeFirstOrNull() ?: return
            resolving = true
            @Suppress("DEPRECATION")
            nsd.resolveService(s, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                    main.post { resolving = false; next() }
                }

                override fun onServiceResolved(info: NsdServiceInfo) {
                    @Suppress("DEPRECATION")
                    val ip = info.host?.hostAddress.orEmpty()
                    main.post {
                        resolving = false
                        if (ip.isNotEmpty() && !ip.contains(':') && seen.add(ip)) {
                            onFound(Host(info.serviceName, ip, info.port))
                        }
                        next()
                    }
                }
            })
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                main.post { if (!finished) { finished = true; onDone() } }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onServiceFound(info: NsdServiceInfo) {
                main.post { queue.addLast(info); next() }
            }
            override fun onServiceLost(info: NsdServiceInfo) = Unit
        }
        try {
            nsd.discoverServices("_smb._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            main.post(onDone)
            return
        }
        main.postDelayed({
            if (finished) return@postDelayed
            finished = true
            runCatching { nsd.stopServiceDiscovery(listener) }
            onDone()
        }, timeoutMs)
    }

    /* ---------------------------------------------------------------- SMB 共享列表 */

    /** 列出 SMB 服务器上的文件共享（去掉 IPC$、C$ 这类隐藏 / 管理共享）。阻塞 */
    fun listShares(host: String, port: Int, user: String, password: String, domain: String): List<String> {
        val client = com.hierynomus.smbj.SMBClient(
            com.hierynomus.smbj.SmbConfig.builder()
                .withTimeout(15, TimeUnit.SECONDS)
                .withSecurityProvider(com.hierynomus.security.bc.BCSecurityProvider())
                .build(),
        )
        try {
            val conn = client.connect(host, if (port > 0) port else 445)
            try {
                val auth = if (user.isEmpty()) com.hierynomus.smbj.auth.AuthenticationContext.guest()
                else com.hierynomus.smbj.auth.AuthenticationContext(user, password.toCharArray(), domain.ifEmpty { null })
                val session = conn.authenticate(auth)
                val ipc = session.connectShare("IPC$") as? com.hierynomus.smbj.share.PipeShare
                    ?: throw IOException("服务器不支持列出共享")
                val pipe = ipc.open(
                    "srvsvc",
                    com.hierynomus.mssmb2.SMB2ImpersonationLevel.Impersonation,
                    EnumSet.of(com.hierynomus.msdtyp.AccessMask.MAXIMUM_ALLOWED),
                    null,
                    EnumSet.of(com.hierynomus.mssmb2.SMB2ShareAccess.FILE_SHARE_READ, com.hierynomus.mssmb2.SMB2ShareAccess.FILE_SHARE_WRITE),
                    com.hierynomus.mssmb2.SMB2CreateDisposition.FILE_OPEN,
                    null,
                )
                try {
                    val ack = pipe.transact(bindPdu())
                    if (ack.size < 3 || ack[2].toInt() != 12) throw IOException("服务器拒绝了共享列表请求")
                    val resp = pipe.transact(requestPdu(host))
                    return parseShares(resp)
                } finally {
                    runCatching { pipe.close() }
                    runCatching { ipc.close() }
                    runCatching { session.close() }
                }
            } finally {
                runCatching { conn.close() }
            }
        } finally {
            runCatching { client.close() }
        }
    }

    private fun le(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    /** srvsvc 4b324fc8-1670-01d3-1278-5a47bf6ee188 v3.0 / NDR 8a885d04-1ceb-11c9-9fe8-08002b104860 v2 */
    private val SRVSVC = byteArrayOf(
        0xc8.toByte(), 0x4f, 0x32, 0x4b, 0x70, 0x16, 0xd3.toByte(), 0x01,
        0x12, 0x78, 0x5a, 0x47, 0xbf.toByte(), 0x6e, 0xe1.toByte(), 0x88.toByte(),
    )
    private val NDR = byteArrayOf(
        0x04, 0x5d, 0x88.toByte(), 0x8a.toByte(), 0xeb.toByte(), 0x1c, 0xc9.toByte(), 0x11,
        0x9f.toByte(), 0xe8.toByte(), 0x08, 0x00, 0x2b, 0x10, 0x48, 0x60,
    )

    private fun header(b: ByteBuffer, type: Int, len: Int, callId: Int) {
        b.put(5).put(0).put(type.toByte()).put(3)
        b.put(0x10).put(0).put(0).put(0)
        b.putShort(len.toShort()).putShort(0).putInt(callId)
    }

    private fun bindPdu(): ByteArray {
        val b = le(72)
        header(b, 11, 72, 1)
        b.putShort(4280).putShort(4280).putInt(0)
        b.put(1).put(0).put(0).put(0)
        b.putShort(0).put(1).put(0)
        b.put(SRVSVC).putShort(3).putShort(0)
        b.put(NDR).putInt(2)
        return b.array()
    }

    private fun requestPdu(host: String): ByteArray {
        val stub = ByteArrayOutputStream()
        fun u32(v: Int) {
            val x = le(4).putInt(v).array()
            stub.write(x)
        }
        // ServerName：[unique] wchar_t*
        val name = "\\\\$host"
        val n = name.length + 1
        u32(0x00020000); u32(n); u32(0); u32(n)
        stub.write((name + "\u0000").toByteArray(Charsets.UTF_16LE))
        while (stub.size() % 4 != 0) stub.write(0)
        // InfoStruct：Level 1，SHARE_INFO_1_CONTAINER { 0, NULL }
        u32(1); u32(1); u32(0x00020004); u32(0); u32(0)
        // PreferedMaximumLength、ResumeHandle
        u32(-1); u32(0x00020008); u32(0)
        val s = stub.toByteArray()
        val len = 24 + s.size
        val b = le(len)
        header(b, 0, len, 2)
        b.putInt(s.size).putShort(0).putShort(15)
        b.put(s)
        return b.array()
    }

    private fun parseShares(resp: ByteArray): List<String> {
        if (resp.size < 24 || resp[2].toInt() != 2) throw IOException("共享列表返回格式不对")
        val b = ByteBuffer.wrap(resp).order(ByteOrder.LITTLE_ENDIAN)
        b.position(24)
        b.int // level
        b.int // switch
        b.int // container ptr
        val count = b.int
        b.int // buffer ptr
        val max = b.int
        val n = minOf(count, max, 500)
        data class E(val namePtr: Int, val type: Int, val remarkPtr: Int)
        val entries = (0 until n).map { E(b.int, b.int, b.int) }
        fun str(): String {
            val mx = b.int
            b.int // offset
            val actual = b.int
            if (actual < 0 || actual > mx || actual > 4096) throw IOException("bad string")
            val chars = ByteArray(actual * 2)
            b.get(chars)
            if ((actual * 2) % 4 != 0) b.position(b.position() + (4 - (actual * 2) % 4))
            return String(chars, Charsets.UTF_16LE).trimEnd('\u0000')
        }
        val out = ArrayList<String>()
        try {
            for (e in entries) {
                val name = if (e.namePtr != 0) str() else ""
                if (e.remarkPtr != 0) str()
                val special = (e.type.toLong() and 0x80000000L) != 0L
                if (name.isNotEmpty() && (e.type and 0xFFFF) == 0 && !special && !name.endsWith("$")) out += name
            }
        } catch (e: Exception) {
            // 响应被截断（共享特别多）：已经解析出来的先用上
        }
        return out
    }
}

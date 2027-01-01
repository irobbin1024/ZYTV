package com.zytv.client

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 局域网 / 网络共享：SMB、WebDAV、FTP（含 FTPS）、SFTP。
 *
 * 每种协议实现同一个 [RemoteFs]：列目录、从任意偏移读文件、读小文件（nfo / 海报 / 字幕）。
 * 播放器用伪地址 `nas://<共享 id>/<路径>`，由 [NasDataSource] 在加载线程里打开，
 * 所以拖动进度就是「从新的偏移重新读」，四种协议都支持。
 *
 * AFP 没做：安卓上没有可用的实现，苹果自己也已弃用（macOS 文件共享只走 SMB）。
 *
 * 夸克网盘也实现成一个 [RemoteFs]（协议 quark，固定 id [NetFs.QUARK_ID]），好让夸克页用同一套
 * 扫描 / 刮削 / Infuse 式界面；它的数据只在夸克页出现，不进「媒体库」。
 */
data class NetShare(
    val id: String,
    /** smb / webdav / ftp / sftp */
    val protocol: String,
    val name: String,
    val host: String,
    /** 0 = 协议默认端口 */
    val port: Int = 0,
    /** SMB：共享名（比如 video）；WebDAV / FTP / SFTP：起始目录（可空） */
    val share: String = "",
    val user: String = "",
    val password: String = "",
    val domain: String = "",
    /** WebDAV 用 https；FTP 用 FTPS（显式 TLS） */
    val secure: Boolean = false,
) {
    val isQuark: Boolean get() = protocol == "quark"

    val defaultPort: Int
        get() = when (protocol) {
            "smb" -> 445
            "webdav" -> if (secure) 443 else 80
            "ftp" -> 21
            "sftp" -> 22
            else -> 0
        }
    val realPort: Int get() = if (port > 0) port else defaultPort

    val protocolLabel: String
        get() = when (protocol) {
            "smb" -> "SMB"
            "webdav" -> if (secure) "WebDAV (HTTPS)" else "WebDAV"
            "ftp" -> if (secure) "FTPS" else "FTP"
            "sftp" -> "SFTP"
            "quark" -> "夸克网盘"
            else -> protocol.uppercase()
        }

    /** 给人看的地址：smb://192.168.1.2/video */
    val display: String
        get() {
            if (isQuark) return "夸克网盘"
            val scheme = when (protocol) {
                "webdav" -> if (secure) "https" else "http"
                "ftp" -> if (secure) "ftps" else "ftp"
                else -> protocol
            }
            val p = if (port > 0 && port != defaultPort) ":$port" else ""
            val tail = share.trim('/').let { if (it.isEmpty()) "" else "/$it" }
            return "$scheme://$host$p$tail"
        }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("protocol", protocol).put("name", name).put("host", host).put("port", port)
        .put("share", share).put("user", user).put("password", password).put("domain", domain).put("secure", secure)

    companion object {
        fun fromJson(o: JSONObject): NetShare? {
            val id = o.optString("id")
            val host = o.optString("host")
            if (id.isEmpty() || host.isEmpty()) return null
            return NetShare(
                id = id,
                protocol = o.optString("protocol", "smb"),
                name = o.optString("name"),
                host = host,
                port = o.optInt("port", 0),
                share = o.optString("share"),
                user = o.optString("user"),
                password = o.optString("password"),
                domain = o.optString("domain"),
                secure = o.optBoolean("secure", false),
            )
        }
    }
}

data class NetEntry(
    val name: String,
    /** 相对共享根的路径，以 / 分隔，不以 / 开头 */
    val path: String,
    val isDir: Boolean,
    val size: Long,
    val mtime: Long,
    /** 夸克：文件 fid（播放走 quark:// 地址）；其它协议为空 */
    val id: String = "",
)

interface RemoteFs : Closeable {
    /** 列目录（不含 . 和 ..）；path 为空 = 共享根 */
    fun list(path: String): List<NetEntry>

    /** 从 offset 开始读；调用方负责关闭 */
    fun open(path: String, offset: Long): InputStream

    fun size(path: String): Long

    /** 读一个小文件（nfo / 字幕 / 海报），超过 max 字节返回 null */
    fun readBytes(path: String, max: Int = 12 * 1024 * 1024): ByteArray? = try {
        if (size(path) > max) null else open(path, 0).use { it.readBytes() }
    } catch (e: Exception) {
        null
    }
}

object NetFs {
    const val SCHEME = "nas"
    const val QUARK_ID = "quark"

    private var prefs: Prefs? = null
    private var app: Context? = null
    private val pool = ConcurrentHashMap<String, RemoteFs>()

    /**
     * 共享列表存在主设置里（lib_shares），手机 ⇄ 电视会同步；密码用 [Secrets] 加密后再存。
     * 旧版本存在单独的 netshares 文件里：第一次启动时搬过来。
     */
    fun init(ctx: Context) {
        if (app == null) app = ctx.applicationContext
        if (prefs != null) return
        val p = Prefs(ctx.applicationContext)
        prefs = p
        if (p.libShares.isEmpty()) {
            val old = ctx.applicationContext.getSharedPreferences("netshares", Context.MODE_PRIVATE)
            val list = old.getString("list", "").orEmpty()
            if (list.isNotEmpty() && list != "[]") {
                p.libShares = Secrets.mapSharePasswords(list) { Secrets.encrypt(it) }
                old.edit().clear().apply()
            }
        }
    }

    /** 夸克网盘这个「共享」：登录后自动有 */
    fun ensureQuarkShare(): NetShare {
        share(QUARK_ID)?.let { return it }
        val s = NetShare(id = QUARK_ID, protocol = "quark", name = "夸克网盘", host = "pan.quark.cn")
        saveShare(s)
        return s
    }

    /** 媒体库里列出的共享（不含夸克） */
    fun userShares(): List<NetShare> = shares().filter { !it.isQuark }

    /* ---------------------------------------------------------------- 共享列表 */

    fun shares(): List<NetShare> {
        val p = prefs ?: return emptyList()
        val arr = runCatching { JSONArray(p.libShares.ifEmpty { "[]" }) }.getOrDefault(JSONArray())
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let(NetShare::fromJson)?.let { s -> s.copy(password = Secrets.decrypt(s.password)) }
        }
    }

    fun share(id: String): NetShare? = shares().firstOrNull { it.id == id }

    fun saveShare(s: NetShare) {
        val list = shares().filter { it.id != s.id } + s
        writeShares(list)
        drop(s.id)
    }

    fun removeShare(id: String) {
        writeShares(shares().filter { it.id != id })
        drop(id)
    }

    private fun writeShares(list: List<NetShare>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.copy(password = Secrets.encrypt(it.password)).toJson()) }
        prefs?.libShares = arr.toString()
    }

    /** 同步把共享改了（手机 ⇄ 电视）：已建立的连接全部作废，下次用新配置重连 */
    fun dropAll() {
        pool.keys.toList().forEach { drop(it) }
    }

    fun newId(): String = java.util.UUID.randomUUID().toString().replace("-", "").take(10)

    /* ---------------------------------------------------------------- 连接池 */

    /** 取（或建立）这个共享的连接。阻塞，放后台线程 */
    fun fs(id: String): RemoteFs {
        pool[id]?.let { return it }
        val s = share(id) ?: throw IOException("共享不存在（可能已被删除）")
        return synchronized(this) {
            pool[id] ?: connect(s).also { pool[id] = it }
        }
    }

    /** 用一份还没保存的配置试连：成功返回根目录内容 */
    fun test(s: NetShare): List<NetEntry> = connect(s).use { it.list("") }

    fun connect(s: NetShare): RemoteFs = when (s.protocol) {
        "smb" -> SmbFs(s)
        "webdav" -> WebDavFs(s)
        "ftp" -> FtpFs(s)
        "sftp" -> SftpFs(s)
        "quark" -> {
            app?.let { Quark.init(it) }
            if (!Quark.loggedIn) throw IOException("夸克网盘还没登录")
            QuarkFs()
        }
        else -> throw IOException("不支持的协议：${s.protocol}")
    }

    /** 连接断了（NAS 休眠、换网络）：丢掉旧连接，下次重新连 */
    fun drop(id: String) {
        pool.remove(id)?.let { runCatching { it.close() } }
    }

    /** 带一次自动重连 */
    fun <T> withFs(id: String, block: (RemoteFs) -> T): T = try {
        block(fs(id))
    } catch (e: Exception) {
        drop(id)
        block(fs(id))
    }

    /* ---------------------------------------------------------------- 伪地址 */

    fun uri(shareId: String, path: String): String =
        "$SCHEME://$shareId/" + path.trim('/').split('/').joinToString("/") { enc(it) }

    fun isNas(url: String): Boolean = url.startsWith("$SCHEME://")

    /** nas://id/a/b.mkv → (id, "a/b.mkv") */
    fun parse(url: String): Pair<String, String>? {
        if (!isNas(url)) return null
        val rest = url.removePrefix("$SCHEME://")
        val slash = rest.indexOf('/')
        if (slash <= 0) return null
        val id = rest.substring(0, slash)
        val path = rest.substring(slash + 1).split('/').joinToString("/") { dec(it) }
        return id to path
    }

    fun readBytes(url: String, max: Int = 12 * 1024 * 1024): ByteArray? {
        val (id, path) = parse(url) ?: return null
        return runCatching { withFs(id) { it.readBytes(path, max) } }.getOrNull()
    }

    fun readText(url: String): String? = readBytes(url, 2 * 1024 * 1024)?.let { decodeText(it) }

    /** 字幕 / nfo 常见 GBK：UTF-8 解不干净就按 GB18030 */
    fun decodeText(b: ByteArray): String {
        if (b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte()) {
            return String(b, 3, b.size - 3, Charsets.UTF_8)
        }
        if (b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte()) return String(b, Charsets.UTF_16LE)
        if (b.size >= 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()) return String(b, Charsets.UTF_16BE)
        val dec = Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        return try {
            dec.decode(java.nio.ByteBuffer.wrap(b)).toString()
        } catch (e: java.nio.charset.CharacterCodingException) {
            String(b, charset("GB18030"))
        }
    }

    fun parentOf(path: String): String = path.trim('/').substringBeforeLast('/', "")

    fun join(dir: String, name: String): String = if (dir.isEmpty()) name else "${dir.trimEnd('/')}/$name"

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    private fun dec(s: String): String = URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")

    /** 给人看的错误原因 */
    fun describe(e: Throwable): String {
        val msg = e.message.orEmpty()
        return when {
            e is java.net.UnknownHostException -> "找不到主机，检查地址"
            e is java.net.ConnectException || msg.contains("ECONNREFUSED") || msg.contains("Connection refused") ->
                "连不上（端口没开或协议选错了）"
            e is java.net.SocketTimeoutException || msg.contains("timed out", true) -> "连接超时（NAS 可能在休眠，或不在同一网络）"
            msg.contains("STATUS_LOGON_FAILURE") || msg.contains("Auth fail", true) || msg.contains("530") ||
                msg.contains("401") -> "用户名或密码不对"
            msg.contains("STATUS_BAD_NETWORK_NAME") -> "共享名不对（SMB 要填共享文件夹名，比如 video）"
            msg.contains("STATUS_ACCESS_DENIED") || msg.contains("403") -> "没有访问权限"
            msg.contains("STATUS_OBJECT_NAME_NOT_FOUND") || msg.contains("STATUS_OBJECT_PATH_NOT_FOUND") ||
                msg.contains("404") -> "路径不存在"
            else -> msg.ifEmpty { e.javaClass.simpleName }
        }
    }
}

/* ======================================================================== SMB */

/** SMB 2/3（smbj）。共享名在 [NetShare.share]，路径相对共享根 */
private class SmbFs(private val s: NetShare) : RemoteFs {
    private val client = com.hierynomus.smbj.SMBClient(
        com.hierynomus.smbj.SmbConfig.builder()
            .withTimeout(30, TimeUnit.SECONDS)
            .withSoTimeout(45, TimeUnit.SECONDS)
            .withMultiProtocolNegotiate(true)
            .withDfsEnabled(false)
            // 安卓自带的加密库没有 NTLM 要用的 MD4 等算法：用 smbj 带的 BouncyCastle 实现
            .withSecurityProvider(com.hierynomus.security.bc.BCSecurityProvider())
            .build(),
    )
    private val connection: com.hierynomus.smbj.connection.Connection
    private val session: com.hierynomus.smbj.session.Session
    private val disk: com.hierynomus.smbj.share.DiskShare

    init {
        val shareName = s.share.trim('/', '\\').substringBefore('/').substringBefore('\\')
        if (shareName.isEmpty()) throw IOException("SMB 需要填共享名（比如 video）")
        connection = client.connect(s.host, s.realPort)
        val auth = when {
            s.user.isEmpty() -> com.hierynomus.smbj.auth.AuthenticationContext.guest()
            else -> com.hierynomus.smbj.auth.AuthenticationContext(s.user, s.password.toCharArray(), s.domain.ifEmpty { null })
        }
        session = connection.authenticate(auth)
        disk = session.connectShare(shareName) as? com.hierynomus.smbj.share.DiskShare
            ?: throw IOException("「$shareName」不是文件共享")
    }

    /** 共享名后面还可以带子目录（video/电影），统一拼在路径前面 */
    private val basePath: String = s.share.trim('/', '\\').replace('\\', '/').substringAfter('/', "")

    private fun p(path: String): String =
        NetFs.join(basePath, path.trim('/')).trim('/').replace('/', '\\')

    override fun list(path: String): List<NetEntry> = disk.list(p(path)).mapNotNull { f ->
        val name = f.fileName
        if (name == "." || name == "..") return@mapNotNull null
        val dir = (f.fileAttributes and 0x10L) != 0L
        val hidden = (f.fileAttributes and 0x2L) != 0L
        if (hidden && name.startsWith(".")) return@mapNotNull null
        NetEntry(name, NetFs.join(path.trim('/'), name), dir, f.endOfFile, f.lastWriteTime.toEpochMillis())
    }

    override fun size(path: String): Long = disk.getFileInformation(p(path)).standardInformation.endOfFile

    override fun open(path: String, offset: Long): InputStream {
        val f = disk.openFile(
            p(path),
            EnumSet.of(com.hierynomus.msdtyp.AccessMask.GENERIC_READ),
            null,
            com.hierynomus.mssmb2.SMB2ShareAccess.ALL,
            com.hierynomus.mssmb2.SMB2CreateDisposition.FILE_OPEN,
            null,
        )
        return SmbInput(f, offset)
    }

    override fun close() {
        runCatching { disk.close() }
        runCatching { session.close() }
        runCatching { connection.close() }
        runCatching { client.close() }
    }

    /** 按偏移读的流：每次向 NAS 要一大块（1 MB），解复用器的小读取从缓冲里取，不会一字节一个来回 */
    private class SmbInput(private val f: com.hierynomus.smbj.share.File, start: Long) : InputStream() {
        private var pos = start
        private val buf = ByteArray(1 shl 20)
        private var bufLen = 0
        private var bufPos = 0
        private var eof = false

        private fun fill(): Boolean {
            if (eof) return false
            var got = 0
            while (got < buf.size) {
                val n = f.read(buf, pos + got, got, buf.size - got)
                if (n <= 0) break
                got += n
                // 一次读回来不足一块就先交出去，别为凑满再等一个来回
                if (got > 0) break
            }
            if (got <= 0) {
                eof = true
                return false
            }
            pos += got
            bufLen = got
            bufPos = 0
            return true
        }

        override fun read(): Int {
            if (bufPos >= bufLen && !fill()) return -1
            return buf[bufPos++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (bufPos >= bufLen && !fill()) return -1
            val n = minOf(len, bufLen - bufPos)
            System.arraycopy(buf, bufPos, b, off, n)
            bufPos += n
            return n
        }

        override fun close() {
            runCatching { f.close() }
        }
    }
}

/* ===================================================================== WebDAV */

private class WebDavFs(private val s: NetShare) : RemoteFs {
    private val http = OkHttpClient.Builder().addInterceptor(RunLog.http("webdav", quiet = true))
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
    private val base: String = run {
        val scheme = if (s.secure) "https" else "http"
        val port = if (s.port > 0 && s.port != s.defaultPort) ":${s.port}" else ""
        val root = s.share.trim('/').split('/').filter { it.isNotEmpty() }.joinToString("/") { enc(it) }
        "$scheme://${s.host}$port/" + if (root.isEmpty()) "" else "$root/"
    }
    private val basePathDecoded: String = Uri.parse(base).path.orEmpty()

    private fun url(path: String): String =
        base + path.trim('/').split('/').filter { it.isNotEmpty() }.joinToString("/") { enc(it) }

    private fun req(u: String): Request.Builder = Request.Builder().url(u).apply {
        header("User-Agent", "ZYTV-Android")
        if (s.user.isNotEmpty()) header("Authorization", Credentials.basic(s.user, s.password, Charsets.UTF_8))
    }

    override fun list(path: String): List<NetEntry> {
        val dirUrl = url(path).let { if (it.endsWith("/")) it else "$it/" }
        val body = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/><d:getlastmodified/></d:prop></d:propfind>"""
        val r = req(dirUrl).header("Depth", "1")
            .method("PROPFIND", body.toRequestBody("application/xml; charset=utf-8".toMediaType())).build()
        val xml = http.newCall(r).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            resp.body?.string().orEmpty()
        }
        val selfPath = Uri.parse(dirUrl).path.orEmpty().trimEnd('/')
        return parseMultistatus(xml).mapNotNull { (href, isDir, size, mtime) ->
            val hp = (Uri.parse(href).path ?: href).trimEnd('/')
            if (hp == selfPath || hp.isEmpty()) return@mapNotNull null
            val name = hp.substringAfterLast('/')
            if (name.isEmpty() || name.startsWith(".")) return@mapNotNull null
            NetEntry(name, NetFs.join(path.trim('/'), name), isDir, size, mtime)
        }
    }

    private data class Prop(val href: String, val dir: Boolean, val size: Long, val mtime: Long)

    private fun parseMultistatus(xml: String): List<Prop> {
        val out = ArrayList<Prop>()
        val p = android.util.Xml.newPullParser()
        p.setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        p.setInput(java.io.StringReader(xml))
        var href = ""
        var dir = false
        var size = 0L
        var mtime = 0L
        var tag = ""
        var ev = p.eventType
        while (ev != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            when (ev) {
                org.xmlpull.v1.XmlPullParser.START_TAG -> {
                    tag = p.name.substringAfter(':').lowercase()
                    when (tag) {
                        "response" -> { href = ""; dir = false; size = 0L; mtime = 0L }
                        "collection" -> dir = true
                    }
                }
                org.xmlpull.v1.XmlPullParser.TEXT -> {
                    val t = p.text.orEmpty().trim()
                    if (t.isNotEmpty()) when (tag) {
                        "href" -> href = t
                        "getcontentlength" -> size = t.toLongOrNull() ?: 0L
                        "getlastmodified" -> mtime = runCatching {
                            java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US).parse(t)?.time
                        }.getOrNull() ?: 0L
                    }
                }
                org.xmlpull.v1.XmlPullParser.END_TAG -> {
                    val name = p.name.substringAfter(':').lowercase()
                    if (name == "response" && href.isNotEmpty()) out += Prop(href, dir, size, mtime)
                    tag = ""
                }
            }
            ev = p.next()
        }
        return out
    }

    override fun size(path: String): Long {
        val r = req(url(path)).head().build()
        http.newCall(r).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            return resp.header("Content-Length")?.toLongOrNull() ?: -1L
        }
    }

    override fun open(path: String, offset: Long): InputStream {
        val b = req(url(path))
        if (offset > 0) b.header("Range", "bytes=$offset-")
        val resp = http.newCall(b.build()).execute()
        if (!resp.isSuccessful) {
            resp.close()
            throw IOException("HTTP ${resp.code}")
        }
        val stream = resp.body?.byteStream() ?: run { resp.close(); throw IOException("空响应") }
        // 服务器不支持 Range（返回 200 整个文件）：手动跳过
        if (offset > 0 && resp.code == 200) {
            var left = offset
            while (left > 0) {
                val n = stream.skip(left)
                if (n <= 0) break
                left -= n
            }
        }
        return object : InputStream() {
            override fun read(): Int = stream.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = stream.read(b, off, len)
            override fun close() {
                runCatching { stream.close() }
                resp.close()
            }
        }
    }

    override fun close() {
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private fun enc(x: String) = URLEncoder.encode(x, "UTF-8").replace("+", "%20")
}

/* ======================================================================== FTP */

/**
 * FTP 一条控制连接同一时间只能传一个文件：列目录用一条常驻连接（加锁），
 * 每次打开文件单独建一条连接（播放器拖动时会关掉旧的、开新的）。
 */
private class FtpFs(private val s: NetShare) : RemoteFs {
    private val lock = Any()
    private var ctl: org.apache.commons.net.ftp.FTPClient = login()
    private val root = "/" + s.share.trim('/')

    private fun login(): org.apache.commons.net.ftp.FTPClient {
        val c = if (s.secure) org.apache.commons.net.ftp.FTPSClient(false) else org.apache.commons.net.ftp.FTPClient()
        c.controlEncoding = "UTF-8"
        c.connectTimeout = 15_000
        c.setDefaultTimeout(30_000)
        c.connect(s.host, s.realPort)
        if (!org.apache.commons.net.ftp.FTPReply.isPositiveCompletion(c.replyCode)) {
            runCatching { c.disconnect() }
            throw IOException("FTP 服务器拒绝连接（${c.replyCode}）")
        }
        if (c is org.apache.commons.net.ftp.FTPSClient) {
            c.execPBSZ(0)
            c.execPROT("P")
        }
        val ok = if (s.user.isEmpty()) c.login("anonymous", "zytv@") else c.login(s.user, s.password)
        if (!ok) {
            runCatching { c.disconnect() }
            throw IOException("530 用户名或密码不对")
        }
        // 支持 UTF-8 的服务器打开它，中文文件名才不乱码
        runCatching { c.sendCommand("OPTS UTF8 ON") }
        c.enterLocalPassiveMode()
        c.setFileType(org.apache.commons.net.ftp.FTP.BINARY_FILE_TYPE)
        c.soTimeout = 60_000
        return c
    }

    private fun p(path: String): String = NetFs.join(root.trimEnd('/'), path.trim('/')).ifEmpty { "/" }

    private fun <T> ctl(block: (org.apache.commons.net.ftp.FTPClient) -> T): T = synchronized(lock) {
        try {
            if (!ctl.isConnected) ctl = login()
            block(ctl)
        } catch (e: IOException) {
            runCatching { ctl.disconnect() }
            ctl = login()
            block(ctl)
        }
    }

    override fun list(path: String): List<NetEntry> = ctl { c ->
        c.listFiles(p(path)).orEmpty().mapNotNull { f ->
            val name = f?.name ?: return@mapNotNull null
            if (name == "." || name == ".." || name.startsWith(".")) return@mapNotNull null
            NetEntry(name, NetFs.join(path.trim('/'), name), f.isDirectory, f.size, f.timestamp?.timeInMillis ?: 0L)
        }
    }

    override fun size(path: String): Long = ctl { c ->
        runCatching { c.mlistFile(p(path))?.size }.getOrNull()
            ?: c.listFiles(p(path)).orEmpty().firstOrNull()?.size
            ?: -1L
    }

    override fun open(path: String, offset: Long): InputStream {
        val c = login()
        if (offset > 0) c.restartOffset = offset
        val stream = c.retrieveFileStream(p(path)) ?: run {
            val code = c.replyCode
            runCatching { c.disconnect() }
            throw IOException("FTP 打开文件失败（$code）")
        }
        return object : InputStream() {
            override fun read(): Int = stream.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = stream.read(b, off, len)
            override fun close() {
                runCatching { stream.close() }
                // 中途关闭时服务器会回 426，忽略即可；直接断开这条连接
                runCatching { c.abort() }
                runCatching { c.disconnect() }
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            runCatching { ctl.logout() }
            runCatching { ctl.disconnect() }
        }
    }
}

/* ======================================================================= SFTP */

private class SftpFs(private val s: NetShare) : RemoteFs {
    private val session: com.jcraft.jsch.Session = com.jcraft.jsch.JSch().getSession(s.user, s.host, s.realPort).apply {
        setPassword(s.password)
        setConfig("StrictHostKeyChecking", "no")
        setConfig("PreferredAuthentications", "password,keyboard-interactive")
        setServerAliveInterval(30_000)
        connect(15_000)
    }
    private val lock = Any()
    private var ctl: com.jcraft.jsch.ChannelSftp = channel()
    private val root = "/" + s.share.trim('/')

    private fun channel(): com.jcraft.jsch.ChannelSftp =
        (session.openChannel("sftp") as com.jcraft.jsch.ChannelSftp).apply { connect(15_000) }

    private fun p(path: String): String = NetFs.join(root.trimEnd('/'), path.trim('/')).ifEmpty { "/" }

    private fun <T> ctl(block: (com.jcraft.jsch.ChannelSftp) -> T): T = synchronized(lock) {
        if (!ctl.isConnected) ctl = channel()
        block(ctl)
    }

    override fun list(path: String): List<NetEntry> = ctl { c ->
        c.ls(p(path)).mapNotNull { any ->
            val e = any as? com.jcraft.jsch.ChannelSftp.LsEntry ?: return@mapNotNull null
            val name = e.filename
            if (name == "." || name == ".." || name.startsWith(".")) return@mapNotNull null
            NetEntry(name, NetFs.join(path.trim('/'), name), e.attrs.isDir, e.attrs.size, e.attrs.getMTime() * 1000L)
        }
    }

    override fun size(path: String): Long = ctl { it.stat(p(path)).size }

    override fun open(path: String, offset: Long): InputStream {
        // 每个流一个通道：播放器读视频的同时，媒体库还能继续列目录
        val ch = channel()
        val stream = try {
            ch.get(p(path), null, offset)
        } catch (e: Exception) {
            runCatching { ch.disconnect() }
            throw IOException(e.message, e)
        }
        return object : InputStream() {
            override fun read(): Int = stream.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = stream.read(b, off, len)
            override fun close() {
                runCatching { stream.close() }
                runCatching { ch.disconnect() }
            }
        }
    }

    override fun close() {
        runCatching { ctl.disconnect() }
        runCatching { session.disconnect() }
    }
}

/* ====================================================================== 夸克 */

/**
 * 夸克网盘按路径访问：列目录时把「路径 → fid」记下来，打开文件时用 fid 换原画直链、带 Range 读。
 * 视频本身播放走 quark:// 地址（播放器里有直链过期重取、转码兜底），这里主要给扫描读 nfo / 海报 / 字幕用。
 */
private class QuarkFs : RemoteFs {
    private val fids = ConcurrentHashMap<String, String>().apply { put("", "0") }
    private val sizes = ConcurrentHashMap<String, Long>()
    private val http = OkHttpClient.Builder().addInterceptor(RunLog.http("quark", quiet = true))
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun fid(path: String): String {
        val p = path.trim('/')
        fids[p]?.let { return it }
        // 没列过父目录：从上往下逐级列
        val parent = NetFs.parentOf(p)
        if (!fids.containsKey(parent)) fid(parent)
        list(parent)
        return fids[p] ?: throw IOException("夸克网盘里找不到：/$p")
    }

    override fun list(path: String): List<NetEntry> {
        val p = path.trim('/')
        return Quark.api.list(fid(p)).map { f ->
            val cp = NetFs.join(p, f.name)
            fids[cp] = f.fid
            if (!f.dir) sizes[cp] = f.size
            NetEntry(f.name, cp, f.dir, f.size, f.updatedAt, f.fid)
        }
    }

    override fun size(path: String): Long {
        val p = path.trim('/')
        sizes[p]?.let { return it }
        list(NetFs.parentOf(p))
        return sizes[p] ?: -1L
    }

    override fun open(path: String, offset: Long): InputStream {
        val id = fid(path)
        var lastError: IOException? = null
        repeat(2) { attempt ->
            if (attempt > 0) Quark.evict(id)
            val b = Request.Builder().url(Quark.playUrl(id))
            Quark.headers().forEach { (k, v) -> b.header(k, v) }
            if (offset > 0) b.header("Range", "bytes=$offset-")
            val resp = http.newCall(b.build()).execute()
            if (resp.isSuccessful) {
                val stream = resp.body?.byteStream() ?: run { resp.close(); throw IOException("空响应") }
                return object : InputStream() {
                    override fun read(): Int = stream.read()
                    override fun read(b: ByteArray, off: Int, len: Int): Int = stream.read(b, off, len)
                    override fun close() {
                        runCatching { stream.close() }
                        resp.close()
                    }
                }
            }
            lastError = IOException("HTTP ${resp.code}")
            resp.close()
        }
        throw lastError ?: IOException("夸克读取失败")
    }

    override fun close() {
        http.connectionPool.evictAll()
    }
}

/* ================================================================ 播放数据源 */

/** `nas://` 地址的数据源：从 Media3 要求的偏移开始读，拖动进度 = 重新打开 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class NasDataSource : BaseDataSource(true) {
    private var uri: Uri? = null
    private var stream: InputStream? = null
    private var remaining = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val url = dataSpec.uri.toString()
        // 蓝光 ISO 里的文件：nas://共享/镜像.iso!/BDMV/STREAM/00800.m2ts
        val iso = UdfIso.parse(url)
        val (id, path) = if (iso != null) iso.first to iso.second else NetFs.parse(url) ?: throw IOException("网络共享地址无效")
        val (total, s) = try {
            if (iso != null) {
                try {
                    UdfIso.cached(iso.first, iso.second).let { u -> u.size(iso.third) to u.open(iso.third, dataSpec.position) }
                } catch (e: Exception) {
                    // 连接断了：重新连、重新解析镜像，再试一次
                    UdfIso.evict(iso.first)
                    NetFs.drop(iso.first)
                    UdfIso.cached(iso.first, iso.second).let { u -> u.size(iso.third) to u.open(iso.third, dataSpec.position) }
                }
            } else NetFs.withFs(id) { fs -> fs.size(path) to fs.open(path, dataSpec.position) }
        } catch (e: IOException) {
            throw IOException(NetFs.describe(e), e)
        } catch (e: Exception) {
            throw IOException(NetFs.describe(e), e)
        }
        stream = s
        remaining = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            total > 0 -> total - dataSpec.position
            else -> C.LENGTH_UNSET.toLong()
        }
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val s = stream ?: throw IOException("数据源未打开")
        val want = if (remaining == C.LENGTH_UNSET.toLong()) length else minOf(length.toLong(), remaining).toInt()
        val n = s.read(buffer, offset, want)
        if (n < 0) return C.RESULT_END_OF_INPUT
        if (remaining != C.LENGTH_UNSET.toLong()) remaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        val s = stream
        stream = null
        uri = null
        try {
            s?.close()
        } finally {
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }
}

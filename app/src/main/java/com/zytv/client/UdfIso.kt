package com.zytv.client

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * 蓝光 ISO 镜像：在网络共享上按需读镜像里的 UDF 文件系统（不用下载整个镜像）。
 *
 * 支持 UDF 2.50 / 2.60（蓝光用的版本，带元数据分区）和普通的类型 1 分区；只读目录和文件的分布（extent），
 * 读文件时把「文件内偏移」换算成「镜像内偏移」，交给底层共享（SMB / WebDAV / FTP / SFTP / 夸克）按偏移读。
 *
 * 地址格式：nas://<共享>/<镜像路径>!/BDMV/STREAM/00800.m2ts
 */
class UdfIso private constructor(
    /** 每次读的时候再取底层连接：共享断线重连后镜像照样能读 */
    private val rawFs: () -> RemoteFs,
    private val isoPath: String,
) {

    private data class Extent(val pos: Long, val len: Long)
    private data class Node(val name: String, val dir: Boolean, val size: Long, val extents: List<Extent>, val embedded: ByteArray?)
    private data class PartMap(val type: Int, val partNum: Int, var metaExtents: List<Extent> = emptyList())

    private val bs = 2048L
    private var partStart = 0L
    private val maps = ArrayList<PartMap>()
    private lateinit var root: Node
    private val dirCache = ConcurrentHashMap<String, List<Node>>()

    private fun read(pos: Long, len: Int): ByteArray = rawFs().open(isoPath, pos).use { s ->
        val b = ByteArray(len)
        var got = 0
        while (got < len) {
            val n = s.read(b, got, len - got)
            if (n <= 0) break
            got += n
        }
        if (got < len) throw IOException("镜像读取不完整")
        b
    }

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
    private fun u16(b: ByteArray, i: Int) = u8(b, i) or (u8(b, i + 1) shl 8)
    private fun u32(b: ByteArray, i: Int): Long = (u16(b, i).toLong()) or (u16(b, i + 2).toLong() shl 16)
    private fun u64(b: ByteArray, i: Int): Long = u32(b, i) or (u32(b, i + 4) shl 32)
    private fun tag(b: ByteArray, i: Int = 0) = u16(b, i)

    /** 逻辑块 → 镜像内字节偏移 */
    private fun phys(partRef: Int, lbn: Long): Long {
        val m = maps.getOrNull(partRef) ?: maps.firstOrNull() ?: throw IOException("没有分区")
        if (m.type != 2) return (partStart + lbn) * bs
        // 元数据分区：在元数据文件里找这个块
        var off = lbn * bs
        for (e in m.metaExtents) {
            if (off < e.len) return e.pos + off
            off -= e.len
        }
        throw IOException("元数据块越界")
    }

    private fun open() {
        val avdp = read(256 * bs, 512)
        if (tag(avdp) != 2) throw IOException("不是 UDF 镜像（蓝光 ISO 才支持）")
        val vdsLen = u32(avdp, 16)
        val vdsPos = u32(avdp, 20)
        val vds = read(vdsPos * bs, vdsLen.coerceAtMost(64 * bs).toInt())
        var fsdLbn = -1L
        var fsdPart = 0
        var p = 0
        while (p + 512 <= vds.size) {
            when (tag(vds, p)) {
                5 -> partStart = u32(vds, p + 188)
                6 -> {
                    fsdLbn = u32(vds, p + 252)
                    fsdPart = u16(vds, p + 256)
                    val nMaps = u32(vds, p + 268).toInt()
                    var q = p + 440
                    repeat(nMaps) {
                        val type = u8(vds, q)
                        val len = u8(vds, q + 1)
                        if (type == 1) {
                            maps += PartMap(1, u16(vds, q + 4))
                        } else {
                            val ident = String(vds, q + 5, 23, Charsets.US_ASCII)
                            if (ident.startsWith("*UDF Metadata Partition")) {
                                maps += PartMap(2, u16(vds, q + 38)).also { it.metaExtents = listOf(Extent(u32(vds, q + 40), 0)) }
                            } else {
                                maps += PartMap(type, u16(vds, q + 38))
                            }
                        }
                        q += len.coerceAtLeast(6)
                    }
                }
                8 -> break
            }
            p += bs.toInt()
        }
        if (fsdLbn < 0) throw IOException("镜像里没有逻辑卷")
        // 元数据分区：先读元数据文件（在物理分区里）的分布
        for (m in maps) {
            if (m.type != 2) continue
            val metaLbn = m.metaExtents.first().pos
            val fe = read((partStart + metaLbn) * bs, bs.toInt())
            m.metaExtents = fileNode(fe, "meta", physicalPartition = true).extents
        }
        val fsd = read(phys(fsdPart, fsdLbn), 512)
        if (tag(fsd) != 256) throw IOException("找不到文件集描述符")
        val rootLbn = u32(fsd, 404)
        val rootPart = u16(fsd, 408)
        root = readEntry(rootPart, rootLbn, "")
    }

    private fun readEntry(partRef: Int, lbn: Long, name: String): Node {
        val fe = read(phys(partRef, lbn), bs.toInt())
        return fileNode(fe, name, physicalPartition = false, partRef = partRef)
    }

    /** File Entry（261）/ Extended File Entry（266）→ 大小和分布 */
    private fun fileNode(fe: ByteArray, name: String, physicalPartition: Boolean, partRef: Int = 0): Node {
        val t = tag(fe)
        if (t != 261 && t != 266) throw IOException("文件项损坏（tag $t）")
        val icbFlags = u16(fe, 34)
        val dir = u8(fe, 27) == 4
        val size = u64(fe, 56)
        val (lEa, lAd, base) = if (t == 266) Triple(u32(fe, 208).toInt(), u32(fe, 212).toInt(), 216) else Triple(u32(fe, 168).toInt(), u32(fe, 172).toInt(), 176)
        val adStart = base + lEa
        val adType = icbFlags and 7
        if (adType == 3) return Node(name, dir, size, emptyList(), fe.copyOfRange(adStart, (adStart + lAd).coerceAtMost(fe.size)))
        val ext = ArrayList<Extent>()
        var i = adStart
        val end = (adStart + lAd).coerceAtMost(fe.size)
        while (i < end) {
            val rawLen = u32(fe, i)
            val len = rawLen and 0x3FFFFFFF
            val kind = (rawLen ushr 30).toInt()
            if (len == 0L) break
            if (adType == 0) {
                val pos = u32(fe, i + 4)
                if (kind == 0) ext += Extent(if (physicalPartition) (partStart + pos) * bs else phys(partRef, pos), len)
                i += 8
            } else {
                val pos = u32(fe, i + 4)
                val pr = u16(fe, i + 8)
                if (kind == 0) ext += Extent(phys(pr, pos), len)
                i += 16
            }
        }
        return Node(name, dir, size, ext, null)
    }

    private fun readAll(n: Node, max: Int = 4 shl 20): ByteArray {
        n.embedded?.let { return it }
        val out = java.io.ByteArrayOutputStream()
        for (e in n.extents) {
            if (out.size() >= max) break
            out.write(read(e.pos, e.len.coerceAtMost((max - out.size()).toLong()).toInt()))
        }
        return out.toByteArray()
    }

    private fun children(dirPath: String, dir: Node): List<Node> = dirCache.getOrPut(dirPath) {
        val d = readAll(dir)
        val out = ArrayList<Node>()
        var p = 0
        while (p + 38 <= d.size) {
            if (tag(d, p) != 257) break
            val chars = u8(d, p + 18)
            val lFi = u8(d, p + 19)
            val icbLbn = u32(d, p + 24)
            val icbPart = u16(d, p + 28)
            val lIu = u16(d, p + 36)
            val nameStart = p + 38 + lIu
            val parent = (chars and 0x08) != 0
            val deleted = (chars and 0x04) != 0
            if (!parent && !deleted && lFi > 0 && nameStart + lFi <= d.size) {
                val comp = u8(d, nameStart)
                val nm = if (comp == 16) String(d, nameStart + 1, lFi - 1, Charsets.UTF_16BE) else String(d, nameStart + 1, lFi - 1, Charsets.ISO_8859_1)
                runCatching { readEntry(icbPart, icbLbn, nm) }.getOrNull()?.let { out += it }
            }
            p += (38 + lIu + lFi + 3) and 3.inv()
        }
        out
    }

    private fun find(path: String): Node {
        var n = root
        var cur = ""
        for (part in path.trim('/').split('/').filter { it.isNotEmpty() }) {
            n = children(cur, n).firstOrNull { it.name.equals(part, ignoreCase = true) } ?: throw IOException("镜像里没有：$path")
            cur = NetFs.join(cur, n.name)
        }
        return n
    }

    fun list(path: String): List<NetEntry> {
        val p = path.trim('/')
        val n = find(p)
        return children(p, n).map { c -> NetEntry(c.name, NetFs.join(p, c.name), c.dir, c.size, 0L) }
    }

    fun size(path: String): Long = find(path).size

    fun open(path: String, offset: Long): InputStream {
        val n = find(path)
        n.embedded?.let { return java.io.ByteArrayInputStream(it, offset.toInt().coerceAtMost(it.size), (it.size - offset).toInt().coerceAtLeast(0)) }
        return ExtentStream(n.extents, offset)
    }

    /** 跨多个分布顺序读：到一段末尾就从下一段的镜像偏移重新打开 */
    private inner class ExtentStream(private val ext: List<Extent>, start: Long) : InputStream() {
        private var idx = 0
        private var inExt = start
        private var cur: InputStream? = null
        private var left = 0L

        init {
            while (idx < ext.size && inExt >= ext[idx].len) {
                inExt -= ext[idx].len
                idx++
            }
        }

        private fun ensure(): Boolean {
            while (left <= 0) {
                cur?.close()
                cur = null
                if (idx >= ext.size) return false
                val e = ext[idx]
                cur = rawFs().open(isoPath, e.pos + inExt)
                left = e.len - inExt
                inExt = 0
                idx++
            }
            return true
        }

        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) <= 0) -1 else b[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (!ensure()) return -1
            val n = cur!!.read(b, off, minOf(len.toLong(), left).toInt())
            if (n <= 0) {
                left = 0
                return if (ensure()) read(b, off, len) else -1
            }
            left -= n
            return n
        }

        override fun close() {
            cur?.close()
            cur = null
        }
    }

    /** 把镜像包装成一个 RemoteFs：扫描原盘的代码不用区分是文件夹还是镜像 */
    fun asFs(): RemoteFs = object : RemoteFs {
        override fun list(path: String) = this@UdfIso.list(path)
        override fun open(path: String, offset: Long) = this@UdfIso.open(path, offset)
        override fun size(path: String) = this@UdfIso.size(path)
        override fun close() = Unit
    }

    companion object {
        private val cache = ConcurrentHashMap<String, UdfIso>()

        /** 扫描时用：直接拿当前连接 */
        fun open(raw: RemoteFs, isoPath: String): UdfIso = UdfIso({ raw }, isoPath).also { it.open() }

        /** 播放时用：同一个镜像只解析一次；底层连接每次现取（断线重连后照样能读） */
        fun cached(shareId: String, isoPath: String): UdfIso = cache.getOrPut("$shareId|$isoPath") {
            UdfIso({ NetFs.fs(shareId) }, isoPath).also { it.open() }
        }

        fun evict(shareId: String) {
            cache.keys.filter { it.startsWith("$shareId|") }.forEach { cache.remove(it) }
        }

        /** nas://id/a/b.iso!/BDMV/x → (id, "a/b.iso", "BDMV/x") */
        fun parse(url: String): Triple<String, String, String>? {
            val i = url.indexOf("!/")
            if (i < 0) return null
            val (id, iso) = NetFs.parse(url.substring(0, i)) ?: return null
            val inner = url.substring(i + 2).split('/').joinToString("/") { java.net.URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }
            return Triple(id, iso, inner)
        }

        fun uri(shareId: String, isoPath: String, inner: String): String =
            NetFs.uri(shareId, isoPath) + "!/" + inner.trim('/').split('/').joinToString("/") {
                java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20")
            }
    }
}

package com.zytv.client

import android.net.Uri
import android.util.SparseArray
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.ConcatenatingMediaSource2
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.extractor.ts.TsPayloadReader

/**
 * 蓝光原盘（BDMV 文件夹）：
 *
 *   · 扫描：读 BDMV 下 PLAYLIST 目录里的 .mpls，挑出正片播放列表（去重后总时长最长的），记下它由哪几段 m2ts 组成、
 *     每段多长，以及音轨 / 字幕的 PID → 语言、编码（m2ts 里没有语言信息，只有播放列表里有）
 *   · 播放：几段 m2ts 用 [ConcatenatingMediaSource2] 接成一个连续的视频；m2ts 每包 192 字节（188 + 4 字节时间戳），
 *     [M2tsDataSource] 把那 4 字节剥掉，ExoPlayer 的 TS 解析器才认
 *   · 音频：蓝光专用的流类型（TrueHD 0x83、DD+ 0x84、DTS-HD 0x85/0x86）ExoPlayer 不认，
 *     [BdPayloadReaderFactory] 把它们交给 AC3 / DTS 解析器 —— TrueHD 取里面的 AC3 核心、DTS-HD 取 DTS 核心，
 *     和不支持无损音轨的蓝光机一样
 */
object Bluray {

    data class Clip(val name: String, val inMs: Long, val outMs: Long) {
        val durationMs: Long get() = (outMs - inMs).coerceAtLeast(0)
    }

    data class Stream(val pid: Int, val kind: String, val lang: String, val coding: Int)

    data class Playlist(
        val file: String,
        val clips: List<Clip>,
        val streams: List<Stream>,
        /** 主视频格式：8 = 2160p，6 = 1080p，… */
        val videoFormat: Int,
        val videoCoding: Int,
    ) {
        val durationMs: Long get() = clips.sumOf { it.durationMs }

        /** 同一段反复出现的「假播放列表」（防拷贝用）只算一次 */
        val uniqueDurationMs: Long get() = clips.distinctBy { it.name }.sumOf { it.durationMs }
    }

    fun codecName(coding: Int): String = when (coding) {
        0x80 -> "LPCM"
        0x81 -> "Dolby Digital"
        0x82 -> "DTS"
        0x83 -> "TrueHD"
        0x84 -> "Dolby Digital+"
        0x85 -> "DTS-HD HR"
        0x86 -> "DTS-HD MA"
        0xA1 -> "Dolby Digital+"
        0xA2 -> "DTS-HD"
        0x90 -> "PGS"
        0x91 -> "IG"
        0x92 -> "文本字幕"
        0x1B -> "H.264"
        0x24 -> "HEVC"
        0xEA -> "VC-1"
        0x02 -> "MPEG-2"
        else -> ""
    }

    /** 解析 .mpls；格式不对返回 null */
    fun parseMpls(b: ByteArray, file: String): Playlist? = try {
        parse(b, file)
    } catch (e: IndexOutOfBoundsException) {
        null
    }

    private fun parse(b: ByteArray, file: String): Playlist? {
        if (b.size < 40 || String(b, 0, 4, Charsets.US_ASCII) != "MPLS") return null
        fun u8(i: Int) = b[i].toInt() and 0xFF
        fun u16(i: Int) = (u8(i) shl 8) or u8(i + 1)
        fun u32(i: Int): Long = (u16(i).toLong() shl 16) or u16(i + 2).toLong()
        fun ascii(i: Int, n: Int) = String(b, i, n, Charsets.US_ASCII).trim { it <= ' ' }

        val plStart = u32(8).toInt()
        if (plStart <= 0 || plStart + 10 > b.size) return null
        val nItems = u16(plStart + 6)
        var p = plStart + 10
        val clips = ArrayList<Clip>()
        var streams: List<Stream> = emptyList()
        var vFormat = 0
        var vCoding = 0
        for (idx in 0 until nItems) {
            val len = u16(p)
            val s = p + 2
            val name = ascii(s, 5)
            val multiAngle = (u8(s + 10) and 0x10) != 0
            val inT = u32(s + 12)
            val outT = u32(s + 16)
            // 45 kHz 时钟
            clips += Clip(name, inT / 45, outT / 45)
            var q = s + 32
            if (multiAngle) {
                val angles = u8(q)
                q += 2 + (angles - 1).coerceAtLeast(0) * 10
            }
            if (idx == 0) {
                val (st, vf, vc) = parseStn(b, q)
                streams = st
                vFormat = vf
                vCoding = vc
            }
            p = s + len
        }
        if (clips.isEmpty()) return null
        return Playlist(file, clips, streams, vFormat, vCoding)
    }

    /** STN 表：主视频 / 音轨 / 图形字幕各自的 PID、语言、编码 */
    private fun parseStn(b: ByteArray, q: Int): Triple<List<Stream>, Int, Int> {
        fun u8(i: Int) = b[i].toInt() and 0xFF
        fun u16(i: Int) = (u8(i) shl 8) or u8(i + 1)
        fun ascii(i: Int, n: Int) = String(b, i, n, Charsets.US_ASCII).trim { it <= ' ' }
        if (u16(q) == 0) return Triple(emptyList(), 0, 0)
        val counts = listOf(
            "video" to u8(q + 4), "audio" to u8(q + 5), "sub" to u8(q + 6), "ig" to u8(q + 7),
            "audio2" to u8(q + 8), "video2" to u8(q + 9), "pip" to u8(q + 10),
        )
        val out = ArrayList<Stream>()
        var e = q + 16
        var vFormat = 0
        var vCoding = 0
        for ((kind, n) in counts) {
            repeat(n) {
                val elen = u8(e)
                val type = u8(e + 1)
                val pid = when (type) {
                    1 -> u16(e + 2)
                    2, 4 -> u16(e + 4)
                    3 -> u16(e + 3)
                    else -> 0
                }
                val a = e + 1 + elen
                val alen = u8(a)
                val coding = u8(a + 1)
                when (kind) {
                    "video" -> if (vCoding == 0) {
                        vCoding = coding
                        vFormat = u8(a + 2) shr 4
                    }
                    "audio" -> out += Stream(pid, "audio", ascii(a + 3, 3), coding)
                    "sub" -> out += Stream(pid, "sub", if (coding == 0x92) ascii(a + 3, 3) else ascii(a + 2, 3), coding)
                }
                e = a + 1 + alen
            }
        }
        return Triple(out, vFormat, vCoding)
    }

    /** 正片：去重后总时长最长；一样长时片段少的优先（正片通常一整段） */
    fun pickMain(list: List<Playlist>): Playlist? = list.filter { it.clips.isNotEmpty() }
        .maxWithOrNull(compareBy<Playlist>({ it.uniqueDurationMs }, { -it.clips.size }, { it.streams.size }))

    fun newTsExtractor(): TsExtractor = TsExtractor(
        TsExtractor.MODE_SINGLE_PMT,
        0,
        DefaultSubtitleParserFactory(),
        androidx.media3.common.util.TimestampAdjuster(0),
        BdPayloadReaderFactory(),
        600 * 188,
    )
}

/** 蓝光专用的音频流类型交给 ExoPlayer 认识的解析器（取 AC3 / DTS 核心） */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class BdPayloadReaderFactory : TsPayloadReader.Factory {
    private val base = DefaultTsPayloadReaderFactory()

    override fun createInitialPayloadReaders(): SparseArray<TsPayloadReader> = base.createInitialPayloadReaders()

    override fun createPayloadReader(streamType: Int, esInfo: TsPayloadReader.EsInfo): TsPayloadReader? = when (streamType) {
        // TrueHD（带 AC3 核心）、DD+（主 / 副）
        0x83, 0x84, 0xA1 -> base.createPayloadReader(TsExtractor.TS_STREAM_TYPE_AC3, esInfo)
        // DTS-HD HR / MA / 副音轨：DTS 核心
        0x85, 0x86, 0xA2 -> base.createPayloadReader(TsExtractor.TS_STREAM_TYPE_HDMV_DTS, esInfo)
        else -> base.createPayloadReader(streamType, esInfo)
    }
}

/**
 * m2ts → 标准 TS：每 192 字节的包去掉开头 4 字节。偏移是线性换算的，所以拖动进度照样能直接跳。
 * 逻辑偏移 L 对应物理偏移 (L / 188) × 192 + 4 + L % 188。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class M2tsDataSource(private val upstream: DataSource) : DataSource {
    private var posInPacket = 0
    private val skip = ByteArray(4)

    class Factory(private val upstream: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = M2tsDataSource(upstream.createDataSource())
    }

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        val l = dataSpec.position
        val within = (l % 188).toInt()
        val phys = (l / 188) * 192 + 4 + within
        val physLen = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
            C.LENGTH_UNSET.toLong()
        } else {
            val endL = l + dataSpec.length
            val endP = (endL / 188) * 192 + (if (endL % 188 == 0L) 0 else 4 + endL % 188)
            endP - phys
        }
        val n = upstream.open(dataSpec.buildUpon().setPosition(phys).setLength(physLen).build())
        posInPacket = 4 + within
        if (dataSpec.length != C.LENGTH_UNSET.toLong()) return dataSpec.length
        if (n == C.LENGTH_UNSET.toLong()) return C.LENGTH_UNSET.toLong()
        // 物理剩余 n 字节里有多少有效（去掉包头）
        val first = minOf(n, (192 - posInPacket).toLong())
        val rest = n - first
        val tail = rest % 192
        return first + (rest / 192) * 188 + (tail - 4).coerceAtLeast(0)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (true) {
            if (posInPacket >= 192) posInPacket = 0
            if (posInPacket < 4) {
                val r = upstream.read(skip, 0, 4 - posInPacket)
                if (r == C.RESULT_END_OF_INPUT) return C.RESULT_END_OF_INPUT
                posInPacket += r
                continue
            }
            val want = minOf(length, 192 - posInPacket)
            val r = upstream.read(buffer, offset, want)
            if (r == C.RESULT_END_OF_INPUT) return C.RESULT_END_OF_INPUT
            posInPacket += r
            return r
        }
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() = upstream.close()
}

/**
 * 播放器的媒体源：.mpls（原盘正片）→ 几段 m2ts 接成一个；单个 .m2ts → 去包头 + 蓝光音轨解析；其余照旧。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class BdMediaSourceFactory(
    private val base: MediaSource.Factory,
    private val dataSourceFactory: DataSource.Factory,
) : MediaSource.Factory {
    private val m2ts = ProgressiveMediaSource.Factory(
        M2tsDataSource.Factory(dataSourceFactory),
        ExtractorsFactory { arrayOf(Bluray.newTsExtractor()) },
    )

    override fun setDrmSessionManagerProvider(drmSessionManagerProvider: DrmSessionManagerProvider): MediaSource.Factory {
        base.setDrmSessionManagerProvider(drmSessionManagerProvider)
        m2ts.setDrmSessionManagerProvider(drmSessionManagerProvider)
        return this
    }

    override fun setLoadErrorHandlingPolicy(loadErrorHandlingPolicy: LoadErrorHandlingPolicy): MediaSource.Factory {
        base.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        m2ts.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        return this
    }

    override fun getSupportedTypes(): IntArray = base.supportedTypes

    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val url = mediaItem.localConfiguration?.uri?.toString().orEmpty()
        val path = (Uri.parse(url).path ?: url).lowercase()
        if (path.endsWith(".mpls")) {
            val clips = MediaLibrary.discClips(url)
            if (clips.isNotEmpty()) {
                val b = ConcatenatingMediaSource2.Builder().setMediaItem(mediaItem)
                clips.forEach { c ->
                    b.add(m2ts.createMediaSource(MediaItem.fromUri(c.uri)), if (c.durationMs > 0) c.durationMs else C.TIME_UNSET)
                }
                val disc = b.build()
                // 外挂 / 在线下载的字幕：和 DefaultMediaSourceFactory 一样，每条字幕一个源，合并进来
                val subs = mediaItem.localConfiguration?.subtitleConfigurations.orEmpty()
                if (subs.isEmpty()) return disc
                return androidx.media3.exoplayer.source.MergingMediaSource(disc, *subs.map { subtitleSource(it) }.toTypedArray())
            }
        }
        if (path.endsWith(".m2ts") || path.endsWith(".mts")) return m2ts.createMediaSource(mediaItem)
        return base.createMediaSource(mediaItem)
    }

    private fun subtitleSource(cfg: MediaItem.SubtitleConfiguration): MediaSource {
        val format = androidx.media3.common.Format.Builder()
            .setSampleMimeType(cfg.mimeType)
            .setLanguage(cfg.language)
            .setSelectionFlags(cfg.selectionFlags)
            .setRoleFlags(cfg.roleFlags)
            .setLabel(cfg.label)
            .setId(cfg.id)
            .build()
        val parsers = DefaultSubtitleParserFactory()
        val extractors = ExtractorsFactory {
            arrayOf(androidx.media3.extractor.text.SubtitleExtractor(parsers.create(format), format))
        }
        return ProgressiveMediaSource.Factory(dataSourceFactory, extractors)
            .createMediaSource(MediaItem.fromUri(cfg.uri))
    }
}

package com.zytv.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream

/** 蓝光播放列表（.mpls）解析：手工拼一个最小的播放列表 */
class BlurayMplsTest {

    private class W {
        val b = ByteArrayOutputStream()
        fun u8(v: Int) = apply { b.write(v and 0xFF) }
        fun u16(v: Int) = apply { u8(v shr 8); u8(v) }
        fun u32(v: Long) = apply { u16((v shr 16).toInt()); u16(v.toInt()) }
        fun str(s: String) = apply { b.write(s.toByteArray(Charsets.US_ASCII)) }
        fun zeros(n: Int) = apply { repeat(n) { u8(0) } }
        fun bytes(): ByteArray = b.toByteArray()
        val size get() = b.size()
    }

    /** 一个片段（00800，60 秒）+ 主视频 HEVC 2160p + 英语 TrueHD + 中文 PGS */
    private fun sample(): ByteArray {
        val stn = W()
        stn.zeros(2) // reserved
        stn.u8(1).u8(1).u8(1).u8(0).u8(0).u8(0).u8(0) // video / audio / pg / ig / 副音频 / 副视频 / PiP
        stn.zeros(5)
        // 视频：stream_entry(type 1, PID 0x1011) + attributes(HEVC, 2160p)
        stn.u8(9).u8(1).u16(0x1011).zeros(6)
        stn.u8(5).u8(0x24).u8(0x81).zeros(3)
        // 音频：PID 0x1100，TrueHD，eng
        stn.u8(9).u8(1).u16(0x1100).zeros(6)
        stn.u8(5).u8(0x83).u8(0x61).str("eng")
        // 字幕：PID 0x1200，PGS，chi
        stn.u8(9).u8(1).u16(0x1200).zeros(6)
        stn.u8(5).u8(0x90).str("chi").u8(0)
        val stnBytes = stn.bytes()

        val item = W()
        item.str("00800").str("M2TS")
        item.u8(0).u8(0) // 非多角度
        item.u8(0) // STC id
        item.u32(0L).u32(45_000L * 60) // IN / OUT（45 kHz）
        item.zeros(8) // UO mask
        item.u8(0).u8(0).u16(0) // random access / still mode / still time
        item.u16(stnBytes.size).b.write(stnBytes)
        val itemBytes = item.bytes()

        val out = W()
        out.str("MPLS0200")
        out.u32(40L).u32(0L).u32(0L) // PlayList / PlayListMark / ExtensionData 起始
        out.zeros(40 - out.size)
        out.u32((6 + 2 + itemBytes.size).toLong()) // PlayList length
        out.u16(0).u16(1).u16(0) // reserved / PlayItem 数 / SubPath 数
        out.u16(itemBytes.size).b.write(itemBytes)
        return out.bytes()
    }

    @Test
    fun parsesClipsAndStreams() {
        val pl = Bluray.parseMpls(sample(), "00001.mpls")
        assertNotNull(pl)
        pl!!
        assertEquals(1, pl.clips.size)
        assertEquals("00800", pl.clips[0].name)
        assertEquals(60_000L, pl.durationMs)
        assertEquals(8, pl.videoFormat)
        assertEquals(0x24, pl.videoCoding)
        val audio = pl.streams.first { it.kind == "audio" }
        assertEquals(0x1100, audio.pid)
        assertEquals("eng", audio.lang)
        assertEquals(0x83, audio.coding)
        val sub = pl.streams.first { it.kind == "sub" }
        assertEquals(0x1200, sub.pid)
        assertEquals("chi", sub.lang)
    }

    @Test
    fun rejectsGarbage() {
        assertNull(Bluray.parseMpls(ByteArray(64), "x.mpls"))
        assertNull(Bluray.parseMpls(sample().copyOf(50), "x.mpls"))
    }

    @Test
    fun picksLongestUniquePlaylist() {
        val main = Bluray.Playlist("a", listOf(Bluray.Clip("00800", 0, 7_000_000)), emptyList(), 8, 0x24)
        // 防拷贝的假列表：同一段重复很多次，总时长更长但去重后很短
        val fake = Bluray.Playlist("b", List(20) { Bluray.Clip("00001", 0, 600_000) }, emptyList(), 8, 0x24)
        assertEquals("a", Bluray.pickMain(listOf(fake, main))?.file)
    }
}

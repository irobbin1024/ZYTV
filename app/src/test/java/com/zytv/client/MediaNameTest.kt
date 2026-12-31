package com.zytv.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 文件名解析：各种命名都要拆对片名 / 年份 / 外文名，最容易被奇怪命名打挂的地方 */
class MediaNameTest {

    private fun p(name: String) = MediaLibrary.parseName(name)

    @Test
    fun chineseWithEnglishTitle() {
        val r = p("流浪地球2.The.Wandering.Earth.II.2023.2160p.WEB-DL.H265.mkv")
        assertEquals("流浪地球2", r.title)
        assertEquals(2023, r.year)
        assertEquals("The Wandering Earth II", r.alt)
    }

    @Test
    fun englishScene() {
        val r = p("The.Matrix.1999.1080p.BluRay.x264.mkv")
        assertEquals("The Matrix", r.title)
        assertEquals(1999, r.year)
    }

    @Test
    fun folderWithYearInBrackets() {
        val r = p("小妇人 (2018)")
        assertEquals("小妇人", r.title)
        assertEquals(2018, r.year)
    }

    @Test
    fun releaseGroupPrefixStripped() {
        val r = p("[字幕组] 某电影 2020 1080p.mp4")
        assertEquals("某电影", r.title)
        assertEquals(2020, r.year)
    }

    @Test
    fun yearLikeTitleNotTakenAsYear() {
        // 片名就是年份：开头那个不算年份
        val r = p("2012.2009.1080p.mkv")
        assertEquals("2012", r.title)
        assertEquals(2009, r.year)
    }

    @Test
    fun badges() {
        assertEquals(listOf("4K", "HDR", "7.1"), MediaLibrary.badgesOf("Movie.2160p.HDR.DTS-HD.MA.7.1.mkv"))
        assertTrue(MediaLibrary.badgesOf("Movie.2160p.DV.HDR.mkv").contains("杜比视界"))
        assertTrue(MediaLibrary.badgesOf("movie.1080p.REMUX.mkv").containsAll(listOf("1080P", "REMUX")))
    }
}

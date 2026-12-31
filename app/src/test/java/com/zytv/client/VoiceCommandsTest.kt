package com.zytv.client

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoiceCommandsTest {

    private val pb = JSONObject().put("active", true).put("is_live", false).put("chapter", 2)
        .put("audio_tracks", JSONArray()
            .put(JSONObject().put("label", "英语 · TrueHD 7.1"))
            .put(JSONObject().put("label", "国语 · AC3 5.1"))
            .put(JSONObject().put("label", "粤语 · AC3 2.0")))
        .put("subtitle_tracks", JSONArray()
            .put(JSONObject().put("label", "中文（简体）"))
            .put(JSONObject().put("label", "中文（繁体）"))
            .put(JSONObject().put("label", "英语")))
    private val live = listOf("CCTV-1 综合", "湖南卫视", "浙江卫视")

    private fun playing(t: String) = VoiceCommands.parse(t, pb, live)!!
    private fun idle(t: String) = VoiceCommands.parse(t, null, live)!!

    @Test fun playbackControl() {
        assertEquals("pause", playing("暂停").args.getString("action"))
        assertEquals("play", playing("继续").args.getString("action"))
        assertEquals("next", playing("下一集").args.getString("action"))
        assertEquals("previous", playing("上一集").args.getString("action"))
        assertEquals("restart", playing("从头开始").args.getString("action"))
        assertEquals("stop", playing("退出播放").args.getString("action"))
        assertEquals(3, playing("第三集").args.getInt("episode"))
    }

    @Test fun seeking() {
        assertEquals(30, playing("快进三十秒").args.getInt("seconds"))
        assertEquals(90, playing("快进一分半").args.getInt("seconds"))
        assertEquals(10, playing("后退十秒").args.getInt("seconds"))
        assertEquals("seek_back", playing("后退十秒").args.getString("action"))
        assertEquals(false, playing("快进").args.has("seconds"))
        assertEquals(4800, playing("快进到一小时二十分").args.getInt("seconds"))
        assertEquals("seek_to", playing("快进到一小时二十分").args.getString("action"))
        assertEquals(4830, playing("跳到1:20:30").args.getInt("seconds"))
        assertEquals(600, playing("跳到第十分钟").args.getInt("seconds"))
    }

    @Test fun options() {
        assertEquals(2.0, playing("两倍速").args.getDouble("speed"), 0.001)
        assertEquals(1.5, playing("一点五倍速").args.getDouble("speed"), 0.001)
        assertEquals(1.0, playing("正常速度").args.getDouble("speed"), 0.001)
        assertEquals(0, playing("关闭字幕").args.getInt("subtitle_track"))
        assertEquals(3, playing("换成英文字幕").args.getInt("subtitle_track"))
        assertEquals(2, playing("繁体字幕").args.getInt("subtitle_track"))
        assertEquals(2, playing("换成国语").args.getInt("audio_track"))
        assertEquals(3, playing("粤语配音").args.getInt("audio_track"))
        assertEquals(1, playing("原声").args.getInt("audio_track"))
        assertEquals(5, playing("第五章").args.getInt("chapter"))
        assertEquals(3, playing("下一章").args.getInt("chapter"))
        assertEquals(true, playing("打开弹幕").args.getBoolean("danmaku"))
    }

    @Test fun play() {
        val a = idle("播放繁花第三集")
        assertEquals("search_and_play", a.tool)
        assertEquals("繁花", a.args.getString("title"))
        assertEquals(3, a.args.getInt("episode"))
        val b = idle("看三体第二季第五集")
        assertEquals(2, b.args.getInt("season"))
        assertEquals(5, b.args.getInt("episode"))
        assertEquals("星际穿越", idle("请播放星际穿越。").args.getString("title"))
        // 播放中说片名：也是换片，不是播放控制
        assertEquals("search_and_play", playing("播放繁花第三集").tool)
    }

    @Test fun navigationAndLive() {
        assertEquals("library", idle("打开媒体库").args.getString("page"))
        assertEquals("quark", idle("去夸克网盘").args.getString("page"))
        assertEquals("live", idle("看直播").args.getString("page"))
        assertEquals("home", idle("回到首页").args.getString("page"))
        assertEquals("bili", idle("看B站").args.getString("page"))
        assertEquals("湖南卫视", idle("看湖南卫视").args.getString("name"))
        assertEquals("CCTV-1 综合", idle("打开CCTV1").args.getString("name"))
        assertEquals("resume_history", idle("继续看繁花").tool)
    }

    @Test fun searchFallback() {
        assertEquals("奥本海默", idle("搜索奥本海默").args.getString("query"))
        assertEquals("让子弹飞", idle("帮我找一下让子弹飞吧").args.getString("query"))
        assertEquals("科幻", idle("我想看点科幻片").args.getString("query"))
        assertEquals("诺兰", idle("放一部诺兰的电影").args.getString("query"))
        assertEquals("search", idle("繁花").args.getString("page"))
        assertNull(VoiceCommands.parse("", null))
        assertNull(VoiceCommands.parse("嗯", null))
    }

    @Test fun numbers() {
        assertEquals(15, VoiceCommands.cnNumber("十五"))
        assertEquals(23, VoiceCommands.cnNumber("二十三"))
        assertEquals(120, VoiceCommands.cnNumber("一百二十"))
        assertEquals(105, VoiceCommands.cnNumber("一百零五"))
        assertEquals(2, VoiceCommands.cnNumber("两"))
        assertEquals(1.5, VoiceCommands.cnDecimal("一点五")!!, 0.001)
    }
}

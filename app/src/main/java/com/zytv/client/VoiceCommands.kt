package com.zytv.client

import org.json.JSONArray
import org.json.JSONObject

/**
 * 语音指令：把一句话（语音识别出来的文字）翻译成一次 MCP 工具调用。
 *
 * 纯本地规则，不联网：常用说法（播放 X 第 N 集 / 快进 30 秒 / 换英文字幕 / 打开媒体库 / 暂停……）
 * 直接对上工具；对不上的整句当搜索词。
 */
data class VoiceIntent(
    val tool: String,
    val args: JSONObject,
    /** 语音界面上「马上执行」卡片的大字 */
    val label: String,
    /** 卡片的小字：怎么执行的 */
    val sub: String,
)

object VoiceCommands {

    private const val NUM = "([0-9]+(?:\\.[0-9]+)?|[零〇一二两三四五六七八九十百千点]+)"

    /**
     * @param playback 正在播放时的状态（PlayerBridge.status()）；null = 没在播放
     * @param liveNames 收藏的直播频道名，用来认「看湖南卫视」这种
     */
    fun parse(raw: String, playback: JSONObject?, liveNames: List<String> = emptyList()): VoiceIntent? {
        val text = clean(raw)
        if (text.isEmpty()) return null
        val playing = playback?.optBoolean("active") == true
        if (playing) playbackIntent(text, playback!!)?.let { return it }
        navigateIntent(text)?.let { return it }
        liveIntent(text, liveNames)?.let { return it }
        resumeIntent(text)?.let { return it }
        searchIntent(text)?.let { return it }
        playIntent(text)?.let { return it }
        return search(text, "听不懂的话都当成搜索词：在线片源和媒体库一起搜")
    }

    /* ------------------------------------------------------------ 播放中的控制 */

    private fun playbackIntent(t: String, pb: JSONObject): VoiceIntent? {
        fun ctl(action: String, label: String, extra: JSONObject.() -> Unit = {}) =
            VoiceIntent("playback_control", JSONObject().put("action", action).apply(extra), label, "playback_control · $action")
        fun opt(label: String, sub: String, build: JSONObject.() -> Unit) =
            VoiceIntent("set_playback_options", JSONObject().apply(build), label, "set_playback_options · $sub")
        val live = pb.optBoolean("is_live")

        if (Regex("^(暂停|停一下|先停一下|停下|先停)$").matches(t)) return ctl("pause", "⏸ 暂停播放")
        if (Regex("^(继续|继续播放|接着放|接着播|接着看|播放|开始播放|恢复播放)$").matches(t)) return ctl("play", "▶ 继续播放")
        if (Regex("^(退出播放|停止播放|关闭播放|不看了|退出|关掉|关闭)$").matches(t)) return ctl("stop", "退出播放")
        if (Regex("^(下一集|下集|播放下一集|放下一集|看下一集)$").matches(t) || live && Regex("^(下一个台|下一个频道|换台|下一台)$").matches(t)) {
            return ctl("next", if (live) "下一个频道" else "⏭ 下一集")
        }
        if (Regex("^(上一集|上集|播放上一集|看上一集)$").matches(t) || live && Regex("^(上一个台|上一个频道|上一台)$").matches(t)) {
            return ctl("previous", if (live) "上一个频道" else "⏮ 上一集")
        }
        if (Regex("^(从头(开始|播放|看)?|重新播放|重头(开始|看)?|重新开始)$").matches(t)) return ctl("restart", "从头播放")

        Regex("^(快进|往后|向后|快速前进)(跳)?(.*)$").find(t)?.let { m ->
            val rest = m.groupValues[3]
            if (rest.startsWith("到")) {
                val to = clock(rest.drop(1)) ?: duration(rest.drop(1))
                if (to != null) return ctl("seek_to", "跳到 ${human(to)}") { put("seconds", to) }
            }
            val sec = duration(rest)
            return ctl("seek_forward", if (sec != null) "⏩ 快进 ${human(sec)}" else "⏩ 快进") { if (sec != null) put("seconds", sec) }
        }
        Regex("^(快退|后退|倒退|往前|向前|倒回|回退)(跳)?(.*)$").find(t)?.let { m ->
            val sec = duration(m.groupValues[3])
            return ctl("seek_back", if (sec != null) "⏪ 后退 ${human(sec)}" else "⏪ 后退") { if (sec != null) put("seconds", sec) }
        }
        Regex("^(跳到|跳转到|拖到|定位到|调到)(第)?(.+)$").find(t)?.let { m ->
            val sec = clock(m.groupValues[3]) ?: duration(m.groupValues[3])
            if (sec != null) return ctl("seek_to", "跳到 ${human(sec)}") { put("seconds", sec) }
        }
        Regex("^(看|放|播放|跳到|切到)?第${NUM}集$").find(t)?.let { m ->
            val n = cnNumber(m.groupValues[2])
            if (n != null && n > 0) return ctl("episode", "▶ 第 $n 集") { put("episode", n) }
        }

        // 倍速
        if (Regex("^(正常速度|原速|一倍速|1倍速|恢复正常速度|恢复原速)(播放)?$").matches(t)) {
            return opt("倍速 1.0×", "speed 1.0") { put("speed", 1.0) }
        }
        Regex("^(调到|换成|改成|用)?${NUM}倍速?(播放)?$").find(t)?.let { m ->
            val v = cnDecimal(m.groupValues[2])
            if (v != null && v in 0.25..4.0) return opt("倍速 ${fmt(v)}×", "speed $v") { put("speed", v) }
        }
        Regex("^倍速${NUM}$").find(t)?.let { m ->
            val v = cnDecimal(m.groupValues[1])
            if (v != null && v in 0.25..4.0) return opt("倍速 ${fmt(v)}×", "speed $v") { put("speed", v) }
        }

        // 字幕
        if (Regex("^(关闭|关掉|去掉|不要|隐藏|关)字幕$").matches(t)) return opt("关闭字幕", "subtitle_track 0") { put("subtitle_track", 0) }
        Regex("^(换成|切换到|切换成|切到|改成|用|换|打开|开启|显示|要)?(.*)字幕$").find(t)?.let { m ->
            val want = m.groupValues[2].trim()
            val tracks = pb.optJSONArray("subtitle_tracks") ?: JSONArray()
            if (tracks.length() == 0) return opt("这个片子没有字幕", "set_playback_options") { put("subtitle_track", 1) }
            val idx = if (want.isEmpty()) 1 else matchTrack(tracks, want)
            if (idx != null) {
                val label = tracks.optJSONObject(idx - 1)?.optString("label").orEmpty()
                return opt("字幕：$label", "按语言匹配字幕轨（第 $idx 条）") { put("subtitle_track", idx) }
            }
        }

        // 音轨 / 配音
        if (Regex("^(原声|原音|原版声音)$").matches(t)) {
            val label = pb.optJSONArray("audio_tracks")?.optJSONObject(0)?.optString("label").orEmpty()
            if (label.isNotEmpty()) return opt("音轨：$label", "第 1 条音轨（一般是原声）") { put("audio_track", 1) }
        }
        val audio = Regex("^(换成|切换到|切换成|切到|改成|用|换|听)?(.+?)(音轨|配音|音频|声道|发音|版)?$").find(t)
        if (audio != null && (audio.groupValues[3].isNotEmpty() || Regex("^(换成|切换到|切到|改成|用|听)(国语|粤语|英语|原声|普通话|日语|韩语)$").matches(t))) {
            val want = audio.groupValues[2].trim()
            val tracks = pb.optJSONArray("audio_tracks") ?: JSONArray()
            val idx = if (want == "原声") 1 else matchTrack(tracks, want)
            if (idx != null) {
                val label = tracks.optJSONObject(idx - 1)?.optString("label").orEmpty()
                return opt("音轨：$label", "按语言匹配音轨（第 $idx 条）") { put("audio_track", idx) }
            }
        }

        // 章节（原盘）
        Regex("^(跳到|看|到)?第${NUM}章$").find(t)?.let { m ->
            val n = cnNumber(m.groupValues[2])
            if (n != null && n > 0) return opt("跳到第 $n 章", "chapter $n") { put("chapter", n) }
        }
        if (Regex("^(下一章|下一个章节)$").matches(t) && pb.has("chapter")) {
            val n = pb.optInt("chapter") + 1
            return opt("跳到第 $n 章", "chapter $n") { put("chapter", n) }
        }

        // 弹幕
        if (Regex("^(打开|开启|开|显示)弹幕$").matches(t)) return opt("打开弹幕", "danmaku on") { put("danmaku", true) }
        if (Regex("^(关闭|关掉|关|隐藏|不要)弹幕$").matches(t)) return opt("关闭弹幕", "danmaku off") { put("danmaku", false) }
        return null
    }

    /* ------------------------------------------------------------ 切页面 */

    private val PAGES = listOf(
        Triple("home", "首页", "首页|主页|主界面|推荐"),
        Triple("library", "媒体库", "媒体库|本地媒体库|局域网媒体库|nas|NAS"),
        Triple("quark", "夸克网盘", "夸克网盘|夸克|网盘"),
        Triple("history", "最近播放", "最近播放|播放记录|观看记录|历史记录|历史|看过的"),
        Triple("live", "直播", "直播|电视直播|电视台"),
        Triple("hongguo", "红果短剧", "红果短剧|红果|短剧"),
        Triple("bili", "哔哩哔哩", "哔哩哔哩|b站|B站|bilibili|blbl"),
        Triple("settings", "设置", "设置"),
        Triple("sources", "片源管理", "片源管理|片源"),
        Triple("search", "搜索", "搜索"),
    )

    private fun navigateIntent(t: String): VoiceIntent? {
        val m = Regex("^(打开|去|进入|回到|返回|切到|切换到|看看|看|到)?(.+?)(页面|页|界面)?$").find(t) ?: return null
        val hasVerb = m.groupValues[1].isNotEmpty()
        // 「首页」本身带「页」：整段和去掉后缀两种都试
        val candidates = listOf(m.groupValues[2] + m.groupValues[3], m.groupValues[2])
        for ((page, name, alias) in PAGES) {
            if (candidates.any { Regex("^($alias)$", RegexOption.IGNORE_CASE).matches(it) }) {
                // 「直播」单说可能是想看直播；「搜索」单说没意义：都需要动词或页面字样
                if (!hasVerb && m.groupValues[3].isEmpty() && page in setOf("search")) return null
                return VoiceIntent("navigate", JSONObject().put("page", page), "打开$name", "navigate · $page")
            }
        }
        return null
    }

    /* ------------------------------------------------------------ 直播频道 */

    private fun liveIntent(t: String, names: List<String>): VoiceIntent? {
        if (names.isEmpty()) return null
        val m = Regex("^(我要看|我想看|看|打开|切到|换到|播放|放)(.+?)(频道|台)?$").find(t) ?: return null
        val want = chan(m.groupValues[2])
        if (want.length < 2) return null
        val hit = names.firstOrNull { chan(it) == want } ?: names.firstOrNull { chan(it).startsWith(want) || want.startsWith(chan(it)) && chan(it).length >= 3 }
            ?: return null
        return VoiceIntent("play_live_channel", JSONObject().put("name", hit), "📺 直播：$hit", "play_live_channel · 收藏的频道")
    }

    private fun chan(s: String): String = s.uppercase().replace(Regex("[\\s\\-_·]"), "")
        .replace("中央", "CCTV").replace("央视", "CCTV").replace("套", "").replace("台", "")

    /* ------------------------------------------------------------ 续播 / 搜索 / 播放 */

    private fun resumeIntent(t: String): VoiceIntent? {
        val m = Regex("^(继续看|接着看|继续播放|接着放|继续放)(.+)$").find(t) ?: return null
        val title = stripTitle(m.groupValues[2])
        if (title.isEmpty()) return null
        return VoiceIntent("resume_history", JSONObject().put("title", title), "▶ 继续看《$title》", "resume_history · 从最近播放里续播")
    }

    private fun searchIntent(t: String): VoiceIntent? {
        val m = Regex("^(搜索一下|搜一下|搜索|查找一下|查找|找一下|搜|找|查一下|查)(.+)$").find(t) ?: return null
        val q = stripTitle(m.groupValues[2])
        if (q.isEmpty()) return null
        return search(q, "navigate · search（在线片源）")
    }

    private fun playIntent(t: String): VoiceIntent? {
        val verb = Regex("^(我想看|我要看|想看|帮我放|播放一下|播放|放一下|放一集|放一部|放|来一部|来一集|来一个|来点|看一下|看看|看|打开)(.+)$").find(t)
        val body = verb?.groupValues?.get(2) ?: t
        val season = Regex("第${NUM}季").find(body)?.let { cnNumber(it.groupValues[1]) }
        val episode = Regex("第${NUM}集").find(body)?.let { cnNumber(it.groupValues[1]) }
        val year = Regex("((?:19|20)[0-9]{2})年?(版|的)?").find(body)?.groupValues?.get(1)?.toIntOrNull()
        // 没有动词也没有「第几集」：不当播放（交给搜索）
        if (verb == null && episode == null && season == null) return null
        // 「诺兰的电影」「周星驰的片子」：按人搜，不当片名
        Regex("^(一部|一些|几部)?(.+?)的(电影|片子|片|剧|电视剧|作品)$").find(body)?.let { pm ->
            val who = pm.groupValues[2].trim()
            if (who.isNotEmpty()) return search(who, "按「$who」搜索（导演 / 演员）")
        }
        var title = body
            .replace(Regex("第${NUM}季"), "")
            .replace(Regex("第${NUM}集"), "")
            .replace(Regex("((?:19|20)[0-9]{2})年?(版|的)?"), "")
        title = stripTitle(title)
        if (title.isEmpty()) return null
        // 「看点科幻片」「来点喜剧」：类型，不是片名 → 搜索
        if (Regex("^(点|些|一些)?(.{1,4})(片|电影|剧|片子)$").matches(title) && GENRES.any { title.contains(it) }) {
            val g = GENRES.first { title.contains(it) }
            return search(g, "没有明确片名，按类型「$g」搜索")
        }
        val args = JSONObject().put("title", title)
        season?.let { args.put("season", it) }
        episode?.let { args.put("episode", it) }
        year?.let { args.put("year", it) }
        val tail = listOfNotNull(season?.let { "第 $it 季" }, episode?.let { "第 $it 集" }).joinToString(" ")
        return VoiceIntent("search_and_play", args, "▶ 播放《$title》$tail", "search_and_play · 先找媒体库，再搜在线片源")
    }

    private val GENRES = listOf("科幻", "喜剧", "动作", "恐怖", "悬疑", "爱情", "动画", "纪录", "战争", "犯罪", "剧情", "惊悚", "武侠", "古装", "奇幻")

    private fun search(q: String, sub: String) =
        VoiceIntent("navigate", JSONObject().put("page", "search").put("query", q), "🔍 搜索「$q」", sub)

    /* ------------------------------------------------------------ 文本工具 */

    /** 去掉标点、语气词和「帮我 / 请」之类的前缀 */
    fun clean(raw: String): String {
        var s = raw.trim()
            .replace(Regex("(?<=[0-9])[：:](?=[0-9])"), "#")
            .replace(Regex("[。！？!?,，、；;：:“”\"'‘’]+"), " ")
            .replace("#", ":")
            .replace(Regex("\\s+"), " ")
            .trim()
        s = s.replace(Regex("^(小助手|你好|那个|嗯|呃|请|麻烦|帮我|给我|帮忙|我想要|我需要)+\\s*"), "")
        s = s.replace(Regex("(吧|啊|呀|一下吧|好吗|好不好|谢谢)$"), "")
        return s.replace(" ", "").trim()
    }

    private fun stripTitle(s: String): String =
        s.trim()
            .replace(Regex("^(那个|一部|一集|一下|的)"), "")
            .replace(Regex("(这部电影|这部剧|这部片子|这部|电视剧|电影|的片子|片子|吧|呗)$"), "")
            .replace(Regex("的$"), "")
            .replace(Regex("^[《「]|[》」]$"), "")
            .trim()

    /** 在音轨 / 字幕列表里按语言找，返回从 1 开始的序号 */
    private fun matchTrack(tracks: JSONArray, want: String): Int? {
        val keys: List<String> = when {
            Regex("繁").containsMatchIn(want) -> listOf("繁", "traditional", "zh-hant", "cht", "big5")
            Regex("简|中文|中字|国语|普通话|汉语|华语").containsMatchIn(want) -> listOf("简", "中文", "国语", "普通话", "汉语", "华语", "chinese", "chi", "zho", "zh", "中")
            Regex("粤").containsMatchIn(want) -> listOf("粤", "cantonese", "yue")
            Regex("英|english", RegexOption.IGNORE_CASE).containsMatchIn(want) -> listOf("英", "english", "eng")
            Regex("日").containsMatchIn(want) -> listOf("日", "japanese", "jpn")
            Regex("韩").containsMatchIn(want) -> listOf("韩", "korean", "kor")
            Regex("法").containsMatchIn(want) -> listOf("法", "french", "fre", "fra")
            else -> listOf(want.lowercase())
        }
        for (i in 0 until tracks.length()) {
            val label = tracks.optJSONObject(i)?.optString("label").orEmpty().lowercase()
            if (keys.any { label.contains(it) }) return i + 1
        }
        return null
    }

    /** 「三十秒」「一分半」「2分钟」「一个小时」→ 秒 */
    fun duration(s0: String): Int? {
        val s = s0.replace("个", "").replace("钟", "").trim()
        if (s.isEmpty()) return null
        Regex("^${NUM}小时(${NUM}分)?$").find(s)?.let { m ->
            val h = cnNumber(m.groupValues[1]) ?: return null
            val mi = m.groupValues[3].takeIf { it.isNotEmpty() }?.let { cnNumber(it) } ?: 0
            return h * 3600 + mi * 60
        }
        Regex("^${NUM}分(半|${NUM}秒?)?$").find(s)?.let { m ->
            val mi = cnNumber(m.groupValues[1]) ?: return null
            val rest = m.groupValues[2]
            val sec = when {
                rest == "半" -> 30
                rest.isNotEmpty() -> cnNumber(rest.removeSuffix("秒")) ?: 0
                else -> 0
            }
            return mi * 60 + sec
        }
        if (s == "半分") return 30
        Regex("^${NUM}秒?$").find(s)?.let { m -> return cnNumber(m.groupValues[1]) }
        return null
    }

    /** 「1:20:30」「01:05」「一小时二十分」→ 秒 */
    private fun clock(s: String): Int? {
        Regex("^([0-9]{1,2}):([0-9]{2})(?::([0-9]{2}))?$").find(s.trim())?.let { m ->
            val a = m.groupValues[1].toInt()
            val b = m.groupValues[2].toInt()
            val c = m.groupValues[3]
            return if (c.isEmpty()) a * 60 + b else a * 3600 + b * 60 + c.toInt()
        }
        return null
    }

    private fun human(sec: Int): String = when {
        sec >= 3600 -> "${sec / 3600} 小时" + if (sec % 3600 / 60 > 0) " ${sec % 3600 / 60} 分" else ""
        sec >= 60 -> "${sec / 60} 分钟" + if (sec % 60 > 0) " ${sec % 60} 秒" else ""
        else -> "$sec 秒"
    }

    private fun fmt(v: Double): String = if (v == Math.floor(v)) v.toInt().toString() + ".0" else v.toString()

    private val DIGIT = mapOf('零' to 0, '〇' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)

    /** 阿拉伯数字或中文数字（到千）→ 整数 */
    fun cnNumber(s0: String): Int? {
        val s = s0.trim()
        if (s.isEmpty()) return null
        s.toIntOrNull()?.let { return it }
        if (s.any { it != '十' && it != '百' && it != '千' && it !in DIGIT }) return null
        var total = 0
        var cur = 0
        for (c in s) {
            when (c) {
                '十' -> { total += (if (cur == 0) 1 else cur) * 10; cur = 0 }
                '百' -> { total += (if (cur == 0) 1 else cur) * 100; cur = 0 }
                '千' -> { total += (if (cur == 0) 1 else cur) * 1000; cur = 0 }
                else -> cur = cur * 10 + (DIGIT[c] ?: return null)
            }
        }
        return total + cur
    }

    /** 「1.5」「一点五」「两」→ 小数 */
    fun cnDecimal(s0: String): Double? {
        val s = s0.trim()
        s.toDoubleOrNull()?.let { return it }
        val parts = s.split('点')
        val whole = cnNumber(parts[0]) ?: return null
        if (parts.size == 1) return whole.toDouble()
        val frac = parts[1].map { DIGIT[it] ?: return null }.joinToString("")
        return "$whole.$frac".toDoubleOrNull()
    }
}

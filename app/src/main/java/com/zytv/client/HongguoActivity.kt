package com.zytv.client

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 红果短剧（按「红果短剧 TV」的结构重做）：
 *   左侧竖排导航：推荐 / 找剧 / 排行榜 / 新剧 / 历史 / 收藏 / 点赞 / 追更 / 预约 …… 我的
 *   排行榜：热播榜可按全部 / 真人剧 / 漫剧 / AI 剧筛，左边榜单、右边带名次的列表（播放 / 详情）
 *   新剧：新剧推荐 / 上新（今天 / 7 / 14 / 30 天内），按全部 / 男频 / 女频
 *   找剧：搜索（自带键盘 + 联想词）+ 可展开的筛选（排序 / 体裁 / 题材 / 状态 / 频道）
 *   详情：弹窗，选集 / 系列剧 / 相关推荐；追剧、收藏同步到红果账号
 * 历史 / 收藏 / 追更没登录也能用（用本机记录），点赞 / 预约要登录红果账号。
 */
class HongguoActivity : Activity() {

    companion object {
        /** 打开哪一页：rec / find / rank / new / hist / fav / like / follow / reserve / me */
        const val EXTRA_PAGE = "page"
        /** 直接打开这部剧的详情弹窗（从全局搜索、最近播放、追剧进来） */
        const val EXTRA_SERIES_ID = "series_id"
        const val EXTRA_SERIES_TITLE = "series_title"
        const val EXTRA_SERIES_COVER = "series_cover"

        private val NAV = listOf(
            "rec" to "推荐", "find" to "找剧", "rank" to "排行榜", "new" to "新剧",
            "hist" to "历史", "fav" to "收藏", "like" to "点赞", "follow" to "追更", "reserve" to "预约",
        )
        private val BOARDS = listOf(
            "hot" to "热播榜", "prestige-drama" to "臻果榜", "upcoming" to "预约榜", "new-drama" to "新剧榜",
            "hot-search-drama" to "热搜榜", "must-watch-drama" to "必看榜", "followed-drama" to "收藏榜",
        )
        private val HOT_TYPES = listOf("hot-drama" to "全部", "hot-real-drama" to "真人剧", "hot-comic-drama" to "漫剧", "hot-ai-drama" to "AI 剧")
    }

    private lateinit var prefs: Prefs
    private lateinit var root: FrameLayout
    private lateinit var content: LinearLayout
    private val navViews = LinkedHashMap<String, TextView>()
    private val scope = MainScope()
    private val isPhone by lazy { Ui.isPhoneMode(this) }
    private var ready = false

    /* ---- 当前页和各页自己的状态 ---- */
    private var page = "rank"
    private var recTab = "guess"
    private var board = "hot"
    private var hotType = "hot-drama"
    private var newTab = "new"
    private var newGender = ""
    private var newWindow = "today"
    private var findQuery = ""
    private var findSort = "hot_score"
    private var findGenre = "short_play"
    private var findTheme = ""
    private var findStatus = ""
    private var findGender = ""
    private var filterOpen = false

    /* ---- 列表 ---- */
    private val items = ArrayList<Hongguo.Card>()
    private var next = 0
    private var hasMore = true
    private var loading = false
    private var error = ""
    private var listKey = ""
    private var token = 0
    private var listJob: Job? = null
    private var listBox: LinearLayout? = null
    private var listScroll: ScrollView? = null
    private val listViews = ArrayList<View>()
    private var columns = 5
    private var cardW = 118
    private var status: TextView? = null
    private var firstFocusDone = false

    /* ---- 详情弹窗 ---- */
    private var modal: FrameLayout? = null
    private var modalReturn: View? = null
    private var modalJob: Job? = null

    /* ---- 自带键盘 ---- */
    private var kb: TvKeyboard? = null
    private var promptLayer: FrameLayout? = null
    private var promptReturn: View? = null

    private var loginJob: Job? = null

    /* ================================================================ 生命周期 */

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        ready = runCatching { Hongguo.init(this) }.isSuccess
        LibImages.init(this)
        requestedOrientation = if (isPhone) {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        } else {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
        root = FrameLayout(this).apply { setBackgroundColor(Ui.BG) }
        setContentView(root)
        buildFrame()
        val wanted = intent.getStringExtra(EXTRA_PAGE).orEmpty()
        if (wanted.isNotEmpty() && (NAV.any { it.first == wanted } || wanted == "me")) page = wanted
        showPage(page)
        val sid = intent.getStringExtra(EXTRA_SERIES_ID).orEmpty()
        if (sid.isNotEmpty()) {
            val card = Hongguo.Card(sid, intent.getStringExtra(EXTRA_SERIES_TITLE).orEmpty(), intent.getStringExtra(EXTRA_SERIES_COVER).orEmpty(), 0, "")
            root.post { openDetail(card) }
        }
    }

    override fun onResume() {
        super.onResume()
        // 从播放页回来：选集里「看到第几集」、历史列表要更新
        if (modal != null) refreshModalEpisodes()
        if (page == "hist" && !HongguoAccount.loggedIn) reload()
        updateFollowBadge()
    }

    override fun onPause() {
        Voice.onPause(this)
        super.onPause()
    }

    override fun onDestroy() {
        loginJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    @Deprecated("权限回调仍走 onRequestPermissionsResult")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        @Suppress("DEPRECATION")
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        Voice.onPermissionResult(this, requestCode, grantResults)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (Voice.handleKey(this, event)) return true
        if (TvPrompt.handleKey(this, event)) return true
        if (kb?.handleKey(event) == true) return true
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
            when {
                promptLayer != null -> closePrompt()
                modal != null -> closeModal()
                currentFocus != null && !isInSidebar(currentFocus!!) -> navViews[page]?.requestFocus() ?: finish()
                else -> finish()
            }
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_BACK) return true
        return super.dispatchKeyEvent(event)
    }

    private fun isInSidebar(v: View): Boolean {
        var p: View? = v
        while (p != null) {
            if (p.tag == "hg_sidebar") return true
            p = p.parent as? View
        }
        return false
    }

    /* ================================================================ 小工具 */

    private fun dp(v: Int): Int = Ui.dp(this, v)
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun text(s: String, size: Float, color: Int = Ui.TEXT, bold: Boolean = false, lines: Int = 0): TextView =
        TextView(this).apply {
            text = s
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            if (lines > 0) {
                maxLines = lines
                ellipsize = TextUtils.TruncateAt.END
            }
            includeFontPadding = false
        }

    private fun vCol(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        clipToPadding = false
    }

    private fun hRow(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = false
        clipToPadding = false
    }

    private fun roundClip(v: View, radiusDp: Int) {
        val r = dp(radiusDp).toFloat()
        v.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, r)
        }
        v.clipToOutline = true
    }

    /**
     * 可聚焦的文字按钮（导航、页签、筛选、按钮都用它）：
     * 选中 = 橙色淡底 + 橙字；聚焦 = 白底黑字（和 ZYTV 其它页面一致）；primary = 橙底。
     */
    private fun tab(label: String, selected: Boolean = false, primary: Boolean = false, radius: Int = Ui.R_PILL, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = 15f
            gravity = Gravity.CENTER
            isSingleLine = true
            setPadding(dp(14), dp(7), dp(14), dp(7))
            val normalBg = when {
                primary -> Ui.bg(this@HongguoActivity, Ui.ACCENT, radius)
                selected -> Ui.bg(this@HongguoActivity, Ui.ACCENT_SOFT, radius)
                else -> null
            }
            val normalText = when {
                primary -> Ui.ON_ACCENT
                selected -> Ui.ACCENT
                else -> Ui.TEXT_DIM
            }
            background = normalBg
            setTextColor(normalText)
            if (selected || primary) setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            isFocusable = true
            isFocusableInTouchMode = !isPhone
            isClickable = true
            setOnClickListener { onClick() }
            setOnFocusChangeListener { v, has ->
                (v as TextView).background = if (has) Ui.bg(this@HongguoActivity, Color.WHITE, radius) else normalBg
                v.setTextColor(if (has) Color.BLACK else normalText)
            }
        }

    private fun chipRow(options: List<Pair<String, String>>, current: String, onPick: (String) -> Unit): View {
        val row = hRow()
        options.forEach { (id, label) ->
            row.addView(tab(label, selected = id == current) { onPick(id) }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(4) })
        }
        return row
    }

    private fun hScroll(v: View): HorizontalScrollView = HorizontalScrollView(this).apply {
        isHorizontalScrollBarEnabled = false
        clipChildren = false
        clipToPadding = false
        addView(v)
    }

    /* ================================================================ 框架：左侧导航 + 右侧内容 */

    private fun buildFrame() {
        val frame = LinearLayout(this).apply {
            orientation = if (isPhone) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        }
        root.addView(frame, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val side = LinearLayout(this).apply {
            orientation = if (isPhone) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            tag = "hg_sidebar"
            setPadding(dp(12), dp(if (isPhone) 10 else 18), dp(12), dp(14))
            if (!isPhone) background = GradientDrawable().apply { setColor(0xFF0E0E12.toInt()) }
        }
        if (!isPhone) {
            val logo = hRow().apply { setPadding(dp(8), 0, 0, dp(16)) }
            logo.addView(View(this).apply { background = Ui.accentGradient(this@HongguoActivity, 8) }, LinearLayout.LayoutParams(dp(26), dp(26)))
            logo.addView(text("红果短剧", 18f, Ui.TEXT, bold = true).apply { setPadding(dp(10), 0, 0, 0) })
            side.addView(logo)
        }
        navViews.clear()
        fun navItem(id: String, label: String) {
            val v = tab(label, radius = 10) { showPage(id) }.apply {
                gravity = if (isPhone) Gravity.CENTER else Gravity.CENTER_VERTICAL or Gravity.START
                textSize = if (isPhone) 15f else 16f
                setPadding(dp(14), dp(9), dp(14), dp(9))
            }
            navViews[id] = v
            side.addView(v, if (isPhone) {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            } else {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(2) }
            })
        }
        NAV.forEach { (id, label) -> navItem(id, label) }
        if (!isPhone) side.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        navItem("me", if (HongguoAccount.loggedIn) "我的 · 已登录" else "我的")
        if (isPhone) {
            frame.addView(hScroll(side))
        } else {
            frame.addView(ScrollView(this).apply {
                isVerticalScrollBarEnabled = false
                isFillViewport = true
                tag = "hg_sidebar"
                addView(side)
            }, LinearLayout.LayoutParams(dp(176), ViewGroup.LayoutParams.MATCH_PARENT))
        }

        content = vCol().apply { setPadding(dp(if (isPhone) 14 else 28), dp(if (isPhone) 6 else 14), dp(if (isPhone) 14 else 28), 0) }
        frame.addView(content, if (isPhone) {
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        } else {
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        })
        updateFollowBadge()
    }

    private fun styleNav() {
        navViews.forEach { (id, v) ->
            val sel = id == page
            v.background = if (v.isFocused) Ui.bg(this, Color.WHITE, 10) else if (sel) Ui.bg(this, Ui.ACCENT_SOFT, 10) else null
            v.setTextColor(if (v.isFocused) Color.BLACK else if (sel) Ui.ACCENT else Ui.TEXT_DIM)
            v.setTypeface(Typeface.DEFAULT, if (sel) Typeface.BOLD else Typeface.NORMAL)
            v.setOnFocusChangeListener { view, has ->
                val s = id == page
                (view as TextView).background = if (has) Ui.bg(this, Color.WHITE, 10) else if (s) Ui.bg(this, Ui.ACCENT_SOFT, 10) else null
                view.setTextColor(if (has) Color.BLACK else if (s) Ui.ACCENT else Ui.TEXT_DIM)
            }
        }
    }

    /** 追更的角标：本机追剧里有更新的部数 */
    private fun updateFollowBadge() {
        val v = navViews["follow"] ?: return
        val n = prefs.follows().count { it.sourceUrl == Hongguo.SOURCE_URL && it.newCount > 0 }
        v.text = if (n > 0) "追更 · $n" else "追更"
    }

    /* ================================================================ 页面 */

    private fun showPage(id: String) {
        val changed = id != page
        page = id
        loginJob?.cancel()
        styleNav()
        content.removeAllViews()
        listBox = null
        listScroll = null
        listViews.clear()
        status = null
        firstFocusDone = !changed && currentFocus != null && !isInSidebar(currentFocus!!)

        // 顶部一行：当前位置 + 账号状态
        val top = hRow()
        top.addView(text(NAV.firstOrNull { it.first == id }?.second ?: "我的", 13f, Ui.TEXT_FAINT))
        top.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        top.addView(text(
            if (HongguoAccount.loggedIn) "● 已登录红果账号" + HongguoAccount.nickname.let { if (it.isNotEmpty()) " · $it" else "" }
            else "○ 未登录（点赞 / 预约需要登录）",
            13f, if (HongguoAccount.loggedIn) Ui.OK else Ui.TEXT_FAINT,
        ))
        content.addView(top)

        if (!ready) {
            content.addView(text("红果模块初始化失败：重新安装一次 ZYTV 试试", 16f, Ui.DANGER).apply { setPadding(0, dp(40), 0, 0) })
            return
        }
        when (id) {
            "rank" -> buildRank()
            "me" -> buildMe()
            else -> buildGridPage(id)
        }
    }

    private fun header(title: String): LinearLayout {
        val row = hRow().apply { setPadding(0, dp(12), 0, dp(10)) }
        row.addView(text(title, if (isPhone) 24f else 30f, Ui.TEXT, bold = true).apply { setPadding(0, 0, dp(16), 0) })
        content.addView(row)
        return row
    }

    private fun addStatus(into: ViewGroup = content) {
        val st = text("", 13f, Ui.TEXT_FAINT).apply { setPadding(0, dp(2), 0, dp(6)) }
        status = st
        into.addView(st)
    }

    /* ---------------------------------------------------------------- 海报网格类的页面 */

    private fun buildGridPage(id: String) {
        val hdr = header(NAV.first { it.first == id }.second)
        when (id) {
            "rec" -> hdr.addView(chipRow(listOf("guess" to "猜你喜欢", "hot" to "最热", "latest" to "最新"), recTab) { recTab = it; showPage(page) })
            "new" -> {
                hdr.addView(chipRow(listOf("new" to "新剧推荐", "recent" to "上新日历"), newTab) { newTab = it; showPage(page) })
                hdr.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
                hdr.addView(chipRow(Hongguo.GENDER_OPTIONS, newGender) { newGender = it; showPage(page) })
                if (newTab == "recent") {
                    content.addView(chipRow(Hongguo.WINDOW_OPTIONS, newWindow) { newWindow = it; showPage(page) },
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })
                }
            }
            "find" -> buildFindBar()
        }
        val needLogin = (id == "like" || id == "reserve") && !HongguoAccount.loggedIn
        if (needLogin) {
            val box = vCol().apply { gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, dp(60), 0, 0) }
            box.addView(text("登录红果账号后才能看${NAV.first { it.first == id }.second}", 20f, Ui.TEXT, bold = true))
            box.addView(text("在「我的」里用手机红果 App 扫码登录，手机上的点赞、预约都会同步过来", 14f, Ui.TEXT_DIM).apply { setPadding(0, dp(10), 0, dp(18)) })
            box.addView(tab("去登录", primary = true) { showPage("me") })
            content.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            return
        }
        addStatus()
        buildListArea()
        if (id == "follow") refreshFollowCounts()
        reloadIfNeeded()
    }

    private fun buildListArea() {
        val dm = resources.displayMetrics
        val availDp = dm.widthPixels / dm.density - (if (isPhone) 28f else 176f + 56f) - 8f
        cardW = if (isPhone) 104 else 118
        val gap = if (isPhone) 10 else 16
        columns = ((availDp + gap) / (cardW + gap)).toInt().coerceIn(3, 10)
        val box = vCol().apply { setPadding(dp(6), dp(6), dp(6), dp(48)) }
        val sc = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            addView(box)
        }
        sc.setOnScrollChangeListener { _, _, y, _, _ ->
            if (y + sc.height >= box.height - dp(400)) loadList(more = true)
        }
        listBox = box
        listScroll = sc
        content.addView(sc, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    /* ---------------------------------------------------------------- 找剧：搜索 + 筛选 */

    private fun buildFindBar() {
        val bar = hRow().apply { setPadding(0, 0, 0, dp(8)) }
        val box = tab(if (findQuery.isEmpty()) "输入剧名 / 关键词" else "搜索：$findQuery", radius = 10) { promptSearch() }.apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setTextColor(if (findQuery.isEmpty()) Ui.TEXT_FAINT else Ui.TEXT)
            background = Ui.bg(this@HongguoActivity, Ui.SURFACE, 10, strokeDp = 2, strokeColor = Ui.ACCENT)
            setPadding(dp(14), dp(9), dp(14), dp(9))
            setOnFocusChangeListener { v, has ->
                (v as TextView).background = if (has) Ui.bg(this@HongguoActivity, Color.WHITE, 10)
                else Ui.bg(this@HongguoActivity, Ui.SURFACE, 10, strokeDp = 2, strokeColor = Ui.ACCENT)
                v.setTextColor(if (has) Color.BLACK else if (findQuery.isEmpty()) Ui.TEXT_FAINT else Ui.TEXT)
            }
        }
        bar.addView(box, LinearLayout.LayoutParams(dp(if (isPhone) 200 else 320), ViewGroup.LayoutParams.WRAP_CONTENT))
        bar.addView(tab("搜索", primary = true, radius = 10) { promptSearch() }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(10) })
        if (findQuery.isNotEmpty()) {
            bar.addView(tab("清除", radius = 10) { findQuery = ""; showPage(page) }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(6) })
        }
        bar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        if (findQuery.isEmpty()) {
            bar.addView(text("筛选：" + filterSummary(), 13f, Ui.TEXT_DIM, lines = 1).apply { setPadding(dp(8), 0, dp(10), 0) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f))
            bar.addView(tab(if (filterOpen) "收起筛选" else "展开筛选", radius = 10) { filterOpen = !filterOpen; showPage(page) })
        }
        content.addView(bar)
        if (filterOpen && findQuery.isEmpty()) {
            val panel = vCol().apply {
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = Ui.bg(this@HongguoActivity, Ui.SURFACE, 12)
            }
            fun line(label: String, v: View) {
                val r = hRow().apply { setPadding(0, dp(2), 0, dp(2)) }
                r.addView(text(label, 13f, Ui.TEXT_FAINT).apply { minWidth = dp(44) })
                r.addView(hScroll(v), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                panel.addView(r)
            }
            line("排序", chipRow(Hongguo.SORT_OPTIONS, findSort) { findSort = it; showPage(page) })
            line("体裁", chipRow(Hongguo.GENRE_OPTIONS, findGenre) { findGenre = it; showPage(page) })
            line("题材", chipRow(listOf("" to "全部") + Hongguo.themes().map { it to it }, findTheme) { findTheme = it; showPage(page) })
            line("状态", chipRow(Hongguo.STATUS_OPTIONS, findStatus) { findStatus = it; showPage(page) })
            line("频道", chipRow(Hongguo.GENDER_OPTIONS, findGender) { findGender = it; showPage(page) })
            content.addView(panel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
        }
    }

    private fun filterSummary(): String = listOf(
        Hongguo.SORT_OPTIONS.firstOrNull { it.first == findSort }?.second,
        Hongguo.GENRE_OPTIONS.firstOrNull { it.first == findGenre }?.second?.takeIf { findGenre != "short_play" },
        findTheme.takeIf { it.isNotEmpty() },
        findStatus.takeIf { it.isNotEmpty() },
        findGender.takeIf { it.isNotEmpty() },
    ).filterNotNull().joinToString(" · ").ifEmpty { "最高热度" }

    /** 自带键盘输入剧名（带红果的联想词） */
    private fun promptSearch() {
        tvPrompt("找剧", findQuery, "输入剧名 / 关键词（拼音首字母也行）") { q ->
            findQuery = q.trim()
            showPage("find")
        }
    }

    private fun tvPrompt(title: String, initial: String, hint: String, onDone: (String) -> Unit) {
        closePrompt()
        promptReturn = currentFocus
        val layer = FrameLayout(this).apply {
            setBackgroundColor(0xF20A0A0D.toInt())
            isClickable = true
        }
        val box = vCol().apply { setPadding(dp(56), dp(48), dp(56), 0) }
        box.addView(text(title, 26f, Ui.TEXT, bold = true))
        val et = NoScrollEditText(this).apply {
            kbSuggest = true
            setText(initial)
            setSelection(initial.length)
            setHint(hint)
            setSingleLine(true)
            textSize = 20f
            setTextColor(Ui.TEXT)
            setHintTextColor(Ui.TEXT_FAINT)
            background = Ui.bg(this@HongguoActivity, Ui.SURFACE, 12)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            showSoftInputOnFocus = false
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            inputType = InputType.TYPE_CLASS_TEXT
        }
        box.addView(et, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)).apply { topMargin = dp(16) })
        box.addView(text("方向键选字，OK 输入；按「完成」搜索，返回键取消", 13f, Ui.TEXT_FAINT).apply { setPadding(0, dp(10), 0, 0) })
        layer.addView(box, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(layer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        promptLayer = layer
        val k = TvKeyboard(
            this,
            layer,
            qrUrl = { "" },
            qrBitmap = { _, _ -> null },
            suggest = { q, cb ->
                scope.launch {
                    val list = withContext(Dispatchers.IO) { Hongguo.suggestions(q) }
                    cb(list)
                }
            },
            onSystemIme = { e ->
                e.showSoftInputOnFocus = true
                e.requestFocus()
                (getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)?.showSoftInput(e, 0)
            },
        )
        kb = k
        et.setOnEditorActionListener { _, _, _ ->
            val v = et.text.toString()
            closePrompt()
            onDone(v)
            true
        }
        et.setOnClickListener { if (!k.isOpen) k.open(et) }
        // 键盘上按返回：连弹窗一起关掉（不用再按一次）
        k.onClosed = { reason -> if (reason == "back") closePrompt() }
        k.open(et)
    }

    private fun closePrompt() {
        kb?.dismissSilently()
        kb = null
        promptLayer?.let { root.removeView(it) }
        promptLayer = null
        promptReturn?.takeIf { it.isAttachedToWindow }?.requestFocus()
        promptReturn = null
    }

    /* ---------------------------------------------------------------- 排行榜 */

    private fun buildRank() {
        val hdr = header("排行榜")
        if (board == "hot") hdr.addView(chipRow(HOT_TYPES, hotType) { hotType = it; showPage(page) })
        val body = LinearLayout(this).apply {
            orientation = if (isPhone) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        }
        val boards = LinearLayout(this).apply {
            orientation = if (isPhone) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            setPadding(0, 0, dp(if (isPhone) 0 else 18), dp(if (isPhone) 8 else 0))
        }
        BOARDS.forEach { (id, label) ->
            boards.addView(tab(label, selected = id == board, radius = 10) { board = id; showPage(page) }.apply {
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                setPadding(dp(16), dp(8), dp(16), dp(8))
            }, LinearLayout.LayoutParams(
                if (isPhone) ViewGroup.LayoutParams.WRAP_CONTENT else dp(118), ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(2) })
        }
        body.addView(if (isPhone) hScroll(boards) else boards)
        val right = vCol()
        val title = hRow().apply { setPadding(0, 0, 0, dp(4)) }
        val boardName = BOARDS.first { it.first == board }.second + if (board == "hot" && hotType != "hot-drama") " · " + HOT_TYPES.first { it.first == hotType }.second else ""
        title.addView(text(boardName, 18f, Ui.TEXT, bold = true).apply { setPadding(0, 0, dp(10), 0) })
        right.addView(title)
        addStatus(right)
        val box = vCol().apply { setPadding(dp(4), 0, dp(4), dp(48)) }
        val sc = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            addView(box)
        }
        sc.setOnScrollChangeListener { _, _, y, _, _ ->
            if (y + sc.height >= box.height - dp(400)) loadList(more = true)
        }
        listBox = box
        listScroll = sc
        right.addView(sc, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        body.addView(right, if (isPhone) {
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        } else {
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        })
        content.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        reloadIfNeeded()
    }

    private fun rankRow(c: Hongguo.Card, index: Int): View {
        val row = hRow().apply { setPadding(0, dp(8), 0, dp(8)) }
        val color = when (c.rank) { 1 -> Ui.DANGER; 2 -> Ui.ACCENT; 3 -> Ui.STAR; else -> Ui.TEXT_FAINT }
        row.addView(text(if (c.rank > 0) c.rank.toString() else "", 22f, color, bold = true).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(dp(36), ViewGroup.LayoutParams.WRAP_CONTENT))
        val cover = FrameLayout(this).apply { background = Ui.bg(this@HongguoActivity, Ui.SURFACE, 8) }
        roundClip(cover, 8)
        val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        cover.addView(iv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        loadImage(iv, c.cover, dp(72), dp(100))
        row.addView(cover, LinearLayout.LayoutParams(dp(72), dp(100)).apply { leftMargin = dp(6); rightMargin = dp(14) })
        val info = vCol()
        info.addView(text(c.title, 17f, Ui.TEXT, bold = true, lines = 1))
        val meta = listOf(
            c.score.takeIf { it.isNotEmpty() }?.let { "$it 分" },
            c.episodeCount.takeIf { it > 0 }?.let { "全 $it 集" },
            c.upcoming.takeIf { it.isNotEmpty() },
            c.heat.takeIf { it.isNotEmpty() },
        ).filterNotNull().joinToString(" · ")
        info.addView(text(meta, 12f, Ui.TEXT_DIM, lines = 1).apply { setPadding(0, dp(6), 0, 0) })
        if (c.summary.isNotEmpty()) info.addView(text(c.summary, 13f, Ui.TEXT_DIM, lines = 2).apply { setPadding(0, dp(6), 0, 0); setLineSpacing(0f, 1.2f) })
        row.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val btns = vCol().apply { gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(12), 0, 0, 0) }
        val play = tab(if (c.upcoming.isEmpty()) "▶ 播放" else "未上线", primary = c.upcoming.isEmpty(), radius = 8) {
            if (c.upcoming.isNotEmpty()) toast("《${c.title}》还没上线：${c.upcoming}") else quickPlay(c)
        }
        btns.addView(play)
        btns.addView(tab("详情", radius = 8) { openDetail(c) }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        play.setOnFocusChangeListener { v, has ->
            (v as TextView).background = if (has) Ui.bg(this, Color.WHITE, 8) else if (c.upcoming.isEmpty()) Ui.bg(this, Ui.ACCENT, 8) else null
            v.setTextColor(if (has) Color.BLACK else if (c.upcoming.isEmpty()) Ui.ON_ACCENT else Ui.TEXT_DIM)
            if (has) onItemFocus(index)
        }
        row.addView(btns)
        val wrap = vCol()
        wrap.addView(row)
        wrap.addView(View(this).apply { setBackgroundColor(Ui.SURFACE) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
        wrap.tag = play
        return wrap
    }

    /* ---------------------------------------------------------------- 我的：账号 + 设置 */

    private fun buildMe() {
        header("我的")
        val body = LinearLayout(this).apply { orientation = if (isPhone) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL }
        val acct = vCol().apply {
            setPadding(dp(20), dp(18), dp(20), dp(18))
            background = Ui.bg(this@HongguoActivity, Ui.SURFACE, Ui.R_CARD)
        }
        if (HongguoAccount.loggedIn) {
            val head = hRow()
            val face = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = Ui.bg(this@HongguoActivity, Ui.SURFACE_HI, Ui.R_PILL) }
            roundClip(face, 30)
            loadImage(face, HongguoAccount.avatar, dp(60), dp(60))
            head.addView(face, LinearLayout.LayoutParams(dp(60), dp(60)))
            val names = vCol().apply { setPadding(dp(14), 0, 0, 0) }
            names.addView(text(HongguoAccount.nickname.ifEmpty { "红果用户" }, 20f, Ui.TEXT, bold = true))
            val stats = text(HongguoAccount.userId.takeIf { it.isNotEmpty() }?.let { "ID $it" }.orEmpty(), 13f, Ui.TEXT_DIM).apply { setPadding(0, dp(6), 0, 0) }
            names.addView(stats)
            head.addView(names)
            acct.addView(head)
            scope.launch {
                val st = withContext(Dispatchers.IO) { runCatching { HongguoAccount.stats() }.getOrNull() } ?: return@launch
                stats.text = listOfNotNull(st.follows?.let { "关注 $it" }, st.fans?.let { "粉丝 $it" }, st.likes?.let { "获赞 $it" },
                    HongguoAccount.userId.takeIf { it.isNotEmpty() }?.let { "ID $it" }).joinToString("  ·  ")
            }
            acct.addView(text("电视上的观看进度、追剧和收藏会同步到红果账号；历史、点赞、预约和手机上的一致。", 14f, Ui.TEXT_DIM).apply {
                setPadding(0, dp(14), 0, dp(16)); setLineSpacing(0f, 1.3f)
            })
            acct.addView(tab("退出登录", radius = 10) {
                AlertDialog.Builder(this)
                    .setTitle("退出红果账号？")
                    .setMessage("只清掉这台设备上的登录态，本机的最近播放和追剧不受影响。")
                    .setPositiveButton("退出") { _, _ ->
                        HongguoAccount.logout()
                        toast("已退出红果账号")
                        rebuildFrame()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            })
        } else {
            acct.addView(text("扫码登录红果账号", 20f, Ui.TEXT, bold = true))
            val row = LinearLayout(this).apply {
                orientation = if (isPhone) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(12), 0, 0)
            }
            val qrBox = FrameLayout(this).apply {
                background = Ui.bg(this@HongguoActivity, Color.WHITE, Ui.R_CARD)
                setPadding(dp(8), dp(8), dp(8), dp(8))
            }
            val qr = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
            qrBox.addView(qr, FrameLayout.LayoutParams(dp(170), dp(170)))
            row.addView(qrBox)
            val side = vCol().apply { setPadding(dp(if (isPhone) 0 else 18), dp(if (isPhone) 12 else 0), 0, 0) }
            val state = text("正在获取二维码…", 16f, Ui.TEXT, bold = true)
            side.addView(state)
            side.addView(text("1. 打开手机上的红果短剧 App\n2. 用「扫一扫」扫左边的二维码\n3. 在手机上确认登录", 14f, Ui.TEXT_DIM).apply {
                setPadding(0, dp(10), 0, dp(10)); setLineSpacing(0f, 1.4f)
            })
            side.addView(text("凭证只存在本机。第一次登录的手机号要先在官方红果 App 里登录过一次。", 12f, Ui.TEXT_FAINT).apply { setPadding(0, 0, 0, dp(12)) })
            side.addView(tab("刷新二维码", radius = 10) { startLogin(qr, state) })
            row.addView(side, LinearLayout.LayoutParams(if (isPhone) ViewGroup.LayoutParams.MATCH_PARENT else 0, ViewGroup.LayoutParams.WRAP_CONTENT, if (isPhone) 0f else 1f))
            acct.addView(row)
            startLogin(qr, state)
        }
        body.addView(acct, if (isPhone) LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        else LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f))

        val set = vCol().apply {
            setPadding(dp(20), dp(18), dp(20), dp(18))
            background = Ui.bg(this@HongguoActivity, Ui.SURFACE, Ui.R_CARD)
        }
        set.addView(text("播放设置", 18f, Ui.TEXT, bold = true).apply { setPadding(0, 0, 0, dp(10)) })
        fun toggle(label: String, on: Boolean, flip: () -> Unit) {
            val r = hRow().apply { setPadding(0, dp(4), 0, dp(4)) }
            r.addView(text(label, 15f, Ui.TEXT_DIM), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            r.addView(tab(if (on) "开" else "关", selected = on, radius = 10) { flip(); showPage("me") })
            set.addView(r)
        }
        toggle("弹幕", prefs.danmakuEnabled) { prefs.danmakuEnabled = !prefs.danmakuEnabled }
        toggle("一集放完自动播下一集", prefs.autoNext) { prefs.autoNext = !prefs.autoNext }
        toggle("记住进度并续播", prefs.resumeEnabled) { prefs.resumeEnabled = !prefs.resumeEnabled }
        set.addView(text("更多播放设置在 ZYTV「设置 → 播放」里", 12f, Ui.TEXT_FAINT).apply { setPadding(0, dp(10), 0, 0) })
        body.addView(set, if (isPhone) LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }
        else LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(16) })
        content.addView(ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(body) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    /** 取二维码并每 2 秒问一次；离开「我的」就停 */
    private fun startLogin(qr: ImageView, state: TextView) {
        loginJob?.cancel()
        loginJob = scope.launch {
            try {
                state.text = "正在获取二维码…"
                state.setTextColor(Ui.TEXT)
                qr.alpha = 1f
                val (bmp, seconds) = withContext(Dispatchers.IO) { HongguoAccount.startQr() }
                qr.setImageBitmap(bmp)
                state.text = "等待扫码…（${if (seconds > 0) "${seconds / 60} 分钟" else "几分钟"}内有效）"
                while (page == "me") {
                    delay(2_000L)
                    if (page != "me") break
                    if (withContext(Dispatchers.IO) { HongguoAccount.pollQr() }) {
                        toast("红果登录成功" + HongguoAccount.nickname.let { if (it.isNotEmpty()) "：$it" else "" })
                        page = "hist"
                        rebuildFrame()
                        return@launch
                    }
                }
                withContext(Dispatchers.IO) { HongguoAccount.cancelQr() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                HongguoAccount.cancelQr()
                throw e
            } catch (e: Exception) {
                state.text = HongguoAccount.readableFailure(e, "登录")
                state.setTextColor(Ui.DANGER)
                qr.alpha = 0.25f
            }
        }
    }

    /** 登录状态变了：导航（「我的 · 已登录」）和列表都要重建 */
    private fun rebuildFrame() {
        root.removeAllViews()
        modal = null
        listKey = ""
        buildFrame()
        showPage(page)
        navViews[page]?.requestFocus()
    }

    /* ================================================================ 列表加载 */

    private fun currentKey(): String = when (page) {
        "rec" -> "rec|$recTab"
        "rank" -> "rank|$board|$hotType"
        "new" -> "new|$newTab|$newGender|$newWindow"
        "find" -> "find|$findQuery|$findSort|$findGenre|$findTheme|$findStatus|$findGender"
        else -> page + "|" + HongguoAccount.loggedIn
    }

    private fun fetch(key: String, offset: Int, seen: List<String>): Hongguo.Page {
        val loggedIn = HongguoAccount.loggedIn
        return when (page) {
            "rec" -> when (recTab) {
                "hot" -> Hongguo.hot(offset, seen)
                "latest" -> Hongguo.latest(offset, seen)
                else -> Hongguo.guess(offset, seen)
            }
            "rank" -> when (board) {
                "hot" -> Hongguo.rank(hotType, offset)
                "upcoming" -> Hongguo.upcoming(offset)
                else -> Hongguo.rank(board, offset)
            }
            "new" -> if (newTab == "recent") Hongguo.recent(newWindow, newGender, offset, seen) else Hongguo.newReleases(newGender, offset, seen)
            "find" -> if (findQuery.isNotEmpty()) Hongguo.search(findQuery, offset)
            else Hongguo.find(findGenre, findSort, findTheme, findStatus, findGender, offset = offset, seen = seen)
            else -> {
                // 账号 / 本机列表：一次拿完
                if (offset > 0) return Hongguo.Page(emptyList(), false, offset)
                val list = when (page) {
                    "hist" -> if (loggedIn) HongguoAccount.history() else localHistory()
                    "fav" -> if (loggedIn) HongguoAccount.favorites() else localFavorites()
                    "like" -> HongguoAccount.likes()
                    "reserve" -> HongguoAccount.reservations()
                    "follow" -> localFollows()
                    else -> emptyList()
                }
                Hongguo.Page(list.distinctBy { it.id }, false, 1)
            }
        }
    }

    private fun localHistory(): List<Hongguo.Card> = prefs.history()
        .filter { it.sourceUrl == Hongguo.SOURCE_URL && it.vodId.isNotEmpty() }
        .map { Hongguo.Card(it.vodId, it.title, it.cover, it.episodeCount, "", heat = it.episodeLabel.ifEmpty { "看过" }) }

    private fun localFavorites(): List<Hongguo.Card> = prefs.favShows()
        .filter { it.sourceUrl == Hongguo.SOURCE_URL }
        .map { Hongguo.Card(it.vodId, it.title, it.cover, 0, "") }

    private fun localFollows(): List<Hongguo.Card> = prefs.follows()
        .filter { it.sourceUrl == Hongguo.SOURCE_URL }
        .sortedWith(compareByDescending<FollowShow> { it.newCount }.thenByDescending { it.updatedAt })
        .map { f ->
            Hongguo.Card(f.vodId, f.title, f.cover, f.episodeCount, "",
                heat = if (f.newCount > 0) "更新 ${f.newCount} 集" else "看到第 ${f.seenCount.coerceAtLeast(1)} 集")
        }

    /** 追更：进页面时拉一次最新集数，有变化就重画 */
    private fun refreshFollowCounts() {
        val ids = prefs.follows().filter { it.sourceUrl == Hongguo.SOURCE_URL }.map { it.vodId }
        if (ids.isEmpty()) return
        scope.launch {
            val counts = withContext(Dispatchers.IO) { runCatching { Hongguo.episodeCounts(ids) }.getOrNull() } ?: return@launch
            val fresh = prefs.applyFollowCounts(counts.mapKeys { "${Hongguo.SOURCE_URL}#${it.key}" })
            updateFollowBadge()
            if (page == "follow" && fresh > 0) reload()
        }
    }

    private fun reloadIfNeeded() {
        val key = currentKey()
        if (key == listKey && items.isNotEmpty() && !loading) {
            renderAppend()
            updateStatus()
            restoreFocus()
        } else {
            reload()
        }
    }

    private fun reload() {
        listJob?.cancel()
        items.clear()
        next = 0
        hasMore = true
        loading = false
        error = ""
        listKey = currentKey()
        listBox?.removeAllViews()
        listViews.clear()
        loadList(more = false)
    }

    private fun loadList(more: Boolean) {
        if (!ready || listBox == null) return
        if (more && (loading || !hasMore || items.isEmpty())) return
        val key = listKey
        val offset = next
        val seen = items.map { it.id }
        val t = ++token
        loading = true
        error = ""
        updateStatus()
        listJob = scope.launch {
            try {
                val p = withContext(Dispatchers.IO) { fetch(key, offset, seen) }
                if (key != listKey) return@launch
                val known = items.map { it.id }.toHashSet()
                items.addAll(p.items.filter { known.add(it.id) })
                next = p.next
                hasMore = p.hasMore
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                error = if (e is com.hongguo.account.protocol.AccountProtocolException) HongguoAccount.readableFailure(e, "加载")
                else Hongguo.readableFailure(e, "加载")
            } finally {
                if (t == token) loading = false
            }
            if (key != listKey) return@launch
            renderAppend()
            updateStatus()
            if (!firstFocusDone && items.isNotEmpty() && (currentFocus == null || modal == null && !isInSidebar(currentFocus ?: root))) {
                firstFocusDone = true
                focusItem(0)
            }
        }
    }

    private fun updateStatus() {
        val st = status ?: return
        st.text = when {
            error.isNotEmpty() && items.isEmpty() -> "加载失败：$error（换个页签再回来重试）"
            loading && items.isEmpty() -> "正在加载…"
            items.isEmpty() -> when (page) {
                "find" -> if (findQuery.isNotEmpty()) "没有搜到「$findQuery」" else "没有符合条件的剧，换个筛选试试"
                "hist" -> "还没有看过红果短剧"
                "fav" -> "还没有收藏：在详情里点「收藏」"
                "follow" -> "还没有追剧：在详情里点「追剧」，有更新会显示在这里"
                "reserve" -> "还没有预约"
                "like" -> "还没有点赞过"
                else -> "暂时没有内容"
            }
            else -> "已加载 ${items.size} 部" + when {
                loading -> " · 加载中…"
                !hasMore -> " · 到底了"
                else -> " · 往下翻自动加载"
            } + if (page == "find" && findQuery.isNotEmpty()) " · 搜索时不按筛选条件" else ""
        }
        st.setTextColor(if (error.isNotEmpty() && items.isEmpty()) Ui.DANGER else Ui.TEXT_FAINT)
    }

    /** 把还没画的条目补到末尾（续页只追加，不重建，焦点和滚动位置都不动） */
    private fun renderAppend() {
        val box = listBox ?: return
        for (i in listViews.size until items.size) {
            val c = items[i]
            if (page == "rank") {
                val v = rankRow(c, i)
                box.addView(v)
                listViews.add(v)
                continue
            }
            var row = if (i % columns == 0) null else box.getChildAt(box.childCount - 1) as? LinearLayout
            if (row == null) {
                row = hRow().apply { setPadding(0, dp(8), 0, dp(8)) }
                box.addView(row)
            }
            val v = posterCard(c, i)
            row.addView(v, LinearLayout.LayoutParams(dp(cardW), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(if (isPhone) 10 else 16)
            })
            listViews.add(v)
        }
    }

    private fun onItemFocus(index: Int) {
        val perRow = if (page == "rank") 1 else columns
        if (index >= items.size - perRow * 2) loadList(more = true)
    }

    private var lastFocusIndex = 0

    private fun focusItem(index: Int) {
        val v = listViews.getOrNull(index.coerceIn(0, (listViews.size - 1).coerceAtLeast(0))) ?: return
        val target = (v.tag as? View) ?: v.findFocus() ?: focusableIn(v)
        target?.requestFocus()
    }

    private fun focusableIn(v: View): View? {
        if (v.isFocusable) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) focusableIn(v.getChildAt(i))?.let { return it }
        return null
    }

    private fun restoreFocus() {
        root.post { if (modal == null && promptLayer == null) focusItem(lastFocusIndex) }
    }

    /* ---------------------------------------------------------------- 海报卡 */

    private fun posterCard(c: Hongguo.Card, index: Int): View {
        val w = dp(cardW)
        val h = w * 3 / 2
        val col = vCol()
        val card = FrameLayout(this).apply { background = Ui.bg(this@HongguoActivity, Ui.SURFACE, 10) }
        roundClip(card, 10)
        card.addView(text(c.title, 13f, Ui.TEXT_FAINT, bold = true, lines = 4).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(8), 0)
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        card.addView(iv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        loadImage(iv, c.cover, w, h)
        // 左上角：更新 N 集 / 上线时间 / 第 N 季
        val season = Hongguo.seasonNumber(c.title)
        val tagText = when {
            c.upcoming.isNotEmpty() -> c.upcoming
            page == "follow" && c.heat.startsWith("更新") -> c.heat
            season > 1 -> "第 $season 季"
            else -> ""
        }
        if (tagText.isNotEmpty()) {
            val accent = c.upcoming.isEmpty() && c.heat.startsWith("更新")
            card.addView(text(tagText, 11f, if (accent) Ui.ON_ACCENT else Color.WHITE, bold = true, lines = 1).apply {
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = Ui.bg(this@HongguoActivity, if (accent) Ui.ACCENT else 0xB3000000.toInt(), 6)
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
                setMargins(dp(6), dp(6), dp(6), 0)
            })
        }
        // 右下角：集数
        if (c.episodeCount > 0) {
            card.addView(text("共 ${c.episodeCount} 集", 11f, Color.WHITE).apply {
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = Ui.bg(this@HongguoActivity, 0x99000000.toInt(), 6)
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                setMargins(0, 0, dp(6), dp(6))
            })
        }
        focusCard(card) {
            lastFocusIndex = index
            onItemFocus(index)
        }
        card.setOnClickListener {
            lastFocusIndex = index
            if (c.upcoming.isNotEmpty()) toast("《${c.title}》还没上线：${c.upcoming}") else openDetail(c, card)
        }
        col.addView(card, LinearLayout.LayoutParams(w, h))
        col.addView(text(c.title, 13f, Ui.TEXT, lines = 1).apply { setPadding(dp(2), dp(7), dp(2), 0) },
            LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT))
        val sub = when {
            page == "hist" || page == "follow" -> c.heat
            c.score.isNotEmpty() -> "${c.score} 分"
            c.heat.isNotEmpty() -> c.heat
            else -> ""
        }
        if (sub.isNotEmpty()) {
            col.addView(text(sub, 12f, if (c.score.isNotEmpty() && page != "hist" && page != "follow") Ui.STAR else Ui.TEXT_DIM, lines = 1).apply {
                setPadding(dp(2), dp(3), dp(2), 0)
            }, LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        col.tag = card
        return col
    }

    /** 聚焦放大 + 白色描边（和媒体库的海报一致） */
    private fun focusCard(v: View, onFocus: () -> Unit) {
        v.isFocusable = true
        v.isFocusableInTouchMode = !isPhone
        v.isClickable = true
        val ring = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setStroke(dp(3), Ui.FOCUS)
            setColor(Color.TRANSPARENT)
        }
        v.setOnFocusChangeListener { view, has ->
            view.animate().scaleX(if (has) 1.07f else 1f).scaleY(if (has) 1.07f else 1f).setDuration(130).start()
            view.translationZ = if (has) dp(8).toFloat() else 0f
            view.foreground = if (has) ring else null
            if (has) onFocus()
        }
    }

    private fun loadImage(iv: ImageView, url: String, w: Int, h: Int) {
        if (url.isEmpty()) return
        iv.tag = url
        LibImages.load(url, w, h) { b -> if (iv.tag == url && b != null) iv.setImageBitmap(b) }
    }

    /* ================================================================ 播放 */

    private fun resumeIndex(eps: List<String>): Int {
        val started = eps.indexOfLast { prefs.isStarted(it) }
        if (started < 0) return 0
        return if (prefs.isWatched(eps[started]) && started < eps.lastIndex) started + 1 else started
    }

    private fun play(c: Hongguo.Card, d: Detail, index: Int, fromStart: Boolean = false) {
        if (d.episodes.isEmpty()) return
        val title = d.info.title.ifEmpty { c.title }
        val cover = d.info.cover.ifEmpty { c.cover }
        CrashLog.breadcrumb("红果播放：$title 第 ${index + 1}/${d.episodes.size} 集")
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            putStringArrayListExtra(PlayerActivity.EXTRA_URLS, ArrayList(d.episodes))
            putExtra(PlayerActivity.EXTRA_INDEX, index.coerceIn(0, d.episodes.lastIndex))
            putExtra(PlayerActivity.EXTRA_TITLE, title)
            putExtra(PlayerActivity.EXTRA_COVER, cover)
            putExtra(PlayerActivity.EXTRA_FROM_START, fromStart)
            putExtra(PlayerActivity.EXTRA_SERIES_KEY, Hongguo.seriesKey(c.id))
            putExtra(PlayerActivity.EXTRA_SOURCE_NAME, Hongguo.SOURCE_NAME)
            putExtra(PlayerActivity.EXTRA_SOURCE_URL, Hongguo.SOURCE_URL)
            putExtra(PlayerActivity.EXTRA_VOD_ID, c.id)
        })
    }

    /** 排行榜的「播放」：拿到选集直接从上次看到的地方播 */
    private fun quickPlay(c: Hongguo.Card) {
        toast("正在打开《${c.title}》…")
        scope.launch {
            val d = withContext(Dispatchers.IO) { runCatching { Hongguo.detail(Hongguo.toSearchItem(c)) } }
            d.onSuccess { play(c, it, resumeIndex(it.episodes)) }
                .onFailure { toast(Hongguo.readableFailure(it, "获取选集")) }
        }
    }

    /* ================================================================ 详情弹窗 */

    private var mCard: Hongguo.Card? = null
    private var mDetail: Detail? = null
    private var mTab = "eps"
    private var mSeasons: List<Hongguo.Season>? = null
    private var mRelated: List<Hongguo.Card>? = null
    private var mBody: LinearLayout? = null
    private var mPlayBtn: TextView? = null
    private var mMeta: TextView? = null
    private var mDesc: TextView? = null
    private var mTitle: TextView? = null
    private var mCover: ImageView? = null

    private fun openDetail(c: Hongguo.Card, from: View? = currentFocus) {
        modalJob?.cancel()
        if (modal == null) modalReturn = from
        modal?.let { root.removeView(it) }
        mCard = c
        mDetail = null
        mTab = "eps"
        mSeasons = null
        mRelated = null

        val layer = FrameLayout(this).apply {
            setBackgroundColor(0xB3000000.toInt())
            isClickable = true
            setOnClickListener { closeModal() }
        }
        val dm = resources.displayMetrics
        val panelW = (dm.widthPixels - dp(if (isPhone) 16 else 96)).coerceAtMost(dp(840))
        val panelH = dm.heightPixels - dp(if (isPhone) 24 else 48)
        val panel = vCol().apply {
            background = Ui.bg(this@HongguoActivity, Ui.SURFACE, 16, strokeDp = 1, strokeColor = Ui.STROKE)
            isClickable = true
            setPadding(dp(20), dp(18), dp(20), dp(10))
        }
        layer.addView(panel, FrameLayout.LayoutParams(panelW, panelH, Gravity.CENTER))

        val head = hRow().apply { gravity = Gravity.TOP }
        val coverBox = FrameLayout(this).apply { background = Ui.bg(this@HongguoActivity, Ui.SURFACE_HI, 10) }
        roundClip(coverBox, 10)
        val cover = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        coverBox.addView(cover, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        loadImage(cover, c.cover, dp(90), dp(126))
        head.addView(coverBox, LinearLayout.LayoutParams(dp(90), dp(126)))
        val info = vCol().apply { setPadding(dp(16), 0, 0, 0) }
        val title = text(c.title.ifEmpty { "正在加载…" }, 21f, Ui.TEXT, bold = true, lines = 2)
        info.addView(title)
        val meta = text(metaLine(c, null), 13f, Ui.TEXT_DIM, lines = 1).apply { setPadding(0, dp(6), 0, 0) }
        info.addView(meta)
        val desc = text(c.summary, 13f, Ui.TEXT_DIM, lines = 2).apply { setPadding(0, dp(6), 0, dp(8)); setLineSpacing(0f, 1.25f) }
        info.addView(desc)
        val btns = hRow()
        val playBtn = tab("▶ 播放", primary = true, radius = 10) {
            val d = mDetail ?: return@tab toast("选集还在加载…")
            play(c, d, resumeIndex(d.episodes))
        }
        btns.addView(playBtn)
        btns.addView(tab("从头播放", radius = 10) {
            val d = mDetail ?: return@tab toast("选集还在加载…")
            play(c, d, 0, fromStart = true)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) })
        val followBtn = tab(if (prefs.followOf(Hongguo.SOURCE_URL, c.id) != null) "已追剧" else "追剧", radius = 10) {}
        followBtn.setOnClickListener { toggleFollow(c, followBtn) }
        btns.addView(followBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) })
        val favBtn = tab(if (prefs.isFavShow(Hongguo.SOURCE_URL, c.id)) "已收藏" else "收藏", radius = 10) {}
        favBtn.setOnClickListener { toggleFav(c, favBtn) }
        btns.addView(favBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) })
        info.addView(btns)
        head.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(tab("✕", radius = Ui.R_PILL) { closeModal() }.apply { contentDescription = "关闭" })
        panel.addView(head)

        val tabs = hRow().apply { setPadding(0, dp(12), 0, dp(6)) }
        panel.addView(tabs)
        panel.addView(View(this).apply { setBackgroundColor(Ui.STROKE) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
        val body = vCol().apply { setPadding(dp(4), dp(10), dp(4), dp(16)) }
        panel.addView(ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            addView(body)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        mBody = body
        mPlayBtn = playBtn
        mMeta = meta
        mDesc = desc
        mTitle = title
        mCover = cover
        fun renderTabs() {
            tabs.removeAllViews()
            listOf("eps" to "选集", "series" to "系列剧", "related" to "相关推荐").forEach { (id, label) ->
                tabs.addView(tab(label, selected = id == mTab, radius = 8) {
                    mTab = id
                    renderTabs()
                    renderModalBody()
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })
            }
        }
        renderTabs()
        root.addView(layer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        modal = layer
        playBtn.requestFocus()
        renderModalBody()

        modalJob = scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { Hongguo.detail(Hongguo.toSearchItem(c)) } }
            if (mCard !== c) return@launch
            r.onSuccess { d ->
                mDetail = d
                title.text = d.info.title.ifEmpty { c.title }
                meta.text = metaLine(c, d)
                if (d.info.desc.isNotEmpty()) desc.text = d.info.desc
                if (c.cover.isEmpty()) loadImage(cover, d.info.cover, dp(90), dp(126))
                // 看过详情 = 看到了最新集数：追更的「更新 N 集」清掉
                prefs.ackFollow(Hongguo.SOURCE_URL, c.id, d.episodes.size, d.info.cover)
                updateFollowBadge()
                updatePlayLabel()
                if (mTab == "eps") renderModalBody()
            }.onFailure { e ->
                if (mTab == "eps") {
                    body.removeAllViews()
                    body.addView(text(Hongguo.readableFailure(e, "获取选集"), 14f, Ui.DANGER))
                }
            }
        }
    }

    private fun metaLine(c: Hongguo.Card, d: Detail?): String = listOfNotNull(
        c.score.takeIf { it.isNotEmpty() }?.let { "$it 分" },
        (d?.episodes?.size ?: c.episodeCount).takeIf { it > 0 }?.let { "全 $it 集" },
        d?.info?.remarks?.takeIf { it.isNotEmpty() },
        d?.info?.actor?.takeIf { it.isNotEmpty() }?.let { "主演 $it" },
        c.category.takeIf { it.isNotEmpty() },
    ).joinToString(" · ")

    private fun updatePlayLabel() {
        val d = mDetail ?: return
        val i = resumeIndex(d.episodes)
        val started = d.episodes.any { prefs.isStarted(it) }
        mPlayBtn?.text = when {
            !started -> "▶ 从第 1 集播放"
            d.episodes.size > 1 -> "▶ 继续看第 ${i + 1} 集"
            else -> "▶ 继续播放"
        }
    }

    private fun refreshModalEpisodes() {
        if (mDetail == null) return
        updatePlayLabel()
        if (mTab == "eps") renderModalBody()
    }

    private fun renderModalBody() {
        val body = mBody ?: return
        val c = mCard ?: return
        body.removeAllViews()
        when (mTab) {
            "eps" -> {
                val d = mDetail
                if (d == null) {
                    body.addView(text("正在加载选集…", 14f, Ui.TEXT_FAINT))
                    return
                }
                val cur = resumeIndex(d.episodes)
                val perRow = if (isPhone) 5 else 10
                var row: LinearLayout? = null
                d.episodes.forEachIndexed { i, url ->
                    if (i % perRow == 0) {
                        row = hRow().apply { setPadding(0, 0, 0, dp(8)) }
                        body.addView(row)
                    }
                    val watched = prefs.isWatched(url)
                    val isCur = i == cur && d.episodes.any { prefs.isStarted(it) }
                    val normalBg = Ui.bg(this, when { isCur -> Ui.ACCENT; watched -> Ui.STROKE; else -> Ui.SURFACE_HI }, 8)
                    val normalFg = when { isCur -> Ui.ON_ACCENT; watched -> Ui.TEXT_FAINT; else -> Ui.TEXT }
                    val cell = TextView(this).apply {
                        text = (i + 1).toString()
                        textSize = 14f
                        gravity = Gravity.CENTER
                        background = normalBg
                        setTextColor(normalFg)
                        isFocusable = true
                        isFocusableInTouchMode = !isPhone
                        isClickable = true
                        setOnClickListener { play(c, d, i) }
                        setOnFocusChangeListener { v, has ->
                            v.background = if (has) Ui.bg(this@HongguoActivity, Color.WHITE, 8) else normalBg
                            (v as TextView).setTextColor(if (has) Color.BLACK else normalFg)
                        }
                    }
                    row?.addView(cell, LinearLayout.LayoutParams(0, dp(36), 1f).apply { rightMargin = dp(8) })
                }
                // 最后一行补空位，格子宽度和上面对齐
                val rest = (perRow - d.episodes.size % perRow) % perRow
                repeat(rest) { row?.addView(View(this), LinearLayout.LayoutParams(0, dp(36), 1f).apply { rightMargin = dp(8) }) }
                body.addView(text("深色 = 看完了 · 橙色 = 看到这一集", 12f, Ui.TEXT_FAINT).apply { setPadding(0, dp(4), 0, 0) })
            }
            "series" -> {
                val list = mSeasons
                if (list == null) {
                    body.addView(text("正在找这部剧的其它季…", 14f, Ui.TEXT_FAINT))
                    scope.launch {
                        val r = withContext(Dispatchers.IO) { runCatching { Hongguo.seasons(c.id, c.title.ifEmpty { mDetail?.info?.title.orEmpty() }) }.getOrDefault(emptyList()) }
                        if (mCard !== c) return@launch
                        mSeasons = r
                        if (mTab == "series") renderModalBody()
                    }
                    return
                }
                if (list.isEmpty()) {
                    body.addView(text("这部剧只有一季", 14f, Ui.TEXT_FAINT))
                    return
                }
                val row = hRow()
                list.forEach { s ->
                    val card = Hongguo.Card(s.id, s.title, s.cover, s.episodeCount, "")
                    row.addView(miniCard(card, s.label + if (s.id == c.id) " · 当前" else "") { if (s.id != c.id) openDetail(card) },
                        LinearLayout.LayoutParams(dp(104), ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(14) })
                }
                body.addView(hScroll(row))
            }
            "related" -> {
                val list = mRelated
                if (list == null) {
                    body.addView(text("正在找相关推荐…", 14f, Ui.TEXT_FAINT))
                    scope.launch {
                        val r = withContext(Dispatchers.IO) { runCatching { Hongguo.related(c) }.getOrDefault(emptyList()) }
                        if (mCard !== c) return@launch
                        mRelated = r
                        if (mTab == "related") renderModalBody()
                    }
                    return
                }
                if (list.isEmpty()) {
                    body.addView(text("暂时没有相关推荐", 14f, Ui.TEXT_FAINT))
                    return
                }
                val perRow = if (isPhone) 3 else 6
                var row: LinearLayout? = null
                list.forEachIndexed { i, r ->
                    if (i % perRow == 0) {
                        row = hRow().apply { setPadding(0, 0, 0, dp(12)) }
                        body.addView(row)
                    }
                    row?.addView(miniCard(r, if (r.episodeCount > 0) "全 ${r.episodeCount} 集" else "") { openDetail(r) },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(12) })
                }
                val rest = (perRow - list.size % perRow) % perRow
                repeat(rest) { row?.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { rightMargin = dp(12) }) }
            }
        }
    }

    /** 弹窗里的小海报（系列剧 / 相关推荐） */
    private fun miniCard(c: Hongguo.Card, sub: String, onClick: () -> Unit): View {
        val col = vCol()
        val card = FrameLayout(this).apply { background = Ui.bg(this@HongguoActivity, Ui.SURFACE_HI, 10) }
        roundClip(card, 10)
        card.addView(text(c.title, 12f, Ui.TEXT_FAINT, lines = 3).apply { gravity = Gravity.CENTER; setPadding(dp(6), 0, dp(6), 0) },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        card.addView(iv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        loadImage(iv, c.cover, dp(104), dp(150))
        focusCard(card) {}
        card.setOnClickListener { onClick() }
        col.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0).apply { height = dp(150) })
        col.addView(text(c.title, 12f, Ui.TEXT, lines = 1).apply { setPadding(dp(2), dp(6), dp(2), 0) })
        if (sub.isNotEmpty()) col.addView(text(sub, 11f, Ui.TEXT_DIM, lines = 1).apply { setPadding(dp(2), dp(2), dp(2), 0) })
        return col
    }

    private fun closeModal() {
        modalJob?.cancel()
        modal?.let { root.removeView(it) }
        modal = null
        mCard = null
        mBody = null
        // 追剧 / 收藏可能变了：对应的列表刷新一下
        if (page == "fav" || page == "follow") reload()
        modalReturn?.takeIf { it.isAttachedToWindow }?.requestFocus() ?: restoreFocus()
        modalReturn = null
    }

    /* ---------------------------------------------------------------- 追剧 / 收藏（同步到红果账号） */

    private fun toggleFollow(c: Hongguo.Card, btn: TextView) {
        val cur = prefs.followOf(Hongguo.SOURCE_URL, c.id)
        val d = mDetail
        if (cur != null) {
            prefs.removeFollow(cur.identity)
            btn.text = "追剧"
            toast("已取消追剧")
        } else {
            val count = d?.episodes?.size ?: c.episodeCount
            prefs.toggleFollow(FollowShow(
                title = d?.info?.title?.ifEmpty { null } ?: c.title,
                cover = d?.info?.cover?.ifEmpty { null } ?: c.cover,
                vodId = c.id,
                sourceName = Hongguo.SOURCE_NAME,
                sourceUrl = Hongguo.SOURCE_URL,
                episodeCount = count,
                seenCount = count,
            ))
            btn.text = "已追剧"
            toast("已追剧：有更新会显示在「追更」里")
        }
        updateFollowBadge()
        syncCloud(c.id)
    }

    private fun toggleFav(c: Hongguo.Card, btn: TextView) {
        val title = mDetail?.info?.title?.ifEmpty { null } ?: c.title
        val cover = mDetail?.info?.cover?.ifEmpty { null } ?: c.cover
        val on = prefs.toggleFavShow(FavShow.of(Hongguo.toSearchItem(c), title, cover))
        btn.text = if (on) "已收藏" else "收藏"
        toast(if (on) "已收藏" else "已取消收藏")
        syncCloud(c.id)
    }

    /** 本机「追剧 / 收藏」还有一个在，红果账号里就保留收藏；两个都取消时再移除（和 ZYTV 详情页的规则一样） */
    private fun syncCloud(id: String) {
        if (!HongguoAccount.loggedIn || !id.matches(Regex("[0-9]{1,30}"))) return
        val want = prefs.followOf(Hongguo.SOURCE_URL, id) != null || prefs.isFavShow(Hongguo.SOURCE_URL, id)
        scope.launch {
            val err = withContext(Dispatchers.IO) { runCatching { HongguoAccount.setFavorite(id, want) }.exceptionOrNull() }
            if (err != null) toast(HongguoAccount.readableFailure(err, "同步到红果账号"))
        }
    }
}

package com.zytv.client

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 媒体库（参考 Apple TV 上的 Infuse）：
 *   首页   —— 顶部大背景图跟着焦点换；继续观看 / 最近添加 / 电影 / 剧集 / 收藏 / 类型
 *   电影、剧集 —— 海报墙，排序（最近添加 / 片名 / 年份 / 评分）+ 筛选（未看 / 已看 / 收藏 / 类型）
 *   详情   —— 全屏背景、Logo 或大标题、年份 · 片长 · 评分 · 类型、画质徽标、简介、播放 / 继续、演员、文件信息
 *   剧集   —— 选季、剧照横排、每集进度与「看过」、焦点集的简介
 *   文件夹 —— 共享（SMB / WebDAV / FTP / SFTP）的添加与浏览，把文件夹加进库、重新扫描
 *
 * 夸克网盘页也是这个 Activity（[EXTRA_SCOPE] = "quark"）：同一套界面、刮削和播放，
 * 数据只含网盘里的片；顶栏换成 首页 / 电影 / 剧集 / 分享链接 / 账号。刮削设置在 App 的「设置」里。
 */
class LibraryActivity : Activity() {

    companion object {
        const val EXTRA_TITLE_ID = "title_id"
        /** 从首页「最近播放」点进来：直接续播 */
        const val EXTRA_RESUME = "resume"
        /** "quark" = 夸克网盘页；空 = 媒体库 */
        const val EXTRA_SCOPE = "scope"
        /** 和 EXTRA_RESUME 一起用（MCP「播放第几季第几集」）：指定季 / 集；0 = 不指定 */
        const val EXTRA_SEASON = "season"
        const val EXTRA_EPISODE = "episode"
        const val EXTRA_FROM_START = "from_start"
        /** 夸克页：打开后直接转存这个分享链接（手机扫到夸克分享二维码时用） */
        const val EXTRA_QUARK_SHARE = "quark_share"
        private const val REQ_QUARK_LOGIN = 31
    }

    private var scope = ""
    private val isQuark: Boolean get() = scope == "quark"
    private fun lib(): List<LibTitle> = MediaLibrary.scoped(scope)

    private lateinit var prefs: Prefs
    private lateinit var root: FrameLayout
    private var api: Api? = null
    private val handler = Handler(Looper.getMainLooper())
    private val cscope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val isPhone by lazy { Ui.isPhoneMode(this) }

    /** 返回栈：每一页是一个「重画这页」的函数 */
    private val stack = ArrayList<() -> Unit>()
    private var current: (() -> Unit)? = null
    private var screen = ""
    private var statusView: TextView? = null
    private var returnedFromPlayer = false
    private var emptyShown = false

    /* 首页 / 详情的大背景 */
    private var hero: ImageView? = null
    /** 首页大图压在海报墙上：边缘烤成透明渐隐，不再盖黑色渐变 */
    private var heroFade = false

    /** 底色：所有海报拼成的倾斜海报墙（模糊 + 压暗），详情页不显示 */
    private var wallLayer: FrameLayout? = null
    private var wallImage: ImageView? = null
    private var wallKey = ""
    private var heroLogo: ImageView? = null
    private var heroTitle: TextView? = null
    private var heroMeta: TextView? = null
    private var heroOverview: TextView? = null
    private var heroKey = ""
    private val heroTask = Runnable { applyHero() }
    private var pendingHero: LibTitle? = null
    private var pendingHeroImage = ""

    /** 卡片上的「更多操作」（菜单键 / 长按） */
    private val menus = java.util.WeakHashMap<View, () -> Unit>()

    /* 海报墙的排序 / 筛选 */
    private var gridSort = "added"
    private var gridFilter = "all"
    private var gridGenre = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        MediaLibrary.init(this)
        LibImages.init(this)
        if (prefs.serverUrl.isNotEmpty()) {
            api = Api(prefs.serverUrl).also { it.restoreCookie(prefs.cookie) }
        }
        LibImages.api = api
        requestedOrientation = if (isPhone) {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        } else {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
        root = FrameLayout(this).apply { setBackgroundColor(Ui.BG) }
        setContentView(root)
        buildWallLayer()
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
        // 鼠标 / 触屏点一下就生效（不用先点一下拿焦点）：手机如此，电视接上鼠标也要这样
        Ui.clickOnFirstTap(root)
        MediaLibrary.onChanged = { onLibraryChanged() }
        CrashLog.setContext("页面", "媒体库")

        scope = intent.getStringExtra(EXTRA_SCOPE).orEmpty()
        val id = intent.getStringExtra(EXTRA_TITLE_ID)
        val t = id?.let { MediaLibrary.title(it) }
        if (t != null) scope = if (MediaLibrary.inScope(t, "quark")) "quark" else ""
        if (isQuark) {
            Quark.init(this)
            CrashLog.setContext("页面", "夸克网盘")
            if (Quark.loggedIn) quarkAutoScan()
        }
        if (t != null) {
            if (intent.getBooleanExtra(EXTRA_RESUME, false)) {
                // 续播完回到详情页
                current = { showDetail(t) }
                screen = "detail"
                val season = intent.getIntExtra(EXTRA_SEASON, 0)
                val episode = intent.getIntExtra(EXTRA_EPISODE, 0)
                val ep = if (t.isTv && episode > 0) {
                    t.orderedEpisodes().firstOrNull { it.episode == episode && (season == 0 || it.season == season) }
                } else null
                play(t, ep ?: nextUp(t), fromStart = intent.getBooleanExtra(EXTRA_FROM_START, false))
                current?.invoke()
            } else {
                navigate { showDetail(t) }
            }
        } else if (isQuark && !Quark.loggedIn) {
            pendingShare = intent.getStringExtra(EXTRA_QUARK_SHARE)
            navigate { showQuarkAccount() }
        } else if (isQuark && !intent.getStringExtra(EXTRA_QUARK_SHARE).isNullOrBlank()) {
            pendingShare = intent.getStringExtra(EXTRA_QUARK_SHARE)
            navigate { showQuarkShares() }
        } else {
            navigate { showHome() }
        }
        // 媒体库：距上次扫描超过 6 小时，进来时后台增量重扫（文件没变的片不会重新读 nfo）
        if (!isQuark && !MediaLibrary.scanning) {
            val mine = MediaLibrary.foldersOf("")
            if (mine.isNotEmpty() && System.currentTimeMillis() - MediaLibrary.lastMediaScanAt > 6 * 60 * 60_000L) {
                MediaLibrary.scan(mine.map { it.id }, api = api)
            }
        }
        refreshWall()
    }

    /* ================================================================ 海报墙底色 */

    private fun buildWallLayer() {
        val layer = FrameLayout(this).apply {
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        layer.addView(iv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // 压暗 62%（demo 里定的值）
        layer.addView(View(this).apply { setBackgroundColor(0x9E0A0A0D.toInt()) },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // 底部再渐暗一些：下面两排卡片的字更清楚
        layer.addView(View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x000A0A0D, 0xBF0A0A0D.toInt()))
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (screenH * 0.44f).toInt(), Gravity.BOTTOM))
        root.addView(layer, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        wallLayer = layer
        wallImage = iv
    }

    /** 海报有增减就重新拼（有缓存时几乎是瞬间的） */
    private fun refreshWall() {
        val iv = wallImage ?: return
        val posters = lib().sortedByDescending { it.addedAt }.map { it.poster }.filter { it.isNotEmpty() }.distinct().take(160)
        if (posters.isEmpty()) {
            wallKey = ""
            iv.setImageDrawable(null)
            return
        }
        val key = PosterWall.keyOf(if (isQuark) "quark" else "lib", posters)
        if (key == wallKey && iv.drawable != null) return
        wallKey = PosterWall.load(this, if (isQuark) "quark" else "lib", posters) { k, bmp ->
            if (isFinishing || isDestroyed || k != wallKey || bmp == null) return@load
            val first = iv.drawable == null
            iv.setImageBitmap(bmp)
            if (first) {
                iv.alpha = 0f
                iv.animate().alpha(1f).setDuration(600).start()
            }
        }
    }

    /** 夸克：第一次进来、或距上次扫描超过 12 小时，先跟进分享订阅的新集，再扫一遍网盘 */
    private fun quarkAutoScan(force: Boolean = false) {
        if (MediaLibrary.scanning) return
        val folder = MediaLibrary.ensureQuarkFolder()
        val age = System.currentTimeMillis() - MediaLibrary.lastScanAt
        val empty = lib().isEmpty()
        if (!force && !empty && age < 12 * 60 * 60_000L) return
        cscope.launch {
            withContext(Dispatchers.IO) { runCatching { QuarkShares.checkDue(this@LibraryActivity, prefs, Quark.api) } }
            MediaLibrary.scan(listOf(folder.id), api = api)
            onLibraryChanged()
        }
    }

    override fun onPause() {
        Voice.onPause(this)
        super.onPause()
    }

    @Deprecated("权限回调仍走 onRequestPermissionsResult")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        @Suppress("DEPRECATION")
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        Voice.onPermissionResult(this, requestCode, grantResults)
    }

    override fun onResume() {
        super.onResume()
        // 手机 ⇄ 电视同步过来的共享 / 文件夹 / 收藏：新文件夹直接开扫
        val fresh = MediaLibrary.syncFromPrefs()
        if (fresh.isNotEmpty() && !MediaLibrary.scanning) MediaLibrary.scan(fresh, api = api)
        if (returnedFromPlayer) {
            returnedFromPlayer = false
            // 回来时刷新进度 / 看过标记
            current?.invoke()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (MediaLibrary.onChanged != null) MediaLibrary.onChanged = null
        handler.removeCallbacksAndMessages(null)
        cscope.cancel()
    }

    private fun navigate(render: () -> Unit) {
        current?.let { stack.add(it) }
        current = render
        render()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (promptLayer != null) {
            closePrompt()
            return
        }
        if (stack.isEmpty()) {
            @Suppress("DEPRECATION")
            super.onBackPressed()
            return
        }
        current = stack.removeAt(stack.lastIndex)
        current?.invoke()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // 菜单键：详情页 / 海报上 = 更多操作
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            val v = currentFocus
            val longClick = v?.let { menus[it] }
            if (longClick != null) {
                longClick()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun onLibraryChanged() {
        statusView?.let { v ->
            val s = MediaLibrary.scanStatus
            v.text = s
            v.visibility = if (s.isEmpty()) View.GONE else View.VISIBLE
        }
        // 空库正在扫：扫出东西就重画首页；扫完也重画一次
        if (!MediaLibrary.scanning) refreshWall()
        if (screen == "home" && (emptyShown && lib().isNotEmpty() || !MediaLibrary.scanning)) {
            if (!MediaLibrary.scanning || emptyShown) {
                emptyShown = false
                current?.invoke()
            }
        }
    }

    /* ================================================================ 小工具 */

    private fun dp(v: Int): Int = Ui.dp(this, v)
    private fun dpf(v: Int): Float = dp(v).toFloat()
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private val screenW: Int get() = resources.displayMetrics.widthPixels
    private val screenH: Int get() = resources.displayMetrics.heightPixels
    private val sidePad: Int get() = if (isPhone) 16 else 56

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

    private fun setScreen(name: String, v: View) {
        screen = name
        handler.removeCallbacks(heroTask)
        hero = null
        heroFade = false
        heroLogo = null
        heroTitle = null
        heroMeta = null
        heroOverview = null
        heroKey = ""
        statusView = null
        kb?.dismissSilently()
        kb = null
        promptLayer = null
        // 海报墙那一层留着，只换页面
        for (i in root.childCount - 1 downTo 0) {
            if (root.getChildAt(i) !== wallLayer) root.removeViewAt(i)
        }
        wallLayer?.visibility = if (name == "detail") View.GONE else View.VISIBLE
        root.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun roundClip(v: View, radiusDp: Int) {
        val r = dpf(radiusDp)
        v.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, r)
            }
        }
        v.clipToOutline = true
    }

    /**
     * Infuse 式焦点：放大浮起 + 白色描边（描边画在前景层，盖在图片上面）。
     * [onFocus] 拿到焦点时回调（换背景图、显示简介）。
     */
    private fun focusCard(v: View, radiusDp: Int, scale: Float = 1.08f, onFocus: (() -> Unit)? = null) {
        v.isFocusable = true
        v.isFocusableInTouchMode = !isPhone
        v.isClickable = true
        val ring = GradientDrawable().apply {
            cornerRadius = dpf(radiusDp)
            setStroke(dp(3), Ui.FOCUS)
            setColor(Color.TRANSPARENT)
        }
        v.setOnFocusChangeListener { view, has ->
            view.animate().scaleX(if (has) scale else 1f).scaleY(if (has) scale else 1f).setDuration(140).start()
            view.translationZ = if (has) dpf(10) else 0f
            view.foreground = if (has) ring else null
            if (has) onFocus?.invoke()
        }
    }

    /** 胶囊按钮：聚焦时白底黑字（Infuse / tvOS 的按钮样式） */
    private fun pill(label: String, primary: Boolean = false, small: Boolean = false, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = if (small) 14f else 16f
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            val h = if (small) 12 else 22
            val v = if (small) 7 else 11
            setPadding(dp(h), dp(v), dp(h), dp(v))
            val normalBg = if (primary) Ui.bg(this@LibraryActivity, 0x40FFFFFF, Ui.R_PILL) else Ui.bg(this@LibraryActivity, 0x26FFFFFF, Ui.R_PILL)
            background = normalBg
            setTextColor(Ui.TEXT)
            isFocusable = true
            isFocusableInTouchMode = !isPhone
            isClickable = true
            setOnClickListener { onClick() }
            setOnFocusChangeListener { view, has ->
                (view as TextView).background = if (has) Ui.bg(this@LibraryActivity, Color.WHITE, Ui.R_PILL) else normalBg
                view.setTextColor(if (has) Color.BLACK else Ui.TEXT)
                view.animate().scaleX(if (has) 1.06f else 1f).scaleY(if (has) 1.06f else 1f).setDuration(120).start()
            }
        }

    private fun hRow(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        clipChildren = false
        clipToPadding = false
    }

    private fun vCol(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        clipToPadding = false
    }

    private fun gap(w: Int = 0, h: Int = 0): View = View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(w), dp(h)) }

    /** 一行横向滚动的内容（标题 + 卡片） */
    private fun shelf(title: String, cards: List<View>, cardGap: Int = 18, more: (() -> Unit)? = null): View {
        val col = vCol()
        val head = hRow().apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(sidePad), 0, dp(sidePad), 0) }
        head.addView(text(title, if (isPhone) 17f else 20f, Ui.TEXT, bold = true))
        col.addView(head)
        val strip = hRow().apply { setPadding(dp(sidePad), dp(16), dp(sidePad), dp(22)) }
        cards.forEachIndexed { i, c ->
            strip.addView(c)
            if (i < cards.lastIndex) strip.addView(gap(cardGap))
        }
        if (more != null) {
            strip.addView(gap(cardGap))
            strip.addView(moreTile(more, cards.firstOrNull()))
        }
        col.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(strip)
        })
        return col
    }

    private fun moreTile(onClick: () -> Unit, like: View?): View {
        val lp = like?.layoutParams
        val w = lp?.width?.takeIf { it > 0 } ?: dp(140)
        val h = (like as? ViewGroup)?.getChildAt(0)?.layoutParams?.height?.takeIf { it > 0 } ?: dp(210)
        val tile = FrameLayout(this).apply {
            background = Ui.bg(this@LibraryActivity, Ui.SURFACE, 12)
            addView(text("查看全部 ›", 16f, Ui.TEXT, bold = true).apply { gravity = Gravity.CENTER },
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            setOnClickListener { onClick() }
        }
        focusCard(tile, 12)
        tile.layoutParams = LinearLayout.LayoutParams(w, h)
        return tile
    }

    /** 加载图片到 ImageView：复用时按 tag 防串图，加载完淡入 */
    private fun loadInto(iv: ImageView, src: String, w: Int, h: Int, placeholder: View? = null) {
        iv.tag = src
        if (src.isEmpty()) {
            iv.setImageDrawable(null)
            placeholder?.visibility = View.VISIBLE
            return
        }
        LibImages.load(src, w, h) { b ->
            if (iv.tag != src) return@load
            if (b != null) {
                iv.setImageBitmap(b)
                iv.alpha = 0f
                iv.animate().alpha(1f).setDuration(200).start()
                placeholder?.visibility = View.GONE
            } else {
                placeholder?.visibility = View.VISIBLE
            }
        }
    }

    private fun progressBar(fraction: Float, widthPx: Int): View = FrameLayout(this).apply {
        background = Ui.bg(this@LibraryActivity, 0x66000000, 2)
        addView(View(this@LibraryActivity).apply { background = Ui.bg(this@LibraryActivity, Ui.ACCENT, 2) },
            FrameLayout.LayoutParams((widthPx * fraction.coerceIn(0.02f, 1f)).toInt(), ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun checkBadge(): View = TextView(this).apply {
        text = "✓"
        textSize = 13f
        setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(Color.BLACK)
        gravity = Gravity.CENTER
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
    }

    /* ================================================================ 进度 / 看过 */

    private fun fileProgress(uri: String): Float {
        if (prefs.isWatched(uri)) return 1f
        val pos = prefs.progressOf(uri)
        val dur = prefs.durationOf(uri)
        return if (pos > 0 && dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f
    }

    private fun allUris(t: LibTitle): List<String> = if (t.isTv) t.episodes.map { it.file.uri } else t.files.map { it.uri }

    private fun isWatched(t: LibTitle): Boolean = if (t.isTv) {
        t.episodes.isNotEmpty() && t.episodes.all { prefs.isWatched(it.file.uri) }
    } else t.files.any { prefs.isWatched(it.uri) }

    private fun isStarted(t: LibTitle): Boolean = allUris(t).any { prefs.isStarted(it) }

    private fun unwatchedCount(t: LibTitle): Int = t.episodes.count { !prefs.isWatched(it.file.uri) }

    /** 剧集的「下一集」：看到一半的 > 最后一集看过的下一集 > 第一集 */
    private fun nextUp(t: LibTitle): LibEpisode? {
        val eps = t.orderedEpisodes()
        if (eps.isEmpty()) return null
        eps.firstOrNull { !prefs.isWatched(it.file.uri) && prefs.progressOf(it.file.uri) > 0 }?.let { return it }
        val lastWatched = eps.indexOfLast { prefs.isWatched(it.file.uri) }
        if (lastWatched >= 0 && lastWatched < eps.lastIndex) return eps[lastWatched + 1]
        return eps.firstOrNull { !prefs.isWatched(it.file.uri) } ?: eps.first()
    }

    private fun setWatched(t: LibTitle, watched: Boolean) {
        allUris(t).forEach { if (watched) prefs.markWatched(it) else prefs.unmarkWatched(it) }
    }

    private fun fmtRuntime(min: Int): String = when {
        min <= 0 -> ""
        min < 60 -> "$min 分钟"
        else -> "${min / 60} 小时 ${min % 60} 分"
    }

    private fun fmtTime(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    private fun fmtSize(b: Long): String = when {
        b >= 1L shl 30 -> "%.2f GB".format(b / (1024.0 * 1024 * 1024))
        b >= 1L shl 20 -> "%.0f MB".format(b / (1024.0 * 1024))
        else -> "${b / 1024} KB"
    }

    private fun metaLine(t: LibTitle): String {
        val parts = ArrayList<String>()
        if (t.year > 0) parts += t.year.toString()
        if (t.isTv) {
            val seasons = t.seasons.count { it > 0 }
            if (seasons > 0) parts += "$seasons 季"
            parts += "${t.episodes.size} 集"
        } else if (t.runtime > 0) parts += fmtRuntime(t.runtime)
        if (t.rating > 0) parts += "★ " + "%.1f".format(t.rating)
        if (t.genres.isNotEmpty()) parts += t.genres.take(3).joinToString(" / ")
        return parts.joinToString("  ·  ")
    }

    /* ================================================================ 背景大图 */

    /** 背景层：全宽大图 + 左侧、底部压暗（文字压在上面看得清） */
    private fun backdropLayer(page: FrameLayout, heightFraction: Float, strong: Boolean) {
        val h = (screenH * heightFraction).toInt()
        val iv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            alpha = 0f
        }
        page.addView(iv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h, Gravity.TOP or Gravity.END))
        hero = iv
        // 首页（不是整屏的详情大图）压在海报墙上：不盖黑色渐变，改成大图自己的边缘渐隐
        if (wallLayer != null && heightFraction < 0.99f) {
            heroFade = true
            iv.scaleType = ImageView.ScaleType.FIT_XY
            return
        }
        page.addView(View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(
                Ui.BG, (if (strong) 0xE6 else 0xCC) shl 24 or (Ui.BG and 0xFFFFFF), 0x00000000,
            ))
        }, FrameLayout.LayoutParams((screenW * if (isPhone) 1f else 0.72f).toInt(), h))
        page.addView(View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x00000000, 0x00000000, Ui.BG))
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h))
    }

    private fun showHeroFor(t: LibTitle, image: String = t.backdrop.ifEmpty { t.poster }) {
        pendingHero = t
        pendingHeroImage = image
        handler.removeCallbacks(heroTask)
        handler.postDelayed(heroTask, 220)
        // 文字立刻换，图片稍后（快速划过时不至于每张都去加载）
        heroTitle?.text = t.title
        heroMeta?.text = metaLine(t)
        heroOverview?.text = t.overview
    }

    private fun applyHero() {
        val t = pendingHero ?: return
        val iv = hero ?: return
        val img = pendingHeroImage
        if (heroKey == img) return
        heroKey = img
        iv.animate().cancel()
        LibImages.load(img, screenW / 2, screenH / 2) { b ->
            if (heroKey != img || hero !== iv) return@load
            if (b == null) {
                iv.animate().alpha(0f).setDuration(200).start()
            } else {
                val shown = if (heroFade) {
                    runCatching { PosterWall.fadeEdges(b, iv.width.takeIf { it > 0 } ?: screenW, iv.layoutParams.height.takeIf { it > 0 } ?: iv.height) }.getOrDefault(b)
                } else b
                iv.setImageBitmap(shown)
                iv.alpha = 0f
                iv.animate().alpha(1f).setDuration(350).start()
            }
        }
        heroLogo?.let { logo ->
            if (t.logo.isEmpty()) {
                logo.visibility = View.GONE
                heroTitle?.visibility = View.VISIBLE
            } else {
                LibImages.load(t.logo, dp(360), dp(120)) { b ->
                    if (pendingHero !== t) return@load
                    if (b != null) {
                        logo.setImageBitmap(b)
                        logo.visibility = View.VISIBLE
                        heroTitle?.visibility = View.GONE
                    } else {
                        logo.visibility = View.GONE
                        heroTitle?.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    /* ================================================================ 顶栏 */

    private fun navBar(active: String): View {
        val bar = hRow().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(sidePad), dp(if (isPhone) 14 else 24), dp(sidePad), dp(8))
        }
        bar.addView(text(if (isQuark) "夸克网盘" else "媒体库", if (isPhone) 20f else 24f, Ui.TEXT, bold = true).apply { setPadding(0, 0, dp(24), 0) })
        val tabs = if (isQuark) {
            listOf("home" to "首页", "movie" to "电影", "tv" to "剧集", "search" to "搜索", "share" to "分享链接", "account" to "账号")
        } else {
            listOf("home" to "首页", "movie" to "电影", "tv" to "剧集", "search" to "搜索", "folders" to "文件夹")
        }
        val tabRow = hRow().apply { gravity = Gravity.CENTER_VERTICAL }
        tabs.forEach { (id, label) ->
            val on = id == active
            val tab = TextView(this).apply {
                text = label
                textSize = if (isPhone) 14f else 17f
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                setPadding(dp(16), dp(8), dp(16), dp(8))
                val normal = if (on) Ui.bg(this@LibraryActivity, 0x33FFFFFF, Ui.R_PILL) else null
                background = normal
                setTextColor(if (on) Ui.TEXT else Ui.TEXT_DIM)
                isFocusable = true
                isFocusableInTouchMode = !isPhone
                isClickable = true
                setOnFocusChangeListener { v, has ->
                    (v as TextView).background = if (has) Ui.bg(this@LibraryActivity, Color.WHITE, Ui.R_PILL) else normal
                    v.setTextColor(if (has) Color.BLACK else if (on) Ui.TEXT else Ui.TEXT_DIM)
                }
                setOnClickListener {
                    if (on) return@setOnClickListener
                    // 顶栏页签之间切换不进返回栈：返回键直接回首页 / 退出
                    stack.clear()
                    if (id != "home") stack.add { showHome() }
                    current = when (id) {
                        "home" -> { { showHome() } }
                        "movie" -> { { showGrid("movie") } }
                        "tv" -> { { showGrid("tv") } }
                        "folders" -> { { showFolders() } }
                        "share" -> { { showQuarkShares() } }
                        "search" -> { { showSearch() } }
                        else -> { { showQuarkAccount() } }
                    }
                    current?.invoke()
                }
            }
            tabRow.addView(tab)
            tabRow.addView(gap(4))
        }
        bar.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(tabRow)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val status = text(MediaLibrary.scanStatus, 13f, Ui.TEXT_DIM, lines = 1).apply {
            visibility = if (MediaLibrary.scanStatus.isEmpty()) View.GONE else View.VISIBLE
            maxWidth = dp(320)
        }
        statusView = status
        bar.addView(status)
        return bar
    }

    /* ================================================================ 首页 */

    private fun showHome() {
        val all = lib()
        val page = FrameLayout(this)
        if (isQuark && !Quark.loggedIn) {
            showQuarkAccount()
            return
        }
        if (all.isEmpty() && isQuark) {
            emptyShown = true
            val col = vCol()
            col.addView(navBar("home"))
            val box = vCol().apply {
                gravity = Gravity.CENTER
                setPadding(dp(sidePad), dp(60), dp(sidePad), dp(40))
            }
            box.addView(text(if (MediaLibrary.scanning) "正在整理网盘…" else "网盘里还没扫到视频", 30f, Ui.TEXT, bold = true).apply { gravity = Gravity.CENTER })
            box.addView(text(
                if (MediaLibrary.scanning) MediaLibrary.scanStatus.ifEmpty { "正在扫描…" }
                else "把视频放进夸克网盘，或在「分享链接」里转存别人的分享，\n这里会自动整理成电影和剧集，并配上海报和简介。",
                16f, Ui.TEXT_DIM,
            ).apply { gravity = Gravity.CENTER; setPadding(0, dp(14), 0, dp(28)); setLineSpacing(0f, 1.3f) })
            val b1 = pill(if (MediaLibrary.scanning) "扫描中…" else "重新扫描网盘", primary = true) { quarkAutoScan(force = true) }
            box.addView(b1)
            box.addView(gap(h = 14))
            box.addView(pill("转存分享链接") { navigate { showQuarkShares() } })
            col.addView(box)
            page.addView(col)
            setScreen("home", page)
            b1.requestFocus()
            return
        }
        if (all.isEmpty()) {
            emptyShown = true
            val col = vCol()
            col.addView(navBar("home"))
            val box = vCol().apply {
                gravity = Gravity.CENTER
                setPadding(dp(sidePad), dp(60), dp(sidePad), dp(40))
            }
            box.addView(text("还没有影片", 30f, Ui.TEXT, bold = true).apply { gravity = Gravity.CENTER })
            box.addView(text(
                if (MediaLibrary.scanning) MediaLibrary.scanStatus.ifEmpty { "正在扫描…" }
                else "添加 NAS 或电脑上的共享文件夹（SMB / WebDAV / FTP / SFTP），\nZYTV 会自动整理成电影和剧集，并配上海报和简介。",
                16f, Ui.TEXT_DIM,
            ).apply { gravity = Gravity.CENTER; setPadding(0, dp(14), 0, dp(28)); setLineSpacing(0f, 1.3f) })
            val add = pill("＋ 添加共享", primary = true) { navigate { showShareForm(null) } }
            box.addView(add, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            if (NetFs.userShares().isNotEmpty()) {
                box.addView(gap(h = 14))
                box.addView(pill("管理文件夹") { navigate { showFolders() } })
            }
            col.addView(box)
            page.addView(col)
            setScreen("home", page)
            add.requestFocus()
            return
        }
        emptyShown = false

        backdropLayer(page, if (isPhone) 0.42f else 0.72f, strong = false)
        val col = vCol()
        col.addView(navBar("home"))

        // 大标题区：跟着焦点换
        val heroBox = vCol().apply {
            setPadding(dp(sidePad), dp(if (isPhone) 12 else 28), dp(sidePad), dp(10))
        }
        val logo = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_START
            adjustViewBounds = true
            visibility = View.GONE
        }
        heroBox.addView(logo, LinearLayout.LayoutParams(dp(if (isPhone) 220 else 380), dp(if (isPhone) 70 else 110)))
        val ht = text("", if (isPhone) 26f else 40f, Ui.TEXT, bold = true, lines = 2)
        heroBox.addView(ht)
        val hm = text("", if (isPhone) 13f else 16f, Ui.TEXT_DIM, lines = 1).apply { setPadding(0, dp(10), 0, 0) }
        heroBox.addView(hm)
        val ho = text("", if (isPhone) 13f else 16f, 0xFFD4D4D8.toInt(), lines = if (isPhone) 2 else 3).apply {
            setPadding(0, dp(10), 0, 0)
            setLineSpacing(0f, 1.25f)
        }
        heroBox.addView(ho, LinearLayout.LayoutParams((screenW * if (isPhone) 0.9f else 0.46f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT))
        heroLogo = logo
        heroTitle = ht
        heroMeta = hm
        heroOverview = ho
        col.addView(heroBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (screenH * if (isPhone) 0.26f else 0.36f).toInt()))

        val rows = vCol().apply { setPadding(0, 0, 0, dp(40)) }
        var first: View? = null

        // 继续观看：按最近播放排序（剧集显示下一集）
        val cont = continueWatching()
        if (cont.isNotEmpty()) {
            val cards = cont.map { (t, ep) -> landscapeCard(t, ep) }
            rows.addView(shelf("继续观看", cards))
            first = first ?: cards.first()
        }
        val recent = all.sortedByDescending { it.addedAt }.take(20)
        val recentCards = recent.map { posterCard(it) }
        rows.addView(shelf("最近添加", recentCards))
        first = first ?: recentCards.firstOrNull()

        val movies = all.filter { !it.isTv }
        if (movies.isNotEmpty()) {
            rows.addView(shelf("电影", movies.sortedBy { it.sortTitle }.take(20).map { posterCard(it) },
                more = { navigate { showGrid("movie") } }))
        }
        val shows = all.filter { it.isTv }
        if (shows.isNotEmpty()) {
            rows.addView(shelf("剧集", shows.sortedBy { it.sortTitle }.take(20).map { posterCard(it) },
                more = { navigate { showGrid("tv") } }))
        }
        val fav = all.filter { it.favorite }
        if (fav.isNotEmpty()) {
            rows.addView(shelf("收藏", fav.map { posterCard(it) }, more = {
                gridFilter = "fav"
                navigate { showGrid("all") }
            }))
        }
        val genres = MediaLibrary.genres(all).take(14)
        if (genres.isNotEmpty()) {
            rows.addView(shelf("类型", genres.map { g -> genreTile(g, all.filter { g in it.genres }) }, cardGap = 14))
        }

        col.addView(ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(rows)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        page.addView(col)
        setScreen("home", page)
        (cont.firstOrNull()?.first ?: recent.firstOrNull())?.let { showHeroFor(it) }
        first?.requestFocus()
    }

    private fun continueWatching(): List<Pair<LibTitle, LibEpisode?>> {
        val out = ArrayList<Pair<LibTitle, LibEpisode?>>()
        val seen = HashSet<String>()
        for (h in prefs.history()) {
            if (h.sourceName != MediaLibrary.SOURCE_NAME) continue
            val t = MediaLibrary.title(h.vodId) ?: continue
            if (!MediaLibrary.inScope(t, scope)) continue
            if (!seen.add(t.id)) continue
            if (t.isTv) {
                val ep = nextUp(t) ?: continue
                if (isWatched(t)) continue
                out += t to ep
            } else {
                if (t.files.all { prefs.isWatched(it.uri) }) continue
                out += t to null
            }
            if (out.size >= 15) break
        }
        return out
    }

    private fun genreTile(g: String, items: List<LibTitle>): View {
        val w = dp(if (isPhone) 150 else 210)
        val h = w * 9 / 16
        val card = FrameLayout(this).apply { background = Ui.bg(this@LibraryActivity, Ui.SURFACE_HI, 12) }
        roundClip(card, 12)
        val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; alpha = 0.5f }
        card.addView(iv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        items.firstOrNull { it.backdrop.isNotEmpty() }?.let { loadInto(iv, it.backdrop, w, h) }
        card.addView(View(this).apply { setBackgroundColor(0x66000000) },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        card.addView(text(g, 18f, Ui.TEXT, bold = true).apply { gravity = Gravity.CENTER },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        card.layoutParams = LinearLayout.LayoutParams(w, h)
        focusCard(card, 12)
        card.setOnClickListener {
            gridGenre = g
            gridFilter = "all"
            navigate { showGrid("all") }
        }
        return card
    }

    /* ================================================================ 卡片 */

    /** 竖版海报：图 + 片名；看过打勾，看到一半有进度条，剧集右上角是未看集数 */
    private fun posterCard(t: LibTitle, widthDp: Int = if (isPhone) 104 else 150): View {
        val w = dp(widthDp)
        val h = w * 3 / 2
        val col = vCol()
        val card = FrameLayout(this).apply { background = Ui.bg(this@LibraryActivity, Ui.SURFACE, 10) }
        roundClip(card, 10)
        val ph = text(t.title, 15f, Ui.TEXT_DIM, bold = true, lines = 4).apply {
            gravity = Gravity.CENTER
            setPadding(dp(10), 0, dp(10), 0)
        }
        card.addView(ph, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        card.addView(iv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        loadInto(iv, t.poster, w, h, ph)
        if (isWatched(t)) {
            card.addView(checkBadge(), FrameLayout.LayoutParams(dp(22), dp(22), Gravity.TOP or Gravity.END).apply {
                setMargins(0, dp(7), dp(7), 0)
            })
        } else if (t.isTv && isStarted(t)) {
            card.addView(text(unwatchedCount(t).toString(), 12f, Color.BLACK, bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(7), dp(2), dp(7), dp(2))
                background = Ui.bg(this@LibraryActivity, Color.WHITE, Ui.R_PILL)
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(20), Gravity.TOP or Gravity.END).apply {
                setMargins(0, dp(7), dp(7), 0)
            })
        } else if (!t.isTv) {
            val f = t.files.maxOfOrNull { fileProgress(it.uri) } ?: 0f
            if (f > 0f && f < 1f) {
                card.addView(progressBar(f, w - dp(16)), FrameLayout.LayoutParams(w - dp(16), dp(4), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                    bottomMargin = dp(8)
                })
            }
        }
        focusCard(card, 10) { showHeroFor(t) }
        card.setOnClickListener { navigate { showDetail(t) } }
        menus[card] = { titleMenu(t) }
        card.setOnLongClickListener { titleMenu(t); true }
        col.addView(card, LinearLayout.LayoutParams(w, h))
        col.addView(text(t.title, 13f, Ui.TEXT_DIM, lines = 1).apply { setPadding(dp(2), dp(8), dp(2), 0) },
            LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.layoutParams = LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT)
        return col
    }

    /** 横版卡（继续观看）：背景图 / 剧照 + 进度条 + 「S1E3 · 剩 23 分钟」 */
    private fun landscapeCard(t: LibTitle, ep: LibEpisode?): View {
        val w = dp(if (isPhone) 210 else 320)
        val h = w * 9 / 16
        val col = vCol()
        val card = FrameLayout(this).apply { background = Ui.bg(this@LibraryActivity, Ui.SURFACE, 12) }
        roundClip(card, 12)
        val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        card.addView(iv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val img = ep?.still?.ifEmpty { null } ?: t.backdrop.ifEmpty { t.poster }
        loadInto(iv, img, w, h)
        card.addView(View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x00000000, 0x00000000, 0xCC000000.toInt()))
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val uri = ep?.file?.uri ?: t.files.firstOrNull()?.uri.orEmpty()
        val f = fileProgress(uri)
        val inner = vCol().apply { setPadding(dp(12), 0, dp(12), dp(10)) }
        val sub = when {
            ep != null -> ep.code + "  " + ep.title
            else -> ""
        }
        if (sub.isNotEmpty()) inner.addView(text(sub, 13f, Ui.TEXT, bold = true, lines = 1))
        val pos = prefs.progressOf(uri)
        val dur = prefs.durationOf(uri)
        val left = if (pos > 0 && dur > pos) "剩 " + fmtTime(dur - pos) else if (pos > 0) "看到 " + fmtTime(pos) else "下一集"
        inner.addView(text(left, 12f, Ui.TEXT_DIM, lines = 1).apply { setPadding(0, dp(3), 0, dp(6)) })
        if (f > 0f) inner.addView(progressBar(f, w - dp(24)), LinearLayout.LayoutParams(w - dp(24), dp(4)))
        card.addView(inner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        focusCard(card, 12, scale = 1.06f) { showHeroFor(t) }
        // 继续观看：OK 直接续播；菜单键 = 详情 / 更多
        card.setOnClickListener { play(t, ep, fromStart = false) }
        menus[card] = { titleMenu(t) }
        card.setOnLongClickListener { titleMenu(t); true }
        col.addView(card, LinearLayout.LayoutParams(w, h))
        col.addView(text(t.title, 14f, Ui.TEXT_DIM, lines = 1).apply { setPadding(dp(2), dp(8), 0, 0) },
            LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.layoutParams = LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT)
        return col
    }

    /* ================================================================ 海报墙 */

    private fun showGrid(kind: String) {
        val all = when (kind) {
            "movie" -> lib().filter { !it.isTv }
            "tv" -> lib().filter { it.isTv }
            else -> lib()
        }
        var list = all
        if (gridGenre.isNotEmpty()) list = list.filter { gridGenre in it.genres }
        list = when (gridFilter) {
            "unwatched" -> list.filter { !isWatched(it) }
            "watched" -> list.filter { isWatched(it) }
            "fav" -> list.filter { it.favorite }
            "progress" -> list.filter { isStarted(it) && !isWatched(it) }
            else -> list
        }
        list = when (gridSort) {
            "title" -> list.sortedBy { it.sortTitle }
            "year" -> list.sortedByDescending { it.year }
            "rating" -> list.sortedByDescending { it.rating }
            else -> list.sortedByDescending { it.addedAt }
        }

        val page = FrameLayout(this)
        val col = vCol()
        col.addView(navBar(if (kind == "all") "" else kind))
        val title = when {
            gridGenre.isNotEmpty() -> gridGenre
            kind == "movie" -> "电影"
            kind == "tv" -> "剧集"
            gridFilter == "fav" -> "收藏"
            else -> "全部"
        }
        val head = hRow().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(sidePad), dp(10), dp(sidePad), dp(14))
        }
        head.addView(text(title, if (isPhone) 22f else 30f, Ui.TEXT, bold = true))
        head.addView(text("  ${list.size} 部", 15f, Ui.TEXT_DIM))
        head.addView(gap(), LinearLayout.LayoutParams(0, 1, 1f))
        val sortLabels = linkedMapOf("added" to "最近添加", "title" to "片名", "year" to "年份", "rating" to "评分")
        val filterLabels = linkedMapOf("all" to "全部", "unwatched" to "未看", "progress" to "看了一半", "watched" to "已看", "fav" to "收藏")
        val controls = hRow().apply { gravity = Gravity.CENTER_VERTICAL }
        controls.addView(pill("排序：" + sortLabels[gridSort], small = true) {
            choose("排序", sortLabels.values.toList(), sortLabels.keys.indexOf(gridSort)) {
                gridSort = sortLabels.keys.toList()[it]
                current?.invoke()
            }
        })
        controls.addView(gap(10))
        controls.addView(pill("筛选：" + filterLabels[gridFilter], small = true) {
            choose("筛选", filterLabels.values.toList(), filterLabels.keys.indexOf(gridFilter)) {
                gridFilter = filterLabels.keys.toList()[it]
                current?.invoke()
            }
        })
        controls.addView(gap(10))
        val genres = all.flatMap { it.genres }.distinct()
        controls.addView(pill("类型：" + gridGenre.ifEmpty { "全部" }, small = true) {
            val opts = listOf("全部") + genres
            choose("类型", opts, opts.indexOf(gridGenre).coerceAtLeast(0)) {
                gridGenre = if (it == 0) "" else opts[it]
                current?.invoke()
            }
        })
        if (isPhone) {
            col.addView(head)
            col.addView(HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                setPadding(dp(sidePad), 0, dp(sidePad), dp(10))
                clipToPadding = false
                addView(controls)
            })
        } else {
            head.addView(controls)
            col.addView(head)
        }

        val grid = vCol().apply { setPadding(dp(sidePad), dp(12), dp(sidePad), dp(48)) }
        val cardDp = if (isPhone) 100 else 150
        val gapDp = if (isPhone) 12 else 26
        val usable = screenW - dp(sidePad) * 2
        val cols = ((usable + dp(gapDp)) / (dp(cardDp) + dp(gapDp))).coerceAtLeast(2)
        var row: LinearLayout? = null
        var firstCard: View? = null
        list.forEachIndexed { i, t ->
            if (i % cols == 0) {
                row = hRow().apply { setPadding(0, 0, 0, dp(22)) }
                grid.addView(row)
            }
            val c = posterCard(t, cardDp)
            if (i % cols != 0) row?.addView(gap(gapDp))
            row?.addView(c)
            if (firstCard == null) firstCard = (c as ViewGroup).getChildAt(0)
        }
        if (list.isEmpty()) {
            grid.addView(text(if (all.isEmpty()) "这里还没有内容" else "没有符合条件的影片", 18f, Ui.TEXT_DIM).apply {
                setPadding(0, dp(60), 0, 0)
            })
        }
        col.addView(ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = false
            addView(grid)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        page.addView(col)
        setScreen("grid", page)
        firstCard?.requestFocus()
    }

    private fun choose(title: String, labels: List<String>, checked: Int, onPick: (Int) -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { d, which ->
                d.dismiss()
                onPick(which)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /* ================================================================ 详情 */

    private var detailSeason = -1
    private var detailTitleId = ""
    private var detailEpisodeInfo: TextView? = null

    private fun showDetail(t0: LibTitle) {
        val t = MediaLibrary.title(t0.id) ?: t0
        val page = FrameLayout(this)
        backdropLayer(page, if (isPhone) 0.45f else 1f, strong = true)
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val col = vCol().apply { setPadding(0, dp(if (isPhone) 120 else 90), 0, dp(56)) }

        val info = vCol().apply { setPadding(dp(sidePad), 0, dp(sidePad), 0) }
        val logo = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_START
            adjustViewBounds = true
            visibility = View.GONE
        }
        info.addView(logo, LinearLayout.LayoutParams(dp(if (isPhone) 240 else 420), dp(if (isPhone) 80 else 130)))
        val title = text(t.title, if (isPhone) 28f else 44f, Ui.TEXT, bold = true, lines = 2)
        info.addView(title)
        heroLogo = logo
        heroTitle = title
        if (t.originalTitle.isNotEmpty() && t.originalTitle != t.title) {
            info.addView(text(t.originalTitle, 15f, Ui.TEXT_DIM, lines = 1).apply { setPadding(0, dp(6), 0, 0) })
        }
        info.addView(text(metaLine(t), if (isPhone) 13f else 16f, Ui.TEXT_DIM, lines = 2).apply { setPadding(0, dp(12), 0, 0) })

        // 画质徽标（来自文件名）
        val badges = (t.files.firstOrNull()?.badges ?: t.episodes.firstOrNull()?.file?.badges).orEmpty()
        val subsCount = (t.files.firstOrNull()?.subs ?: nextUp(t)?.file?.subs).orEmpty().size
        if (badges.isNotEmpty() || subsCount > 0) {
            val br = hRow().apply { setPadding(0, dp(12), 0, 0) }
            (badges + if (subsCount > 0) listOf("外挂字幕 $subsCount") else emptyList()).forEach { b ->
                br.addView(text(b, 12f, Ui.TEXT, bold = true).apply {
                    setPadding(dp(8), dp(3), dp(8), dp(3))
                    background = Ui.bg(this@LibraryActivity, Color.TRANSPARENT, 4, 0, 1, 0x99FFFFFF.toInt())
                })
                br.addView(gap(8))
            }
            info.addView(br)
        }
        if (t.overview.isNotEmpty()) {
            info.addView(text(t.overview, if (isPhone) 14f else 16f, 0xFFD4D4D8.toInt(), lines = if (isPhone) 5 else 4).apply {
                setPadding(0, dp(16), 0, 0)
                setLineSpacing(0f, 1.3f)
            }, LinearLayout.LayoutParams(if (isPhone) ViewGroup.LayoutParams.MATCH_PARENT else (screenW * 0.5f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        // 按钮
        val buttons = hRow().apply { setPadding(0, dp(24), 0, dp(8)); gravity = Gravity.CENTER_VERTICAL }
        val up = if (t.isTv) nextUp(t) else null
        val mainUri = up?.file?.uri ?: t.files.firstOrNull()?.uri.orEmpty()
        val pos = prefs.progressOf(mainUri)
        val playLabel = when {
            t.isTv && up != null && pos > 0 -> "▶  继续 ${up.code}"
            t.isTv && up != null -> "▶  播放 ${up.code}"
            pos > 0 -> "▶  继续播放 · ${fmtTime(pos)}"
            else -> "▶  播放"
        }
        val playBtn = pill(playLabel, primary = true) { play(t, up, fromStart = false) }
        buttons.addView(playBtn)
        if (pos > 0) {
            buttons.addView(gap(12))
            buttons.addView(pill("从头播放") { play(t, up, fromStart = true) })
        }
        buttons.addView(gap(12))
        val watched = isWatched(t)
        buttons.addView(pill(if (watched) "✓ 已看" else "标为已看") {
            setWatched(t, !watched)
            toast(if (!watched) "已标记为看过" else "已标记为未看")
            current?.invoke()
        })
        buttons.addView(gap(12))
        buttons.addView(pill(if (t.favorite) "★ 已收藏" else "☆ 收藏") {
            t.favorite = !t.favorite
            MediaLibrary.update(t)
            current?.invoke()
        })
        buttons.addView(gap(12))
        buttons.addView(pill("更多…") { titleMenu(t) })
        info.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            addView(buttons)
        })
        col.addView(info)

        // 剧集：选季 + 剧照横排
        if (t.isTv && t.episodes.isNotEmpty()) {
            col.addView(gap(h = 24))
            val seasons = t.seasons
            if (detailTitleId != t.id || detailSeason !in seasons) detailSeason = up?.season ?: seasons.first()
            detailTitleId = t.id
            val seasonRow = hRow().apply { setPadding(dp(sidePad), 0, dp(sidePad), dp(4)); gravity = Gravity.CENTER_VERTICAL }
            val epHost = FrameLayout(this)
            val epInfo = text("", 15f, Ui.TEXT_DIM, lines = 3).apply {
                setPadding(dp(sidePad), dp(4), dp(sidePad), 0)
                setLineSpacing(0f, 1.25f)
            }
            detailEpisodeInfo = epInfo
            seasons.forEach { s ->
                val label = if (s == 0) "特别篇" else "第 $s 季"
                seasonRow.addView(seasonTab(label, s == detailSeason) {
                    if (detailSeason == s) return@seasonTab
                    detailSeason = s
                    // 只重画剧集这一行
                    for (i in 0 until seasonRow.childCount) {
                        (seasonRow.getChildAt(i) as? TextView)?.let { tv -> styleSeasonTab(tv, tv.tag == s, tv.isFocused) }
                    }
                    renderEpisodes(t, epHost, null)
                }.also { it.tag = s })
                seasonRow.addView(gap(6))
            }
            if (seasons.size > 1 || seasons.first() != 1) {
                col.addView(HorizontalScrollView(this).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(seasonRow)
                })
            } else {
                col.addView(text("剧集", 20f, Ui.TEXT, bold = true).apply { setPadding(dp(sidePad), 0, 0, 0) })
            }
            col.addView(epHost)
            col.addView(epInfo)
            renderEpisodes(t, epHost, up)
        }

        // 演员
        if (t.cast.isNotEmpty()) {
            col.addView(gap(h = 28))
            col.addView(shelf("演职人员", t.cast.take(20).map { castCard(it) }, cardGap = 20))
        }

        // 信息
        col.addView(gap(h = 10))
        col.addView(infoBlock(t))

        scroll.addView(col)
        page.addView(scroll)
        setScreen("detail", page)
        pendingHero = t
        pendingHeroImage = t.backdrop.ifEmpty { t.poster }
        applyHero()
        playBtn.requestFocus()
        // 焦点回到顶部按钮时滚回最上面（大标题完整露出来）
        playBtn.setOnFocusChangeListener { v, has ->
            (v as TextView).background = if (has) Ui.bg(this, Color.WHITE, Ui.R_PILL) else Ui.bg(this, 0x40FFFFFF, Ui.R_PILL)
            v.setTextColor(if (has) Color.BLACK else Ui.TEXT)
            v.animate().scaleX(if (has) 1.06f else 1f).scaleY(if (has) 1.06f else 1f).setDuration(120).start()
            if (has) scroll.smoothScrollTo(0, 0)
        }
    }

    private fun seasonTab(label: String, on: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 17f
        setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        setPadding(dp(16), dp(8), dp(16), dp(8))
        isFocusable = true
        isFocusableInTouchMode = !isPhone
        isClickable = true
        styleSeasonTab(this, on, false)
        setOnClickListener { onClick() }
        setOnFocusChangeListener { v, has ->
            styleSeasonTab(v as TextView, v.tag == detailSeason, has)
            // Infuse：焦点移到哪一季就切到哪一季
            if (has && v.tag != detailSeason) onClick()
        }
    }

    private fun styleSeasonTab(tv: TextView, on: Boolean, focused: Boolean) {
        tv.background = when {
            focused -> Ui.bg(this, Color.WHITE, Ui.R_PILL)
            on -> Ui.bg(this, 0x33FFFFFF, Ui.R_PILL)
            else -> null
        }
        tv.setTextColor(if (focused) Color.BLACK else if (on) Ui.TEXT else Ui.TEXT_DIM)
    }

    private fun renderEpisodes(t: LibTitle, host: FrameLayout, focus: LibEpisode?) {
        host.removeAllViews()
        val eps = t.orderedEpisodes().filter { it.season == detailSeason }
        val cards = eps.map { episodeCard(t, it) }
        val strip = hRow().apply { setPadding(dp(sidePad), dp(14), dp(sidePad), dp(10)) }
        cards.forEachIndexed { i, c ->
            strip.addView(c)
            if (i < cards.lastIndex) strip.addView(gap(18))
        }
        val hs = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            addView(strip)
        }
        host.addView(hs)
        val idx = if (focus != null) eps.indexOf(focus) else -1
        if (idx >= 0) {
            hs.post {
                val v = cards[idx]
                hs.scrollTo((v.left - dp(sidePad)).coerceAtLeast(0), 0)
            }
            detailEpisodeInfo?.text = epInfoText(eps[idx])
        } else {
            detailEpisodeInfo?.text = eps.firstOrNull()?.let { epInfoText(it) }.orEmpty()
        }
    }

    private fun epInfoText(e: LibEpisode): String {
        val head = listOfNotNull(
            "${e.code}  ${e.title}",
            e.airDate.takeIf { it.isNotEmpty() },
            if (e.runtime > 0) fmtRuntime(e.runtime) else null,
        ).joinToString("  ·  ")
        return if (e.overview.isNotEmpty()) "$head\n${e.overview}" else head
    }

    private fun episodeCard(t: LibTitle, e: LibEpisode): View {
        val w = dp(if (isPhone) 200 else 300)
        val h = w * 9 / 16
        val col = vCol()
        val card = FrameLayout(this).apply { background = Ui.bg(this@LibraryActivity, Ui.SURFACE, 10) }
        roundClip(card, 10)
        val ph = text("E${e.episode}", 22f, Ui.TEXT_FAINT, bold = true).apply { gravity = Gravity.CENTER }
        card.addView(ph, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        card.addView(iv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        loadInto(iv, e.still, w, h, ph)
        val f = fileProgress(e.file.uri)
        if (prefs.isWatched(e.file.uri)) {
            card.addView(checkBadge(), FrameLayout.LayoutParams(dp(22), dp(22), Gravity.TOP or Gravity.END).apply {
                setMargins(0, dp(8), dp(8), 0)
            })
        } else if (f > 0f) {
            card.addView(progressBar(f, w - dp(20)), FrameLayout.LayoutParams(w - dp(20), dp(4), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dp(10)
            })
        }
        focusCard(card, 10, scale = 1.06f) { detailEpisodeInfo?.text = epInfoText(e) }
        card.setOnClickListener { play(t, e, fromStart = false) }
        val menu = { episodeMenu(t, e) }
        menus[card] = menu
        card.setOnLongClickListener { menu(); true }
        col.addView(card, LinearLayout.LayoutParams(w, h))
        col.addView(text("${e.episode}. ${e.title}", 14f, Ui.TEXT, bold = true, lines = 1).apply { setPadding(dp(2), dp(8), 0, 0) },
            LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT))
        val sub = listOfNotNull(
            if (e.runtime > 0) fmtRuntime(e.runtime) else null,
            e.airDate.takeIf { it.isNotEmpty() },
        ).joinToString(" · ")
        if (sub.isNotEmpty()) col.addView(text(sub, 12f, Ui.TEXT_DIM, lines = 1).apply { setPadding(dp(2), dp(3), 0, 0) })
        col.layoutParams = LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT)
        return col
    }

    private fun castCard(c: LibCast): View {
        val size = dp(if (isPhone) 76 else 110)
        val col = vCol().apply { gravity = Gravity.CENTER_HORIZONTAL }
        val circle = FrameLayout(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Ui.SURFACE_HI) }
        }
        circle.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setOval(0, 0, view.width, view.height)
            }
        }
        circle.clipToOutline = true
        val initials = text(c.name.take(1), 30f, Ui.TEXT_DIM, bold = true).apply { gravity = Gravity.CENTER }
        circle.addView(initials, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        circle.addView(iv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        loadInto(iv, c.photo, size, size, initials)
        focusCard(circle, 999, scale = 1.1f)
        circle.setOnClickListener { personMenu(c) }
        col.addView(circle, LinearLayout.LayoutParams(size, size))
        col.addView(text(c.name, 13f, Ui.TEXT, bold = true, lines = 1).apply { gravity = Gravity.CENTER; setPadding(0, dp(8), 0, 0) },
            LinearLayout.LayoutParams(size + dp(24), ViewGroup.LayoutParams.WRAP_CONTENT))
        if (c.role.isNotEmpty()) {
            col.addView(text(c.role, 12f, Ui.TEXT_DIM, lines = 1).apply { gravity = Gravity.CENTER },
                LinearLayout.LayoutParams(size + dp(24), ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        col.layoutParams = LinearLayout.LayoutParams(size + dp(24), ViewGroup.LayoutParams.WRAP_CONTENT)
        return col
    }

    /** 点演员：库里还有哪些片有这个人 */
    private fun personMenu(c: LibCast) {
        val films = lib().filter { t -> t.cast.any { it.name == c.name } }
        if (films.size <= 1) {
            toast("媒体库里没有 ${c.name} 的其他作品")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("${c.name} 的作品（${films.size}）")
            .setItems(films.map { it.title + if (it.year > 0) "（${it.year}）" else "" }.toTypedArray()) { _, i ->
                navigate { showDetail(films[i]) }
            }
            .show()
    }

    private fun infoBlock(t: LibTitle): View {
        val col = vCol().apply { setPadding(dp(sidePad), dp(10), dp(sidePad), 0) }
        col.addView(text("信息", 20f, Ui.TEXT, bold = true).apply { setPadding(0, 0, 0, dp(10)) })
        val rows = ArrayList<Pair<String, String>>()
        if (t.director.isNotEmpty()) rows += (if (t.isTv) "主创" else "导演") to t.director
        if (t.genres.isNotEmpty()) rows += "类型" to t.genres.joinToString(" / ")
        val src = when (t.source) {
            "nfo" -> "本地 nfo（Emby / Jellyfin / Kodi）" + if (t.tmdbId > 0) " + TMDB" else ""
            "tmdb" -> "TMDB"
            "douban" -> "豆瓣"
            else -> "未匹配（菜单里可以手动匹配）"
        }
        rows += "资料来源" to src
        if (!t.isTv) {
            t.files.forEachIndexed { i, f ->
                val label = if (t.files.size > 1) "版本 ${i + 1}" else "文件"
                rows += label to "${f.name}  ·  ${fmtSize(f.size)}" + if (f.subs.isNotEmpty()) "  ·  字幕 ${f.subs.size}" else ""
            }
        } else {
            val total = t.episodes.sumOf { it.file.size }
            rows += "文件" to "${t.episodes.size} 个视频  ·  ${fmtSize(total)}"
        }
        val folder = MediaLibrary.folders.firstOrNull { it.id == t.folderId }
        val share = folder?.let { NetFs.share(it.shareId) }
        if (share != null) rows += "位置" to share.display + "/" + (NetFs.parse(t.dirUri)?.second ?: folder.path)
        rows.forEach { (k, v) ->
            val r = hRow().apply { setPadding(0, dp(5), 0, dp(5)) }
            r.addView(text(k, 14f, Ui.TEXT_FAINT), LinearLayout.LayoutParams(dp(110), ViewGroup.LayoutParams.WRAP_CONTENT))
            r.addView(text(v, 14f, Ui.TEXT_DIM, lines = 2), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            col.addView(r)
        }
        return col
    }

    /* ================================================================ 菜单 */

    private fun titleMenu(t: LibTitle) {
        val items = ArrayList<Pair<String, () -> Unit>>()
        items += "详情" to { if (screen != "detail") navigate { showDetail(t) } }
        val watched = isWatched(t)
        items += (if (watched) "标为未看" else "标为已看") to {
            setWatched(t, !watched)
            current?.invoke()
        }
        items += (if (t.favorite) "取消收藏" else "收藏") to {
            t.favorite = !t.favorite
            MediaLibrary.update(t)
            current?.invoke()
        }
        if (!t.isTv && t.files.size > 1) {
            items += "选择版本播放" to {
                AlertDialog.Builder(this)
                    .setTitle("选择版本")
                    .setItems(t.files.map { "${it.name}（${fmtSize(it.size)}）" }.toTypedArray()) { _, i ->
                        play(t, null, fromStart = false, file = t.files[i])
                    }
                    .show()
            }
        }
        items += "手动匹配（TMDB 搜索）" to { manualMatch(t) }
        items += "重新获取资料" to { rescrape(t) }
        items += "修改片名" to {
            prompt("修改片名", t.title) { v ->
                if (v.isNotBlank()) {
                    t.title = v.trim()
                    t.locked = true
                    MediaLibrary.update(t)
                    current?.invoke()
                }
            }
        }
        items += "从媒体库隐藏（重新扫描会回来）" to {
            MediaLibrary.remove(t)
            toast("已移除")
            onBackPressed()
        }
        AlertDialog.Builder(this)
            .setTitle(t.title)
            .setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }
            .show()
    }

    private fun episodeMenu(t: LibTitle, e: LibEpisode) {
        val watched = prefs.isWatched(e.file.uri)
        val items = ArrayList<Pair<String, () -> Unit>>()
        items += "播放" to { play(t, e, fromStart = false) }
        if (prefs.progressOf(e.file.uri) > 0) items += "从头播放" to { play(t, e, fromStart = true) }
        items += (if (watched) "标为未看" else "标为已看") to {
            if (watched) prefs.unmarkWatched(e.file.uri) else prefs.markWatched(e.file.uri)
            current?.invoke()
        }
        items += "之前的集都标为已看" to {
            t.orderedEpisodes().takeWhile { it !== e }.forEach { prefs.markWatched(it.file.uri) }
            current?.invoke()
        }
        items += "文件信息" to {
            val f = e.file
            AlertDialog.Builder(this)
                .setTitle("${e.code} ${e.title}")
                .setMessage("文件：${f.name}\n大小：${fmtSize(f.size)}\n外挂字幕：" +
                    (if (f.subs.isEmpty()) "无" else f.subs.joinToString("、") { it.label }) +
                    "\n路径：" + (NetFs.parse(f.uri)?.second ?: f.uri))
                .setPositiveButton("好", null)
                .show()
        }
        AlertDialog.Builder(this)
            .setTitle("${e.code}  ${e.title}")
            .setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }
            .show()
    }

    private fun rescrape(t: LibTitle) {
        toast("正在获取资料…")
        cscope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { MediaLibrary.scrape(t, api, force = true) }.getOrDefault(false)
            }
            if (ok) MediaLibrary.update(t)
            toast(if (ok) "已更新" else if (MediaLibrary.tmdbKey.isEmpty()) "没找到（TMDB 没配置 Key，只能用豆瓣）" else "没找到匹配，试试「手动匹配」")
            current?.invoke()
        }
    }

    private fun manualMatch(t: LibTitle) {
        if (MediaLibrary.tmdbKey.isEmpty()) {
            toast("先到 设置 里填 TMDB API Key")
            return
        }
        prompt("搜索 TMDB", t.originalTitle.ifEmpty { t.title }) { q ->
            if (q.isBlank()) return@prompt
            cscope.launch {
                val list = withContext(Dispatchers.IO) {
                    runCatching { MediaLibrary.tmdbCandidates(if (t.isTv) "tv" else "movie", q.trim()) }
                }
                val cands = list.getOrNull()
                if (cands == null) {
                    toast("TMDB 请求失败：" + (list.exceptionOrNull()?.message ?: ""))
                    return@launch
                }
                if (cands.isEmpty()) {
                    toast("没有搜到")
                    return@launch
                }
                AlertDialog.Builder(this@LibraryActivity)
                    .setTitle("选择匹配")
                    .setItems(cands.map { "${it.second}" + if (it.third.isNotEmpty()) "（${it.third}）" else "" }.toTypedArray()) { _, i ->
                        cscope.launch {
                            t.tmdbId = 0
                            val ok = withContext(Dispatchers.IO) {
                                runCatching { MediaLibrary.scrape(t, api, force = true, tmdbOverride = cands[i].first) }.getOrDefault(false)
                            }
                            if (ok) {
                                t.locked = true
                                MediaLibrary.update(t)
                                toast("已更新")
                            } else toast("获取失败")
                            current?.invoke()
                        }
                    }
                    .show()
            }
        }
    }

    /* 电视上的文字输入：和首页一样用自带的遥控器键盘（手机上用系统输入法） */
    private var kb: TvKeyboard? = null
    private var promptLayer: FrameLayout? = null
    private var promptReturnFocus: View? = null

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 键盘：空格 = 确认（转发成回车，和 OK / 回车一致；输入框里不转发）
        KeyNav.remapSpace(event, this)?.let { return dispatchKeyEvent(it) }
        if (Voice.handleKey(this, event)) return true
        if (TvPrompt.handleKey(this, event)) return true
        if (kb?.handleKey(event) == true) return true
        return super.dispatchKeyEvent(event)
    }

    private fun closePrompt() {
        kb?.dismissSilently()
        kb = null
        promptLayer?.let { root.removeView(it) }
        promptLayer = null
        promptReturnFocus?.takeIf { it.isAttachedToWindow }?.requestFocus()
        promptReturnFocus = null
    }

    private fun prompt(title: String, initial: String, password: Boolean = false, hint: String = "", onDone: (String) -> Unit) {
        if (!isPhone) {
            tvPrompt(title, initial, password, hint, onDone)
            return
        }
        val et = EditText(this).apply {
            setText(initial)
            setSelection(initial.length)
            setHint(hint)
            setSingleLine(true)
            inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(et)
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("确定") { _, _ -> onDone(et.text.toString()) }
            .setNegativeButton("取消", null)
            .show()
        et.requestFocus()
    }

    private fun tvPrompt(title: String, initial: String, password: Boolean, hint: String, onDone: (String) -> Unit) {
        closePrompt()
        promptReturnFocus = currentFocus
        val layer = FrameLayout(this).apply {
            setBackgroundColor(0xF20A0A0D.toInt())
            isClickable = true
        }
        val box = vCol().apply { setPadding(dp(sidePad), dp(56), dp(sidePad), 0) }
        box.addView(text(title, 28f, Ui.TEXT, bold = true))
        val et = NoScrollEditText(this).apply {
            setText(initial)
            setSelection(initial.length)
            setHint(hint)
            setSingleLine(true)
            textSize = 20f
            setTextColor(Ui.TEXT)
            setHintTextColor(Ui.TEXT_FAINT)
            background = Ui.bg(this@LibraryActivity, Ui.SURFACE, 12)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            showSoftInputOnFocus = false
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        box.addView(et, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)).apply { topMargin = dp(18) })
        box.addView(text("方向键选字，OK 输入；按「完成」确定，返回键取消", 13f, Ui.TEXT_FAINT).apply { setPadding(0, dp(10), 0, 0) })
        layer.addView(box, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(layer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        promptLayer = layer
        val k = TvKeyboard(
            this,
            layer,
            qrUrl = { "" },
            qrBitmap = { _, _ -> null },
            suggest = { _, cb -> cb(emptyList()) },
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

    /* ================================================================ 播放 */

    private fun play(t: LibTitle, ep: LibEpisode?, fromStart: Boolean, file: LibFile? = null) {
        val urls: List<String>
        val titles: List<String>
        val index: Int
        if (t.isTv) {
            val list = t.orderedEpisodes()
            if (list.isEmpty()) return
            urls = list.map { it.file.uri }
            titles = list.map { "${it.code}  ${it.title}" }
            index = (ep ?: nextUp(t))?.let { list.indexOf(it) }?.coerceAtLeast(0) ?: 0
        } else {
            val f = file ?: t.files.firstOrNull() ?: return
            urls = listOf(f.uri)
            titles = listOf(t.title)
            index = 0
        }
        if (fromStart) prefs.clearProgress(urls[index])
        val key = "lib:" + t.id
        prefs.saveSeriesEpisodes(key, urls)
        val cover = t.poster.let { if (it.startsWith("tmdb:")) MediaLibrary.resolveImage(it) else it }
        returnedFromPlayer = true
        CrashLog.breadcrumb("媒体库播放：${t.title} ${titles.getOrNull(index).orEmpty()}")
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            putStringArrayListExtra(PlayerActivity.EXTRA_URLS, ArrayList(urls))
            putStringArrayListExtra(PlayerActivity.EXTRA_ITEM_TITLES, ArrayList(titles))
            putExtra(PlayerActivity.EXTRA_INDEX, index)
            putExtra(PlayerActivity.EXTRA_TITLE, t.title)
            putExtra(PlayerActivity.EXTRA_COVER, cover)
            putExtra(PlayerActivity.EXTRA_FROM_START, fromStart)
            putExtra(PlayerActivity.EXTRA_SERIES_KEY, key)
            putExtra(PlayerActivity.EXTRA_SOURCE_NAME, MediaLibrary.SOURCE_NAME)
            putExtra(PlayerActivity.EXTRA_VOD_ID, t.id)
        })
    }

    /* ================================================================ 搜索 */

    private var searchQuery = ""

    /** 按片名 / 原名 / 演员 / 导演 / 类型 / 年份 / 分集标题搜 */
    private fun searchHits(q: String): List<LibTitle> {
        val k = q.trim().lowercase()
        if (k.isEmpty()) return emptyList()
        val parts = k.split(Regex("\\s+")).filter { it.isNotEmpty() }
        return lib().map { t ->
            val fields = listOf(t.title, t.originalTitle, t.director, t.year.takeIf { it > 0 }?.toString().orEmpty()) +
                t.cast.map { it.name } + t.genres + t.episodes.map { it.title }
            val hay = fields.joinToString("\u0001").lowercase()
            val score = when {
                t.title.lowercase() == k -> 0
                t.title.lowercase().startsWith(k) -> 1
                t.title.lowercase().contains(k) || t.originalTitle.lowercase().contains(k) -> 2
                parts.all { hay.contains(it) } -> 3
                else -> -1
            }
            t to score
        }.filter { it.second >= 0 }.sortedWith(compareBy({ it.second }, { it.first.sortTitle })).map { it.first }
    }

    private fun showSearch() {
        val page = FrameLayout(this)
        val col = vCol()
        col.addView(navBar("search"))
        val head = hRow().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(sidePad), dp(10), dp(sidePad), dp(14))
        }
        val ask = pill(if (searchQuery.isEmpty()) "🔍  输入片名、演员、导演…" else "🔍  $searchQuery", primary = true) {
            prompt("搜索", searchQuery, hint = "片名、原名、演员、导演、类型都可以") { q ->
                searchQuery = q.trim()
                current?.invoke()
            }
        }
        head.addView(ask)
        val hits = searchHits(searchQuery)
        if (searchQuery.isNotEmpty()) head.addView(text("   ${hits.size} 部", 15f, Ui.TEXT_DIM))
        col.addView(head)
        val grid = vCol().apply { setPadding(dp(sidePad), dp(8), dp(sidePad), dp(48)) }
        val cardDp = if (isPhone) 100 else 150
        val gapDp = if (isPhone) 12 else 26
        val usable = screenW - dp(sidePad) * 2
        val cols = ((usable + dp(gapDp)) / (dp(cardDp) + dp(gapDp))).coerceAtLeast(2)
        var row: LinearLayout? = null
        hits.forEachIndexed { i, t ->
            if (i % cols == 0) {
                row = hRow().apply { setPadding(0, 0, 0, dp(22)) }
                grid.addView(row)
            }
            if (i % cols != 0) row?.addView(gap(gapDp))
            row?.addView(posterCard(t, cardDp))
        }
        if (searchQuery.isNotEmpty() && hits.isEmpty()) {
            grid.addView(text("没有找到「$searchQuery」", 18f, Ui.TEXT_DIM).apply { setPadding(0, dp(40), 0, 0) })
        }
        col.addView(ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = false
            addView(grid)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        page.addView(col)
        setScreen("search", page)
        ask.requestFocus()
        // 第一次进来直接弹出输入
        if (searchQuery.isEmpty()) ask.post { ask.performClick() }
    }

    /* ================================================================ 文件夹 */

    private fun showFolders() {
        val page = FrameLayout(this)
        val col = vCol()
        col.addView(navBar("folders"))
        val body = vCol().apply { setPadding(dp(sidePad), dp(16), dp(sidePad), dp(48)) }
        var first: View? = null

        val actions = hRow()
        val addBtn = pill("＋ 添加共享", primary = true) { navigate { showShareForm(null) } }
        actions.addView(addBtn)
        first = addBtn
        val myFolders = MediaLibrary.foldersOf("")
        if (myFolders.isNotEmpty()) {
            actions.addView(gap(12))
            actions.addView(pill(if (MediaLibrary.scanning) "扫描中…" else "全部重新扫描") {
                if (MediaLibrary.scanning) return@pill
                MediaLibrary.scan(myFolders.map { it.id }, api = api)
                toast("开始扫描，可以先去看别的")
                current?.invoke()
            })
        }
        body.addView(actions)

        body.addView(sectionTitle("媒体库文件夹"))
        if (myFolders.isEmpty()) {
            body.addView(text("还没有。先添加共享，再在共享里选文件夹加入媒体库。", 15f, Ui.TEXT_DIM))
        }
        myFolders.forEach { f ->
            val share = NetFs.share(f.shareId)
            val kind = when (f.kind) { "movie" -> "电影"; "tv" -> "剧集"; else -> "自动识别" }
            val count = MediaLibrary.snapshot().count { it.folderId == f.id }
            body.addView(listRow(
                f.name,
                "${share?.name ?: "共享已删除"} · /${f.path} · $kind · $count 部",
                icon = "▤",
            ) { folderMenu(f) })
        }

        body.addView(sectionTitle("共享"))
        val shares = NetFs.userShares()
        if (shares.isEmpty()) body.addView(text("还没有添加共享。", 15f, Ui.TEXT_DIM))
        shares.forEach { s ->
            body.addView(listRow(s.name, s.protocolLabel + " · " + s.display, icon = "⇄") { shareMenu(s) })
        }
        if (myFolders.isNotEmpty()) {
            body.addView(sectionTitle("维护"))
            body.addView(listRow("清空媒体库", "共享和文件夹保留，影片列表清空后重新扫描；观看进度保留") {
                AlertDialog.Builder(this)
                    .setTitle("清空媒体库？")
                    .setMessage("清空后会重新扫描所有文件夹。")
                    .setPositiveButton("清空") { _, _ ->
                        MediaLibrary.clearScope("")
                        MediaLibrary.scan(myFolders.map { it.id }, api = api)
                        current?.invoke()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            })
            body.addView(text("刮削（TMDB Key、反代地址等）在 App 的「设置 → 媒体库与刮削」里。", 13f, Ui.TEXT_FAINT).apply {
                setPadding(0, dp(16), 0, 0)
            })
        }
        col.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        page.addView(col)
        setScreen("folders", page)
        first.requestFocus()
    }

    private fun sectionTitle(s: String): View = text(s, 18f, Ui.TEXT, bold = true).apply { setPadding(0, dp(30), 0, dp(12)) }

    private fun listRow(title: String, sub: String, icon: String = "", onClick: () -> Unit): View {
        val row = hRow().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(14))
            background = Ui.bg(this@LibraryActivity, Ui.SURFACE, 12)
            setOnClickListener { onClick() }
        }
        if (icon.isNotEmpty()) {
            row.addView(text(icon, 20f, Ui.TEXT_DIM).apply { gravity = Gravity.CENTER },
                LinearLayout.LayoutParams(dp(36), ViewGroup.LayoutParams.WRAP_CONTENT))
            row.addView(gap(10))
        }
        val tc = vCol()
        tc.addView(text(title, 16f, Ui.TEXT, bold = true, lines = 1))
        if (sub.isNotEmpty()) tc.addView(text(sub, 13f, Ui.TEXT_DIM, lines = 1).apply { setPadding(0, dp(4), 0, 0) })
        row.addView(tc, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(text("›", 22f, Ui.TEXT_FAINT))
        focusCard(row, 12, scale = 1.02f)
        val wrap = FrameLayout(this).apply { setPadding(0, 0, 0, dp(10)); clipChildren = false; clipToPadding = false }
        wrap.addView(row)
        return wrap
    }

    private fun folderMenu(f: LibFolder) {
        val items = listOf("重新扫描", "重新扫描并重新获取全部资料", "更改类型（电影 / 剧集 / 自动）", "浏览这个文件夹", "从媒体库移除")
        AlertDialog.Builder(this)
            .setTitle(f.name)
            .setItems(items.toTypedArray()) { _, i ->
                when (i) {
                    0, 1 -> {
                        if (MediaLibrary.scanning) {
                            toast("正在扫描，稍后再试")
                        } else {
                            MediaLibrary.scan(listOf(f.id), rescrape = i == 1, api = api)
                            toast("开始扫描")
                        }
                        current?.invoke()
                    }
                    2 -> chooseKind { kind ->
                        val i2 = MediaLibrary.folders.indexOfFirst { it.id == f.id }
                        if (i2 >= 0) MediaLibrary.folders[i2] = f.copy(kind = kind)
                        MediaLibrary.save()
                        MediaLibrary.scan(listOf(f.id), api = api)
                        current?.invoke()
                    }
                    3 -> navigate { showBrowse(f.shareId, f.path) }
                    else -> AlertDialog.Builder(this)
                        .setTitle("从媒体库移除「${f.name}」？")
                        .setMessage("只是不再显示，共享里的文件不会被删除。")
                        .setPositiveButton("移除") { _, _ ->
                            MediaLibrary.removeFolder(f.id)
                            current?.invoke()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }
            .show()
    }

    private fun shareMenu(s: NetShare) {
        val items = listOf("浏览并添加文件夹", "编辑", "删除")
        AlertDialog.Builder(this)
            .setTitle(s.name)
            .setItems(items.toTypedArray()) { _, i ->
                when (i) {
                    0 -> navigate { showBrowse(s.id, "") }
                    1 -> navigate { showShareForm(s) }
                    else -> AlertDialog.Builder(this)
                        .setTitle("删除共享「${s.name}」？")
                        .setMessage("这个共享下加入媒体库的文件夹也会一起移除（文件本身不受影响）。")
                        .setPositiveButton("删除") { _, _ ->
                            MediaLibrary.removeShareData(s.id)
                            NetFs.removeShare(s.id)
                            current?.invoke()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }
            .show()
    }

    private fun chooseKind(onPick: (String) -> Unit) {
        val labels = listOf("电影", "剧集", "混合（自动识别电影和剧集）")
        val kinds = listOf("movie", "tv", "auto")
        AlertDialog.Builder(this)
            .setTitle("这个文件夹里放的是？")
            .setItems(labels.toTypedArray()) { _, i -> onPick(kinds[i]) }
            .show()
    }

    /* ================================================================ 添加 / 编辑共享 */

    private var draft: NetShare? = null

    private fun showShareForm(edit: NetShare?) {
        val d = draft?.takeIf { it.id == edit?.id || (edit == null && it.id.startsWith("new")) }
            ?: edit ?: NetShare(id = "new" + NetFs.newId(), protocol = "smb", name = "", host = "")
        draft = d
        val page = FrameLayout(this)
        val col = vCol()
        col.addView(navBar("folders"))
        val body = vCol().apply { setPadding(dp(sidePad), dp(10), dp(sidePad), dp(48)) }
        body.addView(text(if (edit == null) "添加共享" else "编辑共享", if (isPhone) 22f else 28f, Ui.TEXT, bold = true))
        body.addView(text("NAS（群晖、威联通、极空间…）、Windows / macOS 共享文件夹、Alist 的 WebDAV 都可以。", 14f, Ui.TEXT_DIM).apply {
            setPadding(0, dp(8), 0, dp(18))
        })

        // 协议
        val protoRow = hRow().apply { gravity = Gravity.CENTER_VERTICAL }
        var firstFocus: View? = null
        listOf("smb" to "SMB", "webdav" to "WebDAV", "ftp" to "FTP", "sftp" to "SFTP").forEach { (p, label) ->
            val on = d.protocol == p
            val b = pill((if (on) "● " else "") + label, primary = on, small = true) {
                draft = d.copy(protocol = p, port = 0)
                current?.invoke()
            }
            if (on) firstFocus = b
            protoRow.addView(b)
            protoRow.addView(gap(10))
        }
        body.addView(protoRow)
        body.addView(gap(h = 16))
        if (d.protocol == "smb") {
            body.addView(listRow("🔍  发现局域网里的设备", "自动找群晖、威联通、极空间、Mac 的共享（Windows 电脑请手动填地址）") { discoverHosts() })
        }

        fun field(label: String, value: String, hint: String, password: Boolean = false, set: (String) -> NetShare) {
            val shown = when {
                value.isEmpty() -> hint
                password -> "•".repeat(value.length.coerceAtMost(12))
                else -> value
            }
            body.addView(listRow(label, shown) {
                prompt(label, value, password, hint) { v ->
                    draft = set(v.trim())
                    current?.invoke()
                }
            })
        }
        field("地址", d.host, "比如 192.168.1.10 或 nas.local") { v ->
            // 用户贴了完整地址（smb://192.168.1.10/video）：拆开
            val m = Regex("^(smb|https?|ftps?|sftp)://([^/:]+)(?::(\\d+))?(/.*)?$", RegexOption.IGNORE_CASE).find(v)
            if (m != null) {
                val sch = m.groupValues[1].lowercase()
                val proto = when (sch) { "http", "https" -> "webdav"; "ftps" -> "ftp"; else -> sch }
                draft!!.copy(
                    protocol = proto, host = m.groupValues[2], port = m.groupValues[3].toIntOrNull() ?: 0,
                    share = m.groupValues[4].trim('/').ifEmpty { draft!!.share }, secure = sch == "https" || sch == "ftps",
                )
            } else draft!!.copy(host = v)
        }
        field(
            if (d.protocol == "smb") "共享名" else "起始路径",
            d.share,
            if (d.protocol == "smb") "共享文件夹名，比如 video（可以带子目录：video/电影）" else "可空，比如 /dav 或 /media",
        ) { draft!!.copy(share = it) }
        if (d.protocol == "smb") {
            body.addView(listRow("从服务器列出共享", "先填好地址（和账号），这里列出 NAS 上的共享文件夹，选一个就行") { pickSmbShare() })
        }
        field("用户名", d.user, if (d.protocol == "smb") "留空 = 访客" else if (d.protocol == "ftp") "留空 = 匿名" else "用户名") { draft!!.copy(user = it) }
        field("密码", d.password, "密码", password = true) { draft!!.copy(password = it) }
        field("端口", if (d.port > 0) d.port.toString() else "", "默认 ${d.defaultPort}") { draft!!.copy(port = it.toIntOrNull() ?: 0) }
        if (d.protocol == "webdav" || d.protocol == "ftp") {
            body.addView(listRow(if (d.protocol == "webdav") "使用 HTTPS" else "使用 FTPS（加密）", if (d.secure) "开" else "关") {
                draft = draft!!.copy(secure = !draft!!.secure, port = 0)
                current?.invoke()
            })
        }
        if (d.protocol == "smb") field("域（可选）", d.domain, "一般不用填") { draft!!.copy(domain = it) }
        field("名称", d.name, "显示用，留空用地址") { draft!!.copy(name = it) }

        val status = text("", 14f, Ui.TEXT_DIM).apply { setPadding(0, dp(12), 0, dp(4)) }
        body.addView(status)
        val btns = hRow().apply { setPadding(0, dp(8), 0, 0) }
        btns.addView(pill("测试连接") { testShare(status, browseAfter = false) })
        btns.addView(gap(12))
        btns.addView(pill("保存并浏览", primary = true) { testShare(status, browseAfter = true) })
        body.addView(btns)

        col.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        page.addView(col)
        setScreen("shareform", page)
        firstFocus?.requestFocus()
    }

    /** mDNS 扫 4 秒，列出发现的设备，选一个填进地址 */
    private fun discoverHosts() {
        val found = ArrayList<NetDiscovery.Host>()
        val msg = TextView(this).apply {
            text = "正在找局域网里的设备…"
            setTextColor(Ui.TEXT_DIM)
            textSize = 15f
            setPadding(dp(24), dp(12), dp(24), dp(4))
        }
        val dlg = AlertDialog.Builder(this).setTitle("发现设备").setView(msg).setNegativeButton("取消", null).show()
        NetDiscovery.discover(this, 4000, { h ->
            found += h
            msg.text = "已发现 ${found.size} 台：" + found.joinToString("、") { it.name }
        }) {
            if (!dlg.isShowing) return@discover
            dlg.dismiss()
            if (found.isEmpty()) {
                AlertDialog.Builder(this)
                    .setTitle("没找到设备")
                    .setMessage("NAS 可能没开 Bonjour / mDNS（群晖：控制面板 → 文件服务 → 高级 → 启用 Bonjour），或者是 Windows 电脑。可以直接手动填地址。")
                    .setPositiveButton("好", null)
                    .show()
                return@discover
            }
            AlertDialog.Builder(this)
                .setTitle("选择设备")
                .setItems(found.map { "${it.name}（${it.host}）" }.toTypedArray()) { _, i ->
                    val h = found[i]
                    draft = draft?.copy(host = h.host, name = draft?.name?.ifEmpty { h.name } ?: h.name)
                    current?.invoke()
                }
                .show()
        }
    }

    /** 用填好的地址 / 账号列出 SMB 共享，选一个填进共享名 */
    private fun pickSmbShare() {
        val d = draft ?: return
        if (d.host.isBlank()) {
            toast("先填地址")
            return
        }
        toast("正在列出 ${d.host} 上的共享…")
        cscope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching { NetDiscovery.listShares(d.host, d.port, d.user, d.password, d.domain) }
            }
            val list = r.getOrNull()
            if (list == null) {
                toast("列不出来：" + NetFs.describe(r.exceptionOrNull() ?: Exception()) + "（可以手动填共享名）")
                return@launch
            }
            if (list.isEmpty()) {
                toast("没有可访问的共享（账号可能没有权限）")
                return@launch
            }
            AlertDialog.Builder(this@LibraryActivity)
                .setTitle("${d.host} 上的共享")
                .setItems(list.toTypedArray()) { _, i ->
                    draft = draft?.copy(share = list[i])
                    current?.invoke()
                }
                .show()
        }
    }

    private fun testShare(status: TextView, browseAfter: Boolean) {
        val d0 = draft ?: return
        if (d0.host.isBlank()) {
            status.text = "请先填地址"
            status.setTextColor(Ui.DANGER)
            return
        }
        if (d0.protocol == "smb" && d0.share.isBlank()) {
            status.text = "SMB 需要填共享名（比如 video）"
            status.setTextColor(Ui.DANGER)
            return
        }
        val d = d0.copy(name = d0.name.ifBlank { d0.host + (if (d0.share.isNotBlank()) "/" + d0.share.trim('/') else "") })
        status.text = "正在连接 ${d.display} …"
        status.setTextColor(Ui.TEXT_DIM)
        cscope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { NetFs.test(d) } }
            val list = r.getOrNull()
            if (list == null) {
                status.text = "连接失败：" + NetFs.describe(r.exceptionOrNull() ?: Exception())
                status.setTextColor(Ui.DANGER)
                return@launch
            }
            status.text = "连接成功，根目录有 ${list.size} 项"
            status.setTextColor(Ui.OK)
            if (browseAfter) {
                val saved = if (d.id.startsWith("new")) d.copy(id = NetFs.newId()) else d
                NetFs.saveShare(saved)
                draft = null
                // 表单页不留在返回栈里
                current = stack.removeLastOrNull() ?: { showFolders() }
                navigate { showBrowse(saved.id, "") }
            }
        }
    }

    /* ================================================================ 浏览共享 */

    private fun showBrowse(shareId: String, path: String) {
        val share = NetFs.share(shareId) ?: run {
            toast("共享不存在")
            onBackPressed()
            return
        }
        val page = FrameLayout(this)
        val col = vCol()
        col.addView(navBar("folders"))
        val head = vCol().apply { setPadding(dp(sidePad), dp(8), dp(sidePad), dp(10)) }
        head.addView(text(share.name, if (isPhone) 20f else 26f, Ui.TEXT, bold = true, lines = 1))
        head.addView(text(share.display + "/" + path, 13f, Ui.TEXT_DIM, lines = 1).apply { setPadding(0, dp(4), 0, dp(14)) })
        val actions = hRow()
        val inLib = MediaLibrary.folders.firstOrNull { it.shareId == shareId && it.path == path.trim('/') }
        val addBtn = pill(if (inLib != null) "✓ 已在媒体库（点击重新扫描）" else "＋ 把这个文件夹加入媒体库", primary = true) {
            if (inLib != null) {
                MediaLibrary.scan(listOf(inLib.id), api = api)
                toast("开始扫描")
                return@pill
            }
            chooseKind { kind ->
                val f = MediaLibrary.addFolder(shareId, path, kind)
                MediaLibrary.scan(listOf(f.id), api = api)
                toast("已加入，正在扫描「${f.name}」")
                stack.clear()
                current = { showHome() }
                current?.invoke()
            }
        }
        actions.addView(addBtn)
        if (path.isNotEmpty()) {
            actions.addView(gap(12))
            actions.addView(pill("上一级") {
                current = { showBrowse(shareId, NetFs.parentOf(path)) }
                current?.invoke()
            })
        }
        head.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(actions) })
        col.addView(head)
        val list = vCol().apply { setPadding(dp(sidePad), dp(8), dp(sidePad), dp(48)) }
        val loading = text("正在读取…", 15f, Ui.TEXT_DIM)
        list.addView(loading)
        col.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        page.addView(col)
        setScreen("browse", page)
        addBtn.requestFocus()

        cscope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { NetFs.withFs(shareId) { it.list(path) } } }
            if (screen != "browse") return@launch
            list.removeAllViews()
            val entries = r.getOrNull()
            if (entries == null) {
                list.addView(text("读取失败：" + NetFs.describe(r.exceptionOrNull() ?: Exception()), 15f, Ui.DANGER))
                return@launch
            }
            val dirs = entries.filter { it.isDir }.sortedBy { it.name.lowercase() }
            val videos = entries.filter { !it.isDir && it.name.substringAfterLast('.', "").lowercase() in MediaLibrary.VIDEO_EXT }
                .sortedBy { it.name.lowercase() }
            if (dirs.isEmpty() && videos.isEmpty()) list.addView(text("这个文件夹里没有子文件夹和视频", 15f, Ui.TEXT_DIM))
            dirs.forEach { e ->
                list.addView(listRow(e.name, "", icon = "📁") {
                    // 进子目录：同一层级替换，返回键一次回到上一页面
                    navigate { showBrowse(shareId, e.path) }
                })
            }
            videos.forEach { e ->
                list.addView(listRow(e.name, fmtSize(e.size), icon = "▶") { playLoose(shareId, e, videos) })
            }
        }
    }

    /** 浏览时直接播放一个文件（不进媒体库） */
    private fun playLoose(shareId: String, e: NetEntry, siblings: List<NetEntry>) {
        val urls = siblings.map { NetFs.uri(shareId, it.path) }
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            putStringArrayListExtra(PlayerActivity.EXTRA_URLS, ArrayList(urls))
            putStringArrayListExtra(PlayerActivity.EXTRA_ITEM_TITLES, ArrayList(siblings.map { it.name.substringBeforeLast('.') }))
            putExtra(PlayerActivity.EXTRA_INDEX, siblings.indexOf(e).coerceAtLeast(0))
            putExtra(PlayerActivity.EXTRA_TITLE, e.name.substringBeforeLast('.'))
        })
    }

    /* ================================================================ 夸克：分享链接 */

    private var quarkBusy = false

    /** 跑一个夸克后台操作（转存、检查更新）：进度写在页面状态行 */
    private fun quarkTask(status: TextView?, block: ((String) -> Unit) -> String) {
        if (quarkBusy) {
            toast("还有夸克操作在进行，请稍等")
            return
        }
        quarkBusy = true
        cscope.launch {
            val msg = withContext(Dispatchers.IO) {
                try {
                    block { p -> runOnUiThread { status?.text = p } }
                } catch (e: Exception) {
                    Quark.readableFailure(e, "操作")
                }
            }
            quarkBusy = false
            toast(msg)
            if (screen == "qshare" || screen == "qaccount") current?.invoke()
        }
    }

    /** 待转存的分享链接（扫码进来时带的）；没登录的话登录完回到分享页再处理 */
    private var pendingShare: String? = null

    private fun showQuarkShares() {
        if (!Quark.loggedIn) {
            showQuarkAccount()
            return
        }
        val page = FrameLayout(this)
        val col = vCol()
        col.addView(navBar("share"))
        val body = vCol().apply { setPadding(dp(sidePad), dp(10), dp(sidePad), dp(48)) }
        body.addView(text("分享链接", if (isPhone) 22f else 28f, Ui.TEXT, bold = true))
        body.addView(text("贴一个夸克分享链接：转存到你网盘的 /ZYTV 目录并整理进这里；之后分享里有新集会自动跟进。", 14f, Ui.TEXT_DIM).apply {
            setPadding(0, dp(8), 0, dp(18))
            setLineSpacing(0f, 1.3f)
        })
        val status = text(if (quarkBusy) "正在处理…" else "", 14f, Ui.TEXT_DIM).apply { setPadding(0, 0, 0, dp(10)) }
        val actions = hRow()
        fun addShare(url: String) {
            quarkTask(status) { progress ->
                val sub = QuarkShares.add(this, prefs, Quark.api, url.trim(), progress)
                progress("正在整理到夸克页…")
                runOnUiThread { MediaLibrary.scan(listOf(MediaLibrary.ensureQuarkFolder().id), api = api) }
                "已转存到 ${sub.dirPath}，正在整理（右上角看进度）"
            }
        }
        val add = pill("＋ 贴分享链接", primary = true) {
            prompt("夸克分享链接", "", hint = "https://pan.quark.cn/s/xxxx（带提取码的话一起贴上）") { url ->
                if (url.isBlank()) return@prompt
                addShare(url)
            }
        }
        // 从扫码进来的：页面画好后直接开始转存（只处理一次）
        pendingShare?.let { url ->
            pendingShare = null
            if (!quarkBusy) body.post { addShare(url) }
        }
        actions.addView(add)
        val subs = QuarkShares.list(prefs).sortedByDescending { it.addedAt }
        if (subs.isNotEmpty()) {
            actions.addView(gap(12))
            actions.addView(pill("全部检查更新") {
                quarkTask(status) { progress ->
                    progress("正在检查分享更新…")
                    val n = QuarkShares.checkDue(this, prefs, Quark.api, force = true)
                    if (n > 0) runOnUiThread { MediaLibrary.scan(listOf(MediaLibrary.ensureQuarkFolder().id), api = api) }
                    if (n > 0) "转存了 $n 个新文件，正在整理" else "都是最新的"
                }
            })
        }
        body.addView(actions)
        body.addView(status)
        body.addView(sectionTitle("已订阅的分享（${subs.size}）"))
        if (subs.isEmpty()) body.addView(text("还没有。", 15f, Ui.TEXT_DIM))
        subs.forEach { sub ->
            val state = when {
                sub.error.isNotEmpty() -> "⚠ " + sub.error
                sub.lastCheck > 0 -> "上次检查 " + java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA).format(java.util.Date(sub.lastCheck)) +
                    if (sub.lastNew > 0) " · 新增 ${sub.lastNew}" else ""
                else -> ""
            }
            body.addView(listRow(sub.title, listOf(sub.dirPath, state).filter { it.isNotEmpty() }.joinToString(" · "), icon = "⇩") {
                val opened = lib().firstOrNull { t -> (NetFs.parse(t.dirUri)?.second ?: "").let { "/$it".startsWith(sub.dirPath) } }
                val items = ArrayList<Pair<String, () -> Unit>>()
                if (opened != null) items += "打开" to { navigate { showDetail(opened) } }
                items += "检查更新" to {
                    quarkTask(status) { progress ->
                        progress("正在检查「${sub.title}」…")
                        val n = QuarkShares.check(this, prefs, Quark.api, sub)
                        if (n > 0) runOnUiThread { MediaLibrary.scan(listOf(MediaLibrary.ensureQuarkFolder().id), api = api) }
                        if (n > 0) "转存了 $n 个新文件" else "没有更新"
                    }
                }
                items += "取消订阅（网盘里已转存的不删）" to {
                    QuarkShares.remove(prefs, sub.id)
                    current?.invoke()
                }
                AlertDialog.Builder(this)
                    .setTitle(sub.title)
                    .setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }
                    .show()
            })
        }
        col.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        page.addView(col)
        setScreen("qshare", page)
        add.requestFocus()
    }

    /* ================================================================ 夸克：账号 */

    private fun showQuarkAccount() {
        val page = FrameLayout(this)
        val col = vCol()
        col.addView(navBar("account"))
        val body = vCol().apply { setPadding(dp(sidePad), dp(10), dp(sidePad), dp(48)) }
        val first: View
        if (!Quark.loggedIn) {
            body.addView(text("登录夸克网盘", if (isPhone) 22f else 28f, Ui.TEXT, bold = true))
            body.addView(text(
                if (isPhone) "点下面的按钮，在夸克 App 里确认登录后回到 ZYTV。没装夸克 App 也可以用网页登录。"
                else "会显示夸克官方的登录二维码，用手机夸克 App 扫码并确认即可。\n登录后自动扫描网盘，整理成电影和剧集。",
                15f, Ui.TEXT_DIM,
            ).apply { setPadding(0, dp(10), 0, dp(24)); setLineSpacing(0f, 1.35f) })
            first = pill(if (isPhone) "用夸克 App 登录" else "扫码登录", primary = true) { openQuarkLogin() }
            body.addView(first)
        } else {
            body.addView(text(prefs.quarkName.ifEmpty { "夸克用户" }, if (isPhone) 22f else 28f, Ui.TEXT, bold = true))
            val all = lib()
            val last = MediaLibrary.lastScanAt
            body.addView(text(
                "电影 ${all.count { !it.isTv }} 部 · 剧集 ${all.count { it.isTv }} 部" +
                    if (last > 0) " · 上次扫描 " + java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA).format(java.util.Date(last)) else "",
                15f, Ui.TEXT_DIM,
            ).apply { setPadding(0, dp(10), 0, dp(20)) })
            first = listRowView("重新扫描网盘", if (MediaLibrary.scanning) MediaLibrary.scanStatus.ifEmpty { "扫描中…" } else "跟进分享订阅的新集，再整理一遍网盘") {
                if (MediaLibrary.scanning) {
                    toast("正在扫描")
                } else {
                    quarkAutoScan(force = true)
                    toast("开始扫描，进度在右上角")
                }
            }
            body.addView(first)
            body.addView(listRow("重新获取全部资料", "海报、简介、演员重新刮削（手动匹配过的不动）") {
                if (MediaLibrary.scanning) return@listRow
                MediaLibrary.scan(listOf(MediaLibrary.ensureQuarkFolder().id), rescrape = true, api = api)
                toast("开始，进度在右上角")
            })
            body.addView(listRow("重新登录 / 换账号", "") { openQuarkLogin() })
            body.addView(listRow("退出登录", "清掉本机的登录态和这里的片单（网盘里的文件不受影响）") {
                AlertDialog.Builder(this)
                    .setTitle("退出夸克网盘？")
                    .setMessage("配对的手机 / 电视同步后也会退出。")
                    .setPositiveButton("退出") { _, _ ->
                        Quark.logout(this)
                        MediaLibrary.removeShareData(NetFs.QUARK_ID)
                        NetFs.drop(NetFs.QUARK_ID)
                        stack.clear()
                        current = { showQuarkAccount() }
                        current?.invoke()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            })
            body.addView(text(
                "整理规则和媒体库一样：「剧名/Season 1/剧名 S01E01.mkv」认作剧集，其余视频各算一部电影；" +
                    "网盘里有 Emby / Jellyfin 的 nfo 和海报就直接用，没有的用 TMDB 刮削（设置 → 媒体库与刮削）、豆瓣兜底。",
                13f, Ui.TEXT_FAINT,
            ).apply { setPadding(0, dp(24), 0, 0); setLineSpacing(0f, 1.4f) })
        }
        col.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        page.addView(col)
        setScreen("qaccount", page)
        first.requestFocus()
    }

    /** listRow 的外层是留间距的 FrameLayout；要拿到能聚焦的那一行用这个 */
    private fun listRowView(title: String, sub: String, onClick: () -> Unit): View = listRow(title, sub, onClick = onClick)

    private fun openQuarkLogin() {
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(this, QuarkLoginActivity::class.java), REQ_QUARK_LOGIN)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_QUARK_LOGIN || resultCode != RESULT_OK) return
        val cookie = data?.getStringExtra(QuarkLoginActivity.EXTRA_COOKIE).orEmpty()
        if (cookie.isEmpty()) return
        val name = data?.getStringExtra(QuarkLoginActivity.EXTRA_NAME).orEmpty()
        val sameAccount = name.isNotEmpty() && name == prefs.quarkName
        if (!sameAccount) {
            // 换了账号：旧账号的片单清掉
            Quark.dropLegacyCache(this)
            MediaLibrary.removeShareData(NetFs.QUARK_ID)
            prefs.quarkScanAt = 0L
        }
        prefs.quarkCookie = cookie
        prefs.quarkName = name
        NetFs.drop(NetFs.QUARK_ID)
        toast("已登录夸克：${name.ifEmpty { "夸克用户" }}")
        returnedFromPlayer = false
        quarkAutoScan(force = !sameAccount)
        stack.clear()
        // 扫分享码进来、先去登录的：登录完回到分享页接着转存
        current = if (pendingShare != null) ({ showQuarkShares() }) else ({ showHome() })
        current?.invoke()
    }

}

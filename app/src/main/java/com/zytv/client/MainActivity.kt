package com.zytv.client

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 原生客户端主界面。刻意不用 XML 布局、不引 AppCompat/Leanback：
 * 只用框架控件，D-pad 焦点是系统原生支持的，老设备上行为最可预测。
 *
 * 屏幕：设置 → 片源 → 首页（搜索 + 结果）→ 详情（选集）→ 播放器（独立 Activity）
 */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var api: Api
    private lateinit var imageLoader: ImageLoader
    private lateinit var root: FrameLayout
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null

    private var lastResults: List<SearchItem> = emptyList()
    private var liveChannels: List<Channel> = emptyList()
    private var liveChannelSource: String = ""

    /** 频道测活结果：url -> 能不能连上。换源时清空 */
    private val liveProbeResult = mutableMapOf<String, Boolean>()

    /** 只看测活通过的频道 */
    private var liveOnlyAlive = false

    /** 收藏夹视图：不区分直播源，列出全部收藏 */
    private var liveShowFavorites = false

    /** 当前列表里显示的频道 */
    private var liveShown: List<Channel> = emptyList()
    /** 排序后实际渲染的行，左右键要靠它把「当前行」翻回频道 */
    private var liveSorted: List<Channel> = emptyList()
    private var liveListView: ListView? = null
    /** 列表当前焦点所在的行号（selectedItemPosition 会因数据刷新失效，自己记一份） */
    private var livePos = 0
    private var mediaType = "movie"
    private var liveGroupFilter = ""
    private var sourceFilter = ""
    /** 搜索框里还没提交的文字，用于页面重建时恢复 */
    private var searchDraft = ""
    private var busyDialog: AlertDialog? = null
    /** 首页右上角更新胶囊的容器：检测是异步的，结果回来时要能就地把胶囊插进去 */
    private var capsuleHost: LinearLayout? = null
    /** 设置页页脚（版本号 + 有没有新版本），检测结果回来时同样要就地刷新 */
    private var footerView: TextView? = null

    /** 当前界面名，用于实现遥控器 BACK 的层级回退（否则任何界面按返回都会直接退出应用）。 */
    private var currentScreen = "setup"
    /** 设置页是否展开「服务器连接」区块。已连接时默认收起（低频操作不占首屏） */
    private var setupShowFields = false
    private val REQ_PICK_JSON = 1001
    private val REQ_STORAGE = 1002

    /* ---------------------------------------------------------- 焦点视觉 */

    // 电视上最致命的问题就是「看不出焦点在哪」。统一用高对比度方案：
    // 聚焦 = 2dp 亮蓝描边 + 轻微放大。颜色全部取自 Ui，避免各处手写近似色。
    private val ACCENT = Ui.ACCENT
    private val BRIGHT = Ui.BRIGHT
    private val INK = Ui.ON_ACCENT
    private val TEXT_COLOR = Ui.TEXT
    private val PANEL = Ui.SURFACE_HI
    private val BRIGHTER_TEXT = 0xFFCBD5E1.toInt()

    /**
     * 给任意可聚焦控件装上焦点视觉。
     *
     * 关键点（踩过坑）：海报格子整块被 ImageView 占满，如果只改 background，
     * 焦点色会被图片盖住 —— 真机上看起来就是「焦点还是黑的」。
     * 所以额外用 **foreground** 画一圈亮色描边，它画在内容之上，
     * 图片加载成功、失败、纯色占位都能看见焦点。
     *
     * 另外用 InsetDrawable 内缩 3dp，让相邻按钮/行之间天然有缝，
     * 不会因为 LinearLayout 没设 margin 而连成一片。
     *
     * @param textView 需要跟着变色的文字（控件本身就是文字时传它自己）
     * @param focusedBg 聚焦时的填充色（主按钮本身就是蓝色，需要更亮一档才看得出变化）
     */
    private fun applyFocusStyle(
        view: View,
        normalBg: Int,
        textView: TextView? = null,
        normalText: Int = TEXT_COLOR,
        focusedBg: Int = ACCENT,
        onFocusChanged: ((Boolean) -> Unit)? = null,
        focusScale: Float = 1.03f,
        inset: Int = 3,
        focusedOutline: Int = Ui.FOCUS,
        radiusDp: Int = Ui.R_BTN,
        /** 传了就用 Infuse 式「反白」焦点：聚焦时填充 focusedBg、文字变 focusedText */
        focusedText: Int? = null,
    ) {
        val radius = radiusDp
        val normal = InsetDrawable(
            GradientDrawable().apply {
                setColor(normalBg)
                cornerRadius = dp(radius).toFloat()
            },
            dp(inset),
        )
        // 焦点态 = 原填充 + 2dp 亮色描边。描边放在背景里而不是 foreground：
        // 实测 Button 上 foreground 不渲染（放大截图里 5 个按钮完全一样），
        // 画进背景则一定能画出来，卡片和按钮也就能共用同一套样式。
        //
        // 描边从早期的 5dp 收到 2dp：5dp 在 1080p 电视上像一圈「相框」，
        // 反而盖住了控件本身的边界；2dp 足够在 3 米外看清，也更接近成品应用的手感。
        val focused = InsetDrawable(
            GradientDrawable().apply {
                if (focusedText != null) {
                    setColor(focusedBg)
                } else {
                    setColor(normalBg)
                    setStroke(dp(2), focusedOutline)
                }
                // 有描边时半径扣掉半个线宽：聚焦前后外轮廓的圆角一致，不会一聚焦圆角就变「胖」
                cornerRadius = (dp(radius) - if (focusedText == null) dp(2) / 2f else 0f).coerceAtLeast(0f)
            },
            dp(inset),
        )

        // View.setBackground() 会用背景 drawable 的 padding 覆盖控件自身的 padding！
        // InsetDrawable 会报告 inset 的 padding，于是我们设的 16dp 内边距被无声吃掉，
        // 文字直接顶到边框（真机上表现为「左边距没了、开头几个字符被裁」）。
        // 所以先把原始 padding 存下来，每次换背景后立刻还回去。
        val padLeft = view.paddingLeft
        val padTop = view.paddingTop
        val padRight = view.paddingRight
        val padBottom = view.paddingBottom

        fun render(focusedNow: Boolean) {
            // 焦点只用亮色外框表示：不改填充、不反转文字颜色。
            // （早期用蓝底+深色字，深色主题下反而显得脏；白框在深色背景上已经足够醒目）
            view.background = if (focusedNow) focused else normal
            view.setPadding(padLeft, padTop, padRight, padBottom)
            if (textView != null && focusedText != null) {
                textView.setTextColor(if (focusedNow) focusedText else normalText)
            }
            val s = if (focusedNow) focusScale else 1f
            // 聚焦的控件放大后会盖住 / 被盖住相邻的控件：LinearLayout 按子 View 顺序画，后面那个会压在
            // 放大的焦点上面，焦点的圆角被切掉一截（B 站导航条的橙色胶囊就是这样）。
            // 给焦点一点点 Z 值：父布局按 Z 排序绘制，焦点永远画在最上面；1px 小到不会出阴影
            view.translationZ = if (focusedNow) 1f else 0f
            // 缩放带一点动画：Infuse 的焦点是「浮起来」的，不是瞬间跳变
            if (view.isAttachedToWindow) {
                view.animate().scaleX(s).scaleY(s).setDuration(130).start()
            } else {
                view.scaleX = s
                view.scaleY = s
            }
        }

        // 立刻按当前状态渲染一次：Adapter 复用时控件可能本来就是聚焦的，
        // 只挂监听不会触发，焦点框就会丢
        render(view.isFocused)
        view.onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus ->
            render(hasFocus)
            // 额外回调（例如输入框聚焦时弹软键盘）必须走这里，
            // 否则会被这里 setOnFocusChangeListener 覆盖掉
            onFocusChanged?.invoke(hasFocus)
        }
    }

    /** 横向工具栏放进可滚动容器：按钮再多也不会被挤出屏幕 */
    private fun hScroll(row: View): HorizontalScrollView =
        HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            // 关键：容器自己不能抢焦点，否则焦点会停在滚动容器上，
            // 里面一排按钮一个都不高亮（真机表现为「焦点是灰的、看不出选中哪个」）
            isFocusable = false
            isFocusableInTouchMode = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            addView(row)
        }

    /** 进界面时若没有任何元素获得焦点，主动聚焦第一个可聚焦控件。 */
    private fun focusFirstAvailable(container: View) {
        container.post {
            if (root.findFocus() != null) return@post
            firstFocusable(container)?.requestFocus()
        }
    }

    private fun firstFocusable(v: View): View? {
        if (v.visibility != View.VISIBLE) return null
        if (v.isFocusable && v !is ViewGroup) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                firstFocusable(v.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        api = Api(prefs.serverUrl.ifEmpty { BuildConfig.DEFAULT_URL })
        api.restoreCookie(prefs.cookie)
        imageLoader = ImageLoader(api)
        // 红果短剧的上游核心：只做本地初始化（读配置、生成本机设备号），不发网络请求
        hongguoReady = runCatching { Hongguo.init(this) }.isSuccess
        Quark.init(this)
        Bili.init(this)
        // 媒体库：只读共享配置、准备图片缓存目录（片库本身在进媒体库时才加载）
        NetFs.init(this)
        LibImages.init(this)
        // 闪退记录：装上未捕获异常处理；后台看看上次是不是闪退了（有就弹提示）
        CrashLog.install(this)
        CrashLog.setContext("页面", "主界面")
        checkLastCrash()
        Updater.cleanup(this)
        maybeCheckUpdate()

        // 电视横屏不变；手机竖屏用（清单里不再写死横屏）
        requestedOrientation = if (isPhone) {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        } else {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
        root = FrameLayout(this)
        root.setBackgroundColor(Ui.BG)
        setContentView(root)
        hideSystemUi()
        if (isPhone) {
            // 手机：点一下就生效；刘海 / 挖孔屏顶部让出安全区，顶栏不被摄像头挡住
            Ui.clickOnFirstTap(root)
            root.setOnApplyWindowInsetsListener { v, insets ->
                val cut = if (android.os.Build.VERSION.SDK_INT >= 28) insets.displayCutout else null
                v.setPadding(cut?.safeInsetLeft ?: 0, cut?.safeInsetTop ?: 0, cut?.safeInsetRight ?: 0, 0)
                insets
            }
        }

        // 有服务器就直接进首页，后台连接；连不上也不挡着（设置页可以重连）
        if (prefs.serverUrl.isEmpty()) {
            showSetup()
        } else {
            showRecommend()
            connectServer()
        }
        // 手机遥控服务常驻（不只在搜索页）：手机页开着时，在哪个界面都能遥控
        ensureRemoteServer()
    }

    override fun onDestroy() {
        qrServer?.stop()
        remoteServer?.stop()
        scope.cancel()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        hideSystemUi()
        // 刚去系统设置里允许了「安装未知应用」：接着下载安装
        if (updateAfterPermission && ::prefs.isInitialized) {
            updateAfterPermission = false
            if (Updater.canInstall(this)) root.post { startUpdate() } else toast("还没允许安装未知应用，更新已取消")
        }
        // 手机：回到前台就和电视同步一次（看完一集回来，进度马上到电视上）
        if (::prefs.isInitialized) autoSync()
        // 从播放器回来：把「看到哪了」刷新到当前界面上
        if (::prefs.isInitialized) {
            when (currentScreen) {
                "recommend" -> {
                    fillContinueRow()
                    // 电视常常一直停在首页：回到前台时也查一下追剧（15 分钟节流）
                    refreshFollows()
                }
                "history" -> showHistoryCards()
                "detail" -> {
                    val item = openItem
                    val d = lastDetail
                    if (item != null && d != null) showDetail(item, d)
                }
            }
        }
    }

    override fun onPause() {
        foreground = false
        super.onPause()
    }

    /**
     * 窗口尺寸变了（平板 / 电脑上拖窗口、手机转屏）：清单里接管了配置变化、Activity 不重建，
     * 每行几张海报 / 几集是建页面时按宽度算的，所以把当前页面按新尺寸重建一遍。
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::prefs.isInitialized) return
        when (currentScreen) {
            "recommend" -> showRecommend(autoFocus = false)
            "hongguo" -> showHongguo()
            "quark" -> showQuark()
            "bili" -> showBili()
            "browse" -> showBrowse()
            "history" -> showHistoryCards()
            "detail" -> {
                val item = openItem
                if (item != null) showDetail(item, lastDetail)
            }
        }
    }

    private fun hideSystemUi() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            showSetup()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    /**
     * BACK 的层级回退：详情/片源/设置/直播 都退回上一层，
     * 只有最外层（推荐首页）才真的退出。以前任何界面按返回都直接杀掉应用。
     */
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        when (currentScreen) {
            "files" -> showSources()
            "qradd" -> { qrServer?.stop(); qrServer = null; showSources() }
            // 结果页回到发起搜索的那一页，而不是无条件回首页
            "results" -> backFromResults()
            "serversettings" -> if (prefs.serverUrl.isEmpty()) super.onBackPressed() else showSetup()
            "detail" -> backFromDetail()
            "browse" -> showRecommend()
            "hongguo" -> showRecommend()
            "quark" -> if (qkFromSetup) { qkFromSetup = false; showSetup() } else showRecommend()
            "bili" -> if (blFromSetup) { blFromSetup = false; showSetup() } else showRecommend()
            "bilivideo" -> backFromBiliVideo()
            "biliseason" -> backFromBiliSeason()
            "biliaccounts" -> showBili()
            "remote" -> showRecommend()
            "live", "setup", "history" -> showRecommend()
            "sources" -> if (sourcesOrigin == "setup") showSetup() else showRecommend()
            "home" -> showRecommend()
            // 首页不再直接退出：卡片 → 顶部按钮 → 退出确认，逐级退
            "recommend" -> backFromRecommend()
            // 导入流程内的页面：逐级退回上一级，而不是退出 App
            "input" -> showAddSource()
            "manualadd" -> showAddSource()
            "addsource" -> showSources()
            "import" -> showSources()
            "homebar", "playsettings" -> showSetup()
            else -> showRecommend()
        }
    }

    /**
     * 首页顶部按钮栏的左右键拦截。
     * 系统在 View 层就完成了焦点搜索，等到 onKeyDown 已经太晚，
     * 所以在派发之前判断：邻居不在同一个栏里，就直接吞掉按键。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 自带键盘开着：返回键收键盘，遥控器数字键 / 删除键直接输入
        if (tvKeyboard?.handleKey(event) == true) return true
        if (event.action == KeyEvent.ACTION_DOWN &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)
        ) {
            val bar = homeBar
            val focused = currentFocus
            val dir = if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) View.FOCUS_RIGHT else View.FOCUS_LEFT
            val next = focused?.focusSearch(dir)
            if (bar != null && focused != null && focused.parent === bar) {
                if (next == null || next.parent !== bar) return true
            }
        }
        return super.dispatchKeyEvent(event)
    }
    /* ------------------------------------------------------------ 通用小工具 */

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun setScreen(view: View, focusFirst: Boolean = true) {
        tvKeyboard?.dismissSilently()
        root.removeAllViews()
        // 手机：一级页面（首页 / 红果 / 夸克 / 搜索 / 设置）底部挂 Tab 栏
        val content = if (isPhone && currentScreen in PHONE_TAB_SCREENS) {
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
                addView(phoneTabBar(), LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        } else {
            view
        }
        root.addView(content, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        if (focusFirst) focusFirstAvailable(view)
    }

    private val PHONE_TAB_SCREENS = setOf("recommend", "hongguo", "quark", "bili", "home", "results", "setup")

    /** 手机底部 Tab：首页 · 红果 · 夸克 · 搜索 · 设置（红果 / 夸克在「首页顶栏」里隐藏了的话这里也不显示） */
    private fun phoneTabBar(): View {
        val hidden = prefs.homeBarHidden()
        val tabs = listOf(
            Triple("recommend", "首页", "⌂"),
            Triple("hongguo", "红果", "▶"),
            Triple("quark", "夸克", "☁"),
            Triple("home", "搜索", "⌕"),
            Triple("setup", "设置", "⚙"),
        ).filter { (id, _, _) -> !((id == "hongguo" || id == "quark") && hidden.contains(id)) }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.SURFACE)
            elevation = dp(8).toFloat()
        }
        wrap.addView(View(this).apply { setBackgroundColor(Ui.STROKE) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(6))
        }
        tabs.forEach { (id, label, glyph) ->
            val active = currentScreen == id || (id == "home" && currentScreen == "results")
            val color = if (active) Ui.ACCENT else Ui.TEXT_DIM
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                setOnClickListener { if (!active || id == "home") openPhoneTab(id) }
            }
            cell.addView(TextView(this).apply {
                text = glyph
                setTextSize(20f)
                setTextColor(color)
                gravity = Gravity.CENTER
                includeFontPadding = false
            })
            cell.addView(TextView(this).apply {
                text = label
                setTextSize(11f)
                setTextColor(color)
                gravity = Gravity.CENTER
                if (active) setTypeface(typeface, Typeface.BOLD)
                setPadding(0, dp(2), 0, 0)
            })
            bar.addView(cell, LinearLayout.LayoutParams(0, dp(50), 1f))
        }
        wrap.addView(bar)
        return wrap
    }

    private fun openPhoneTab(id: String) {
        when (id) {
            "recommend" -> showRecommend()
            "hongguo" -> showHongguo()
            "quark" -> openQuarkHome()
            "home" -> showHome()
            "setup" -> showSetup()
        }
    }

    /* ------------------------------------------------------------ 品牌标识 */

    /**
     * ZYTV 字标：渐变圆角方块 + 图标同款的拟真小电视+ 「ZY」白字「TV」品牌渐变。
     * 用矢量和文字拼，不引位图：任意分辨率都清晰。
     */
    private fun brandRow(showTagline: Boolean = true): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        row.addView(
            ImageView(this).apply {
                setImageResource(R.mipmap.ic_launcher_foreground)
                scaleType = ImageView.ScaleType.FIT_CENTER
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(0xFFFFB54D.toInt(), 0xFFFF733D.toInt(), 0xFFED336E.toInt()),
                ).apply { cornerRadius = dp(9).toFloat() }
            },
            LinearLayout.LayoutParams(dp(34), dp(34)),
        )
        row.addView(
            TextView(this).apply {
                val text = SpannableString("ZYTV")
                text.setSpan(ForegroundColorSpan(TEXT_COLOR), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                text.setSpan(ForegroundColorSpan(ACCENT), 2, 4, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                text.setSpan(StyleSpan(Typeface.BOLD), 0, 4, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setText(text)
                setTextSize(23f)
                letterSpacing = 0.04f
                setPadding(dp(10), 0, dp(12), 0)
                gravity = Gravity.CENTER_VERTICAL
            },
        )
        if (showTagline) {
            row.addView(TextView(this).apply {
                text = "LibreTV 客户端"
                setTextSize(13f)
                setTextColor(Ui.TEXT_FAINT)
            })
        }
        return row
    }

    private fun hintText(text: String): TextView =
        TextView(this).apply {
            setText(text)
            setTextSize(15f)
            setTextColor(Ui.TEXT_DIM)
            setPadding(0, dp(6), 0, dp(10))
        }

    /* ------------------------------------------------------------ 电视自带键盘 */

    private var tvKeyboard: TvKeyboard? = null

    private fun openTvKeyboard(t: EditText) {
        val kb = tvKeyboard ?: TvKeyboard(
            act = this,
            host = root,
            qrUrl = { ensureRemoteServer(); remoteUrl() },
            qrBitmap = { text, size -> qrBitmap(text, size) },
            suggest = { q, cb ->
                if (!::api.isInitialized) {
                    cb(emptyList())
                } else {
                    scope.launch {
                        cb(withContext(Dispatchers.IO) { runCatching { api.suggestTitles(q) }.getOrDefault(emptyList()) })
                    }
                }
            },
            onSystemIme = { et ->
                et.showSoftInputOnFocus = true
                et.requestFocus()
                et.postDelayed({
                    (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                        ?.showSoftInput(et, InputMethodManager.SHOW_FORCED)
                }, 120)
            },
        ).also { tvKeyboard = it }
        kb.open(t)
    }

    /** 电视当前「正在输入」的输入框：自带键盘开着就是它的目标；否则焦点在输入框上也算 */
    private fun activeInputField(): EditText? {
        if (!foreground) return null
        tvKeyboard?.let { if (it.isOpen) return it.target }
        return currentFocus as? EditText
    }

    private fun isPasswordField(t: EditText): Boolean {
        val v = t.inputType and InputType.TYPE_MASK_VARIATION
        return v == InputType.TYPE_TEXT_VARIATION_PASSWORD || v == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
    }

    /** 给手机遥控看的输入状态：在输入哪个框、当前内容（密码框不外传内容） */
    private fun inputJson(): org.json.JSONObject {
        val f = activeInputField() ?: return org.json.JSONObject().put("active", false)
        val pwd = isPasswordField(f)
        val label = tvKeyboard?.labelOf(f) ?: f.hint?.toString().orEmpty()
        val hint = f.hint?.toString().orEmpty()
        return org.json.JSONObject()
            .put("active", true)
            .put("label", label)
            .put("text", if (pwd) "" else f.text?.toString().orEmpty())
            .put("password", pwd)
            .put("url", hint.contains("http") || hint.contains("://"))
            .put("screen", currentScreen)
    }

    /** 手机遥控写入电视当前的输入框；done = 在电视上按了「完成 / 搜索」 */
    private fun applyRemoteInput(text: String, done: Boolean): org.json.JSONObject {
        val f = activeInputField() ?: return fail("电视当前不在输入状态")
        if (f.text?.toString() != text) {
            f.setText(text)
            f.setSelection(f.text?.length ?: 0)
        }
        val kb = tvKeyboard
        if (kb != null && kb.isOpen && kb.target === f) {
            kb.refresh()
            if (done) kb.submit()
        } else if (done) {
            val action = f.imeOptions and EditorInfo.IME_MASK_ACTION
            (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(f.windowToken, 0)
            if (action != EditorInfo.IME_ACTION_UNSPECIFIED && action != EditorInfo.IME_ACTION_NONE) {
                f.onEditorAction(action)
            } else {
                f.focusSearch(View.FOCUS_DOWN)?.requestFocus()
            }
        }
        return org.json.JSONObject().put("ok", true).put("message", if (done) "已在电视上确认" else "")
    }

    /**
     * @param autoIme 聚焦就弹输入法。搜索页传 false：电视输入法一弹就是全屏，
     *                会把整页（包括手机扫码的二维码）盖住；改成按 OK 才弹。
     */
    private fun field(hint: String, value: String = "", password: Boolean = false, autoIme: Boolean = true): EditText =
        NoScrollEditText(this).apply {
            // 我们的焦点框会替换掉系统输入框背景，连带丢掉它自带的内边距 ——
            // 不显式给高度和内边距的话，输入框会塌成一条细线（真机已复现）
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52))
            minHeight = dp(52)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            gravity = Gravity.CENTER_VERTICAL
            setHint(hint)
            setTextColor(Ui.TEXT)
            setHintTextColor(Ui.TEXT_FAINT)
            setTextSize(18f)
            setSingleLine(true)
            inputType = if (password)
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            else InputType.TYPE_CLASS_TEXT
            // 时序坑（真机与模拟器都复现过）：首次布局前控件宽度是 0，此时 setText 会让
            // TextView 按「文字比容器宽」算出横向滚动偏移；布局撑开宽度后这个偏移不归零，
            // 表现为开头 1~2 个字符被裁掉。post{} 无效（它在布局之前执行），
            // 所以改成**等第一次布局真正完成后再写入文字**。
            if (value.isNotEmpty()) {
                addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                    override fun onLayoutChange(
                        v: View, left: Int, top: Int, right: Int, bottom: Int,
                        oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int,
                    ) {
                        v.removeOnLayoutChangeListener(this)
                        (v as EditText).setText(value)
                        v.setSelection(value.length)
                        v.scrollTo(0, 0)
                    }
                })
            }
            // 输入框不放大：放大后它会比父容器宽出 46px，实测会导致聚焦状态首字符渲染异常
            applyFocusStyle(
                view = this,
                normalBg = Ui.SURFACE,
                focusedBg = Ui.SURFACE_HI,
                focusedOutline = ACCENT,
                focusScale = 1f,
                radiusDp = Ui.R_CARD,
                onFocusChanged = { hasFocus ->
                    if (isPhone) {
                        if (hasFocus && autoIme) {
                            postDelayed({
                                (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                                    ?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
                            }, 120)
                        }
                    } else if (!hasFocus) {
                        // 临时切过「系统输入法」的话，离开输入框就恢复成「按 OK 弹自带键盘」
                        showSoftInputOnFocus = false
                    }
                },
            )
            if (!isPhone) {
                // 电视：不弹系统输入法（它占半屏、左边是改不了的「历史」面板），
                // 按 OK 打开 ZYTV 自带键盘 —— 左边是手机扫码输入的二维码
                showSoftInputOnFocus = false
                setOnKeyListener { v, code, ev ->
                    val confirm = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER ||
                        code == KeyEvent.KEYCODE_NUMPAD_ENTER
                    if (!confirm || (v as EditText).showSoftInputOnFocus) return@setOnKeyListener false
                    if (ev.action == KeyEvent.ACTION_UP) openTvKeyboard(v)
                    true
                }
            }
        }

    private fun button(label: String, primary: Boolean = false, onClick: () -> Unit): Button =
        Button(this).apply {
            setText(label)
            isAllCaps = false
            setTextSize(15f)
            isSingleLine = true
            setTextColor(if (primary) INK else TEXT_COLOR)
            // 按内容自适应宽度：固定 dp 宽度在低分辨率电视上会被挤出屏幕
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply { rightMargin = dp(8) }
            minWidth = dp(72)
            minimumWidth = dp(72)
            // 替换背景后按钮自带的内边距会丢，显式补上，避免文字贴边
            setPadding(dp(18), dp(8), dp(18), dp(8))
            // 去掉 Material 默认的按下抬升阴影：全站是扁平深色，阴影反而显脏
            stateListAnimator = null
            setOnClickListener { onClick() }
            // Infuse 式按钮：常态是深色（主按钮是品牌橙），聚焦整颗反白、文字变深
            applyFocusStyle(
                this,
                if (primary) ACCENT else PANEL,
                this,
                if (primary) INK else TEXT_COLOR,
                Ui.FOCUS,
                focusScale = 1.06f,
                inset = 3,
                focusedText = Ui.BG,
            )
        }

    /* ------------------------------------------------------------ 视觉组件 */

    /** 页面骨架：统一留白，省得每个页面各写一遍 setPadding */
    private fun screen(padH: Int = Ui.PAD_H, padV: Int = Ui.PAD_V): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val h = sidePad(padH)
            setPadding(dp(h), dp(padV), dp(h), dp(padV))
        }

    /**
     * 二级页顶栏：返回 + 页面名 + 右侧计数。
     * 原先每个页面都在左上角挂一遍 logo —— 对用户没有信息量，还占掉一行高度。
     * 现在只有首页保留 logo，二级页统一成「返回 + 你在哪一页」。
     */
    private fun topBar(title: String, back: (() -> Unit)? = null, tail: String = ""): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        if (back != null) {
            row.addView(button("返回") { back() })
        } else {
            row.addView(brandRow(false))
        }
        row.addView(
            TextView(this).apply {
                text = title
                setTextSize(if (back == null) 16f else 19f)
                setTextColor(TEXT_COLOR)
                setPadding(dp(14), 0, 0, 0)
                isSingleLine = true
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        if (tail.isNotEmpty()) {
            row.addView(TextView(this).apply {
                text = tail
                setTextSize(13f)
                setTextColor(Ui.TEXT_FAINT)
            })
        }
        return row
    }

    /** 分组小标题：字号小、颜色弱，只用来分段，不跟内容抢注意力 */
    private fun sectionLabel(text: String): TextView = TextView(this).apply {
        // 必须写 this.text：参数名 text 会遮蔽 TextView.text，
        // 直接写 text = text 会被解析成「给参数赋值」→ 'val' cannot be reassigned
        this.text = text
        setTextSize(13f)
        setTextColor(Ui.TEXT_FAINT)
        setPadding(0, dp(16), 0, dp(8))
    }

    /** 卡片容器：比页面底色亮一档 + 1dp 描边，把一组设置项包成一个整体 */
    /**
     * 分组卡片：圆角面板 + 1dp 描边，里面放若干 settingRow。
     *
     * 描边画在**前景层**（foreground），不画在背景里：行是铺满的矩形，画在背景上的描边
     * 会被行整段盖住，只从行与行之间的 1dp 缝里露出一个孤立竖点（就是之前那条「短白条」）。
     * 画在前景则永远压在子 View 之上，整圈描边稳定可见。
     *
     * 圆角交给 clipToOutline 裁，行本身用直角（radiusDp = 0）：否则行自己再画一遍圆弧，
     * 会和卡片圆弧错开 1dp，看着就是「转角虚化」。
     */
    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = Ui.bg(this@MainActivity, Ui.SURFACE, Ui.R_CARD)
        clipToOutline = true
        foreground = Ui.bg(this@MainActivity, android.graphics.Color.TRANSPARENT, Ui.R_CARD, 0, 1, Ui.STROKE)
    }

    /**
     * 卡片内的行间分隔线。
     *
     * 不要左右内缩：内缩后线两头会和卡片描边之间空出 20dp，那截被孤立的竖边
     * 在暗底上看着就像「两端各贴了一个短白条」。通到卡片边缘后是一条完整的线，
     * 和卡片边框接成 T 形，视觉上才连续。
     */
    private fun divider(): View = View(this).apply {
        setBackgroundColor(Ui.STROKE)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(1),
        )
    }

    /**
     * 设置行：左标题、右当前值、最右箭头，整行可聚焦。
     * 取代原来「一列宽度参差的按钮」——那些按钮既看不出当前值，也看不出点进去会怎样。
     */
    private fun settingRow(
        title: String,
        value: String = "",
        onClick: () -> Unit,
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(20), 0, dp(20), 0)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(56))
        isFocusable = true
        isFocusableInTouchMode = true
        setOnClickListener { onClick() }
        addView(
            TextView(this@MainActivity).apply {
                text = title
                setTextSize(16f)
                setTextColor(TEXT_COLOR)
                isSingleLine = true
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        if (value.isNotEmpty()) {
            addView(TextView(this@MainActivity).apply {
                text = value
                setTextSize(14f)
                setTextColor(Ui.TEXT_DIM)
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
                maxWidth = dp(380)
                setPadding(dp(12), 0, dp(10), 0)
            })
        }
        addView(TextView(this@MainActivity).apply {
            text = "›"
            setTextSize(20f)
            setTextColor(Ui.TEXT_FAINT)
        })
        // 行的圆角必须和卡片一致（Ui.R_CARD）：不一样的话卡片弧和行弧错开，
        // 聚焦时外面一圈圆角、里面一圈直角，看着就是「焦点态把圆角弄没了」。
        applyFocusStyle(this, Ui.SURFACE, null, focusScale = 1f, inset = 0, radiusDp = Ui.R_CARD)
    }

    /** 分类页签：选中态是实心强调色，一眼能看出「现在看的是哪一类」 */
    private fun navTab(text: String, active: Boolean, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            setTextSize(17f)
            isSingleLine = true
            gravity = Gravity.CENTER
            setPadding(dp(26), 0, dp(26), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply { rightMargin = dp(8) }
            setTextColor(if (active) TEXT_COLOR else Ui.TEXT_DIM)
            if (active) setTypeface(typeface, Typeface.BOLD)
            isFocusable = true
            isFocusableInTouchMode = true
            setOnClickListener { onClick() }
            // 打上标记：首页按返回时要把焦点还给「当前选中的那个分类」，
            // 而不是永远跳回第一个页签（正看剧集却回到电影会很懵）
            if (active) tag = TAG_ACTIVE_TAB
            // 顶部导航：常态只有文字（当前分类加粗变亮），聚焦时变成白色胶囊 —— Infuse / tvOS 的标准样式
            applyFocusStyle(
                this,
                if (active) 0x1FFFFFFF else Color.TRANSPARENT,
                this,
                if (active) TEXT_COLOR else Ui.TEXT_DIM,
                Ui.FOCUS,
                focusScale = 1.06f,
                inset = 2,
                radiusDp = 22,
                focusedText = Ui.BG,
            )
        }

    /** 小胶囊：热门词、来源筛选这类「可选可不选」的次级操作 */
    private fun chip(text: String, active: Boolean = false, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            setTextSize(14f)
            isSingleLine = true
            gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(16), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)).apply { rightMargin = dp(8) }
            setTextColor(if (active) INK else Ui.TEXT_DIM)
            isFocusable = true
            isFocusableInTouchMode = true
            setOnClickListener { onClick() }
            applyFocusStyle(
                this,
                if (active) ACCENT else Ui.SURFACE,
                this,
                if (active) INK else Ui.TEXT_DIM,
                Ui.FOCUS,
                focusScale = 1.06f,
                inset = 2,
                radiusDp = 19,
                focusedText = Ui.BG,
            )
        }

    /** 海报卡的三个可变部分；用 tag 挂在根布局上，比 getChildAt 下标稳 */
    private class PosterHolder(
        val cell: LinearLayout,
        val img: ImageView,
        val badge: TextView,
        val title: TextView,
        val meta: TextView,
    )

    /**
     * 海报卡：圆角封面 + 评分角标 + 两行标题。
     * 首页、搜索结果、继续观看共用同一套，三处的观感才一致。
     * 圆角靠 clipToOutline 裁剪图片本身（给图片设背景圆角是没用的，图会盖住圆角）。
     */
    private fun buildPoster(): PosterHolder {
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        val frame = FrameLayout(this)
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Ui.SURFACE_HI)
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(
                        0, 0, view.width, view.height, dp(Ui.R_CARD).toFloat(),
                    )
                }
            }
        }
        frame.addView(img, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val badge = TextView(this).apply {
            setTextSize(11f)
            setTextColor(Ui.STAR)
            setPadding(dp(7), dp(2), dp(7), dp(3))
            background = Ui.bg(this@MainActivity, 0xB3000000.toInt(), 6)
            visibility = View.GONE
        }
        frame.addView(badge, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END,
        ).apply {
            topMargin = dp(6)
            rightMargin = dp(6)
        })
        cell.addView(frame, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(206)))
        val title = TextView(this).apply {
            setTextSize(13f)
            setTextColor(Ui.TEXT_DIM)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(7), 0, 0)
        }
        cell.addView(title)
        val meta = TextView(this).apply {
            setTextSize(12f)
            setTextColor(Ui.TEXT_FAINT)
            maxLines = 1
            setPadding(0, dp(2), 0, 0)
            visibility = View.GONE
        }
        cell.addView(meta)
        val holder = PosterHolder(cell, img, badge, title, meta)
        cell.tag = holder
        return holder
    }

    private fun bindPoster(
        holder: PosterHolder,
        cover: String,
        title: String,
        meta: String = "",
        rating: String = "",
    ) {
        holder.title.text = title
        holder.meta.text = meta
        holder.meta.visibility = if (meta.isEmpty()) View.GONE else View.VISIBLE
        if (rating.isEmpty()) {
            holder.badge.visibility = View.GONE
        } else {
            holder.badge.text = "★ $rating"
            holder.badge.visibility = View.VISIBLE
        }
        // 复用时要校验 URL，否则快速滚动会把上一张图贴到新卡片上
        holder.img.tag = cover
        holder.img.setImageBitmap(null)
        imageLoader.load(cover, dp(200), dp(300)) { bmp ->
            if (holder.img.tag == cover) holder.img.setImageBitmap(bmp)
        }
    }

    private fun posterGrid(columns: Int): GridView = newGrid().apply {
        numColumns = if (isPhone) minOf(columns, 3) else columns
        horizontalSpacing = dp(12)
        verticalSpacing = dp(6)
        setPadding(0, dp(4), 0, 0)
        // 海报网格的焦点环画在图片「上面」：画在下面会被封面整个盖住，只剩一圈缝
        setDrawSelectorOnTop(true)
        val ring = InsetDrawable(
            GradientDrawable().apply {
                setColor(0x14FFFFFF)
                cornerRadius = dp(Ui.R_CARD + 2) - dp(3) / 2f
                setStroke(dp(3), Ui.FOCUS)
            },
            dp(2),
        )
        val sel = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), ring)
            addState(intArrayOf(), android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        }
        setSelector(sel)
    }

    /** 把任意 View 裁成圆角（图片必须裁 View 本身，只给背景设圆角会被图盖住） */
    private fun roundClip(v: View, radiusDp: Int = Ui.R_CARD) {
        v.clipToOutline = true
        v.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dp(radiusDp).toFloat())
            }
        }
    }

    private fun progress(text: String = "加载中…") {
        dismissProgress()
        busyDialog = AlertDialog.Builder(this)
            .setMessage(text)
            // 网络挂住时不能把用户锁死在弹窗里（公共采集站经常超时）
            .setCancelable(true)
            .setOnCancelListener {
                job?.cancel()
                busyDialog = null
                toast("已取消")
            }
            .show()
    }

    private fun dismissProgress() {
        busyDialog?.dismiss()
        busyDialog = null
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    /**
     * 电视列表/网格的统一工厂。两者策略不同：
     *
     * · 网格（海报）：让**子项**获得焦点（FOCUS_AFTER_DESCENDANTS），
     *   这样每张海报能画出描边 + 标题变色的焦点样式。
     * · 列表（结果/集数/频道）：让**列表本身**持有焦点，用 AdapterView 的 selector
     *   画选中高亮，配合 onItemClickListener 响应 OK 键。
     *   若让子行抢焦点，会出现「焦点停在列表上、看不出选中哪行」或「ENTER 无反应」。
     *
     * 背景都用深蓝填充 + 亮色描边：浅色文字在上面依然清晰，深色填充也不会瞎眼。
     */
    /**
     * 列表选中高亮用 **状态选择器**：只有列表自己处于聚焦状态时才画描边。
     * 之前靠「失焦时把 selector 换成透明」不生效（AdapterView 会继续沿用旧的 drawable），
     * 导致「焦点在按钮上，集数行还亮着」两个框同时出现。
     */
    private fun listSelector(): android.graphics.drawable.Drawable {
        val ring = InsetDrawable(
            GradientDrawable().apply {
                // 极淡的强调色填充 + 2dp 描边：比纯描边更容易看出「整行被选中」
                setColor(Ui.ACCENT_SOFT)
                cornerRadius = dp(Ui.R_CARD) - dp(2) / 2f
                setStroke(dp(2), Ui.FOCUS)
            },
            dp(2),
        )
        val empty = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
        return android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), ring)
            addState(intArrayOf(), empty)
        }
    }

    private fun newList(dividers: Boolean = true): ListView = ListView(this).apply {
        isFocusable = true
        isFocusableInTouchMode = true
        // 行间细分割线：纯文字列表（搜索历史、按钮排序）没有分隔会糊成一片。
        // 卡片式的列表（片源管理、添加片源）每行自带底色和描边，再加线就重复了，传 false。
        if (dividers) {
            divider = android.graphics.drawable.ColorDrawable(Ui.STROKE)
            dividerHeight = dp(1)
        } else {
            divider = null
            dividerHeight = 0
        }
        // 焦点环只靠 ListView 自己的 selector 状态绘制：AbsListView.shouldShowSelector()
        // 本身就要求 hasFocus()，失焦后不会再画，**不需要**在焦点变化时替换 selector。
        // 之前那版在 OnFocusChangeListener 里调 setSelector()，而 AbsListView.setSelector()
        // 会 requestLayout() —— 焦点一进列表就整页重排一次，观感上是列表「抖一下」（实测
        // 列表顶边 284→282→284 闪一帧）。这里保持同一个 selector 实例，只在重绘时切状态。
        val ring = listSelector()
        setSelector(ring)
        setOnFocusChangeListener { v, hasFocus ->
            // 只改 drawable 的 alpha，不触发 requestLayout（setSelector 才会重排）
            ring.alpha = if (hasFocus) 255 else 0
            v.invalidate()
        }
    }

    private fun bindList(listView: ListView, items: List<CharSequence>, onItem: (Int) -> Unit) {
        listView.adapter = simpleAdapter(items, onItem)
        listView.setOnItemClickListener { _, _, position, _ -> onItem(position) }
        // 有些遥控器/模拟器的 OK 键不走 onItemClick，这里显式兜底，保证按下去一定有反应
        listView.setOnKeyListener { v, keyCode, event ->
            val isOk = keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                keyCode == KeyEvent.KEYCODE_ENTER ||
                keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
            if (event.action == KeyEvent.ACTION_DOWN && isOk) {
                val pos = (v as ListView).selectedItemPosition
                if (pos >= 0) {
                    onItem(pos)
                    true
                } else {
                    false
                }
            } else {
                false
            }
        }
    }

    /**
     * 网格自己持有焦点（和 ListView 一致）。
     * 之前让子项获得焦点，结果方向键走的是系统焦点搜索，而屏幕外的行在 GridView 里
     * 根本还没有相应的 View，焦点找不到下一行 —— 表现为「遥控器无法向下滚动」。
     * 交给 GridView 自己处理，它知道总共有多少项，才能正常换行和滚动。
     */
    private fun newGrid(): GridView = GridView(this).apply {
        isFocusable = true
        isFocusableInTouchMode = true
        setSelector(listSelector())
    }

    /** 统一切到后台线程调用 API，异常在 UI 线程上提示。 */
    private fun <T> runApi(loading: String? = "加载中…", block: () -> T, then: (T) -> Unit) {
        job?.cancel()
        if (loading != null) progress(loading)
        job = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { block() }
                dismissProgress()
                then(result)
            } catch (e: Exception) {
                dismissProgress()
                val msg = describe(e)
                // 以前失败只弹一个一秒就消失的 toast，网络抖动时用户会以为「点了没反应」
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("请求失败")
                    .setMessage(msg)
                    .setPositiveButton("重试") { _, _ -> runApi(loading, block, then) }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
    }

    private fun describe(e: Exception): String = when (e) {
        is HttpError -> {
            // 服务端的 error 文案比 "HTTP 403" 有用得多（例如防 SSRF 的说明）
            val serverMsg = try {
                org.json.JSONObject(e.body).optString("error", "")
            } catch (_: Exception) {
                ""
            }
            when {
                serverMsg.isNotEmpty() -> "$serverMsg（HTTP ${e.status}）"
                e.status == 401 -> "密码错误"
                e.status == 429 -> "尝试次数过多，请等 10 分钟"
                else -> "请求失败 HTTP ${e.status}"
            }
        }
        else -> "网络失败：${e.message ?: e.javaClass.simpleName}"
    }

    /* --------------------------------------------------------- 启动与服务器配置 */

    /** 服务器连接状态：null = 正在连接，true = 已连接，false = 连接失败（原因在 serverError） */
    private var serverOnline: Boolean? = null
    private var serverError = ""
    private var connectJob: Job? = null

    /**
     * 后台连服务器（同时拉取服务端下发的片源配置）。不挡界面：启动时直接进首页，
     * 红果、B 站、夸克、本地记录这些不依赖服务器的内容照常能用；连不上就在设置页显示原因，点一下重连。
     * @param manual 设置页里手动点的「重新连接」：有结果时弹提示
     */
    private fun connectServer(manual: Boolean = false) {
        if (prefs.serverUrl.isEmpty()) return
        connectJob?.cancel()
        serverOnline = null
        if (currentScreen == "setup") showSetup()
        val a = api
        connectJob = scope.launch {
            try {
                val (st, subSources) = withContext(Dispatchers.IO) {
                    val first = a.status()
                    val st = if (first.passwordRequired && !first.verified) a.login(prefs.password) else first
                    if (first.passwordRequired && !st.verified) throw IllegalStateException("访问密码不对，去「服务器地址」里改")
                    // 服务端还可能下发 DEFAULT_SUBSCRIPTIONS（订阅链接），需要再解析一次；
                    // 解析失败（例如内网地址被防 SSRF 拦掉）不影响其它通道
                    val subSources = if (prefs.sources().isEmpty() && st.defaultSources.isEmpty()) {
                        st.defaultSubscriptions.flatMap { url ->
                            runCatching { a.importSourceList(url) }.getOrDefault(emptyList())
                        }
                    } else {
                        emptyList()
                    }
                    st to subSources
                }
                if (a !== api) return@launch  // 期间换了服务器，这次结果作废
                serverOnline = true
                serverError = ""
                a.currentCookie()?.let { prefs.cookie = it }
                seedFromServer(st, subSources)
                if (manual) toast("服务器已连接 v${st.version}")
                // 首页先于登录打开、推荐片单全没拉到的话，连上之后补拉一次
                if (currentScreen == "recommend" && shelfStates.isNotEmpty() &&
                    shelfStates.values.all { it.items.isEmpty() && !it.loading }
                ) {
                    shelfStates.clear()
                    showRecommend()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (a !== api) return@launch
                serverOnline = false
                serverError = describe(e)
                if (manual) toast("连接失败：$serverError")
            }
            if (currentScreen == "setup") showSetup()
        }
    }

    private fun serverStatusText(): String = when (serverOnline) {
        null -> "连接中…"
        true -> "已连接"
        false -> "连不上：" + serverError.lineSequence().firstOrNull().orEmpty().take(40)
    }

    /**
     * 用服务端下发的配置填充本地：这就是「NAS 上配好了片源，客户端不用再配」的通道。
     * 只在本地为空时填充，不覆盖用户自己加过的源。
     */
    private fun seedFromServer(st: AppStatus, extraSources: List<SourceConfig> = emptyList()) {
        val serverSources = st.defaultSources + extraSources
        if (prefs.sources().isEmpty() && serverSources.isNotEmpty()) {
            prefs.saveSources(serverSources)
            toast("已从服务器同步 ${serverSources.size} 个片源")
        }
        if (prefs.liveUrls().isEmpty() && st.defaultLiveSources.isNotEmpty()) {
            prefs.saveLiveUrls(st.defaultLiveSources)
            prefs.activeLiveUrl = st.defaultLiveSources.first()
        }
    }

    /* --------------------------------------------------------- 源列表的导入 */

    /**
     * 所有导入入口最终都走这里：一份文本 → 片源（含网页版导出格式）→ 直播源。
     * 导入是「按 URL 去重追加」，重复导入不会产生重复项。
     */
    private fun importText(text: String) {
        val sources = api.parseSourceList(text)
        val lives = api.parseLiveSources(text)
        if (sources.isEmpty() && lives.isEmpty()) {
            toast("没解析出片源。支持：网页版导出的 LibreTV-Settings_*.json、SourceList JSON、TVBOX 配置")
            return
        }
        val added = prefs.addSources(sources)
        var liveAdded = 0
        if (lives.isNotEmpty()) {
            val current = prefs.liveSources()
            for (src in lives) {
                val idx = current.indexOfFirst { it.url == src.url }
                when {
                    idx < 0 -> {
                        current.add(src)
                        liveAdded++
                    }
                    current[idx].name.isEmpty() && src.name.isNotEmpty() -> current[idx] = src
                }
            }
            prefs.saveLiveSources(current)
            if (prefs.activeLiveUrl.isEmpty()) prefs.activeLiveUrl = current.first().url
        }
        val liveNote = if (liveAdded > 0) "，直播源新增 $liveAdded" else ""
        toast("片源 ${sources.size} 个（新增 $added）$liveNote")
        showSources()
    }

    /** 用系统文件选择器（SAF）读 JSON：不需要任何存储权限，U 盘/下载目录都能选。 */
    private fun pickJsonFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            startActivityForResult(intent, REQ_PICK_JSON)
        } catch (e: Exception) {
            // 电视/投影仪常把 DocumentsUI 精简掉 —— 退回内置文件浏览器
            toast("系统没有文件选择器，改用内置浏览器")
            showFileBrowser()
        }
    }

    /* ------------------------------------------------- 内置文件浏览器（无 SAF 时） */

    private var browsePath = "/storage"

    /** 请求读存储权限（API 23+）。已授权则直接返回 true。 */
    private fun ensureReadPermission(): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= 33) return true // 33+ 由 SAF 负责，这里不折腾
        val granted = checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted) {
            requestPermissions(arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE), REQ_STORAGE)
        }
        return granted
    }

    @Deprecated("权限回调仍走 onRequestPermissionsResult")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_STORAGE) {
            if (grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                showFileBrowser()
            } else {
                toast("没有存储权限，读不到 U 盘文件")
            }
        }
    }

    /**
     * 简易文件浏览器：只列目录与 .json，纯 D-pad 操作。
     * 起点 /storage（U 盘一般挂在 /storage/xxxx-xxxx 或 /mnt/media_rw）。
     */
    /** 判断是不是可导入的文本类文件 */
    private fun isImportableFile(name: String): Boolean {
        val n = name.lowercase()
        return n.endsWith(".json") || n.endsWith(".txt") ||
            n.endsWith(".m3u") || n.endsWith(".m3u8")
    }

    /**
     * Android 11+ 的分区存储下，直接 listFiles() 常常返回空。
     * 这里依次试几个常见位置，返回第一个「存在且能列出内容」的目录，
     * 让内置浏览器至少有个能用的起点（U 盘 / 下载目录 / 内置存储根）。
     */
    private fun findReadableStorageRoot(): String? {
        val candidates = mutableListOf(
            "/sdcard/Download",
            "/storage/emulated/0/Download",
            "/sdcard",
            "/storage/emulated/0",
            "/mnt/media_rw",
            "/storage",
        )
        runCatching {
            java.io.File("/storage").listFiles()?.forEach { f ->
                if (f.isDirectory) candidates.add(f.absolutePath)
            }
        }
        for (p in candidates) {
            val dir = java.io.File(p)
            if (dir.isDirectory && dir.listFiles()?.isNotEmpty() == true) return p
        }
        return null
    }
    private fun showFileBrowser(path: String = browsePath) {
        currentScreen = "files"
        if (!ensureReadPermission()) return
        val dir = java.io.File(path)
        browsePath = dir.absolutePath

        val entries = ArrayList<Pair<String, java.io.File>>()
        dir.parentFile?.let { entries.add("⬆  上级目录" to it) }
        val children = dir.listFiles()?.sortedWith(
            compareBy({ !it.isDirectory }, { it.name.lowercase() }),
        ).orEmpty()
        children.forEach { f ->
            val name = if (f.isDirectory) "📁  " + f.name else "📄  " + f.name
            entries.add(name to f)
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(40), dp(20), dp(40), dp(16))
        }
        col.addView(topBar("选择文件", back = { showSources() }))
        col.addView(TextView(this).apply {
            text = browsePath
            setTextSize(13f)
            setTextColor(Ui.TEXT_FAINT)
            setPadding(0, 0, 0, dp(6))
        })

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(button("/sdcard") { showFileBrowser("/sdcard") })
        bar.addView(button("/storage") { showFileBrowser("/storage") })
        bar.addView(button("自动查找") {
            val found = findReadableStorageRoot()
            if (found != null) {
                showFileBrowser(found)
            } else {
                toast("系统限制访问存储，请改用「粘贴文本」或「从网址下载」")
            }
        })
        col.addView(hScroll(bar))
        // 顶部栏是横向滚动容器：左右键若找不到可见邻居，就吞掉按键，避免焦点跑到屏幕外
        for (bi in 0 until bar.childCount) {
            val bv = bar.getChildAt(bi)
            bv.setOnKeyListener { view, code, ev ->
                if (ev.action != android.view.KeyEvent.ACTION_DOWN) {
                    false
                } else if (code == android.view.KeyEvent.KEYCODE_DPAD_LEFT ||
                    code == android.view.KeyEvent.KEYCODE_DPAD_RIGHT
                ) {
                    val dir = if (code == android.view.KeyEvent.KEYCODE_DPAD_LEFT) {
                        View.FOCUS_LEFT
                    } else {
                        View.FOCUS_RIGHT
                    }
                    val next = view.focusSearch(dir)
                    // 没有邻居，或邻居不可见（在滚动区域外）时，消费掉按键
                    // 只允许在按钮栏内部移动：邻居跑到栏外（比如海报格子）就吞掉按键
                    next == null || next.parent !== bar
                } else {
                    false
                }
            }
        }

        if (entries.isEmpty()) {
            col.addView(hintText("这个目录为空或无权访问。试试 /storage 或 /sdcard。"))
        } else {
            val listView = newList()
            bindList(listView, entries.map { it.first }, onItem = { idx ->
                val f = entries[idx].second
                if (f.isDirectory) {
                    showFileBrowser(f.absolutePath)
                } else if (!isImportableFile(f.name)) {
                    toast("只支持 .json / .txt / .m3u 文件")
                } else {
                    runApi("读取文件…", { f.readText() }, { text -> importText(text) })
                }
            })
            col.addView(listView, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setScreen(col)
    }

    @Deprecated("系统文件选择器仍走 startActivityForResult")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_QUARK_LOGIN) {
            if (resultCode == RESULT_OK) onQuarkLogin(data)
            return
        }
        if (requestCode == REQ_SCAN) {
            if (resultCode == RESULT_OK) data?.getStringExtra(ScanActivity.EXTRA_TEXT)?.let { onScanned(it) }
            return
        }
        if (requestCode != REQ_PICK_JSON || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        runApi("读取文件…", {
            contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
        }, { text -> importText(text) })
    }

    /* ------------------------------------------------------------- 设置界面 */

    /* ------------------------------------------------------------- 设置界面 */

    /** 设置页入口：已连接时只保留高频操作，连接设置收进「修改服务器设置」 */
    /**
     * 设置页入口。
     * @param expand 明确要求展开「服务器连接」区块（用户点了「修改服务器设置」）。
     * 其余情况（从菜单、返回键回来）自动收起 —— 之前这个标志一旦置真就永不复位，
     * 导致改过一次服务器之后，再进设置永远是展开态、页脚也被挤掉。
     */
    private fun showSetup() {
        currentScreen = "setup"
        blFromSetup = false
        qkFromSetup = false
        val hasServer = prefs.serverUrl.isNotEmpty()
        if (prefs.serverUrl.isNotEmpty()) showSetupCompact() else showServerSettings()
    }

    /** 设置页底部的项目主页：开源后方便别人找到仓库，不抢眼但有存在感 */
    private fun githubFooter(): TextView = TextView(this).apply {
        val latest = prefs.latestTag
        val hasNew = UpdateChecker.isNewer(latest, BuildConfig.VERSION_NAME)
        val devTag = if (BuildConfig.TEST_BUILD) "（测试版）" else ""
        val head = "ZYTV v" + BuildConfig.VERSION_NAME + devTag + if (hasNew) "  •  有新版本 $latest" else ""
        val tail = "\n基于开源项目 DpadTV（github.com/AresCNZJ/DpadTV）二次开发，非官方版本\n" +
            "免责声明：本应用仅为聚合客户端，不提供、不存储任何音视频内容，所有内容均来自用户自行配置的第三方接口。"
        val span = SpannableString(head + tail)
        if (hasNew) {
            // 版本号后面加红点 + 提示，用警示色强调
            val start = ("ZYTV v" + BuildConfig.VERSION_NAME).length
            span.setSpan(
                ForegroundColorSpan(0xFFEF4444.toInt()),
                start,
                head.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        setText(span)
        setTextColor(Ui.TEXT_FAINT)
        setTextSize(13f)
        setLineSpacing(dp(4).toFloat(), 1f)
        setPadding(0, dp(18), 0, 0)
    }
    /**
     * 更新检测：每次启动最多检查一次。
     * 请求只发一次（8 秒超时），失败也不影响使用；成功的话已知的新版本标记会保留，
     * 不因后面一次断网就把提示抹掉。
     */
    private fun maybeCheckUpdate() {
        // 上次检查已经知道有新版本：这次启动先弹出来（检查本身有节流，不一定会再发请求）
        if (UpdateChecker.isNewer(prefs.latestTag, BuildConfig.VERSION_NAME)) {
            root.post { promptUpdate(prefs.latestTag) }
        }
        val now = System.currentTimeMillis()
        // 拿到结果后 30 分钟内不再请求；请求失败（断网/被墙/限流）只等 10 分钟，
        // 免得一次网络抖动就把更新提示压掉半天。
        val gap = if (prefs.updateCheckFailed) 10 * 60_000L else 30 * 60_000L
        if (now - prefs.lastUpdateCheck < gap) return
        UpdateChecker.check { info ->
            prefs.lastUpdateCheck = now
            prefs.updateCheckFailed = info == null
            if (info == null) return@check
            if (UpdateChecker.isNewer(info.tag, BuildConfig.VERSION_NAME)) {
                val firstSeen = prefs.latestTag != info.tag
                prefs.latestTag = info.tag
                prefs.latestNotes = info.notes
                prefs.latestUrl = info.url
                prefs.latestApkUrl = info.apkUrl
                prefs.latestApkSize = info.apkSize
                if (firstSeen) promptUpdate(info.tag)
            } else {
                prefs.latestTag = ""
                prefs.latestNotes = ""
                prefs.latestUrl = ""
                prefs.latestApkUrl = ""
                prefs.latestApkSize = 0L
            }
            // 检查是异步的：首页早就画好了，光把 latestTag 写进 prefs 不会自己长出胶囊。
            // 以前只有进一次设置再回来（首页被重建）才看得到提示，现在就地补一次。
            refreshUpdateHints()
        }
    }
    /* --------------------------------------------------------- 应用内更新 */

    /** 这次启动已经弹过更新提示（每次启动最多弹一次） */
    private var updatePrompted = false
    /** 去系统设置里允许「安装未知应用」了：回来后接着装 */
    private var updateAfterPermission = false
    @Volatile
    private var updateCancelled = false

    private fun promptUpdate(tag: String) {
        if (updatePrompted || isFinishing) return
        if (!UpdateChecker.isNewer(tag, BuildConfig.VERSION_NAME)) return
        if (prefs.skippedUpdateTag == tag) return
        updatePrompted = true
        val notes = prefs.latestNotes.trim().ifEmpty { "（这个版本没有写更新说明）" }.let { if (it.length > 1200) it.take(1200) + "…" else it }
        val size = prefs.latestApkSize.takeIf { it > 0 }?.let { " · 安装包 %.1f MB".format(it / 1048576.0) }.orEmpty()
        AlertDialog.Builder(this)
            .setTitle("发现新版本 $tag")
            .setMessage("当前 ${BuildConfig.VERSION_NAME}$size\n\n$notes")
            .setPositiveButton("立即更新") { _, _ -> startUpdate() }
            .setNeutralButton("跳过这个版本") { _, _ ->
                prefs.skippedUpdateTag = tag
                toast("不再提醒 $tag（首页右上角仍可更新）")
            }
            .setNegativeButton("稍后", null)
            .show()
    }

    /** 下载最新 APK 并安装；没有 APK 附件时退回扫码下载 */
    private fun startUpdate() {
        val url = prefs.latestApkUrl
        val tag = prefs.latestTag
        if (url.isEmpty() || tag.isEmpty()) {
            showUpdateDetail()
            return
        }
        if (!Updater.canInstall(this)) {
            AlertDialog.Builder(this)
                .setTitle("需要允许安装更新")
                .setMessage("第一次应用内更新，需要在接下来的系统页面里允许 ZYTV「安装未知应用」，然后按返回键回到 ZYTV，会自动继续。")
                .setPositiveButton("去允许") { _, _ ->
                    updateAfterPermission = true
                    Updater.openInstallPermission(this)
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        val bar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            isIndeterminate = true
        }
        val label = TextView(this).apply {
            setTextColor(Ui.TEXT_DIM)
            setTextSize(14f)
            text = "正在连接 GitHub…"
            setPadding(0, dp(10), 0, 0)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), dp(4))
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(16)))
            addView(label)
        }
        updateCancelled = false
        val dlg = AlertDialog.Builder(this)
            .setTitle("下载 ZYTV $tag")
            .setView(box)
            .setCancelable(false)
            .setNegativeButton("取消") { _, _ -> updateCancelled = true }
            .show()
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    Updater.download(this@MainActivity, url, tag, prefs.latestApkSize, { done, total ->
                        runOnUiThread {
                            if (total > 0) {
                                bar.isIndeterminate = false
                                bar.progress = (done * 1000 / total).toInt()
                                label.text = "%.1f / %.1f MB".format(done / 1048576.0, total / 1048576.0)
                            } else {
                                label.text = "%.1f MB".format(done / 1048576.0)
                            }
                        }
                    }, { updateCancelled })
                }
            }
            runCatching { dlg.dismiss() }
            val apk = r.getOrNull()
            if (apk == null) {
                if (!updateCancelled) {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("下载失败")
                        .setMessage((r.exceptionOrNull()?.message ?: "未知错误") + "\n\n可以稍后再试，或用手机扫码下载后用 U 盘安装。")
                        .setPositiveButton("重试") { _, _ -> startUpdate() }
                        .setNeutralButton("扫码下载") { _, _ -> showUpdateDetail() }
                        .setNegativeButton("取消", null)
                        .show()
                }
                return@launch
            }
            try {
                toast("下载完成，正在安装…")
                Updater.install(this@MainActivity, apk)
            } catch (e: Exception) {
                toast("安装失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    /* --------------------------------------------------------- 更新提示 */

    /** 检测结果回来后，就地刷新首页胶囊与设置页页脚（不重建整页，免得焦点和滚动位置被重置） */
    private fun refreshUpdateHints() {
        // 只处理还挂在窗口上的视图：用户可能已经切到别的页面，那些视图已经脱离视图树
        capsuleHost?.takeIf { it.isAttachedToWindow }?.let { host ->
            host.removeAllViews()
            updateCapsule()?.let { host.addView(it) }
        }
        // 设置页页脚是整块文本，直接原位换成一份新的
        footerView?.takeIf { it.isAttachedToWindow }?.let { old ->
            val parent = old.parent as? android.view.ViewGroup ?: return@let
            val index = parent.indexOfChild(old)
            parent.removeView(old)
            val fresh = githubFooter()
            parent.addView(fresh, index)
            footerView = fresh
        }
    }

    /** 首页右上角的更新胶囊：有新版本且开关打开时才出现 */
    private fun updateCapsule(): TextView? {
        if (!prefs.updateBannerEnabled) return null
        val tag = prefs.latestTag
        if (!UpdateChecker.isNewer(tag, BuildConfig.VERSION_NAME)) return null
        val unseen = prefs.updateBannerSeen != tag
        return button(if (unseen) "● 新版本 $tag" else "新版本 $tag") {
            prefs.updateBannerSeen = tag
            showUpdateDetail()
        }.apply {
            if (!unseen) setTextColor(Ui.TEXT_DIM)
        }
    }

    private fun showUpdateDetail() {
        val notes = prefs.latestNotes.ifEmpty { "（这个版本没有提供更新说明）" }
        val url = prefs.latestUrl.ifEmpty { UpdateChecker.RELEASES_PAGE }

        // 左栏：更新说明，内容长时可滚动
        val notesView = TextView(this).apply {
            setText(notes)
            setTextColor(Ui.TEXT)
            setTextSize(14f)
            setLineSpacing(dp(5).toFloat(), 1f)
            setPadding(0, 0, dp(20), 0)
        }
        val notesScroll = android.widget.ScrollView(this).apply {
            addView(notesView)
            layoutParams = LinearLayout.LayoutParams(0, dp(300), 1f)
        }

        // 右栏：白色圆角卡片包住二维码，下面跟一行提示
        val qrCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.WHITE)
                cornerRadius = dp(12).toFloat()
            }
        }
        qrBitmap(url, dp(168))?.let { bmp ->
            qrCard.addView(ImageView(this).apply { setImageBitmap(bmp) })
        }
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(qrCard, LinearLayout.LayoutParams(dp(196), dp(196)))
            addView(TextView(this@MainActivity).apply {
                setText("扫码下载")
                setTextColor(Ui.TEXT_DIM)
                setTextSize(13f)
                setPadding(0, dp(12), 0, 0)
            })
            addView(TextView(this@MainActivity).apply {
                setText(url)
                setTextColor(ACCENT)
                setTextSize(11f)
                setPadding(0, dp(6), 0, 0)
            })
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(24), dp(18), dp(24), dp(4))
            addView(notesScroll)
            addView(right)
        }

        AlertDialog.Builder(this)
            .setTitle("新版本 " + prefs.latestTag + "（当前 " + BuildConfig.VERSION_NAME + "）")
            .setView(row)
            .apply {
                if (prefs.latestApkUrl.isNotEmpty()) {
                    setPositiveButton("立即更新") { _, _ -> startUpdate() }
                    setNegativeButton("稍后", null)
                } else {
                    setPositiveButton("知道了") { _, _ -> showRecommend() }
                }
            }
            .show()
    }

    /** 把任意文本渲染成二维码位图（复用 ZXing） */
    private fun qrBitmap(text: String, sizePx: Int): android.graphics.Bitmap? = runCatching {
        val matrix = com.google.zxing.qrcode.QRCodeWriter()
            .encode(text, com.google.zxing.BarcodeFormat.QR_CODE, sizePx, sizePx)
        android.graphics.Bitmap
            .createBitmap(sizePx, sizePx, android.graphics.Bitmap.Config.ARGB_8888)
            .also { b ->
                for (x in 0 until sizePx) {
                    for (y in 0 until sizePx) {
                        b.setPixel(
                            x, y,
                            if (matrix.get(x, y)) 0xFF0A0A0D.toInt() else 0xFFFFFFFF.toInt(),
                        )
                    }
                }
            }
    }.getOrNull()
    /* --------------------------------------------------------- 首页按钮排序 */

    /** 首页顶部按钮排序：上移 / 下移 / 恢复默认，改完立刻写回并重绘首页 */
    private fun showHomeBarSettings() {
        currentScreen = "homebar"
        val order = HomeBar.merge(prefs.homeBarOrder())
        val hidden = prefs.homeBarHidden().toMutableSet()

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(48), dp(22), dp(48), dp(18))
        }
        col.addView(topBar("首页按钮排序", back = { showSetup() }))
        col.addView(hintText("选中一条按 OK：上移 / 下移 / 隐藏 / 恢复默认"))

        val listView = newList()
        fun refresh() {
            prefs.saveHomeBarOrder(order)
            prefs.saveHomeBarHidden(hidden)
            bindList(listView, order.mapIndexed { i, id ->
                val mark = if (hidden.contains(id)) "   （已隐藏）" else ""
                "${i + 1}.  ${HomeBar.label(id)}$mark"
            }, onItem = { idx ->
                val id = order[idx]
                val isHidden = hidden.contains(id)
                AlertDialog.Builder(this)
                    .setTitle(HomeBar.label(id) + if (isHidden) "（已隐藏）" else "")
                    .setItems(
                        arrayOf("上移", "下移", if (isHidden) "显示" else "隐藏", "恢复默认顺序"),
                    ) { _, which ->
                        when (which) {
                            0 -> if (idx > 0) {
                                val tmp = order[idx]; order[idx] = order[idx - 1]; order[idx - 1] = tmp
                            } else {
                                toast("已经在最前")
                            }
                            1 -> if (idx < order.size - 1) {
                                val tmp = order[idx]; order[idx] = order[idx + 1]; order[idx + 1] = tmp
                            } else {
                                toast("已经在最后")
                            }
                            2 -> if (isHidden) {
                                hidden.remove(id)
                            } else if (order.size - hidden.size <= 1) {
                                toast("至少要保留一个按钮")
                            } else {
                                hidden.add(id)
                            }
                            else -> {
                                order.clear()
                                order.addAll(HomeBar.DEFAULT)
                                hidden.clear()
                            }
                        }
                        refresh()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            })
        }
        refresh()
        col.addView(listView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setScreen(col)
    }
    /** 播放缓存（磁盘）：显示占用并清空 */
    private fun showClearPlaybackCache() {
        val bytes = PlaybackCache.sizeBytes(this)
        val mb = bytes / 1024.0 / 1024.0
        val text = String.format(java.util.Locale.US, "当前占用 %.1f MB\n上限 2 GB，超出后自动淘汰最久未用的片段。", mb)
        AlertDialog.Builder(this)
            .setTitle("播放缓存")
            .setMessage(text)
            .setPositiveButton("清空") { _, _ ->
                PlaybackCache.clear(this)
                toast("已清空播放缓存")
                showSetup()
            }
            .setNegativeButton("取消", null)
            .show()
    }
    /** 片源管理是从哪进来的：设置页或首页，返回时回到原处 */
    private var sourcesOrigin = "home"

    /** 首页顶部按钮栏；用来拦截左右键，避免焦点跑到栏外 */
    private var homeBar: LinearLayout? = null

    /** 首页当前选中的分类页签的 tag，按返回时据此还原焦点 */
    private val TAG_ACTIVE_TAB = "navTabActive"

    /** 正在测试中的源（列表右侧显示「测试中…」） */
    private val testingUrls = mutableSetOf<String>()

    /**
     * 片源列表的 adapter / 控件引用。
     *
     * 「全部测试」只靠 notifyDataSetChanged() 刷新行状态，**不再整页重建**：
     * 重建（setScreen）会丢掉 ListView 的选中位置和焦点，把所有按键都弹回顶部「返回」，
     * 而测试是逐源串行跑的 —— 73 个源就是 73 次重建，用户表现为「焦点死活离不开返回键」。
     */
    private var sourcesAdapter: BaseAdapter? = null
    private var sourcesList: ListView? = null

    /** 顶栏「共 / 启用 / 可用」统计文字。全部测试跑完后原地改文本，避免整页重建 */
    private var sourcesTail: TextView? = null

    /** 重建片源页后要落回去的行号。null = 按默认逻辑聚焦第一个控件（返回键） */
    private var pendingSourceFocus: Int? = null

    /* ------------------------------------------------------------- 清理缓存 */

    private fun showClearCache() {
        val imgs = if (::imageLoader.isInitialized) imageLoader.cacheSize() else 0
        val hist = prefs.history().size
        val search = prefs.searchHistory().size
        val progress = prefs.progressCount()
        val diskMb = PlaybackCache.sizeBytes(this) / 1024.0 / 1024.0
        val diskText = String.format(java.util.Locale.US, "%.1f MB", diskMb)
        val msg = "图片缓存：$imgs 张\n观看历史：$hist 条\n搜索记录：$search 条\n" +
            "播放进度：$progress 条\n播放缓存（磁盘）：$diskText\n\n片源配置、直播源和服务器设置不会被清除。"
        AlertDialog.Builder(this)
            .setTitle("清理缓存")
            .setMessage(msg)
            .setPositiveButton("清理") { _, _ ->
                val n = imageLoader.clearCache()
                prefs.clearHistory()
                prefs.clearSearchHistory()
                prefs.clearAllProgress()
                toast("已清理（图片 $n 张、历史 $hist 条、搜索 $search 条、进度 $progress 条）")
                showSetup()
            }
            .setNegativeButton("取消", null)
            .show()
    }
    /* ------------------------------------------------------------- 播放设置 */

    /** 单选弹窗（用全局对话框主题，和片源操作菜单同一套样式） */
    private fun deviceModeLabel(): String {
        val auto = if (Ui.detectPhone(this)) "手机" else "电视"
        return when (prefs.deviceMode) {
            "phone" -> "手机"
            "tv" -> "电视"
            else -> "自动（识别为$auto）"
        }
    }

    /**
     * 设备模式：手机界面（竖屏、底部 Tab、触摸手势）/ 电视界面（横屏、遥控器焦点、自带键盘）。
     * 切换后重建整个界面立即生效；播放页下次打开生效。
     */
    private fun chooseDeviceMode() {
        val modes = listOf("auto", "phone", "tv")
        val auto = if (Ui.detectPhone(this)) "手机" else "电视"
        chooseOption(
            "设备模式（切换后界面立即重建）",
            listOf("自动识别（当前识别为$auto）", "手机模式：竖屏、触摸手势", "电视模式：横屏、遥控器操作"),
            modes.indexOf(prefs.deviceMode).coerceAtLeast(0),
        ) { i ->
            if (modes[i] == prefs.deviceMode) return@chooseOption
            prefs.deviceMode = modes[i]
            toast("已切换为" + listOf("自动识别", "手机模式", "电视模式")[i])
            recreate()
        }
    }

    private fun danmakuSummary(): String {
        val D = com.hongguo.android.danmaku.DanmakuPrefs
        if (!prefs.danmakuEnabled) return "关"
        return D.coverageLabel(prefs.danmakuCoverage) + " · " + D.positionLabel(prefs.danmakuPosition).removePrefix("从").removeSuffix("开始") +
            " · " + D.fontLabel(prefs.danmakuFont) + " · " + D.maxLabel(prefs.danmakuMax).substringBefore('（')
    }

    /** 弹幕设置（和播放中 ↑ →「弹幕设置」是同一套） */
    private fun showDanmakuPrefs() {
        val D = com.hongguo.android.danmaku.DanmakuPrefs
        val rows = listOf(
            "弹幕：" + if (prefs.danmakuEnabled) "开" else "关",
            "显示区域：" + D.coverageLabel(prefs.danmakuCoverage),
            "位置：" + D.positionLabel(prefs.danmakuPosition),
            "大小：" + D.fontLabel(prefs.danmakuFont),
            "同屏数量：" + D.maxLabel(prefs.danmakuMax),
            "速度：" + D.speedLabel(prefs.danmakuSpeed),
            "透明度：" + D.opacityLabel(prefs.danmakuOpacity),
            "行距：" + D.densityLabel(prefs.danmakuDensity),
        )
        fun back() {
            showDanmakuPrefs()
            if (currentScreen == "playsettings") showPlaySettings()
        }
        AlertDialog.Builder(this)
            .setTitle("弹幕设置")
            .setItems(rows.toTypedArray()) { _, which ->
                when (which) {
                    0 -> { prefs.danmakuEnabled = !prefs.danmakuEnabled; back() }
                    1 -> chooseOption("显示区域（占屏幕多高）", D.COVERAGE_LABELS, D.coverage(prefs.danmakuCoverage)) { prefs.danmakuCoverage = it; back() }
                    2 -> chooseOption("位置", D.POSITION_LABELS, D.position(prefs.danmakuPosition)) { prefs.danmakuPosition = it; back() }
                    3 -> chooseOption("大小", D.FONT_LABELS, D.font(prefs.danmakuFont)) { prefs.danmakuFont = it; back() }
                    4 -> chooseOption("同屏数量", D.MAX_LABELS, D.maxIndex(prefs.danmakuMax)) { prefs.danmakuMax = it; back() }
                    5 -> chooseOption("速度", D.SPEED_LABELS, D.speed(prefs.danmakuSpeed)) { prefs.danmakuSpeed = it; back() }
                    6 -> chooseOption("透明度", D.OPACITY_LABELS, D.opacityIndex(prefs.danmakuOpacity)) { prefs.danmakuOpacity = D.OPACITY_STEPS[it]; back() }
                    else -> chooseOption("行距（卡的话选「稀疏」）", D.DENSITY_LABELS, D.density(prefs.danmakuDensity)) { prefs.danmakuDensity = it; back() }
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 设置过片头片尾的剧：开关 / 清除 */
    private fun showSkippedSeries() {
        val list = prefs.skippedSeries()
        if (list.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("按剧跳过片头片尾")
                .setMessage("跳过片头片尾是针对具体某部剧的：播放时按遥控器 ↑（或操作栏「片头片尾」），" +
                    "在片头结束 / 片尾开始的位置标记一下，这部剧以后每一集都会自动跳过。没标记过的剧不会跳。")
                .setPositiveButton("知道了", null)
                .show()
            return
        }
        fun t(ms: Long) = if (ms <= 0) "不跳" else formatTime(ms)
        val labels = list.map { e ->
            "《${e.title}》  片头 ${t(e.introMs)} · 片尾 ${t(e.outroMs)}" + if (e.enabled) "" else "（已关闭）"
        }
        AlertDialog.Builder(this)
            .setTitle("按剧跳过片头片尾（${list.size} 部）")
            .setItems(labels.toTypedArray()) { _, which ->
                val e = list[which]
                AlertDialog.Builder(this)
                    .setTitle("《${e.title}》")
                    .setItems(arrayOf(if (e.enabled) "关闭自动跳过" else "开启自动跳过", "清除这部剧的设置")) { _, i ->
                        if (i == 0) prefs.setSeriesSkipEnabled(e.title, !e.enabled) else prefs.clearSeriesSkip(e.title)
                        showSkippedSeries()
                        if (currentScreen == "playsettings") showPlaySettings()
                    }
                    .setNegativeButton("返回", null)
                    .show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun chooseOption(title: String, options: List<String>, current: Int, onPick: (Int) -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(options.toTypedArray(), current) { dialog, which ->
                dialog.dismiss()
                onPick(which)
            }
            .setNegativeButton("取消", null)
            .show()
    }
    /** 播放设置：每项一行，右侧直接显示当前值，点开即选 */
    private fun showPlaySettings() {
        currentScreen = "playsettings"

        fun decodeLabel(): String = when (prefs.decodeMode) {
            1 -> "强制软解"
            2 -> "强制硬解"
            else -> "自动"
        }

        fun cacheLabel(): String = when (prefs.cacheLimitMb) {
            512 -> "512 MB"
            1024 -> "1 GB"
            4096 -> "4 GB"
            else -> "2 GB"
        }

        val col = screen(padH = 48, padV = 22)
        col.addView(topBar("播放设置", back = { showSetup() }))
        col.addView(hintText("选中一行按 OK 修改，改完立刻生效"))

        val c = card()
        c.addView(settingRow("快进 / 快退步长", "${prefs.seekStepSeconds} 秒") {
            chooseOption(
                "快进 / 快退步长",
                listOf("10 秒", "15 秒", "30 秒"),
                listOf(10, 15, 30).indexOf(prefs.seekStepSeconds).coerceAtLeast(0),
            ) { i ->
                prefs.seekStepSeconds = listOf(10, 15, 30)[i]
                showPlaySettings()
            }
        })
        c.addView(divider())
        c.addView(settingRow("自动连播下一集", if (prefs.autoNext) "开" else "关") {
            chooseOption("自动连播下一集", listOf("开", "关"), if (prefs.autoNext) 0 else 1) { i ->
                prefs.autoNext = (i == 0)
                showPlaySettings()
            }
        })
        c.addView(divider())
        // 跳过片头片尾只针对具体的剧：在播放页按 ↑（或操作栏「片头片尾」）给这部剧标记，这里只列出来管理
        val skipped = prefs.skippedSeries()
        c.addView(settingRow(
            "按剧跳过片头片尾",
            if (skipped.isEmpty()) "还没有" else "已设置 ${skipped.size} 部",
        ) { showSkippedSeries() })
        c.addView(divider())
        // 弹幕：红果短剧、B 站视频 / 直播共用；播放中按 ↑ →「弹幕设置」也能改
        c.addView(settingRow("弹幕", danmakuSummary()) { showDanmakuPrefs() })
        c.addView(divider())
        c.addView(settingRow("记住播放进度", if (prefs.resumeEnabled) "开" else "关") {
            chooseOption("记住播放进度", listOf("开", "关"), if (prefs.resumeEnabled) 0 else 1) { i ->
                prefs.resumeEnabled = (i == 0)
                showPlaySettings()
            }
        })
        c.addView(divider())
        c.addView(settingRow("续播起始位置", "超过 ${prefs.resumeThresholdSeconds} 秒") {
            chooseOption(
                "续播起始位置",
                listOf("超过 5 秒", "超过 30 秒", "超过 60 秒"),
                listOf(5, 30, 60).indexOf(prefs.resumeThresholdSeconds).coerceAtLeast(0),
            ) { i ->
                prefs.resumeThresholdSeconds = listOf(5, 30, 60)[i]
                showPlaySettings()
            }
        })
        c.addView(divider())
        c.addView(settingRow("解码方式", decodeLabel()) {
            chooseOption(
                "解码方式（下次播放生效）",
                listOf("自动", "强制软解", "强制硬解"),
                prefs.decodeMode.coerceIn(0, 2),
            ) { i ->
                prefs.decodeMode = i
                showPlaySettings()
            }
        })
        c.addView(divider())
        c.addView(settingRow("播放缓存上限", cacheLabel()) {
            val options = listOf(512, 1024, 2048, 4096)
            chooseOption(
                "播放缓存上限",
                listOf("512 MB", "1 GB", "2 GB", "4 GB"),
                options.indexOf(prefs.cacheLimitMb).coerceAtLeast(2),
            ) { i ->
                prefs.cacheLimitMb = options[i]
                PlaybackCache.recreate(this)
                toast("已设为 ${listOf("512 MB", "1 GB", "2 GB", "4 GB")[i]}，下次播放生效")
                showPlaySettings()
            }
        })
        col.addView(c)

        col.addView(
            button("返回设置") { showSetup() },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44),
            ).apply { topMargin = dp(20) },
        )
        setScreen(ScrollView(this).apply { addView(col) })
    }

    /** 设置页「账号」一栏的摘要：未登录 / 当前账号名 */
    private fun biliAccountSummary(): String {
        if (!Bili.loggedIn) return "未登录"
        val name = Bili.userName.ifEmpty { "B 站用户" }
        val count = Bili.accounts().size
        return "已登录：$name" + if (count > 1) "（$count 个）" else ""
    }

    private fun quarkAccountSummary(): String {
        if (!Quark.loggedIn) return "未登录"
        return "已登录：" + prefs.quarkName.ifEmpty { "夸克用户" }
    }

    /** 设置页 → 哔哩哔哩账号：直接落到「我的」（未登录时就是扫码登录页） */
    private fun openBiliAccount() {
        blFromSetup = true
        blAdding = false
        blPickerShown = true
        blTab = "me"
        blSub["me"] = "hist"
        showBili()
    }

    /** 设置页 → 夸克网盘账号：打开「账号 / 扫描」页签 */
    private fun openQuarkAccount() {
        openQuarkHome()
    }

    /** 夸克网盘：和媒体库同一套 Infuse 式界面（LibraryActivity 的夸克页），登录 / 分享链接也在那里 */
    private fun openQuarkHome() {
        startActivity(Intent(this, LibraryActivity::class.java).putExtra(LibraryActivity.EXTRA_SCOPE, "quark"))
    }

    private fun showSetupCompact() {
        val sources = prefs.sources()
        val enabledCount = sources.count { it.enabled }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(sidePad(48)), dp(24), dp(sidePad(48)), dp(24))
        }
        col.addView(brandRow())
        // 最上面：电视显示配对二维码；手机显示扫码 / 同步 / 遥控
        if (isPhone) {
            col.addView(sectionLabel("电视同步"))
            col.addView(phoneSyncCard())
        } else {
            col.addView(syncQrCard(), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10); bottomMargin = dp(6) })
        }
        col.addView(TextView(this).apply {
            setText("设置")
            setTextSize(24f)
            setTextColor(TEXT_COLOR)
            setPadding(0, dp(2), 0, 0)
        })
        col.addView(TextView(this).apply {
            setText(prefs.serverUrl)
            setTextSize(13f)
            setTextColor(Ui.TEXT_FAINT)
            setPadding(0, dp(4), 0, dp(2))
        })

        // 账号登录信息：点进去就是各自的登录 / 账号管理页
        col.addView(sectionLabel("账号"))
        val accounts = card()
        accounts.addView(settingRow("哔哩哔哩", biliAccountSummary()) { openBiliAccount() })
        accounts.addView(divider())
        accounts.addView(settingRow("夸克网盘", quarkAccountSummary()) { openQuarkAccount() })
        col.addView(accounts)

        // 设置项按「内容 / 播放 / 界面 / 服务器」分组：
        // 原来 7 个按钮平铺，谁高频谁低频完全看不出来，也没有任何当前值。
        col.addView(sectionLabel("内容"))
        val content = card()
        content.addView(settingRow(
            "片源管理",
            "$enabledCount/${sources.size} 个启用",
        ) { showSources() })
        content.addView(divider())
        content.addView(settingRow("直播源", "${prefs.liveUrls().size} 个") {
            liveChannels = emptyList()
            showLive()
        })
        col.addView(content)

        col.addView(sectionLabel("播放"))
        col.addView(card().apply {
            addView(settingRow("播放设置", playSettingsSummary()) { showPlaySettings() })
        })

        col.addView(sectionLabel("界面"))
        val interfaceCard = card()
        interfaceCard.addView(settingRow("设备模式", deviceModeLabel()) { chooseDeviceMode() })
        interfaceCard.addView(divider())
        interfaceCard.addView(settingRow("首页按钮排序") { showHomeBarSettings() })
        interfaceCard.addView(divider())
        interfaceCard.addView(settingRow(
            "首页更新提示",
            if (prefs.updateBannerEnabled) "开" else "关",
        ) {
            prefs.updateBannerEnabled = !prefs.updateBannerEnabled
            showSetup()
        })
        col.addView(interfaceCard)

        col.addView(sectionLabel("媒体库与刮削"))
        col.addView(card().apply {
            MediaLibrary.initSettings(this@MainActivity)
            addView(settingRow("资料刮削", scrapeSummary()) { showScrapeSettings() })
            addView(divider())
            addView(settingRow("局域网媒体库", "SMB / WebDAV / FTP / SFTP 共享") { openLibrary() })
        })

        col.addView(sectionLabel("服务器"))
        val server = card()
        server.addView(settingRow("服务器地址", prefs.serverUrl) { showServerSettings() })
        server.addView(divider())
        server.addView(settingRow("重新连接", serverStatusText()) {
            if (serverOnline == null && connectJob?.isActive == true) toast("正在连接，稍等…") else connectServer(manual = true)
        })
        server.addView(divider())
        server.addView(settingRow("清理缓存", cacheSummary()) { showClearCache() })
        col.addView(server)

        col.addView(sectionLabel("诊断"))
        col.addView(card().apply {
            val n = CrashLog.reports(this@MainActivity).size
            addView(settingRow("闪退记录", if (n == 0) "没有" else "$n 条") { showCrashReports() })
        })

        col.addView(
            button("返回首页", primary = true) { showRecommend() },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44),
            ).apply { topMargin = dp(20) },
        )
        footerView = githubFooter().also { col.addView(it) }
        setScreen(ScrollView(this).apply { addView(col) })
    }

    /* --------------------------------------------------------- 闪退记录 */

    /** 启动时：后台补写上次进程的闪退报告；有新的就提示一下 */
    private fun checkLastCrash() {
        scope.launch {
            val fresh = withContext(Dispatchers.IO) { runCatching { CrashLog.collect(this@MainActivity) }.getOrDefault(emptyList()) }
            val latest = fresh.firstOrNull() ?: return@launch
            if (isFinishing || isDestroyed) return@launch
            AlertDialog.Builder(this@MainActivity)
                .setTitle("ZYTV 上次闪退了")
                .setMessage(
                    CrashLog.summary(latest) +
                        (if (fresh.size > 1) "\n（另有 ${fresh.size - 1} 条）" else "") +
                        "\n\n已自动记下当时在播什么、解码器、最近的操作和出错位置。" +
                        "\n在 Mac 上运行 bash tools/tv-crash.sh 把记录拉到工程里，就能分析原因、修复。" +
                        "\n以后也可以在 设置 → 诊断 → 闪退记录 里查看。",
                )
                .setPositiveButton("知道了", null)
                .setNeutralButton("查看详情") { _, _ -> showCrashReport(latest) }
                .show()
        }
    }

    private fun showCrashReports() {
        val files = CrashLog.reports(this)
        if (files.isEmpty()) {
            toast("还没有闪退记录")
            return
        }
        val labels = files.map { CrashLog.summary(it) }.toMutableList()
        labels += "清空全部闪退记录"
        AlertDialog.Builder(this)
            .setTitle("闪退记录（最近 ${files.size} 条）")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which < files.size) {
                    showCrashReport(files[which])
                } else {
                    AlertDialog.Builder(this)
                        .setTitle("清空全部闪退记录？")
                        .setPositiveButton("清空") { _, _ ->
                            CrashLog.clear(this)
                            toast("已清空")
                            if (currentScreen == "setup") showSetup()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 一份报告的全文（长报告只显示前面，完整内容用 tools/tv-crash.sh 拉到 Mac 上看） */
    private fun showCrashReport(file: java.io.File) {
        val text = runCatching { file.readText() }.getOrDefault("读取失败")
        val shown = if (text.length > 60_000) text.take(60_000) + "\n\n……（太长，完整内容用 tools/tv-crash.sh 拉到 Mac 上看）" else text
        val tv = TextView(this).apply {
            this.text = shown
            setTextSize(12f)
            setTextColor(TEXT_COLOR)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(false)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val sc = ScrollView(this).apply {
            isFocusable = true
            addView(tv)
        }
        AlertDialog.Builder(this)
            .setTitle(CrashLog.summary(file))
            .setView(sc)
            .setPositiveButton("关闭", null)
            .setNegativeButton("删除这条") { _, _ ->
                file.delete()
                toast("已删除")
                if (currentScreen == "setup") showSetup()
            }
            .show()
    }

    /** 设置页右侧的「当前值」摘要：一行字说清现在是什么状态，省得点进去才知道 */
    private fun playSettingsSummary(): String {
        val decode = when (prefs.decodeMode) {
            1 -> "软解"
            2 -> "硬解"
            else -> "自动解码"
        }
        return (if (prefs.autoNext) "连播" else "单集") +
            " · " + decode +
            " · " + prefs.seekStepSeconds + " 秒"
    }

    private fun cacheSummary(): String {
        val mb = PlaybackCache.sizeBytes(this) / 1024.0 / 1024.0
        return String.format(java.util.Locale.US, "%.0f MB", mb)
    }

    /** 服务器设置：只负责地址与密码，其他入口都在设置摘要页 */
    /** 服务器设置页的两个输入框：手机遥控填表时要把内容同步写进来 */
    private var serverUrlField: EditText? = null
    private var serverPwdField: EditText? = null

    /**
     * 连接服务器（阻塞，在后台线程调）：查状态 → 需要密码就登录。
     * 返回 (状态, 新的 Api)；密码不对抛异常。电视上按按钮、手机遥控提交都走这里。
     */
    private fun connectBlocking(url: String, pwd: String): Pair<AppStatus, Api> {
        val a = Api(url)
        val st = a.status()
        val verified = if (st.passwordRequired && !st.verified) a.login(pwd).verified else st.verified
        if (st.passwordRequired && !verified) throw IllegalStateException("密码不对")
        return st to a
    }

    /** 连接成功后落盘并刷新界面（主线程） */
    private fun applyConnected(url: String, pwd: String, st: AppStatus, a: Api) {
        api = a
        imageLoader = ImageLoader(a)
        prefs.serverUrl = url
        prefs.password = pwd
        a.currentCookie()?.let { prefs.cookie = it }
        connectJob?.cancel()
        serverOnline = true
        serverError = ""
        toast("已连接 v${st.version}")
        seedFromServer(st)
        showSetup()
    }

    private fun showServerSettings() {
        currentScreen = "serversettings"
        val rowRoot = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(sidePad(48)), dp(22), dp(sidePad(48)), dp(22))
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // 首次启动时没有「上一页」可回：直接退出应用，而不是原地重绘同一个页面
        val backFromServer: () -> Unit = {
            if (prefs.serverUrl.isEmpty()) finish() else showSetup()
        }
        col.addView(topBar("服务器设置", back = backFromServer))
        if (isPhone) {
            // 手机：电视上已经配好了的话，扫一下电视设置页的二维码就全同步过来，不用手填
            col.addView(button("扫码同步电视（不用手动填）", primary = true) { startScan() }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply { bottomMargin = dp(8) })
            col.addView(hintText("或者手动填写 LibreTV 服务端的地址与访问密码"))
        } else {
            col.addView(hintText("填写 LibreTV 服务端的地址与访问密码（按 OK 用遥控器输入，或用手机扫右边的二维码）"))
        }

        // 输入框的 hint 依赖 BuildConfig.DEFAULT_URL，开源版里它是空的 ——
        // 所以字段名必须显式写在框上方，不能指望占位文字。
        col.addView(sectionLabel("服务器地址"))
        val urlField = field(
            "http://192.168.1.10:8899",
            prefs.serverUrl.ifEmpty { BuildConfig.DEFAULT_URL },
            autoIme = false,
        )
        col.addView(urlField)
        col.addView(sectionLabel("访问密码"))
        val pwdField = field("服务端设置的访问密码", prefs.password, password = true, autoIme = false)
        col.addView(pwdField)
        serverUrlField = urlField
        serverPwdField = pwdField

        val statusLine = TextView(this).apply {
            setText(if (prefs.serverUrl.isEmpty()) "未连接" else "上次连接：" + prefs.serverUrl)
            setTextColor(Ui.TEXT_FAINT)
            setTextSize(13f)
            setPadding(0, dp(14), 0, dp(6))
        }
        col.addView(statusLine)

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(button("连接并登录", primary = true) {
            val url = urlField.text.toString().trim().trimEnd('/')
            val pwd = pwdField.text.toString()
            if (url.isEmpty()) {
                toast("请填服务器地址")
                return@button
            }
            runApi("正在连接…", { connectBlocking(url, pwd) }, { (st, a) -> applyConnected(url, pwd, st, a) })
        })
        bar.addView(button("返回") {
            // 改了没提交也要存下来，避免白填
            if (urlField.text.toString().trim().isNotEmpty()) {
                prefs.serverUrl = urlField.text.toString().trim()
            }
            if (pwdField.text.toString().isNotEmpty()) {
                prefs.password = pwdField.text.toString()
            }
            showSetup()
        })
        col.addView(hScroll(bar))

        rowRoot.addView(
            ScrollView(this).apply { addView(col) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f),
        )
        if (!isPhone) {
            rowRoot.addView(
                phoneQrCard("用手机填写", "扫码后在手机上填服务器地址和密码，\n电视自动填入并连接"),
                LinearLayout.LayoutParams(dp(280), ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(36) },
            )
        }
        setScreen(rowRoot, focusFirst = false)
        // 焦点落在地址框但不弹输入法（电视输入法会盖住半个屏幕）：按 OK 才开始打字
        urlField.requestFocus()
    }

    /* ------------------------------------------------------------- 片源管理 */

    /* ------------------------------------------------------------- 片源管理 */

    /** 片源管理：列表为主，导入走独立页面；每条可编辑/停用/上移下移/测试/删除 */
    private fun showSources() {
        // 记录来源：从设置页进来的，返回时回设置；从首页进来的回首页。
        // 导入流程内部会多次回到这里（输入页 → 片源管理），这些情况要沿用原来的来源，
        // 否则「从设置进片源 → 导入 → 返回」会莫名其妙跳回首页。
        sourcesOrigin = when (currentScreen) {
            "setup" -> "setup"
            "sources", "addsource", "input", "manualadd", "files", "qradd" -> sourcesOrigin
            else -> "home"
        }
        currentScreen = "sources"
        val sources = prefs.sources()
        // 重建前先清掉旧引用，避免「全部测试」把状态刷到已经不在屏幕上的 adapter 上
        sourcesList = null
        sourcesAdapter = null
        sourcesTail = null

        val col = screen(padH = 40, padV = 20)
        // 返回目标取决于从哪进来的：设置页进来回设置，首页进来回首页
        val top = topBar(
            "片源管理",
            back = { if (sourcesOrigin == "setup") showSetup() else showRecommend() },
            tail = sourcesTailText(),
        )
        col.addView(top)
        // 统计文字要在「全部测试」结束后原地更新，所以把 tail 那个 TextView 记下来
        sourcesTail = top.getChildAt(top.childCount - 1) as? TextView

        // 只保留两个高频动作（添加 / 全部测试）；「全部启用 / 停用 / 清空」这类批量操作
        // 平时不用、误按代价大，收进「更多」菜单，避免顶部又变回一排等权按钮
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(button("添加片源", primary = true) { showAddSource() })
        bar.addView(button("全部测试") { runAllSourceTests() })
        bar.addView(button("更多") { sourceBulkActions() })
        col.addView(hScroll(bar))
        col.addView(hintText("OK 打开操作菜单 · 长按直接启用 / 停用"))

        if (sources.isEmpty()) {
            col.addView(emptySourcesCard())
            // 占位把下面的「直播源」推到底部，空状态才不会孤零零浮在屏幕中间
            col.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(1, 0, 1f)
            })
        } else {
            // 每行是带底色描边的卡片，不需要分割线
            val listView = newList(dividers = false)
            listView.adapter = object : BaseAdapter() {
                override fun getCount(): Int = sources.size

                override fun getItem(position: Int): Any = sources[position]

                override fun getItemId(position: Int): Long = position.toLong()

                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    // 外层留 3dp 缝：相邻卡片要能看出边界，焦点框也才有地方画
                    val wrap = (convertView as? LinearLayout)
                        ?: LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dp(3), dp(3), dp(3), dp(3))
                        }
                    wrap.removeAllViews()
                    wrap.addView(sourceRow(sources[position], position))
                    return wrap
                }
            }
            listView.setOnItemClickListener { _, _, position, _ -> sourceActions(position) }
            listView.setOnItemLongClickListener { _, _, position, _ ->
                val list = prefs.sources()
                if (position in list.indices) {
                    list[position] = list[position].copy(enabled = !list[position].enabled)
                    prefs.saveSources(list)
                    toast(
                        if (list[position].enabled) "已启用「${list[position].name}」"
                        else "已停用「${list[position].name}」",
                    )
                    // 重建后把焦点还回这一行，否则焦点会跳到顶部「返回」，
                    // 想连续启用/停用几个源就得每按一次重新往下摸一遍
                    pendingSourceFocus = position
                    showSources()
                }
                true
            }
            col.addView(listView, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            sourcesList = listView
            sourcesAdapter = listView.adapter as BaseAdapter
        }

        // 直播源是另一套数据（M3U 订阅），原先混在片源列表末尾，容易被当成「第 N 个片源」，
        // 而且片源一多就被挤到屏幕外。独立成一行，位置固定、语义也清楚。
        col.addView(card().apply {
            addView(settingRow("直播源", "${prefs.liveUrls().size} 个订阅") { showLive() })
        })

        val focusRow = pendingSourceFocus
        pendingSourceFocus = null
        // 有指定行时不要走「聚焦第一个控件」的兜底，否则会先落到「返回」再被我们抢回来
        setScreen(col, focusFirst = focusRow == null)
        val lv = sourcesList
        if (focusRow != null && lv != null) {
            lv.post {
                lv.requestFocus()
                if (focusRow in 0 until lv.count) lv.setSelection(focusRow)
            }
        }
    }

    /**
     * 片源列表的一行：序号 + 名称/地址 + 右侧状态。
     *
     * 序号不是装饰 —— 列表顺序就是搜索时逐个请求的顺序，用户上移/下移时需要看得见结果。
     *
     * 状态只说「可用 / 不可用」，不再带条数。`Api.testSource` 返回的第二个值是测试请求
     * 拿到的条目数，它既不是片库大小、也不等于实际能搜到多少（实测：某源搜「我」有 100 条，
     * 测试却返回 0），挂在状态后面只会让人误判。原文案还一度把它当毫秒显示成「可用 · 320ms」。
     */
    private fun sourceRow(s: SourceConfig, index: Int): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = Ui.bg(this@MainActivity, Ui.SURFACE, Ui.R_CARD, 0, 1, Ui.STROKE)
        }
        row.addView(TextView(this).apply {
            text = "%02d".format(index + 1)
            setTextSize(13f)
            setTextColor(Ui.TEXT_FAINT)
            setPadding(0, 0, dp(14), 0)
        })

        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = s.name.ifEmpty { labelOf(s.url) }
            setTextSize(16f)
            setTextColor(if (s.enabled) TEXT_COLOR else Ui.TEXT_FAINT)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        texts.addView(TextView(this).apply {
            text = s.url
            setTextSize(12f)
            setTextColor(Ui.TEXT_FAINT)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            setPadding(0, dp(2), 0, 0)
        })
        row.addView(texts, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val r = prefs.sourceTest(s.url)
        val label = when {
            testingUrls.contains(s.url) -> "测试中…"
            !s.enabled -> "已停用"
            r == null -> "未测试"
            r.first -> "可用"
            else -> "不可用"
        }
        val color = when {
            testingUrls.contains(s.url) -> ACCENT
            !s.enabled -> Ui.TEXT_FAINT
            r == null -> Ui.TEXT_DIM
            r.first -> Ui.OK
            else -> Ui.DANGER
        }
        row.addView(TextView(this).apply {
            text = label
            setTextSize(13f)
            setTextColor(color)
            setPadding(dp(16), 0, 0, 0)
        })
        // 停用的整行压暗：比只在右侧写「已停用」更快扫出来
        if (!s.enabled) row.alpha = 0.55f
        return row
    }

    /** 空状态：与其给一张空白列表，不如把「下一步点哪」直接摆出来 */
    /**
     * 空状态：只解释「片源是什么」。
     *
     * 不再放「从服务器同步 / 手动添加」两个按钮 —— 服务端不一定配了 DEFAULT_SOURCES，
     * 把人往那条路上引经常扑空；真正的入口是顶栏那个「添加片源」，六种方式都在里面。
     */
    private fun emptySourcesCard(): LinearLayout = card().apply {
        setPadding(dp(24), dp(20), dp(24), dp(20))
        addView(TextView(this@MainActivity).apply {
            text = "还没有片源"
            setTextColor(TEXT_COLOR)
            setTextSize(19f)
        })
        addView(TextView(this@MainActivity).apply {
            text = "片源就是提供影片数据的采集站。"
            setTextColor(Ui.TEXT_DIM)
            setTextSize(14f)
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(0, dp(10), 0, 0)
        })
    }

    /** 批量操作：平时用不到，但不给入口就只能一个个点 */
    private fun sourceBulkActions() {
        val onlyAvail = prefs.searchOnlyAvailable
        val actions = arrayOf(
            if (onlyAvail) "搜索仅用可用源（当前：开）" else "搜索仅用可用源（当前：关）",
            "全部启用",
            "全部停用",
            "从服务器配置同步",
            "删除全部片源",
        )
        AlertDialog.Builder(this)
            .setTitle("片源批量操作")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> {
                        prefs.searchOnlyAvailable = !onlyAvail
                        toast(
                            if (onlyAvail) "已关闭：搜索时用全部启用的源"
                            else "已开启：搜索时只用「测试可用且有结果」的源",
                        )
                        // 重建以刷新顶部的 共/启用/可用 统计
                        showSources()
                    }
                    1, 2 -> {
                        val list = prefs.sources()
                        if (list.isEmpty()) {
                            toast("还没有片源")
                            return@setItems
                        }
                        val on = which == 1
                        prefs.saveSources(list.map { it.copy(enabled = on) })
                        toast(if (on) "已启用全部 ${list.size} 个" else "已停用全部 ${list.size} 个")
                        showSources()
                    }
                    3 -> importServerConfig()
                    4 -> confirmDeleteAllSources()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 「真实可用」的判定：启用中 + 最近一次连通性测试成功。
     *
     * 不再要求测试条数 > 0：那个条数是服务端探一次拿回的样本量，和「这个源能不能出货」
     * 不是一回事（实测某源搜「我」能出 100 条，测试却返回 0）。用条数做闸门会把好源误杀，
     * 也让列表里「可用」的行和顶栏「可用 N」对不上。
     */
    private fun isUsableSource(s: SourceConfig): Boolean {
        if (!s.enabled) return false
        val t = prefs.sourceTest(s.url) ?: return false
        return t.first
    }

    /** 清空全部片源：不可撤销的操作，必须二次确认并说清楚影响范围 */
    private fun confirmDeleteAllSources() {
        val n = prefs.sources().size
        if (n == 0) {
            toast("还没有片源")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("删除全部 $n 个片源？")
            .setMessage("只清空本机列表，服务器上的配置不受影响，之后可以重新同步。")
            .setPositiveButton("删除") { _, _ ->
                prefs.saveSources(emptyList())
                toast("已清空片源")
                showSources()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 全部测试：逐个探测启用中的源，结果写回 Prefs 供列表展示。
     *
     * 关键约束：**测试过程中绝不能整页重建**。早先每测完一个源就调一次 showSources()，
     * 而 setScreen() 会丢掉ListView 的选中行与焦点、并把焦点落到顶部「返回」，
     * 于是每 1~2 秒焦点就被弹回去一次，用户按方向键等于没按（表现为「焦点死锁在返回键上」）。
     * 现在只 notifyDataSetChanged() 刷行状态，选中行与焦点都留在原地。
     */
    private fun runAllSourceTests() {
        val list = prefs.sources().filter { it.enabled }
        if (list.isEmpty()) {
            toast("没有启用的片源")
            return
        }
        toast("正在测试 ${list.size} 个片源…")
        testingUrls.clear()
        list.forEach { testingUrls.add(it.url) }
        refreshSourceRows()
        scope.launch {
            var failed = 0
            for (s in list) {
                val r = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { api.testSource(s.url) }.getOrNull()
                }
                if (r != null) {
                    prefs.saveSourceTest(s.url, r.first, r.second.toLong())
                    if (!r.first) failed++
                }
                testingUrls.remove(s.url)
                withContext(kotlinx.coroutines.Dispatchers.Main) { refreshSourceRows() }
            }
            testingUrls.clear()
            withContext(kotlinx.coroutines.Dispatchers.Main) {
                refreshSourceRows()
                toast(if (failed > 0) "测试完成：$failed 个不可用" else "测试完成：全部可用")
            }
        }
    }

    /**
     * 只刷新片源行的状态文字，不重建页面。
     * AbsListView 在 notifyDataSetChanged() 后会保留选中位置和焦点，这正是我们要的。
     * 顶部统计也一起原地更新 —— 测试结果落库后「可用」数会变。
     */
    private fun refreshSourceRows() {
        if (currentScreen != "sources") return
        sourcesAdapter?.notifyDataSetChanged()
        sourcesTail?.text = sourcesTailText()
    }

    /** 片源页顶栏统计：总数 / 启用数 / 真实可用数（+ 开关状态） */
    private fun sourcesTailText(): String {
        val sources = prefs.sources()
        if (sources.isEmpty()) return "还没有片源"
        val enabled = sources.count { it.enabled }
        val usable = sources.count { isUsableSource(it) }
        return buildString {
            append("共 ${sources.size} · 启用 $enabled · 可用 $usable")
            if (prefs.searchOnlyAvailable) append(" · 搜索仅用可用")
        }
    }

    private fun sourceActions(index: Int) {
        val s = prefs.sources().getOrNull(index) ?: return
        val actions = arrayOf(
            if (s.enabled) "停用（搜索时跳过）" else "启用",
            "编辑名称",
            "编辑地址",
            "上移",
            "下移",
            "测试连通性",
            "删除",
        )
        AlertDialog.Builder(this)
            .setTitle(s.name)
            .setItems(actions) { _, which ->
                val cur = prefs.sources()
                if (index !in cur.indices) return@setItems
                when (which) {
                    0 -> {
                        cur[index] = cur[index].copy(enabled = !cur[index].enabled)
                        prefs.saveSources(cur)
                        pendingSourceFocus = index
                        showSources()
                    }
                    1 -> editSourceField(index, name = true)
                    2 -> editSourceField(index, name = false)
                    3 -> swapSources(index, index - 1)
                    4 -> swapSources(index, index + 1)
                    5 -> testSource(cur[index])
                    6 -> {
                        prefs.saveSources(cur.filterIndexed { i, _ -> i != index })
                        toast("已删除")
                        // 删除后焦点落到原位置（删的是最后一个就落到新的最后一行）
                        pendingSourceFocus = index.coerceAtMost(cur.size - 2).coerceAtLeast(0)
                        showSources()
                    }
                }
            }
            .show()
    }

    private fun swapSources(a: Int, b: Int) {
        val list = prefs.sources()
        if (a !in list.indices || b !in list.indices) {
            toast("已经到边了")
            return
        }
        val tmp = list[a]
        list[a] = list[b]
        list[b] = tmp
        prefs.saveSources(list)
        // 焦点跟着这一条走，才能连按上移/下移把源推到目标位置
        pendingSourceFocus = b
        showSources()
    }

    private fun editSourceField(index: Int, name: Boolean) {
        val item = prefs.sources().getOrNull(index) ?: return
        val input = field(
            if (name) "名称" else "https://…/api.php/provide/vod",
            if (name) item.name else item.url,
        )
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), 0)
        }
        box.addView(input)
        AlertDialog.Builder(this)
            .setTitle(if (name) "片源名称" else "采集站地址")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val v = input.text.toString().trim()
                if (v.isNotEmpty()) {
                    val list = prefs.sources()
                    if (index in list.indices) {
                        list[index] =
                            if (name) list[index].copy(name = v) else list[index].copy(url = v)
                        prefs.saveSources(list)
                    }
                    pendingSourceFocus = index
                    showSources()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun testSource(s: SourceConfig) {
        runApi("正在测试「${s.name}」…", { api.testSource(s.url) }, { r ->
            toast(
                if (r.first) "「${s.name}」可用"
                else "「${s.name}」不可用（HTTP ${r.second}）",
            )
        })
    }
    /* --------------------------------------------------------------- 添加片源 */

    /* --------------------------------------------------------------- 添加片源 */

    /** 统一样式的输入页：替代 AlertDialog，风格与全站一致（白框 + 按钮） */
    private fun inputPage(
        title: String,
        hint: String,
        value: String = "",
        multiline: Boolean = false,
        backTo: () -> Unit = { showAddSource() },
        onOk: (String) -> Unit,
    ) {
        currentScreen = "input"
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(48), dp(22), dp(48), dp(18))
        }
        col.addView(topBar(title, back = backTo))
        val input = field(hint, value)
        if (multiline) {
            input.setSingleLine(false)
            input.minLines = 8
            input.maxLines = 14
            input.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(300))
        }
        col.addView(input)
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(button("确定", primary = true) { onOk(input.text.toString().trim()) })
        col.addView(hScroll(bar))
        setScreen(col)
        input.requestFocus()
    }

    /** 添加片源列表里的一项：标题 + 一句说明 + 可选角标 */
    private class AddOption(
        val title: String,
        val desc: String,
        val badge: String? = null,
        val key: String? = null,
        val run: () -> Unit,
    )

    /** 服务器是否配了默认片源：null=还没问过 / ready / empty / error */
    private var serverSourceState: String? = null

    /** 「从服务器配置同步」那一行的引用：检测回来后原地更新，不重建页面 */
    private var serverSyncRow: View? = null
    private var serverSyncBadge: TextView? = null

    /**
     * 进页面时问一次服务端有没有配默认片源。
     *
     * 多数人不会去 LibreTV 服务端配 DEFAULT_SOURCES，那一项点进去只会拿到「没有片源」。
     * 检测为空就把它置灰并写明「服务器未配置源」，省得白点一次；
     * 有配置才恢复成可点。结果只更新那一行的角标与透明度，不重建页面（否则焦点会被弹回「返回」）。
     */
    private fun detectServerSources() {
        scope.launch {
            val state = withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { api.status() }.fold(
                    { st ->
                        if (st.defaultSources.isNotEmpty() || st.defaultSubscriptions.isNotEmpty()) "ready" else "empty"
                    },
                    { "error" },
                )
            }
            withContext(kotlinx.coroutines.Dispatchers.Main) {
                serverSourceState = state
                applyServerSourceState()
            }
        }
    }

    /** 按 serverSourceState 刷新「从服务器配置同步」这一行 */
    private fun applyServerSourceState() {
        val row = serverSyncRow ?: return
        val badge = serverSyncBadge ?: return
        val usable = serverSourceState == "ready"
        badge.text = when (serverSourceState) {
            "ready" -> "最省事"
            "empty" -> "服务器未配置源"
            "error" -> "检测失败"
            else -> "检测中…"
        }
        // 不可用时角标也跟着走灰底，否则亮蓝色标签贴在暗行上会更刺眼
        if (usable) {
            badge.background = Ui.bg(this, Ui.ACCENT, 6)
            badge.setTextColor(INK)
        } else {
            badge.background = Ui.bg(this, Ui.SURFACE_HI, 6, 0, 1, Ui.STROKE)
            badge.setTextColor(Ui.TEXT_FAINT)
        }
        row.alpha = if (usable) 1f else 0.45f
        row.isEnabled = usable
    }

    /** 添加片源：应用内列表（不是弹窗） */
    private fun showAddSource() {
        currentScreen = "addsource"

        // 按「最省事 → 最麻烦」排序，每项一句用途说明。
        // 「从服务器配置同步」提到第一：多数人服务端早就配好了，这一步不用碰电视遥控器打字
        // 扫码放第一位：这是唯一不用在电视上用遥控器敲字、也不用插 U 盘的方式，
        // 手机扫一下就能把订阅文件传上电视。服务端同步退到第二，它只适用于服务端确实
        // 配过 DEFAULT_SOURCES 的人，大部分人第一次进来这里其实是空的。
        val options = listOf(
            AddOption("扫码添加", "手机扫码后在网页里选文件或粘贴", badge = "推荐") { showQrAdd() },
            AddOption("从服务器配置同步", "读取服务端 DEFAULT_SOURCES / 订阅链接", badge = "最省事", key = "server") {
                importServerConfig()
            },
            AddOption("粘贴文本", "从电脑复制 sources.json 内容，粘到这里") {
                inputPage("粘贴 sources.json", "把 sources.json 全文粘到这里", multiline = true) { v ->
                    if (v.isEmpty()) toast("内容为空") else importText(v)
                }
            },
            AddOption("从设备文件选择", "读取 U 盘 / 下载目录里的 .json / .m3u") { pickJsonFile() },
            AddOption("从网址导入", "sources.json、订阅链接或 M3U") {
                inputPage("从网址导入", "https://example.com/sources.json") { u ->
                    if (u.isEmpty()) {
                        toast("请填地址")
                    } else {
                        // 先让服务端代拉并解析：订阅地址（返回源列表 JSON）走这条路最稳，
                        // 电视自己拉 gist / GitHub 经常连不上。拉不动再退回本地下载原文解析。
                        runApi("下载中…", {
                            val parsed = runCatching { api.importSourceList(u) }.getOrDefault(emptyList())
                            parsed to (if (parsed.isEmpty()) api.fetchText(u) else "")
                        }, { (parsed, raw) ->
                            if (parsed.isNotEmpty()) {
                                val added = prefs.addSources(parsed)
                                toast("导入 ${parsed.size} 个片源（新增 $added）")
                                showSources()
                            } else {
                                importText(raw)
                            }
                        })
                    }
                }
            },
            AddOption("手动添加采集站", "只添加一个 CMS 接口地址") { showManualAdd() },
        )

        serverSyncRow = null
        serverSyncBadge = null

        val col = screen(padH = 48, padV = 22)
        col.addView(topBar("添加片源", back = { showSources() }))
        col.addView(hintText("越靠上越省事 · 导入按地址去重追加，重复导入不会产生重复项"))
        // 先问一次服务端有没有配默认片源，结果回来只刷新那一行，不重建页面
        detectServerSources()

        val listView = newList(dividers = false)
        listView.adapter = object : BaseAdapter() {
            override fun getCount(): Int = options.size

            override fun getItem(position: Int): Any = options[position]

            override fun getItemId(position: Int): Long = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val wrap = (convertView as? LinearLayout)
                    ?: LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(3), dp(3), dp(3), dp(3))
                    }
                wrap.removeAllViews()
                val opt = options[position]
                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(20), dp(12), dp(16), dp(12))
                    background = Ui.bg(this@MainActivity, Ui.SURFACE, Ui.R_CARD, 0, 1, Ui.STROKE)
                }
                val texts = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                }
                val titleRow = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                titleRow.addView(TextView(this@MainActivity).apply {
                    text = opt.title
                    setTextColor(TEXT_COLOR)
                    setTextSize(17f)
                })
                opt.badge?.let { badge ->
                    val badgeView = TextView(this@MainActivity).apply {
                        text = badge
                        setTextColor(INK)
                        setTextSize(11f)
                        setPadding(dp(8), dp(2), dp(8), dp(2))
                        background = Ui.bg(this@MainActivity, Ui.ACCENT, 6)
                    }
                    titleRow.addView(badgeView, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { leftMargin = dp(10) })
                    if (opt.key == "server") {
                        serverSyncRow = row
                        serverSyncBadge = badgeView
                        applyServerSourceState()
                    }
                }
                texts.addView(titleRow)
                texts.addView(TextView(this@MainActivity).apply {
                    text = opt.desc
                    setTextColor(Ui.TEXT_FAINT)
                    setTextSize(13f)
                    isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setPadding(0, dp(3), 0, 0)
                })
                row.addView(texts, LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(TextView(this@MainActivity).apply {
                    text = "›"
                    setTextSize(20f)
                    setTextColor(Ui.TEXT_FAINT)
                    setPadding(dp(12), 0, 0, 0)
                })
                wrap.addView(row)
                return wrap
            }
        }
        listView.setOnItemClickListener { _, _, position, _ ->
            val opt = options[position]
            if (opt.key == "server" && serverSourceState != "ready") {
                toast(
                    when (serverSourceState) {
                        null -> "正在检测服务器配置…"
                        "error" -> "连不上服务器，用扫码或手动添加吧"
                        else -> "服务器上没有配置默认片源，用扫码或手动添加吧"
                    },
                )
                return@setOnItemClickListener
            }
            opt.run()
        }
        col.addView(listView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setScreen(col)
    }

    /** 手动添加：两个输入框的应用内页面 */
    private fun showManualAdd() {
        currentScreen = "manualadd"
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(48), dp(22), dp(48), dp(18))
        }
        col.addView(topBar("手动添加采集站", back = { showAddSource() }))
        col.addView(hintText("地址形如 https://xxx/api.php/provide/vod（只支持 Apple CMS JSON 接口）"))
        col.addView(sectionLabel("名称"))
        val nameField = field("可留空，自动取域名")
        col.addView(nameField)
        col.addView(sectionLabel("采集站地址"))
        val urlField = field("https://xxx/api.php/provide/vod")
        col.addView(urlField)
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(button("保存", primary = true) {
            val url = urlField.text.toString().trim().trimEnd('/')
            when {
                url.isEmpty() -> {
                    toast("地址不能为空")
                    urlField.requestFocus()
                }
                // 少了协议头服务端会直接 400，用户看到的只是「添加成功但搜不到」，
                // 不如在保存前拦住
                !url.startsWith("http://") && !url.startsWith("https://") -> {
                    toast("地址要以 http:// 或 https:// 开头")
                    urlField.requestFocus()
                }
                prefs.sources().any { it.url.trimEnd('/') == url } -> {
                    toast("这个地址已经在列表里了")
                }
                else -> {
                    val name = nameField.text.toString().trim().ifEmpty {
                        url.substringAfter("//").substringBefore('/')
                    }
                    prefs.addSources(listOf(SourceConfig(name = name, url = url)))
                    toast("已添加「$name」")
                    showSources()
                }
            }
        })
        col.addView(hScroll(bar))
        setScreen(col)
        nameField.requestFocus()
    }


    /* --------------------------------------------------------------- 扫码添加 */

    private var qrServer: QrAddServer? = null

    /** 扫码添加：App 起一个局域网小网页，二维码里就是这个地址，手机扫码后粘贴 sources.json */
    private fun showQrAdd() {
        currentScreen = "qradd"
        qrServer?.stop()
        val server = QrAddServer(this, 8765) { text ->
            val list = api.parseSourceList(text)
            if (list.isEmpty()) throw IllegalArgumentException("no sources")
            prefs.addSources(list)
            val live = api.parseLiveFromExport(text)
            if (live.isNotEmpty()) {
                val cur = prefs.liveUrls()
                live.forEach { if (!cur.contains(it)) cur.add(it) }
                prefs.saveLiveUrls(cur)
                if (prefs.activeLiveUrl.isEmpty()) prefs.activeLiveUrl = cur.first()
            }
            list.size
        }
        qrServer = if (server.start()) server else null
        val url = server.url

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(48), dp(22), dp(48), dp(18))
        }
        // 返回时一定要把局域网服务停掉，否则端口一直被占着，下次进来会启动失败
        col.addView(topBar("扫码添加片源", back = {
            qrServer?.stop()
            qrServer = null
            showSources()
        }))
        col.addView(hintText(
            if (qrServer == null) {
                "无法在 8765 端口启动接收服务（可能被占用）"
            } else {
                "手机连着同一个 WiFi，扫码后把 sources.json 粘贴进网页，点提交即可导入。"
            },
        ))

        if (qrServer != null) {
            val sizePx = dp(240)
            val qr = ImageView(this).apply {
                setBackgroundColor(Color.WHITE)
                setPadding(dp(10), dp(10), dp(10), dp(10))
                roundClip(this, 10)
            }
            val bmp = runCatching {
                val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(
                    url, com.google.zxing.BarcodeFormat.QR_CODE, sizePx, sizePx,
                )
                android.graphics.Bitmap.createBitmap(sizePx, sizePx, android.graphics.Bitmap.Config.ARGB_8888).also { b ->
                    for (x in 0 until sizePx) {
                        for (y in 0 until sizePx) {
                            b.setPixel(x, y, if (matrix.get(x, y)) 0xFF04121B.toInt() else 0xFFFFFFFF.toInt())
                        }
                    }
                }
            }.getOrNull()
            if (bmp != null) qr.setImageBitmap(bmp)
            // 二维码居中：原来贴着左边，看着像没排好版
            val qrBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, dp(10), 0, 0)
            }
            qrBox.addView(qr, LinearLayout.LayoutParams(sizePx + dp(20), sizePx + dp(20)))
            qrBox.addView(TextView(this).apply {
                setText(url)
                setTextColor(BRIGHTER_TEXT)
                setTextSize(16f)
                setPadding(0, dp(14), 0, 0)
            })
            col.addView(qrBox)
        }

        setScreen(col)
    }
    private fun importServerConfig() {
        runApi("读取服务器配置…", {
            val st = api.status()
            // 订阅里通常同时带片源和直播源，一起取回来
            val pairs = st.defaultSubscriptions.map { u ->
                runCatching { api.importSubscription(u) }
                    .getOrDefault(emptyList<SourceConfig>() to emptyList())
            }
            val subs = pairs.flatMap { it.first }
            // 直播源有两个来源：服务端直接配的 DEFAULT_LIVE_SOURCES + 订阅文件里的 liveSources
            val subLives = pairs.flatMap { it.second }
            val serverLives = st.defaultLiveSources.map { LiveSource("", it) }
            Triple(st, subs, (serverLives + subLives).distinctBy { it.url })
        }, { (st, subs, lives) ->
            val all = st.defaultSources + subs
            val added = if (all.isEmpty()) 0 else prefs.addSources(all)

            var liveAdded = 0
            if (lives.isNotEmpty()) {
                val cur = prefs.liveSources()
                lives.forEach { src ->
                    val idx = cur.indexOfFirst { it.url == src.url }
                    when {
                        idx < 0 -> {
                            cur.add(src)
                            liveAdded++
                        }
                        // 老数据只存了地址：这次拿到了名字就补上，不然界面上永远是一串链接
                        cur[idx].name.isEmpty() && src.name.isNotEmpty() -> cur[idx] = src
                    }
                }
                prefs.saveLiveSources(cur)
                if (prefs.activeLiveUrl.isEmpty()) prefs.activeLiveUrl = cur.firstOrNull()?.url.orEmpty()
            }

            if (all.isEmpty() && lives.isEmpty()) {
                toast("服务器没配 DEFAULT_SOURCES / DEFAULT_SUBSCRIPTIONS / DEFAULT_LIVE_SOURCES")
                return@runApi
            }
            val parts = mutableListOf<String>()
            if (all.isNotEmpty()) parts.add("片源 ${all.size} 个（新增 $added）")
            if (lives.isNotEmpty()) parts.add("直播源 ${lives.size} 个（新增 $liveAdded）")
            toast(parts.joinToString("，"))
            liveChannels = emptyList()
            liveChannelSource = ""
            showSources()
        })
    }

    /** 直播源删除：列出已添加的 M3U 订阅，选一个确认后删掉 */
    private fun removeLiveSourceDialog() {
        val sources = prefs.liveSources()
        if (sources.isEmpty()) {
            toast("还没有直播源")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("删除直播源")
            .setItems(sources.map { it.label }.toTypedArray()) { _, which ->
                confirmRemoveLiveSource(sources[which].url)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmRemoveLiveSource(url: String) {
        val dialog = AlertDialog.Builder(this)
            .setTitle("删除这个直播源？")
            .setMessage(url)
            .setPositiveButton("删除") { _, _ ->
                val left = prefs.liveUrls().filter { it != url }
                prefs.saveLiveUrls(left)
                if (prefs.activeLiveUrl == url) prefs.activeLiveUrl = left.firstOrNull().orEmpty()
                resetLiveFilters()
                toast(if (left.isEmpty()) "已删除，没有直播源了" else "已删除")
                if (left.isEmpty()) addLiveDialog() else showLive()
            }
            .setNegativeButton("取消", null)
            .create()
        // 遥控器上 AlertDialog 的按钮默认没有焦点，不主动 requestFocus 的话按 OK 毫无反应，
        // 必须先按一次方向键才能选中 —— 删除这种确认框尤其容易被当成「删不掉」
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
        }
        dialog.show()
    }
    /* ------------------------------------------------- 搜索结果（卡片网格） */

    private var resultGroups: List<Pair<String, List<SearchItem>>> = emptyList()

    /**
     * 搜索结果：和首页同一套海报网格。
     * 同一片名收成一张卡片（多来源在详情页「换源」里切）。
     */
    private fun showResults() {
        currentScreen = "results"
        val visible = if (sourceFilter.isEmpty()) {
            lastResults
        } else {
            lastResults.filter { it.sourceName == sourceFilter }
        }
        resultGroups = visible.groupBy { it.name }.map { (title, items) -> title to items }

        val col = screen()
        col.addView(topBar(
            "搜索结果",
            back = { backFromResults() },
            tail = "${resultGroups.size} 部 · ${visible.size} 条",
        ))

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(chip(
            if (sourceFilter.isEmpty()) "全部来源" else "来源：$sourceFilter",
            active = sourceFilter.isNotEmpty(),
        ) { pickSourceFilter() })
        bar.addView(button("重新搜索") { showHome() })
        col.addView(hScroll(bar))

        if (resultGroups.isEmpty()) {
            col.addView(hintText("没有匹配的结果，换个片名或增加片源试试"))
            setScreen(col)
            return
        }

        val grid = posterGrid(6).apply { setPadding(0, dp(12), 0, 0) }
        grid.adapter = resultsAdapter()
        grid.setOnItemClickListener { _, _, pos, _ ->
            resultGroups.getOrNull(pos)?.let { openDetail(it.second.first(), from = "results") }
        }
        col.addView(grid, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setScreen(col)
        grid.requestFocus()
    }

    /** 来源筛选：多源搜同一部片时，先把结果收窄到一个采集站 */
    private fun pickSourceFilter() {
        val names = listOf("全部来源") + lastResults.map { it.sourceName }.distinct().sorted()
        AlertDialog.Builder(this)
            .setTitle("只看某个采集站的结果")
            .setItems(names.toTypedArray()) { _, which ->
                sourceFilter = if (which == 0) "" else names[which]
                showResults()
            }
            .show()
    }

    private fun resultsAdapter(): BaseAdapter = object : BaseAdapter() {
        override fun getCount() = resultGroups.size
        override fun getItem(position: Int): Any = resultGroups[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val holder = (convertView?.tag as? PosterHolder) ?: buildPoster()
            val group = resultGroups[position]
            val title = group.first
            val items = group.second
            val first = items.first()
            val srcs = items.map { it.sourceName }.distinct()
            // 角标显示「几个来源找得到」，比把来源名塞进标题更省空间
            bindPoster(
                holder,
                first.pic,
                title,
                meta = if (srcs.size > 1) "${srcs.size} 个来源" else srcs.firstOrNull().orEmpty(),
            )
            holder.cell.setOnClickListener { openDetail(first, from = "results") }
            return holder.cell
        }
    }

    /* --------------------------------------------------------------- 搜索页 */

    /** 搜索页热门搜索：按类型缓存，取首页排行榜前 10 条 */
    private val hotSearchTitles = mutableMapOf<String, List<String>>()

    private fun ensureHotSearch() {
        if (hotSearchTitles.size >= 3) return
        scope.launch {
            val specs = listOf("movie" to "热门", "tv" to "热门", "show" to "综艺")
            var changed = false
            for ((type, tag) in specs) {
                if (hotSearchTitles.containsKey(type)) continue
                val items = withContext(Dispatchers.IO) {
                    runCatching { api.douban(type, tag, 0, 10) }.getOrDefault(emptyList())
                }
                hotSearchTitles[type] = items.map { it.title }.filter { it.isNotBlank() }
                changed = true
            }
            // 正在打字时不重建页面（会抢走输入框焦点）；只在搜索框没聚焦时补上热门词
            if (changed && currentScreen == "home" && searchField?.hasFocus() != true && tvKeyboard?.isOpen != true) showHome()
        }
    }

    private fun hotWords(): List<String> = listOf("movie", "tv", "show")
        .flatMap { type -> hotSearchTitles[type].orEmpty().take(5) }
        .distinct()
        .take(14)

    /** 搜索页的输入框：手机遥控打字时要实时写进来 */
    private var searchField: EditText? = null
    private var remoteServer: RemoteServer? = null
    private val REMOTE_PORT = 8766

    private fun remoteUrl(): String {
        val ip = QrAddServer(this) { 0 }.localIp()
        return "http://$ip:$REMOTE_PORT/?t=${prefs.remoteToken}"
    }

    /**
     * 搜索页：左边输入 + 热门 + 最近搜索（都是一点就搜的胶囊），右边一张「手机扫码」卡片。
     *
     * 遥控器打字是电视上最难受的事，所以这一页的主角其实是右边那个二维码：
     * 手机扫一下就能用手机键盘输入、在手机上点选结果和集数，电视同步显示、直接开播。
     */
    private fun showHome() {
        currentScreen = "home"
        val frame = FrameLayout(this)
        frame.setBackgroundColor(Ui.BG)
        val rowRoot = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(48), dp(24), dp(48), dp(24))
        }
        frame.addView(rowRoot, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        /* ---- 左栏 ---- */
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (!isPhone) header.addView(button("返回") { showRecommend() })
        header.addView(TextView(this).apply {
            text = "搜索"
            setTextSize(26f)
            setTextColor(TEXT_COLOR)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            setPadding(dp(14), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val enabledSources = prefs.sources().count { it.enabled }
        header.addView(chip(if (enabledSources == 0) "片源未配置" else "片源 $enabledSources 个") { showSources() })
        col.addView(header)

        val keywordField = field("按 OK 用遥控器输入，或用手机扫右边的二维码", searchDraft, autoIme = false)
        (keywordField as? NoScrollEditText)?.kbSuggest = true
        searchField = keywordField
        // 热门搜索是异步加载的，加载完可能重建这一页；草稿要留住
        keywordField.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchDraft = s?.toString().orEmpty()
            }
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        // 不要全屏输入法：横屏下系统默认把输入法铺满整屏（extract 模式），二维码就看不见了。
        // 关掉以后键盘只占下半屏，右上角的二维码始终露着
        keywordField.imeOptions = EditorInfo.IME_ACTION_SEARCH or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        keywordField.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                doSearch(keywordField.text.toString())
                true
            } else {
                false
            }
        }
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(16), 0, 0)
        }
        searchRow.addView(keywordField, LinearLayout.LayoutParams(0, dp(56), 1f))
        val searchBtn = button("搜索", primary = true) { doSearch(keywordField.text.toString()) }
        var firstChip: View? = null
        searchRow.addView(
            searchBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(56)).apply { leftMargin = dp(10) },
        )
        col.addView(searchRow)

        ensureHotSearch()
        val history = prefs.searchHistory()
        if (history.isNotEmpty()) {
            col.addView(sectionLabel("最近搜索"))
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            history.forEach { kw -> row.addView(chip(kw) { doSearch(kw) }) }
            firstChip = row.getChildAt(0)
            row.addView(chip("清空") { confirmClearSearchHistory() })
            col.addView(hScroll(row))
        }
        val hot = hotWords()
        if (hot.isNotEmpty()) {
            col.addView(sectionLabel("大家在看"))
            // 热门词分两行放：一行十几个词全靠横滚，一屏只看得见前五个
            val half = (hot.size + 1) / 2
            listOf(hot.take(half), hot.drop(half)).filter { it.isNotEmpty() }.forEach { words ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, 0, 0, dp(8))
                }
                words.forEach { w -> row.addView(chip(w) { doSearch(w) }) }
                if (firstChip == null) firstChip = row.getChildAt(0)
                col.addView(hScroll(row))
            }
        }
        if (history.isEmpty() && hot.isEmpty()) {
            col.addView(hintText("输入片名按「搜索」。多源聚合搜索通常要几秒钟。"))
        }
        rowRoot.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))

        /* ---- 右栏：手机扫码 ---- */
        if (!isPhone) {
            val qrCard = phoneQrCard("用手机搜", "扫码后手机打字、点选结果和集数，\n电视同步显示并直接开播")
            rowRoot.addView(qrCard, LinearLayout.LayoutParams(dp(280), ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { leftMargin = dp(36) })
        }

        setScreen(frame, focusFirst = false)
        // 不默认聚焦输入框：一聚焦电视输入法就弹出来，把右边的二维码整个盖住。
        // 有草稿（手机刚输入过）→ 焦点给「搜索」；否则给第一个可点的词；按 ↑ 才进输入框打字
        val initial = if (searchDraft.isNotBlank()) searchBtn else (firstChip ?: searchBtn)
        frame.post { initial.requestFocus() }
    }

    /**
     * 「手机扫码」卡片：搜索页和服务器设置页共用。扫的是同一个遥控网页，
     * 网页会根据电视当前在哪一页，显示搜索或「填写服务器」表单。
     */
    private fun phoneQrCard(title: String, desc: String): LinearLayout {
        val qrCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(22), dp(22), dp(22), dp(18))
            background = Ui.bg(this@MainActivity, Ui.SURFACE, 20, 0, 1, Ui.STROKE)
        }
        qrCard.addView(TextView(this).apply {
            text = title
            setTextSize(19f)
            setTextColor(TEXT_COLOR)
            setTypeface(typeface, Typeface.BOLD)
        })
        qrCard.addView(TextView(this).apply {
            text = desc
            setTextSize(13f)
            setTextColor(Ui.TEXT_DIM)
            gravity = Gravity.CENTER
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(6), 0, dp(14))
        })
        val running = ensureRemoteServer()
        val url = remoteUrl()
        val qrSize = dp(196)
        qrCard.addView(ImageView(this).apply {
            background = Ui.bg(this@MainActivity, 0xFFFFFFFF.toInt(), 12)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            qrBitmap(url, qrSize)?.let { setImageBitmap(it) }
        }, LinearLayout.LayoutParams(qrSize + dp(16), qrSize + dp(16)))
        qrCard.addView(TextView(this).apply {
            text = if (running) url.substringBefore("/?") else "遥控服务没启动（端口被占用），重开 App 试试"
            setTextSize(12f)
            setTextColor(if (running) Ui.TEXT_FAINT else Ui.DANGER)
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        })
        qrCard.addView(TextView(this).apply {
            text = "手机和电视要连同一个路由器"
            setTextSize(12f)
            setTextColor(Ui.TEXT_FAINT)
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
        })
        return qrCard
    }

    /** 清空搜索记录：误按一下就要重新攒，先问一句 */
    private fun confirmClearSearchHistory() {
        AlertDialog.Builder(this)
            .setTitle("清空搜索记录？")
            .setMessage("只会清掉「最近搜索」，观看记录不受影响。")
            .setPositiveButton("清空") { _, _ ->
                prefs.clearSearchHistory()
                showHome()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 当前这一批搜索结果是「从哪进来的」，决定返回键回到搜索页还是首页 */
    private var resultsFrom = "home"

    /** 搜索要用的片源：启用的；打开了「只搜可用源」就再筛一遍（一个都没有时退回全部启用源） */
    private fun searchSources(): List<SourceConfig> {
        val sources = prefs.sources().filter { it.enabled }
        if (!prefs.searchOnlyAvailable) return sources
        val usable = sources.filter { isUsableSource(it) }
        return if (usable.isNotEmpty()) usable else sources
    }

    /** 搜索 + 兜底：豆瓣条目常带「（2023）」「：副标题」，采集站搜不到时再用干净片名试一次 */
    private fun searchBlocking(kw: String, sources: List<SourceConfig>): SearchResult {
        val first = api.search(kw, sources)
        if (first.items.isNotEmpty()) return first
        val cleaned = cleanKeyword(kw)
        return if (cleaned.isNotEmpty() && cleaned != kw) api.search(cleaned, sources) else first
    }

    private fun normTitle(s: String): String = cleanKeyword(s).replace(" ", "").lowercase()

    /**
     * @param autoOpen 从首页海报点进来时为 true：结果里有片名完全一致的，直接打开它的详情，
     *                 省掉「先看一屏搜索结果、再点一次」（返回键仍然会回到结果页）。
     */
    private fun doSearch(keyword: String, autoOpen: Boolean = false) {
        val kw = keyword.trim()
        if (kw.isEmpty()) { toast("请输入片名"); return }
        resultsFrom = if (currentScreen == "home") "home" else "recommend"
        val all = prefs.sources().filter { it.enabled }
        if (all.isEmpty()) { toast("没有启用的片源，去「片源管理」开启或添加"); showSources(); return }
        val sources = searchSources()
        if (prefs.searchOnlyAvailable && sources.size == all.size) {
            toast("暂无「可用且有结果」的源，本次仍搜全部 ${sources.size} 个启用源")
        }
        lastQuery = kw
        runApi("正在搜索「$kw」（${sources.size} 个源，可能需要几秒）…", {
            searchBlocking(kw, sources)
        }, { result ->
            prefs.addSearchHistory(kw)
            lastResults = result.items
            sourceFilter = ""
            val failedNote = if (result.failures > 0) "（${result.failures} 个源无响应）" else ""
            if (result.items.isEmpty()) {
                toast("没有找到「$kw」$failedNote，换个片名或别的源试试")
                if (currentScreen == "home") showHome()
            } else {
                searchDraft = ""
                val exact = if (autoOpen) {
                    result.items.groupBy { it.name }
                        .filter { normTitle(it.key) == normTitle(kw) }
                        .maxByOrNull { it.value.size }
                } else {
                    null
                }
                if (exact != null) {
                    openDetail(exact.value.first(), from = "results")
                } else {
                    toast("找到 ${result.items.size} 个结果$failedNote")
                    showResults()
                }
            }
        })
    }

    /* --------------------------------------------------------------- 浏览片源 */

    /** 当前浏览的采集站 / 分类 / 已加载的片单（返回详情后原样恢复） */
    private var browseSource: SourceConfig? = null
    private var browseClasses: List<CmsClass> = emptyList()
    private var browseClassesFor = ""
    private var browseType = ""
    private val browseItems = ArrayList<SearchItem>()
    private var browsePage = 0
    private var browsePageCount = 1
    private var browseLoading = false
    private var browseError = ""
    private var browseSelection = 0
    private var browseJob: Job? = null
    /** 每次发起加载 +1：被取消的旧请求收尾时不能把新请求的「加载中」状态清掉 */
    private var browseToken = 0
    private var browseGrid: GridView? = null
    private var browseStatus: TextView? = null
    private var browseChips: LinearLayout? = null

    private fun browseSources(): List<SourceConfig> = prefs.sources().filter { it.enabled && !it.isAdult }

    /**
     * 浏览片源：左边是启用的采集站（比如「红牛资源」），右边上方是该站的分类，
     * 下面是海报网格，滚到底自动加载下一页。点海报进详情，返回时回到原来的位置。
     */
    private fun showBrowse() {
        currentScreen = "browse"
        val sources = browseSources()
        val phone = isPhone
        val rowRoot = LinearLayout(this).apply {
            // 手机竖屏：采集站列表放上面（限高），海报网格在下面
            orientation = if (phone) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            setPadding(dp(if (phone) 12 else 40), dp(if (phone) 12 else 22), dp(if (phone) 12 else 40), dp(16))
            setBackgroundColor(Ui.BG)
        }

        /* ---- 左栏：采集站列表 ---- */
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        left.addView(button("返回") { showRecommend() }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)))
        left.addView(TextView(this).apply {
            text = "片源"
            setTextSize(24f)
            setTextColor(TEXT_COLOR)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            setPadding(dp(4), dp(14), 0, dp(8))
        })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (browseSource == null || sources.none { it.url == browseSource?.url }) {
            browseSource = sources.firstOrNull()
            browseItems.clear()
        }
        var activeRow: View? = null
        sources.forEach { src ->
            val active = src.url == browseSource?.url
            val tv = TextView(this).apply {
                text = src.name.ifEmpty { src.url.substringAfter("//").substringBefore('/') }
                setTextSize(16f)
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(dp(16), 0, dp(12), 0)
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = true
                isFocusableInTouchMode = true
                setTextColor(if (active) TEXT_COLOR else Ui.TEXT_DIM)
                if (active) setTypeface(typeface, Typeface.BOLD)
                setOnClickListener { selectBrowseSource(src) }
            }
            applyFocusStyle(
                tv,
                if (active) Ui.SURFACE_HI else Color.TRANSPARENT,
                tv,
                if (active) TEXT_COLOR else Ui.TEXT_DIM,
                Ui.FOCUS,
                focusScale = 1.03f,
                inset = 2,
                focusedText = Ui.BG,
            )
            list.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)))
            if (active) activeRow = tv
        }
        if (sources.isEmpty()) {
            list.addView(hintText("还没有启用的片源"))
        }
        list.addView(button("管理片源") { showSources() }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply { topMargin = dp(12) })
        left.addView(ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(list)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        rowRoot.addView(left, if (phone) {
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(190))
        } else {
            LinearLayout.LayoutParams(dp(210), ViewGroup.LayoutParams.MATCH_PARENT)
        })

        /* ---- 右栏：分类 + 海报网格 ---- */
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(if (phone) 0 else 28), dp(if (phone) 8 else 0), 0, 0)
        }
        val chips = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(4))
        }
        browseChips = chips
        right.addView(hScroll(chips))
        val status = TextView(this).apply {
            setTextSize(13f)
            setTextColor(Ui.TEXT_FAINT)
            setPadding(dp(4), dp(6), 0, dp(4))
        }
        browseStatus = status
        right.addView(status)
        val grid = posterGrid(5).apply { setPadding(0, dp(6), 0, dp(24)) }
        grid.adapter = object : BaseAdapter() {
            override fun getCount() = browseItems.size
            override fun getItem(position: Int): Any = browseItems[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val holder = (convertView?.tag as? PosterHolder) ?: buildPoster()
                val item = browseItems[position]
                bindPoster(holder, item.pic, item.name,
                    meta = listOf(item.year, item.remarks).filter { v -> v.isNotBlank() }.joinToString(" · "))
                return holder.cell
            }
        }
        grid.setOnItemClickListener { _, _, pos, _ ->
            browseItems.getOrNull(pos)?.let {
                browseSelection = pos
                openDetail(it, from = "browse")
            }
        }
        grid.setOnScrollListener(object : android.widget.AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: android.widget.AbsListView, state: Int) = Unit
            override fun onScroll(view: android.widget.AbsListView, first: Int, visible: Int, total: Int) {
                if (total > 0 && first + visible >= total - 6) loadBrowse(more = true)
            }
        })
        grid.setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) {
                browseSelection = pos
                if (pos >= browseItems.size - 10) loadBrowse(more = true)
            }
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) = Unit
        })
        browseGrid = grid
        right.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        rowRoot.addView(right, if (phone) {
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        } else {
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        })

        setScreen(rowRoot, focusFirst = false)
        renderBrowseChips()
        updateBrowseStatus()
        val src = browseSource
        when {
            src == null -> activeRow?.requestFocus() ?: firstFocusable(left)?.requestFocus()
            browseClassesFor != src.url -> {
                loadBrowseClasses(src)
                loadBrowse(more = false)
                (activeRow ?: firstFocusable(left))?.requestFocus()
            }
            browseItems.isEmpty() -> {
                loadBrowse(more = false)
                (activeRow ?: firstFocusable(left))?.requestFocus()
            }
            else -> grid.post {
                // 从详情页返回：焦点回到刚才那张海报
                grid.setSelection(browseSelection.coerceIn(0, browseItems.lastIndex))
                grid.requestFocus()
            }
        }
    }

    private fun selectBrowseSource(src: SourceConfig) {
        if (src.url == browseSource?.url && browseItems.isNotEmpty()) {
            browseGrid?.requestFocus()
            return
        }
        browseSource = src
        browseType = ""
        browseItems.clear()
        browseClasses = emptyList()
        browseClassesFor = ""
        browseSelection = 0
        showBrowse()
    }

    private fun renderBrowseChips() {
        val chips = browseChips ?: return
        chips.removeAllViews()
        val all = listOf(CmsClass("", "全部")) + browseClasses
        all.forEach { c ->
            chips.addView(chip(c.name, active = c.id == browseType) {
                if (c.id != browseType) {
                    browseType = c.id
                    browseItems.clear()
                    browseSelection = 0
                    renderBrowseChips()
                    (browseGrid?.adapter as? BaseAdapter)?.notifyDataSetChanged()
                    loadBrowse(more = false)
                }
            })
        }
    }

    private fun updateBrowseStatus() {
        val st = browseStatus ?: return
        val src = browseSource
        st.text = when {
            src == null -> "没有可浏览的片源：先去「管理片源」添加或启用"
            browseError.isNotEmpty() && browseItems.isEmpty() -> "加载失败：$browseError（换个分类或片源试试）"
            browseLoading && browseItems.isEmpty() -> "正在加载 ${src.name} …"
            browseItems.isEmpty() -> "这个分类下没有内容"
            else -> "${src.name}  ·  已加载 ${browseItems.size} 部  ·  第 $browsePage / $browsePageCount 页" +
                if (browseLoading) "  ·  加载中…" else ""
        }
        st.setTextColor(if (browseError.isNotEmpty() && browseItems.isEmpty()) Ui.DANGER else Ui.TEXT_FAINT)
    }

    private fun loadBrowseClasses(src: SourceConfig) {
        scope.launch {
            val classes = withContext(Dispatchers.IO) { runCatching { api.cmsClasses(src) }.getOrDefault(emptyList()) }
            if (browseSource?.url != src.url) return@launch
            browseClasses = classes
            browseClassesFor = src.url
            if (currentScreen == "browse") renderBrowseChips()
        }
    }

    private fun loadBrowse(more: Boolean) {
        val src = browseSource ?: return
        if (more && (browseLoading || browsePage >= browsePageCount || browseItems.isEmpty())) return
        if (!more) {
            browseJob?.cancel()
            browsePage = 0
            browsePageCount = 1
        }
        val page = browsePage + 1
        val type = browseType
        val token = ++browseToken
        browseLoading = true
        browseError = ""
        updateBrowseStatus()
        browseJob = scope.launch {
            try {
                val res = withContext(Dispatchers.IO) { api.cmsPage(src, type, page) }
                if (browseSource?.url != src.url || browseType != type) return@launch
                val known = browseItems.map { it.vodId }.toHashSet()
                browseItems.addAll(res.items.filter { known.add(it.vodId) })
                browsePage = page
                browsePageCount = maxOf(res.pageCount, page)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                browseError = describe(e)
            } finally {
                if (token == browseToken) browseLoading = false
            }
            if (currentScreen == "browse") {
                (browseGrid?.adapter as? BaseAdapter)?.notifyDataSetChanged()
                updateBrowseStatus()
            }
        }
    }

    /* --------------------------------------------------------------- 红果短剧 */

    /** 上游核心初始化是否成功（读 assets 配置失败时整个入口给出提示，不让 App 崩） */
    private var hongguoReady = false
    /** 当前页签：Hongguo.CATEGORIES 里的 id（hot / latest / c:… / t:…）或 search */
    private var hgTab = "rank:hot-drama"
    private val hgItems = ArrayList<Hongguo.Card>()
    private var hgNext = 0
    private var hgHasMore = true
    private var hgLoading = false
    private var hgError = ""
    private var hgQuery = ""
    private var hgSelection = 0
    private var hgToken = 0
    private var hgJob: Job? = null
    /** 海报区：纵向滚动容器里一行一行放可聚焦的海报卡（不用 GridView：它的行高不齐时滚动会错位，鼠标滚轮也不稳） */
    private var hgScroll: ScrollView? = null
    private var hgRows: LinearLayout? = null
    private var hgCards = ArrayList<View>()
    private var hgColumns = 6
    private var hgStatus: TextView? = null

    /**
     * 红果短剧页：左栏是页签（最热 / 最新 / 搜索），右栏是海报网格，滚到底自动续页。
     * 点海报进 ZYTV 原来的详情页（选集、续播、收藏都和其它片源一样），返回时回到原来那张海报。
     */
    private fun showHongguo() {
        currentScreen = "hongguo"
        // 手机竖屏：左栏改成顶部一行（返回 + 页签），海报区在下面占满
        val phone = isPhone
        val rowRoot = LinearLayout(this).apply {
            orientation = if (phone) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            setPadding(dp(if (phone) 12 else 40), dp(if (phone) 12 else 22), dp(if (phone) 12 else 40), dp(16))
            setBackgroundColor(Ui.BG)
        }

        /* ---- 左栏：页签 ---- */
        val left = LinearLayout(this).apply {
            orientation = if (phone) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            gravity = if (phone) Gravity.CENTER_VERTICAL else Gravity.NO_GRAVITY
        }
        // 手机上有底部 Tab，不需要返回按钮
        if (!phone) left.addView(button("返回") { showRecommend() }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)))
        if (!phone) left.addView(TextView(this).apply {
            text = "红果短剧"
            setTextSize(24f)
            setTextColor(TEXT_COLOR)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            setPadding(dp(4), dp(14), 0, dp(8))
        })
        var activeRow: View? = null
        // 分类页签：精选（最热 / 最新 / 收藏 / 完结 / 男频 / 女频）· 体裁（漫剧 / AI 短剧）· 题材（25 个）· 搜索
        fun tabView(id: String, label: String): TextView {
            val active = id == hgTab
            val tv = TextView(this).apply {
                text = label
                setTextSize(if (phone) 15f else 16f)
                isSingleLine = true
                setPadding(dp(if (phone) 12 else 16), 0, dp(12), 0)
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = true
                isFocusableInTouchMode = true
                setTextColor(if (active) TEXT_COLOR else Ui.TEXT_DIM)
                if (active) setTypeface(typeface, Typeface.BOLD)
                setOnClickListener { selectHongguoTab(id) }
            }
            applyFocusStyle(
                tv,
                if (active) Ui.SURFACE_HI else Color.TRANSPARENT,
                tv,
                if (active) TEXT_COLOR else Ui.TEXT_DIM,
                Ui.FOCUS,
                focusScale = 1.03f,
                inset = 2,
                focusedText = Ui.BG,
            )
            if (active) activeRow = tv
            return tv
        }
        fun groupLabel(text: String): TextView = TextView(this).apply {
            this.text = text
            setTextSize(12f)
            setTextColor(Ui.TEXT_FAINT)
            setPadding(dp(if (phone) 8 else 16), dp(if (phone) 0 else 12), dp(4), dp(4))
            gravity = Gravity.CENTER_VERTICAL
        }
        val groups = Hongguo.tabs().groupBy { it.group }
        val accountLabel = if (HongguoAccount.loggedIn) "👤 " + HongguoAccount.nickname.ifEmpty { "红果账号" } else "登录红果账号"
        if (phone) {
            // 手机：两行横向滑动 —— 第一行精选 + 体裁 + 搜索，第二行题材
            val row1 = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            // 第一行：榜单 + 精选 + 体裁（榜单放最前面）
            (groups["榜单"].orEmpty() + groups["精选"].orEmpty() + groups["体裁"].orEmpty()).forEach { c ->
                row1.addView(tabView(c.id, c.name), LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)).apply { leftMargin = dp(2) })
            }
            row1.addView(tabView("search", "搜索"), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)).apply { leftMargin = dp(2) })
            row1.addView(tabView("account", accountLabel), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)).apply { leftMargin = dp(2) })
            val row2 = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            if (groups["我的"].orEmpty().isNotEmpty()) {
                row2.addView(groupLabel("我的"))
                groups["我的"].orEmpty().forEach { c ->
                    row2.addView(tabView(c.id, c.name), LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)).apply { leftMargin = dp(2) })
                }
            }
            row2.addView(groupLabel("题材"))
            groups["题材"].orEmpty().forEach { c ->
                row2.addView(tabView(c.id, c.name), LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)).apply { leftMargin = dp(2) })
            }
            left.orientation = LinearLayout.VERTICAL
            left.addView(hScroll(row1))
            left.addView(hScroll(row2))
            rowRoot.addView(left)
        } else {
            // 电视：左栏分组竖排，放不下就上下滚
            val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            // 榜单放最前面，搜索跟在榜单后面
            for ((g, cats) in groups) {
                if (g == "精选") {
                    // 没登录：榜单下面放一个「登录红果账号」入口
                    if (!HongguoAccount.loggedIn) {
                        list.addView(groupLabel("我的"))
                        list.addView(tabView("account", accountLabel), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)))
                    }
                    list.addView(tabView("search", "搜索"), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)))
                }
                list.addView(groupLabel(g))
                if (g == "我的") list.addView(tabView("account", accountLabel), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)))
                cats.forEach { c ->
                    list.addView(tabView(c.id, c.name), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)))
                }
            }
            left.addView(ScrollView(this).apply {
                isVerticalScrollBarEnabled = false
                addView(list)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            rowRoot.addView(left, LinearLayout.LayoutParams(dp(190), ViewGroup.LayoutParams.MATCH_PARENT))
        }

        /* ---- 右栏：（搜索框）+ 状态 + 海报网格 ---- */
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(if (phone) 0 else 28), dp(if (phone) 8 else 0), 0, 0)
        }
        // 账号页签：扫码登录 / 账号信息，不显示海报网格
        if (hgTab == "account") {
            right.addView(hongguoAccountPanel(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            rowRoot.addView(right, if (phone) {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            } else {
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            })
            setScreen(rowRoot, focusFirst = false)
            activeRow?.requestFocus()
            return
        }
        var hgSearchBtn: View? = null
        var hgField: EditText? = null
        if (hgTab == "search") {
            val kw = field("按 OK 输入剧名", hgQuery, autoIme = false)
            (kw as? NoScrollEditText)?.kbSuggest = true
            kw.imeOptions = EditorInfo.IME_ACTION_SEARCH or
                EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            kw.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    submitHongguoSearch(kw.text.toString())
                    true
                } else {
                    false
                }
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(kw, LinearLayout.LayoutParams(0, dp(56), 1f))
            val btn = button("搜索", primary = true) { submitHongguoSearch(kw.text.toString()) }
            row.addView(btn, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(56)).apply { leftMargin = dp(10) })
            right.addView(row)
            hgSearchBtn = btn
            hgField = kw
        }
        val status = TextView(this).apply {
            setTextSize(13f)
            setTextColor(Ui.TEXT_FAINT)
            setPadding(dp(4), dp(6), 0, dp(4))
        }
        hgStatus = status
        right.addView(status)
        // 每行几张：右栏宽度 ÷（海报 132dp + 间距 22dp）
        val dm = resources.displayMetrics
        val rightDp = dm.widthPixels / dm.density - (if (phone) 40f else 80f + 190f + 28f)
        hgColumns = ((rightDp + 22f) / 154f).toInt().coerceIn(3, 12)
        val rowsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(8), dp(8), dp(8), dp(40))
        }
        val sc = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFocusable = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            addView(rowsBox)
        }
        // 滚到离底部不到两行时续页（鼠标滚轮、触屏拖动都走这里）
        sc.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            if (currentScreen == "hongguo" && scrollY + sc.height >= rowsBox.height - dp(520)) loadHongguo(more = true)
        }
        hgScroll = sc
        hgRows = rowsBox
        hgCards = ArrayList()
        right.addView(sc, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        rowRoot.addView(right, if (phone) {
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        } else {
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        })

        setScreen(rowRoot, focusFirst = false)
        updateHongguoStatus()
        when {
            !hongguoReady -> activeRow?.requestFocus()
            hgItems.isNotEmpty() -> {
                appendHongguoCards()
                sc.post {
                    // 从详情页返回：焦点回到刚才那张海报，并把它所在的行滚进来
                    val card = hgCards.getOrNull(hgSelection.coerceIn(0, hgCards.lastIndex))
                    card?.requestFocus()
                    (card?.parent as? View)?.let { row -> sc.scrollTo(0, (row.top - dp(40)).coerceAtLeast(0)) }
                }
            }
            hgTab == "search" -> {
                if (hgQuery.isNotBlank() && !hgLoading) loadHongguo(more = false)
                // 不默认聚焦输入框：一聚焦电视输入法就会弹出来
                (if (hgQuery.isBlank()) hgField else hgSearchBtn)?.let { v -> rowRoot.post { v.requestFocus() } }
            }
            else -> {
                loadHongguo(more = false)
                activeRow?.requestFocus()
            }
        }
    }

    /* ---- 红果账号：扫码登录 / 账号信息 ---- */

    private var hgLoginJob: Job? = null

    private fun hongguoAccountPanel(): View {
        val phone = isPhone
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(if (phone) 4 else 8), dp(if (phone) 16 else 8), dp(8), dp(8))
        }
        fun line(text: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
            this.text = text
            setTextSize(size)
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(4), 0, dp(4))
        }
        if (HongguoAccount.loggedIn) {
            hgLoginJob?.cancel()
            val head = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val face = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = Ui.bg(this@MainActivity, Ui.SURFACE_HI, Ui.R_PILL)
            }
            roundClip(face, 36)
            val url = HongguoAccount.avatar
            if (url.isNotEmpty()) {
                face.tag = url
                imageLoader.load(url, dp(72), dp(72)) { bmp -> if (face.tag == url && bmp != null) face.setImageBitmap(bmp) }
            }
            head.addView(face, LinearLayout.LayoutParams(dp(72), dp(72)))
            val names = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), 0, 0, 0)
            }
            names.addView(line(HongguoAccount.nickname.ifEmpty { "红果用户" }, 24f, TEXT_COLOR, bold = true))
            val stats = line(if (HongguoAccount.userId.isNotEmpty()) "ID ${HongguoAccount.userId}" else "", 14f, Ui.TEXT_DIM)
            names.addView(stats)
            head.addView(names)
            panel.addView(head)
            scope.launch {
                val st = withContext(Dispatchers.IO) { runCatching { HongguoAccount.stats() }.getOrNull() } ?: return@launch
                stats.text = listOf(
                    st.follows?.let { "关注 $it" }, st.fans?.let { "粉丝 $it" }, st.likes?.let { "获赞 $it" },
                    HongguoAccount.userId.takeIf { it.isNotEmpty() }?.let { "ID $it" },
                ).filterNotNull().joinToString("  ·  ")
            }
            panel.addView(line(
                "已登录红果短剧：电视上的观看进度、收藏和追剧都会同步到红果账号；" +
                    "左边「我的」里有追剧、观看记录（手机和电视上看过的）、点赞、预约；「猜你喜欢」按你的账号推荐。",
                15f, Ui.TEXT_DIM,
            ).apply { setPadding(0, dp(16), 0, dp(20)) })
            panel.addView(button("退出登录") {
                AlertDialog.Builder(this)
                    .setTitle("退出红果账号？")
                    .setMessage("只清掉这台设备上的登录态，本机的「最近播放」和追剧不受影响。")
                    .setPositiveButton("退出") { _, _ ->
                        HongguoAccount.logout()
                        toast("已退出红果账号")
                        hgItems.clear()
                        if (currentScreen == "hongguo") showHongguo()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(52)))
            return ScrollView(this).apply {
                isVerticalScrollBarEnabled = false
                addView(panel)
            }
        }

        panel.addView(line("扫码登录红果短剧", 24f, TEXT_COLOR, bold = true))
        val body = LinearLayout(this).apply {
            orientation = if (phone) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = if (phone) Gravity.CENTER_HORIZONTAL else Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        val qrSize = dp(if (phone) 200 else 240)
        val qrBox = FrameLayout(this).apply {
            background = Ui.bg(this@MainActivity, 0xFFFFFFFF.toInt(), Ui.R_CARD)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        val qrImg = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        qrBox.addView(qrImg, FrameLayout.LayoutParams(qrSize, qrSize))
        body.addView(qrBox)
        val side = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(if (phone) 0 else 28), dp(if (phone) 14 else 0), 0, 0)
        }
        val state = line("正在获取二维码…", 17f, TEXT_COLOR, bold = true)
        side.addView(state)
        side.addView(line("1. 打开手机上的红果短剧 App\n2. 用 App 里的「扫一扫」扫左边的二维码\n3. 在手机上确认登录", 15f, Ui.TEXT_DIM))
        side.addView(line(
            "登录后：电视上的观看进度、收藏和追剧会同步到红果账号；也能看到手机上的追剧、观看记录、点赞、预约，「猜你喜欢」按账号推荐。凭证只存在本机。" +
                "第一次登录的手机号要先在官方红果 App 里登录过一次。",
            13f, Ui.TEXT_FAINT,
        ).apply { setPadding(0, dp(10), 0, dp(14)) })
        side.addView(button("刷新二维码") { startHongguoLogin(qrImg, state) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)))
        body.addView(side, LinearLayout.LayoutParams(
            if (phone) ViewGroup.LayoutParams.MATCH_PARENT else 0, ViewGroup.LayoutParams.WRAP_CONTENT,
            if (phone) 0f else 1f,
        ))
        panel.addView(body)
        startHongguoLogin(qrImg, state)
        return ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(panel)
        }
    }

    /** 取二维码并每 2 秒问一次；离开账号页签就停 */
    private fun startHongguoLogin(qrImg: ImageView, state: TextView) {
        hgLoginJob?.cancel()
        hgLoginJob = scope.launch {
            try {
                state.text = "正在获取二维码…"
                state.setTextColor(TEXT_COLOR)
                qrImg.alpha = 1f
                val (bmp, seconds) = withContext(Dispatchers.IO) { HongguoAccount.startQr() }
                qrImg.setImageBitmap(bmp)
                state.text = "等待扫码…（二维码 ${if (seconds > 0) "${seconds / 60} 分钟" else "几分钟"}内有效）"
                while (currentScreen == "hongguo" && hgTab == "account") {
                    kotlinx.coroutines.delay(2_000L)
                    if (currentScreen != "hongguo" || hgTab != "account") break
                    state.text = "等待扫码…"
                    val done = withContext(Dispatchers.IO) { HongguoAccount.pollQr() }
                    if (done) {
                        toast("红果登录成功" + HongguoAccount.nickname.let { if (it.isNotEmpty()) "：$it" else "" })
                        hgTab = "my:fav"
                        hgItems.clear()
                        hgNext = 0
                        hgHasMore = true
                        hgError = ""
                        hgSelection = 0
                        showHongguo()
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
                qrImg.alpha = 0.25f
            }
        }
    }

    private fun selectHongguoTab(id: String) {
        if (id == hgTab) {
            if (hgItems.isNotEmpty()) hgCards.getOrNull(0)?.requestFocus()
            return
        }
        hgJob?.cancel()
        hgTab = id
        hgItems.clear()
        hgNext = 0
        hgHasMore = true
        hgLoading = false
        hgError = ""
        hgSelection = 0
        showHongguo()
    }

    private fun submitHongguoSearch(raw: String) {
        val q = raw.trim()
        if (q.isEmpty()) {
            toast("先输入剧名")
            return
        }
        (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(root.windowToken, 0)
        hgQuery = q
        hgItems.clear()
        hgSelection = 0
        resetHongguoCards()
        loadHongguo(more = false)
    }

    private fun updateHongguoStatus() {
        val st = hgStatus ?: return
        val label = when (hgTab) {
            "hot" -> "最热短剧"
            "latest" -> "最新上架"
            "search" -> if (hgQuery.isBlank()) "搜索" else "搜索「$hgQuery」"
            else -> Hongguo.category(hgTab)?.let { c -> if (c.group == "题材") "题材 · ${c.name}" else c.name } ?: "短剧"
        }
        st.text = when {
            !hongguoReady -> "红果模块初始化失败：重新安装一次 ZYTV 试试"
            hgTab == "search" && hgQuery.isBlank() -> "输入剧名后按「搜索」"
            hgError.isNotEmpty() && hgItems.isEmpty() -> "加载失败：$hgError（按左栏页签重试）"
            hgLoading && hgItems.isEmpty() -> "正在加载$label…"
            hgItems.isEmpty() -> if (hgTab == "search") "没有搜到相关短剧" else "暂时没有内容"
            else -> "$label  ·  已加载 ${hgItems.size} 部" + when {
                hgLoading -> "  ·  加载中…"
                !hgHasMore -> "  ·  到底了"
                else -> ""
            }
        }
        st.setTextColor(if (hgError.isNotEmpty() && hgItems.isEmpty()) Ui.DANGER else Ui.TEXT_FAINT)
    }

    private fun loadHongguo(more: Boolean) {
        if (!hongguoReady) return
        if (hgTab == "account") return
        if (hgTab == "search" && hgQuery.isBlank()) return
        if (more && (hgLoading || !hgHasMore || hgItems.isEmpty())) return
        if (!more) {
            hgJob?.cancel()
            hgNext = 0
            hgHasMore = true
        }
        val tab = hgTab
        val query = hgQuery
        val offset = hgNext
        val seen = hgItems.map { it.id }
        val token = ++hgToken
        hgLoading = true
        hgError = ""
        updateHongguoStatus()
        hgJob = scope.launch {
            try {
                val page = withContext(Dispatchers.IO) {
                    if (tab == "search") {
                        Hongguo.search(query, offset)
                    } else {
                        Hongguo.browse(Hongguo.category(tab) ?: Hongguo.CATEGORIES.first(), offset, seen)
                    }
                }
                if (hgTab != tab || hgQuery != query) return@launch
                if (!more) {
                    hgItems.clear()
                    resetHongguoCards()
                }
                val known = hgItems.map { it.id }.toHashSet()
                hgItems.addAll(page.items.filter { known.add(it.id) })
                hgNext = page.next
                hgHasMore = page.hasMore
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                hgError = Hongguo.readableFailure(e, "加载")
            } finally {
                if (token == hgToken) hgLoading = false
            }
            if (currentScreen == "hongguo") {
                val firstLoad = hgCards.isEmpty()
                appendHongguoCards()
                updateHongguoStatus()
                // 第一页到了而焦点还停在左栏：不抢焦点，用户按右键就进海报区
                if (firstLoad && root.findFocus() == null) hgCards.getOrNull(0)?.requestFocus()
            }
        }
    }

    private fun resetHongguoCards() {
        hgRows?.removeAllViews()
        hgCards.clear()
    }

    /** 把还没画出来的海报补到网格末尾（续页时只追加，不重建，焦点和滚动位置都不动） */
    private fun appendHongguoCards() {
        val rows = hgRows ?: return
        val cols = hgColumns
        for (i in hgCards.size until hgItems.size) {
            val c = hgItems[i]
            var row = if (i % cols == 0) null else rows.getChildAt(rows.childCount - 1) as? LinearLayout
            if (row == null) {
                row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    clipChildren = false
                    clipToPadding = false
                    setPadding(0, dp(14), 0, dp(10))
                }
                rows.addView(row)
            }
            val index = i
            val card = posterCard(
                cover = c.cover,
                title = c.title,
                // 榜单：「7139万热度 · 全 24 集」；预约榜：预计上线时间
                sub = when {
                    c.upcoming.isNotEmpty() -> c.upcoming
                    else -> listOf(c.heat, if (c.episodeCount > 0) "全 ${c.episodeCount} 集" else "")
                        .filter { it.isNotEmpty() }.joinToString(" · ")
                },
                badge = when {
                    c.upcoming.isNotEmpty() -> "预约"
                    c.rank > 0 -> "No.${c.rank}"
                    else -> ""
                },
                onFocus = {
                    hgSelection = index
                    // 焦点走到倒数两行：提前续页
                    if (index >= hgItems.size - cols * 2) loadHongguo(more = true)
                },
                onClick = {
                    hgSelection = index
                    if (c.upcoming.isNotEmpty()) {
                        toast("《${c.title}》还没上线：${c.upcoming}")
                    } else {
                        openDetail(Hongguo.toSearchItem(c), from = "hongguo")
                    }
                },
            )
            row.addView(card)
            hgCards.add(card)
        }
    }

    /* --------------------------------------------------------------- 哔哩哔哩 */
    //
    // 样式和功能参考 Apple TV 上的 Miao Project：
    //   · 顶部居中一条胶囊页签：推荐 / 热门 / 番剧 / 排行榜 / 动态 / 直播 / 我的 / 搜索
    //   · 视频卡：16:9 封面，封面底部压暗写时长 · 观看 · 弹幕；下面 UP 主头像 + 标题 + 「UP 主 · 日期」
    //   · 点视频进详情页（标题 / UP 主 + 关注 / 数据 / 简介 / 播放 点赞 投币 收藏 / 分 P / 标签 / 推荐视频）
    //   · 番剧：竖版海报 + 简介 + 「看到第几话」；点进去选集播放、追番
    //   · 动态：顶部一排正在直播的关注主播（头像 + LIVE），下面是关注的人发的视频
    //   · 我的：头像 / 等级 / 大会员 / 硬币 动态 关注 粉丝，历史 / 稍后再看 / 收藏 / 追番 / 设置 / 切换账号 / 登出
    //   · 多账号（最多 5 个）：进 B 站时有多个账号就先问「谁在观看？」

    /** 顶部页签 */
    private var blTab = "rcmd"
    /** 有子页签的页签（番剧 / 排行榜 / 直播 / 我的）当前选的那个 */
    private val blSub = HashMap<String, String>()
    private val blItems = ArrayList<Bili.Video>()
    private var blNext = 0
    private var blHasMore = true
    private var blLoading = false
    private var blError = ""
    private var blQuery = ""
    /** 搜索类型：video / media_bangumi / media_ft / live */
    private var blSearchKind = "video"
    private var blSelection = 0
    private var blToken = 0
    private var blJob: Job? = null
    private var blRows: LinearLayout? = null
    private var blCards = ArrayList<View>()
    private var blColumns = 4
    /** 卡片之间的横向间距（dp） */
    private var blGap = 28
    private var blCardW = 200
    private var blStatus: TextView? = null
    /** 已加载的列表是哪一个（页签 + 子页签 + 搜索词）；变了就重新加载 */
    private var blLoadedKey = ""
    private var blLoginJob: Job? = null
    /** 本次启动是否已经核对过 B 站登录态（过期了要提示重新扫码） */
    private var blUserChecked = false
    private var blFavLoading = false
    /** 本次启动是否已经问过「谁在观看？」 */
    private var blPickerShown = false
    /** 「我的」里正在添加新账号（已登录也显示扫码） */
    private var blAdding = false
    /** 从设置页的「账号」进来：返回 / 登录成功后都回到设置页 */
    private var blFromSetup = false
    private var blStat: Bili.UserStat? = null
    private var blHot: List<String>? = null
    private var blLiveUps: List<Bili.Video>? = null
    private var blPlayJob: Job? = null
    /** 详情页栈：从详情页点推荐视频会一层层往里进，返回时一层层退 */
    private val blVideoStack = ArrayList<String>()
    private var blVideoJob: Job? = null
    /** 详情页 / 番剧页退回到哪个页面（从「最近播放」进来的回最近播放） */
    private var blBackTo = "bili"

    private val BL_PINK = 0xFFFB7299.toInt()

    private fun blSubOf(tab: String): String = blSub[tab] ?: when (tab) {
        "pgc" -> if (Bili.loggedIn) "pgcf1" else "pgc1"
        "rank" -> "rank"
        "live" -> "live"
        "me" -> "hist"
        else -> ""
    }

    /** 当前列表的接口 id */
    private fun blListId(): String = when (blTab) {
        "pgc", "rank", "live", "me" -> blSubOf(blTab)
        else -> blTab
    }

    private fun blListKey(): String = blTab + "|" + blListId() + "|" + blQuery + "|" + blSearchKind + "|" + Bili.userMid

    private fun blResetList() {
        blJob?.cancel()
        blItems.clear()
        blNext = 0
        blHasMore = true
        blLoading = false
        blError = ""
        blSelection = 0
        blLoadedKey = ""
    }

    /** B 站主页 */
    private fun showBili() {
        Bili.init(this)
        // 有多个账号：本次启动第一次进来先问「谁在观看？」
        if (!blPickerShown && Bili.accounts().size > 1) {
            blPickerShown = true
            showBiliAccounts()
            return
        }
        blPickerShown = true
        currentScreen = "bili"
        blVideoStack.clear()
        val phone = isPhone
        checkBiliAccount()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(if (phone) 10 else 48), dp(if (phone) 10 else 20), dp(if (phone) 10 else 48), 0)
            setBackgroundColor(Ui.BG)
        }

        /* ---- 顶部胶囊页签 ---- */
        val tabs = listOf(
            "rcmd" to "推荐", "popular" to "热门", "pgc" to "番剧", "rank" to "排行榜",
            "dyn" to "动态", "live" to "直播", "me" to (if (Bili.loggedIn) "我的" else "登录"), "search" to "🔍",
        )
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = Ui.bg(this@MainActivity, 0xFF1C1C22.toInt(), Ui.R_PILL)
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        var activeTab: View? = null
        tabs.forEach { (id, label) ->
            val tv = blPillTab(label, id == blTab, big = true) { selectBiliTab(id) }
            if (id == blTab) activeTab = tv
            // 页签之间留 4dp：聚焦放大时不和旁边的胶囊贴在一起
            pill.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(if (phone) 42 else 52)).apply {
                if (pill.childCount > 0) leftMargin = dp(4)
            })
        }
        // 导航条始终居中；放不下时（窄屏手机）在居中的滚动框里左右滑
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(if (phone) 4 else 8), 0, dp(4))
        }
        topRow.addView(hScroll(pill), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(topRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        /* ---- 「我的」没登录 / 正在添加账号：扫码页 ---- */
        if (blTab == "me" && (!Bili.loggedIn || blAdding)) {
            root.addView(biliLoginPanel(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            setScreen(root, focusFirst = false)
            activeTab?.requestFocus()
            return
        }

        val dm = resources.displayMetrics
        val screenDp = dm.widthPixels / dm.density
        var contentDp = screenDp - (if (phone) 20f else 96f)

        val body = LinearLayout(this).apply {
            orientation = if (blTab == "me" && !phone) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        }
        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        /* ---- 「我的」：左边个人信息 + 菜单 ---- */
        if (blTab == "me") {
            if (phone) {
                body.addView(biliProfileHeader(compact = true))
            } else {
                val side = biliProfileHeader(compact = false)
                body.addView(ScrollView(this).apply {
                    isVerticalScrollBarEnabled = false
                    addView(side)
                }, LinearLayout.LayoutParams(dp(280), ViewGroup.LayoutParams.MATCH_PARENT))
                contentDp -= 280f + 32f
                right.setPadding(dp(32), 0, 0, 0)
            }
        }

        /* ---- 子页签（番剧 / 排行榜 / 直播 / 收藏夹）---- */
        val subs: List<Pair<String, String>> = when (blTab) {
            "pgc" -> Bili.PGC_CATEGORIES.filter { Bili.loggedIn || !it.id.startsWith("pgcf") }.map { it.id to it.name }
            "rank" -> listOf("rank" to "全站") + Bili.CATEGORIES.filter { it.group == "分区" }.map { it.id to it.name }
            "live" -> Bili.LIVE_CATEGORIES.filter { Bili.loggedIn || it.id != "livefollow" }.map { it.id to it.name }
            "me" -> if (phone) blMeMenu().filter { it.first.isNotEmpty() } else emptyList()
            else -> emptyList()
        }
        var activeSub: View? = null
        if (subs.isNotEmpty()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val cur = blSubOf(blTab)
            subs.forEach { (id, label) ->
                val active = id == cur || (id == "fav" && cur.startsWith("fav:"))
                val chip = blPillTab(label, active, big = false) { selectBiliSub(id) }
                if (active) activeSub = chip
                row.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply { rightMargin = dp(6) })
            }
            right.addView(hScroll(row), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            })
        }
        // 收藏夹：再一行列出各个收藏夹
        if (blTab == "me" && blSubOf("me").startsWith("fav")) {
            val folders = Bili.favFolders.orEmpty()
            if (folders.isNotEmpty()) {
                if (blSubOf("me") == "fav") blSub["me"] = "fav:${folders.first().id}"
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                folders.forEach { f ->
                    val id = "fav:${f.id}"
                    val chip = blPillTab("${f.title} ${f.count}", id == blSubOf("me"), big = false) {
                        blSub["me"] = id
                        blResetList()
                        showBili()
                    }
                    row.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply { rightMargin = dp(6) })
                }
                right.addView(hScroll(row), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(8)
                })
            }
        }

        /* ---- 搜索栏 ---- */
        var searchField: EditText? = null
        if (blTab == "search") right.addView(biliSearchBar { searchField = it })

        val status = TextView(this).apply {
            setTextSize(13f)
            setTextColor(Ui.TEXT_FAINT)
            setPadding(dp(4), dp(10), 0, dp(2))
        }
        blStatus = status
        right.addView(status)

        /* ---- 网格 ---- */
        val seasons = blIsSeasonList()
        // 视频一行 4 列（电视、平板、横屏都是 4 列；只有竖屏手机窄到放不下时 2 列），卡片宽度按右栏宽度排满
        blColumns = if (seasons) {
            when {
                contentDp >= 900f -> 3
                contentDp >= 560f -> 2
                else -> 1
            }
        } else {
            if (!phone || contentDp >= 520f) 4 else 2
        }
        val gap = if (seasons) 24f else if (contentDp >= 700f) 28f else 16f
        blGap = gap.toInt()
        blCardW = ((contentDp - 16f + gap) / blColumns - gap).toInt().coerceAtLeast(80)
        val rowsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(8), dp(4), dp(8), dp(48))
        }
        val sc = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFocusable = false
            clipChildren = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            addView(rowsBox)
        }
        sc.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            if (currentScreen == "bili" && scrollY + sc.height >= rowsBox.height - dp(420)) loadBili(more = true)
        }
        blRows = rowsBox
        blCards = ArrayList()
        // 搜索还没输入：热搜 + 搜索历史
        if (blTab == "search" && blQuery.isBlank()) rowsBox.addView(biliSearchHome())
        // 动态：顶部一排正在直播的关注主播
        if (blTab == "dyn" && Bili.loggedIn) rowsBox.addView(biliLiveUpsRow())
        right.addView(sc, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        body.addView(right, if (blTab == "me" && !phone) {
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        } else {
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        })
        root.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setScreen(root, focusFirst = false)

        val needLogin = (blTab == "dyn" || blListId().startsWith("pgcf") || blListId() == "livefollow") && !Bili.loggedIn
        when {
            needLogin -> {
                blStatus?.text = "这里需要先登录 B 站：点上面的「登录」扫码"
                activeTab?.requestFocus()
            }
            blTab == "search" && blQuery.isBlank() -> {
                blStatus?.text = ""
                root.post { (searchField ?: activeTab)?.requestFocus() }
            }
            blItems.isNotEmpty() && blLoadedKey == blListKey() -> {
                updateBiliStatus()
                appendBiliCards()
                sc.post {
                    val card = blCards.getOrNull(blSelection.coerceIn(0, blCards.lastIndex))
                    card?.requestFocus()
                    (card?.parent as? View)?.let { row -> sc.scrollTo(0, (row.top - dp(40)).coerceAtLeast(0)) }
                }
            }
            else -> {
                blResetList()
                loadBili(more = false)
                (activeSub ?: activeTab)?.requestFocus()
            }
        }
    }

    /** 胶囊页签：选中的白底黑字，焦点橙色反白 */
    private fun blPillTab(label: String, active: Boolean, big: Boolean, bg: Int? = null, onClick: () -> Unit): TextView {
        val tv = TextView(this).apply {
            text = label
            setTextSize(if (big) (if (isPhone) 16f else 20f) else 14f)
            isSingleLine = true
            gravity = Gravity.CENTER
            setPadding(dp(if (big) (if (isPhone) 18 else 28) else 14), 0, dp(if (big) (if (isPhone) 18 else 28) else 14), 0)
            isFocusable = true
            isFocusableInTouchMode = true
            if (active) setTypeface(typeface, Typeface.BOLD)
            setOnClickListener { onClick() }
        }
        applyFocusStyle(
            tv,
            if (active) 0xFFE8E8EC.toInt() else bg ?: Color.TRANSPARENT,
            tv,
            if (active) 0xFF111114.toInt() else Ui.TEXT_DIM,
            ACCENT,
            // 放大不能超出外面那条的内边距（6dp），否则会顶到外框
            focusScale = if (big) 1.04f else 1.05f,
            inset = 0,
            radiusDp = Ui.R_PILL,
            focusedText = INK,
        )
        return tv
    }

    private fun selectBiliTab(id: String) {
        if (id == blTab && blLoadedKey == blListKey() && blItems.isNotEmpty()) {
            blCards.getOrNull(0)?.requestFocus()
            return
        }
        blTab = id
        blAdding = false
        blResetList()
        showBili()
    }

    private fun selectBiliSub(id: String) {
        when (id) {
            "accounts" -> { showBiliAccounts(); return }
            "settings" -> { showBiliSettings(); return }
            "logout" -> { confirmBiliLogout(); return }
        }
        blSub[blTab] = id
        blResetList()
        showBili()
    }

    private fun blIsSeasonList(): Boolean = blListId().startsWith("pgc") ||
        (blTab == "search" && (blSearchKind == "media_bangumi" || blSearchKind == "media_ft"))

    /* ---- 列表加载 ---- */

    private fun updateBiliStatus() {
        val st = blStatus ?: return
        val isLive = blListId().let { it == "live" || it == "livefollow" || it.startsWith("la") } || (blTab == "search" && blSearchKind == "live")
        st.text = when {
            blError.isNotEmpty() && blItems.isEmpty() -> "加载失败：$blError（按上面的页签重试）"
            blLoading && blItems.isEmpty() -> "正在加载…"
            blItems.isEmpty() -> when {
                blTab == "search" -> "没有搜到相关内容"
                blListId() == "livefollow" -> "关注的主播现在都没在直播"
                blListId().startsWith("fav") -> "这个收藏夹是空的"
                else -> "暂时没有内容"
            }
            else -> "${blItems.size} " + (if (isLive) "个直播间  ·  播放时左右键换台" else if (blIsSeasonList()) "部" else "个视频  ·  长按直接播放") + when {
                blLoading -> "  ·  加载中…"
                !blHasMore -> "  ·  到底了"
                else -> ""
            }
        }
        st.setTextColor(if (blError.isNotEmpty() && blItems.isEmpty()) Ui.DANGER else Ui.TEXT_FAINT)
    }

    private fun loadBili(more: Boolean) {
        if (blTab == "me" && (!Bili.loggedIn || blAdding)) return
        if (blTab == "search" && blQuery.isBlank()) return
        if (blTab == "me" && blListId() == "fav") return
        if (more && (blLoading || !blHasMore || blItems.isEmpty())) return
        if (!more) {
            blJob?.cancel()
            blNext = 0
            blHasMore = true
        }
        val key = blListKey()
        val listId = blListId()
        val tab = blTab
        val query = blQuery
        val kind = blSearchKind
        val page = blNext
        val token = ++blToken
        blLoading = true
        blError = ""
        updateBiliStatus()
        blJob = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    if (tab == "search") {
                        when (kind) {
                            "media_bangumi", "media_ft" -> Bili.searchMedia(query, page, kind)
                            "live" -> Bili.searchLive(query, page)
                            else -> Bili.search(query, page)
                        }
                    } else {
                        Bili.browse(Bili.category(listId) ?: Bili.Category(listId, listId, ""), page)
                    }
                }
                if (blListKey() != key) return@launch
                if (!more) {
                    blItems.clear()
                    blRows?.let { rows ->
                        // 搜索首页 / 直播头像行之外的卡片行清掉
                        for (i in rows.childCount - 1 downTo 0) if (rows.getChildAt(i).tag == "cards") rows.removeViewAt(i)
                    }
                    blCards.clear()
                }
                val known = blItems.map { it.bvid }.toHashSet()
                blItems.addAll(result.items.filter { known.add(it.bvid) })
                blNext = result.next
                blHasMore = result.hasMore
                blLoadedKey = key
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                blError = Bili.readableFailure(e, "加载")
            } finally {
                if (token == blToken) blLoading = false
            }
            if (currentScreen == "bili" && blListKey() == key) {
                val firstLoad = blCards.isEmpty()
                appendBiliCards()
                updateBiliStatus()
                if (firstLoad && root.findFocus() == null) blCards.getOrNull(0)?.requestFocus()
            }
        }
    }

    private fun appendBiliCards() {
        val rows = blRows ?: return
        val cols = blColumns
        val w = blCardW
        for (i in blCards.size until blItems.size) {
            val v = blItems[i]
            val last = rows.getChildAt(rows.childCount - 1)
            var row = if (i % cols == 0 || last?.tag != "cards") null else last as? LinearLayout
            if (row == null) {
                row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    clipChildren = false
                    clipToPadding = false
                    tag = "cards"
                    setPadding(0, dp(16), 0, dp(6))
                }
                rows.addView(row)
            }
            val index = i
            val card = when {
                v.season > 0 -> biliSeasonCard(v, w, onFocus = { blOnCardFocus(index) }) { blSelection = index; showBiliSeason(v.season, v) }
                v.live > 0 -> biliVideoCard(v, w, onFocus = { blOnCardFocus(index) }) { blSelection = index; playBiliLive(index) }
                else -> biliVideoCard(v, w, onFocus = { blOnCardFocus(index) }) {
                    blSelection = index
                    blBackTo = "bili"
                    showBiliVideo(v.bvid, v)
                }
            }
            if (v.live == 0L && v.season == 0L) {
                card.setOnLongClickListener {
                    blSelection = index
                    playBili(v)
                    true
                }
            }
            row.addView(card)
            blCards.add(card)
        }
    }

    private fun blOnCardFocus(index: Int) {
        blSelection = index
        if (index >= blItems.size - blColumns * 2) loadBili(more = true)
    }

    /* ---- 卡片 ---- */

    /** 「11-01」/ 跨年时「2021-11-16」 */
    private fun blDate(sec: Long): String {
        if (sec <= 0) return ""
        val d = java.util.Date(sec * 1000)
        val thisYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        val y = java.util.Calendar.getInstance().apply { time = d }.get(java.util.Calendar.YEAR)
        return java.text.SimpleDateFormat(if (y == thisYear) "MM-dd" else "yyyy-MM-dd", java.util.Locale.CHINA).format(d)
    }

    /** 圆形头像 */
    private fun blAvatar(url: String, sizeDp: Int): ImageView {
        val px = dp(sizeDp)
        val iv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = Ui.bg(this@MainActivity, Ui.SURFACE_HI, sizeDp / 2)
        }
        roundClip(iv, sizeDp / 2)
        val face = Bili.cover(url, wide = false).let { if (it.contains("hdslb.com") && it.endsWith("@400w.jpg")) it.replace("@400w.jpg", "@${px}w_${px}h_1c.jpg") else it }
        if (face.isNotEmpty()) {
            iv.tag = face
            imageLoader.load(face, px, px) { bmp -> if (iv.tag == face && bmp != null) iv.setImageBitmap(bmp) }
        }
        return iv
    }

    /** 视频 / 直播卡（Miao 样式） */
    private fun biliVideoCard(v: Bili.Video, wDp: Int, onFocus: () -> Unit, onClick: () -> Unit): LinearLayout {
        val w = dp(wDp)
        val h = w * 9 / 16
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            clipChildren = false
            clipToPadding = false
        }
        val frame = FrameLayout(this).apply {
            background = Ui.bg(this@MainActivity, Ui.SURFACE_HI, Ui.R_CARD)
            pivotX = w / 2f
            pivotY = h * 0.6f
        }
        val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        roundClip(img)
        frame.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // 底部压暗 + 时长 · 观看 · 弹幕
        val shade = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0xCC000000.toInt(), 0x00000000),
            ).apply { cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, dp(Ui.R_CARD).toFloat(), dp(Ui.R_CARD).toFloat(), dp(Ui.R_CARD).toFloat(), dp(Ui.R_CARD).toFloat()) }
        }
        frame.addView(shade, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h / 3, Gravity.BOTTOM))
        val statParts: List<String> = if (v.live > 0) {
            listOf(if (v.views > 0) "👤 " + Bili.formatCount(v.views) else "", v.note)
        } else {
            listOf(
                if (v.duration > 0) Bili.formatDuration(v.duration) else "",
                if (v.views > 0) Bili.formatCount(v.views) + "观看" else "",
                if (v.danmaku > 0) Bili.formatCount(v.danmaku) + "弹幕" else "",
                if (v.note.isNotEmpty()) v.note else "",
            )
        }
        val stats = statParts.filter { it.isNotEmpty() }.joinToString("  ")
        frame.addView(TextView(this).apply {
            text = stats
            setTextSize(11f)
            setTextColor(0xFFEDEDED.toInt())
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            setShadowLayer(4f, 0f, 1f, 0xAA000000.toInt())
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
            leftMargin = dp(8)
            rightMargin = dp(8)
            bottomMargin = dp(6)
        })
        val badge = if (v.live > 0) "直播中" else if (v.parts > 1) "${v.parts}P" else ""
        if (badge.isNotEmpty()) {
            frame.addView(TextView(this).apply {
                text = badge
                setTextSize(11f)
                setTextColor(Color.WHITE)
                setPadding(dp(6), dp(1), dp(6), dp(2))
                background = Ui.bg(this@MainActivity, if (v.live > 0) BL_PINK else 0xB3000000.toInt(), 6)
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                topMargin = dp(6)
                rightMargin = dp(6)
            })
        }
        cell.addView(frame, LinearLayout.LayoutParams(w, h))
        // 头像 + 标题 / UP 主 · 日期
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(0, dp(10), 0, 0)
        }
        val avatar = blAvatar(v.face, 26)
        info.addView(avatar, LinearLayout.LayoutParams(dp(26), dp(26)).apply { rightMargin = dp(8); topMargin = dp(1) })
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val t = TextView(this).apply {
            text = v.title
            setTextSize(14f)
            setTextColor(Ui.TEXT_DIM)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        texts.addView(t)
        val meta = listOf(v.author, if (v.live > 0) "" else blDate(v.pubdate)).filter { it.isNotEmpty() }.joinToString(" · ")
        texts.addView(TextView(this).apply {
            text = meta
            setTextSize(12f)
            setTextColor(Ui.TEXT_FAINT)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        })
        info.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        cell.addView(info, LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT))
        cell.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(blGap) }
        val ring = focusRing()
        cell.setOnFocusChangeListener { _, has ->
            frame.foreground = if (has) ring else null
            frame.animate().scaleX(if (has) 1.08f else 1f).scaleY(if (has) 1.08f else 1f)
                .translationZ(if (has) dp(14).toFloat() else 0f).setDuration(180)
                .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
            info.animate().translationY(if (has) dp(8).toFloat() else 0f).setDuration(180).start()
            t.setTextColor(if (has) TEXT_COLOR else Ui.TEXT_DIM)
            if (has) {
                revealInRow(cell)
                onFocus()
            }
        }
        cell.setOnClickListener { onClick() }
        img.tag = v.cover
        imageLoader.load(v.cover, w, h) { bmp -> if (img.tag == v.cover && bmp != null) img.setImageBitmap(bmp) }
        return cell
    }

    /** 番剧卡：竖版海报 + 标题 / 简介 / 类型地区 / 看到第几话（Miao「我的订阅」样式） */
    private fun biliSeasonCard(v: Bili.Video, wDp: Int, onFocus: () -> Unit, onClick: () -> Unit): LinearLayout {
        val posterW = dp(if (isPhone) 90 else 110)
        val posterH = posterW * 4 / 3
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            isFocusable = true
            isFocusableInTouchMode = true
            clipChildren = false
            clipToPadding = false
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        val frame = FrameLayout(this).apply {
            background = Ui.bg(this@MainActivity, Ui.SURFACE_HI, 8)
            pivotX = posterW / 2f
            pivotY = posterH / 2f
        }
        val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        roundClip(img, 8)
        frame.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        if (v.badge.isNotEmpty()) {
            frame.addView(TextView(this).apply {
                text = v.badge
                setTextSize(10f)
                setTextColor(Color.WHITE)
                setPadding(dp(5), dp(1), dp(5), dp(2))
                background = Ui.bg(this@MainActivity, BL_PINK, 4)
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                topMargin = dp(4)
                rightMargin = dp(4)
            })
        }
        cell.addView(frame, LinearLayout.LayoutParams(posterW, posterH))
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        val t = TextView(this).apply {
            text = v.title
            setTextSize(17f)
            setTextColor(Ui.TEXT_DIM)
            setTypeface(typeface, Typeface.BOLD)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        col.addView(t)
        if (v.desc.isNotEmpty()) col.addView(TextView(this).apply {
            text = v.desc
            setTextSize(12f)
            setTextColor(Ui.TEXT_FAINT)
            maxLines = 4
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(6), 0, 0)
        })
        listOf(v.note, v.total).filter { it.isNotEmpty() }.forEach { line ->
            col.addView(TextView(this).apply {
                text = line
                setTextSize(11f)
                setTextColor(Ui.TEXT_FAINT)
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(4), 0, 0)
            })
        }
        cell.addView(col, LinearLayout.LayoutParams(dp(wDp) - posterW - dp(12), ViewGroup.LayoutParams.WRAP_CONTENT))
        cell.layoutParams = LinearLayout.LayoutParams(dp(wDp), ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(24) }
        val ring = focusRing(8)
        cell.setOnFocusChangeListener { _, has ->
            frame.foreground = if (has) ring else null
            frame.animate().scaleX(if (has) 1.06f else 1f).scaleY(if (has) 1.06f else 1f)
                .translationZ(if (has) dp(10).toFloat() else 0f).setDuration(180).start()
            t.setTextColor(if (has) TEXT_COLOR else Ui.TEXT_DIM)
            cell.background = if (has) Ui.bg(this@MainActivity, 0x14FFFFFF, Ui.R_CARD) else null
            if (has) {
                revealInRow(cell)
                onFocus()
            }
        }
        cell.setOnClickListener { onClick() }
        img.tag = v.cover
        imageLoader.load(v.cover, posterW, posterH) { bmp -> if (img.tag == v.cover && bmp != null) img.setImageBitmap(bmp) }
        return cell
    }

    /* ---- 搜索 ---- */

    private fun biliSearchBar(onField: (EditText) -> Unit): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(14), 0, 0)
        }
        val kw = field("按 OK 输入关键词（视频 / 番剧 / 直播间）", blQuery, autoIme = false)
        (kw as? NoScrollEditText)?.kbSuggest = false
        kw.imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        kw.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                submitBiliSearch(kw.text.toString())
                true
            } else {
                false
            }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(kw, LinearLayout.LayoutParams(0, dp(52), 1f))
        row.addView(button("搜索", primary = true) { submitBiliSearch(kw.text.toString()) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(52)).apply { leftMargin = dp(10) })
        col.addView(row)
        val kinds = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        listOf("video" to "视频", "media_bangumi" to "番剧", "media_ft" to "影视", "live" to "直播间").forEach { (k, label) ->
            kinds.addView(blPillTab(label, k == blSearchKind, big = false) {
                if (k != blSearchKind) {
                    blSearchKind = k
                    blResetList()
                    showBili()
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply { rightMargin = dp(6) })
        }
        col.addView(kinds)
        onField(kw)
        return col
    }

    private fun submitBiliSearch(raw: String) {
        val q = raw.trim()
        if (q.isEmpty()) {
            toast("先输入关键词")
            return
        }
        (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(root.windowToken, 0)
        Bili.addSearchHistory(q)
        blTab = "search"
        blQuery = q
        blResetList()
        showBili()
    }

    /** 搜索首页：热搜 + 搜索历史 */
    private fun biliSearchHome(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        fun section(title: String) = TextView(this).apply {
            text = title
            setTextSize(16f)
            setTextColor(TEXT_COLOR)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(2), dp(14), 0, dp(8))
        }
        fun chips(words: List<String>): FlowRow = FlowRow(this).apply {
            rowSpacing = dp(8)
            words.forEach { w ->
                addView(blPillTab(w, false, big = false, bg = Ui.SURFACE_HI) { submitBiliSearch(w) }, ViewGroup.MarginLayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply { rightMargin = dp(8) })
            }
        }
        val history = Bili.searchHistory()
        if (history.isNotEmpty()) {
            col.addView(section("搜索历史"))
            col.addView(chips(history + listOf("清空历史")).also { fr ->
                (fr.getChildAt(fr.childCount - 1) as? TextView)?.setOnClickListener {
                    Bili.clearSearchHistory()
                    showBili()
                }
            })
        }
        col.addView(section("热搜"))
        val hotBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(hotBox)
        val cached = blHot
        if (cached != null) {
            hotBox.addView(chips(cached))
        } else {
            hotBox.addView(TextView(this).apply {
                text = "正在加载热搜…"
                setTextColor(Ui.TEXT_FAINT)
                setTextSize(13f)
            })
            scope.launch {
                val words = withContext(Dispatchers.IO) { runCatching { Bili.hotWords() }.getOrDefault(emptyList()) }
                blHot = words
                hotBox.removeAllViews()
                hotBox.addView(if (words.isEmpty()) TextView(this@MainActivity).apply {
                    text = "热搜加载失败"
                    setTextColor(Ui.TEXT_FAINT)
                } else chips(words))
            }
        }
        return col
    }

    /* ---- 动态：正在直播的关注主播 ---- */

    private fun biliLiveUpsRow(): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(4))
            clipChildren = false
            clipToPadding = false
        }
        fun fill(list: List<Bili.Video>) {
            box.removeAllViews()
            list.forEachIndexed { i, r ->
                val cell = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    isFocusable = true
                    isFocusableInTouchMode = true
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                }
                val ringBox = FrameLayout(this).apply {
                    background = Ui.bg(this@MainActivity, Color.TRANSPARENT, 36, strokeDp = 3, strokeColor = BL_PINK)
                    setPadding(dp(4), dp(4), dp(4), dp(4))
                }
                ringBox.addView(blAvatar(r.face.ifEmpty { r.cover }, 56), FrameLayout.LayoutParams(dp(56), dp(56)))
                cell.addView(ringBox, LinearLayout.LayoutParams(dp(64), dp(64)))
                cell.addView(TextView(this).apply {
                    text = "LIVE"
                    setTextSize(10f)
                    setTextColor(Color.WHITE)
                    setTypeface(typeface, Typeface.BOLD)
                    setPadding(dp(6), 0, dp(6), dp(1))
                    background = Ui.bg(this@MainActivity, BL_PINK, 8)
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = -dp(10) })
                cell.addView(TextView(this).apply {
                    text = r.author
                    setTextSize(12f)
                    setTextColor(Ui.TEXT_DIM)
                    isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER
                }, LinearLayout.LayoutParams(dp(80), ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
                applyFocusStyle(cell, Color.TRANSPARENT, null, focusScale = 1.08f, inset = 0, radiusDp = Ui.R_CARD)
                cell.setOnClickListener {
                    playFromList(
                        urls = list.map { Bili.liveUrl(it.live) },
                        index = i,
                        title = r.title,
                        cover = r.cover,
                        isLive = true,
                        itemTitles = list.map { x -> "${x.author} · ${x.title}" },
                    )
                }
                box.addView(cell)
            }
        }
        val cached = blLiveUps
        if (cached != null) {
            fill(cached)
        } else {
            scope.launch {
                val list = withContext(Dispatchers.IO) { runCatching { Bili.liveFollowing(0).items }.getOrDefault(emptyList()) }
                blLiveUps = list
                if (list.isNotEmpty()) fill(list)
            }
        }
        return hScroll(box)
    }

    /* ---- 我的 ---- */

    /** 菜单项：(子页签 id, 名字)；id 为 accounts / settings / logout 的是动作 */
    private fun blMeMenu(): List<Pair<String, String>> = listOf(
        "hist" to "历史记录",
        "toview" to "稍后再看",
        "fav" to "我的收藏",
        "pgcf1" to "我的追番",
        "pgcf2" to "我的追剧",
        "accounts" to "切换账号",
        "settings" to "设置",
        "logout" to "登出",
    )

    private fun biliProfileHeader(compact: Boolean): View {
        val col = LinearLayout(this).apply {
            orientation = if (compact) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            gravity = if (compact) Gravity.CENTER_VERTICAL else Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(if (compact) 12 else 24), 0, dp(8))
        }
        col.addView(blAvatar(Bili.userFace, if (compact) 56 else 88), LinearLayout.LayoutParams(dp(if (compact) 56 else 88), dp(if (compact) 56 else 88)))
        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (compact) Gravity.START else Gravity.CENTER_HORIZONTAL
            setPadding(if (compact) dp(12) else 0, if (compact) 0 else dp(10), 0, 0)
        }
        infoCol.addView(TextView(this).apply {
            text = Bili.userName.ifEmpty { "B 站用户" }
            setTextSize(if (compact) 18f else 20f)
            setTextColor(TEXT_COLOR)
            setTypeface(typeface, Typeface.BOLD)
        })
        val badges = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
        }
        if (Bili.userLevel > 0) badges.addView(TextView(this).apply {
            text = "LV${Bili.userLevel}"
            setTextSize(10f)
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(5), 0, dp(5), dp(1))
            background = Ui.bg(this@MainActivity, 0xFFE5484D.toInt(), 3)
        })
        if (Bili.vipLabel.isNotEmpty()) badges.addView(TextView(this).apply {
            text = Bili.vipLabel
            setTextSize(10f)
            setTextColor(Color.WHITE)
            setPadding(dp(5), 0, dp(5), dp(1))
            background = Ui.bg(this@MainActivity, BL_PINK, 3)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(6) })
        infoCol.addView(badges)
        // 硬币 / 动态 / 关注 / 粉丝
        val stats = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(if (compact) 6 else 16), 0, dp(if (compact) 0 else 12))
        }
        fun stat(value: String, label: String) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(10), 0, dp(10), 0)
            addView(TextView(this@MainActivity).apply {
                text = value
                setTextSize(if (compact) 15f else 18f)
                setTextColor(TEXT_COLOR)
                gravity = Gravity.CENTER
            })
            addView(TextView(this@MainActivity).apply {
                text = label
                setTextSize(11f)
                setTextColor(Ui.TEXT_FAINT)
                gravity = Gravity.CENTER
            })
        }
        fun fillStats() {
            stats.removeAllViews()
            val s = blStat
            stats.addView(stat(Bili.userCoins.let { if (it % 1.0 == 0.0) it.toLong().toString() else String.format("%.1f", it) }, "硬币"))
            stats.addView(stat(s?.dynamics?.let { Bili.formatCount(it) } ?: "-", "动态"))
            stats.addView(stat(s?.following?.let { Bili.formatCount(it) } ?: "-", "关注"))
            stats.addView(stat(s?.follower?.let { Bili.formatCount(it) } ?: "-", "粉丝"))
        }
        fillStats()
        if (blStat == null) {
            scope.launch {
                val s = withContext(Dispatchers.IO) { runCatching { Bili.userStat() }.getOrNull() }
                if (s != null) {
                    blStat = s
                    fillStats()
                }
            }
        }
        infoCol.addView(stats)
        col.addView(infoCol)
        if (compact) return col
        // 电视：竖排菜单
        val cur = blSubOf("me")
        blMeMenu().forEach { (id, label) ->
            val active = id == cur || (id == "fav" && cur.startsWith("fav"))
            val item = TextView(this).apply {
                text = label
                setTextSize(16f)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), 0, dp(16), 0)
                isFocusable = true
                isFocusableInTouchMode = true
                setOnClickListener { selectBiliSub(id) }
            }
            applyFocusStyle(
                item,
                if (active) 0x33FFFFFF else 0x14FFFFFF,
                item,
                if (active) TEXT_COLOR else Ui.TEXT_DIM,
                ACCENT,
                focusScale = 1.03f,
                inset = 0,
                radiusDp = Ui.R_BTN,
                focusedText = INK,
            )
            col.addView(item, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)).apply { topMargin = dp(6) })
        }
        return col
    }

    /** 登录态核对（每次启动一次）+ 收藏夹加载；有变化就重建 B 站页 */
    private fun checkBiliAccount() {
        if (!Bili.loggedIn) return
        if (!blUserChecked) {
            blUserChecked = true
            scope.launch {
                val ok = withContext(Dispatchers.IO) { runCatching { Bili.refreshUser() }.getOrDefault(true) }
                if (!ok) toast("B 站登录已过期，请重新扫码登录")
                if (currentScreen == "bili" && (!ok || blTab == "me")) showBili()
            }
        }
        if (Bili.favFolders == null && !blFavLoading) {
            blFavLoading = true
            scope.launch {
                val got = withContext(Dispatchers.IO) { runCatching { Bili.loadFavFolders() }.getOrNull() }
                blFavLoading = false
                if (!got.isNullOrEmpty() && currentScreen == "bili" && blTab == "me" && blSubOf("me").startsWith("fav")) showBili()
            }
        }
    }

    private fun confirmBiliLogout() {
        AlertDialog.Builder(this)
            .setTitle("登出「${Bili.userName}」？")
            .setMessage(
                if (Bili.accounts().size > 1) "登出后切到下一个账号。本机「最近播放」不受影响。"
                else "登出后回到游客模式（一般最高 1080P）。本机「最近播放」不受影响。",
            )
            .setPositiveButton("登出") { _, _ ->
                scope.launch {
                    withContext(Dispatchers.IO) { runCatching { Bili.logout() } }
                    blUserChecked = false
                    blStat = null
                    blLiveUps = null
                    blResetList()
                    toast("已登出")
                    if (currentScreen == "bili") showBili()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** B 站设置 */
    private fun showBiliSettings() {
        fun onOff(b: Boolean) = if (b) "开" else "关"
        val codecs = listOf("自动", "AVC（兼容最好）", "HEVC（省流量）", "AV1（新电视）")
        val rows = listOf(
            "编码偏好：" + codecs[Bili.settingCodec.coerceIn(0, 3)],
            "只加载最高清晰度：" + onOff(Bili.settingTopOnly),
            "过滤超过 60 帧的视频：" + onOff(Bili.settingNo60) + "（掉帧、音画不同步时打开）",
            "不用 PCDN 节点：" + onOff(Bili.settingNoPcdn) + "（经常卡在加载时打开）",
            "弹幕屏蔽等级：" + Bili.danmakuLevel + "（0 不屏蔽，越高屏蔽越多低质量弹幕）",
            "清空搜索历史",
        )
        AlertDialog.Builder(this)
            .setTitle("B 站设置")
            .setItems(rows.toTypedArray()) { _, which ->
                when (which) {
                    0 -> AlertDialog.Builder(this).setTitle("编码偏好")
                        .setSingleChoiceItems(codecs.toTypedArray(), Bili.settingCodec) { d, i ->
                            Bili.settingCodec = i
                            d.dismiss()
                            showBiliSettings()
                        }.show()
                    1 -> { Bili.settingTopOnly = !Bili.settingTopOnly; showBiliSettings() }
                    2 -> { Bili.settingNo60 = !Bili.settingNo60; showBiliSettings() }
                    3 -> { Bili.settingNoPcdn = !Bili.settingNoPcdn; showBiliSettings() }
                    4 -> AlertDialog.Builder(this).setTitle("弹幕屏蔽等级")
                        .setSingleChoiceItems((0..10).map { if (it == 0) "0（不屏蔽）" else it.toString() }.toTypedArray(), Bili.danmakuLevel) { d, i ->
                            Bili.danmakuLevel = i
                            d.dismiss()
                            showBiliSettings()
                        }.show()
                    else -> { Bili.clearSearchHistory(); toast("已清空搜索历史") }
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /* ---- 多账号：谁在观看？ ---- */

    private fun showBiliAccounts() {
        currentScreen = "biliaccounts"
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Ui.BG)
        }
        col.addView(TextView(this).apply {
            text = "谁在观看？"
            setTextSize(30f)
            setTextColor(TEXT_COLOR)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
        })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(40), 0, dp(20))
        }
        val cur = Bili.currentAccount()?.mid
        var first: View? = null
        fun cell(avatar: View, name: String, highlight: Boolean, onClick: () -> Unit): LinearLayout {
            val c = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                isFocusable = true
                isFocusableInTouchMode = true
                setPadding(dp(14), dp(12), dp(14), dp(12))
                setOnClickListener { onClick() }
            }
            c.addView(avatar, LinearLayout.LayoutParams(dp(96), dp(96)))
            c.addView(TextView(this).apply {
                text = name
                setTextSize(15f)
                setTextColor(if (highlight) BL_PINK else Ui.TEXT_DIM)
                gravity = Gravity.CENTER
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(10), 0, 0)
            }, LinearLayout.LayoutParams(dp(120), ViewGroup.LayoutParams.WRAP_CONTENT))
            applyFocusStyle(c, Color.TRANSPARENT, null, focusScale = 1.1f, inset = 0, radiusDp = Ui.R_CARD)
            return c
        }
        Bili.accounts().forEach { a ->
            val c = cell(blAvatar(a.face, 96), a.name.ifEmpty { "UID ${a.mid}" }, a.mid == cur) {
                Bili.switchAccount(a.mid)
                blUserChecked = false
                blStat = null
                blLiveUps = null
                blResetList()
                blTab = "rcmd"
                showBili()
            }
            c.setOnLongClickListener {
                AlertDialog.Builder(this)
                    .setTitle("删除账号「${a.name}」？")
                    .setMessage("只是从这台设备上移除，下次要用重新扫码。")
                    .setPositiveButton("删除") { _, _ ->
                        Bili.removeAccount(a.mid)
                        blResetList()
                        if (Bili.accounts().isEmpty()) { blTab = "me"; showBili() } else showBiliAccounts()
                    }
                    .setNegativeButton("取消", null)
                    .show()
                true
            }
            if (a.mid == cur) first = c
            row.addView(c)
        }
        if (Bili.accounts().size < Bili.MAX_ACCOUNTS) {
            val plus = TextView(this).apply {
                text = "+"
                setTextSize(40f)
                setTextColor(Ui.TEXT_DIM)
                gravity = Gravity.CENTER
                background = Ui.bg(this@MainActivity, Ui.SURFACE_HI, 48)
            }
            row.addView(cell(plus, "添加账户", false) {
                blAdding = true
                blTab = "me"
                showBili()
            })
        }
        col.addView(hScroll(row), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(TextView(this).apply {
            text = "长按头像可以删除账号  ·  最多 ${Bili.MAX_ACCOUNTS} 个"
            setTextSize(13f)
            setTextColor(Ui.TEXT_FAINT)
            gravity = Gravity.CENTER
        })
        setScreen(col, focusFirst = false)
        (first ?: row.getChildAt(0))?.requestFocus()
    }

    /* ---- 扫码登录 ---- */

    private fun biliLoginPanel(): View {
        val phone = isPhone
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(8), dp(24), dp(8), dp(8))
        }
        fun line(text: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
            this.text = text
            setTextSize(size)
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(4), 0, dp(4))
        }
        panel.addView(line(if (blAdding) "添加 B 站账号" else "扫码登录哔哩哔哩", 24f, TEXT_COLOR, bold = true))
        val body = LinearLayout(this).apply {
            orientation = if (phone) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = if (phone) Gravity.CENTER_HORIZONTAL else Gravity.CENTER_VERTICAL
            setPadding(0, dp(16), 0, 0)
        }
        val qrSize = dp(if (phone) 200 else 240)
        val qrBox = FrameLayout(this).apply {
            background = Ui.bg(this@MainActivity, 0xFFFFFFFF.toInt(), Ui.R_CARD)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        val qrImg = ImageView(this)
        qrBox.addView(qrImg, FrameLayout.LayoutParams(qrSize, qrSize))
        body.addView(qrBox)
        val side = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(if (phone) 0 else 32), dp(if (phone) 14 else 0), 0, 0)
        }
        val state = line("正在获取二维码…", 17f, TEXT_COLOR, bold = true)
        side.addView(state)
        side.addView(line("1. 打开手机上的哔哩哔哩 App\n2. 点右上角「扫一扫」扫这个二维码\n3. 在手机上点「确认登录」", 15f, Ui.TEXT_DIM))
        side.addView(line(
            "登录后：个性化推荐、按账号清晰度播放（大会员可到 4K）、进度同步回 B 站、点赞投币收藏、关注动态、追番。" +
                "最多保存 ${Bili.MAX_ACCOUNTS} 个账号，凭证只存在本机。",
            13f, Ui.TEXT_FAINT,
        ).apply { setPadding(0, dp(10), 0, dp(14)) })
        val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btns.addView(button("刷新二维码") { startBiliLogin(qrImg, state, qrSize) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(46)))
        if (blAdding) btns.addView(button("取消") {
            blAdding = false
            blLoginJob?.cancel()
            showBili()
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(46)).apply { leftMargin = dp(10) })
        side.addView(btns)
        body.addView(side, LinearLayout.LayoutParams(if (phone) ViewGroup.LayoutParams.MATCH_PARENT else dp(420), ViewGroup.LayoutParams.WRAP_CONTENT))
        panel.addView(body)
        startBiliLogin(qrImg, state, qrSize)
        return ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(panel)
        }
    }

    /** 取二维码并每 2 秒问一次扫码状态；离开登录页就停 */
    private fun startBiliLogin(qrImg: ImageView, state: TextView, qrSize: Int) {
        blLoginJob?.cancel()
        blLoginJob = scope.launch {
            try {
                state.text = "正在获取二维码…"
                state.setTextColor(TEXT_COLOR)
                val qr = withContext(Dispatchers.IO) { Bili.loginQr() }
                val bmp = withContext(Dispatchers.Default) { qrBitmap(qr.url, qrSize) }
                qrImg.setImageBitmap(bmp)
                qrImg.alpha = 1f
                state.text = "等待扫码…"
                while (currentScreen == "bili" && blTab == "me") {
                    kotlinx.coroutines.delay(2_000L)
                    if (currentScreen != "bili" || blTab != "me") break
                    val code = withContext(Dispatchers.IO) {
                        try {
                            Bili.pollLogin(qr.key)
                        } catch (e: java.io.IOException) {
                            if (e.message?.contains("最多保存") == true) throw e
                            -1
                        }
                    }
                    when (code) {
                        0 -> {
                            toast("B 站登录成功" + Bili.userName.let { if (it.isNotEmpty()) "：$it" else "" })
                            blUserChecked = true
                            blAdding = false
                            blStat = null
                            blLiveUps = null
                            blTab = "rcmd"
                            blResetList()
                            if (blFromSetup) {
                                blFromSetup = false
                                showSetup()
                            } else {
                                showBili()
                            }
                            return@launch
                        }
                        Bili.QR_SCANNED -> {
                            state.text = "已扫码，请在手机上点「确认登录」"
                            state.setTextColor(ACCENT)
                        }
                        Bili.QR_EXPIRED -> {
                            state.text = "二维码已过期，按「刷新二维码」重新获取"
                            state.setTextColor(Ui.DANGER)
                            qrImg.alpha = 0.25f
                            return@launch
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                state.text = Bili.readableFailure(e, "登录")
                state.setTextColor(Ui.DANGER)
            }
        }
    }

    /* ---- 视频详情页 ---- */

    private fun showBiliVideo(bvid: String, preview: Bili.Video? = null, push: Boolean = true) {
        if (push) {
            if (blVideoStack.lastOrNull() != bvid) blVideoStack.add(bvid)
        }
        currentScreen = "bilivideo"
        renderBiliVideo(bvid, null, null, preview)
        blVideoJob?.cancel()
        blVideoJob = scope.launch {
            try {
                val d = withContext(Dispatchers.IO) { Bili.videoDetail(bvid) }
                if (currentScreen != "bilivideo" || blVideoStack.lastOrNull() != bvid) return@launch
                renderBiliVideo(bvid, d, null, preview)
                if (Bili.loggedIn && d.view.aid > 0) {
                    val rel = withContext(Dispatchers.IO) { runCatching { Bili.relation(d.view.aid) }.getOrNull() }
                    if (rel != null && currentScreen == "bilivideo" && blVideoStack.lastOrNull() == bvid) {
                        renderBiliVideo(bvid, d, rel, preview, keepFocus = true)
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (currentScreen == "bilivideo" && blVideoStack.lastOrNull() == bvid) {
                    toast(Bili.readableFailure(e, "打开视频"))
                }
            }
        }
    }

    private fun backFromBiliVideo() {
        blVideoJob?.cancel()
        if (blVideoStack.isNotEmpty()) blVideoStack.removeAt(blVideoStack.lastIndex)
        val prev = blVideoStack.lastOrNull()
        if (prev != null) {
            showBiliVideo(prev, push = false)
            return
        }
        blBackToPrevious()
    }

    private fun blBackToPrevious() {
        when (blBackTo) {
            "bili" -> showBili()
            else -> {
                detailFrom = blBackTo
                backFromDetail()
            }
        }
    }

    /** 渲染详情页；[detail] 为空时先用卡片上的信息出骨架 */
    private fun renderBiliVideo(
        bvid: String,
        detail: Bili.VideoDetail?,
        rel: Bili.Relation?,
        preview: Bili.Video?,
        keepFocus: Boolean = false,
    ) {
        val focusedTag = if (keepFocus) root.findFocus()?.tag else null
        val phone = isPhone
        val v = detail?.view
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(if (phone) 14 else 56), dp(if (phone) 14 else 32), dp(if (phone) 14 else 56), dp(40))
            clipChildren = false
            clipToPadding = false
        }
        val top = LinearLayout(this).apply {
            orientation = if (phone) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
        }
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        val coverUrl = v?.cover ?: preview?.cover.orEmpty()
        val coverView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = Ui.bg(this@MainActivity, Ui.SURFACE_HI, Ui.R_CARD)
        }
        roundClip(coverView)
        val coverW = if (phone) resources.displayMetrics.widthPixels - dp(28) else dp(340)
        val coverH = coverW * 9 / 16
        if (coverUrl.isNotEmpty()) {
            coverView.tag = coverUrl
            imageLoader.load(coverUrl, coverW, coverH) { bmp -> if (coverView.tag == coverUrl && bmp != null) coverView.setImageBitmap(bmp) }
        }
        if (phone) top.addView(coverView, LinearLayout.LayoutParams(coverW, coverH).apply { bottomMargin = dp(12) })

        left.addView(TextView(this).apply {
            text = v?.title ?: preview?.title.orEmpty()
            setTextSize(if (phone) 20f else 26f)
            setTextColor(TEXT_COLOR)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        // UP 主行：头像 + 名字 + 关注 + 粉丝数 + 时长
        val up = detail?.up
        val upRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        upRow.addView(blAvatar(up?.face ?: preview?.face.orEmpty(), 34), LinearLayout.LayoutParams(dp(34), dp(34)).apply { rightMargin = dp(10) })
        val upName = up?.name ?: preview?.author.orEmpty()
        upRow.addView(TextView(this).apply {
            text = upName
            setTextSize(14f)
            setTextColor(TEXT_COLOR)
            setPadding(dp(12), dp(4), dp(12), dp(5))
            background = Ui.bg(this@MainActivity, 0x33FFFFFF, Ui.R_PILL)
            isFocusable = true
            isFocusableInTouchMode = true
            tag = "up"
            // 点 UP 主名字：搜他的视频
            setOnClickListener { if (upName.isNotEmpty()) submitBiliSearch(upName) }
        }.also { applyFocusStyle(it, 0x33FFFFFF, it, TEXT_COLOR, ACCENT, focusScale = 1.05f, inset = 0, radiusDp = Ui.R_PILL, focusedText = INK) })
        if (up != null && up.mid > 0) {
            val following = rel?.following ?: up.following
            upRow.addView(TextView(this).apply {
                text = if (following) "✓ 已关注" else "♡ 关注"
                setTextSize(14f)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(4), dp(12), dp(5))
                isFocusable = true
                isFocusableInTouchMode = true
                tag = "follow"
                setOnClickListener {
                    blRequireLogin {
                        blAct("关注") { Bili.follow(up.mid, !following) }.invoke {
                            toast(if (following) "已取消关注" else "已关注 ${up.name}")
                            renderBiliVideo(bvid, detail!!.copy(up = up.copy(following = !following)), rel?.copy(following = !following), preview, keepFocus = true)
                        }
                    }
                }
            }.also {
                applyFocusStyle(it, if (following) 0x33FFFFFF else BL_PINK, it, TEXT_COLOR, ACCENT, focusScale = 1.05f, inset = 0, radiusDp = Ui.R_PILL, focusedText = INK)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) })
        }
        val upMeta = listOf(
            if ((up?.fans ?: 0L) > 0) Bili.formatCount(up!!.fans) + "粉丝" else "",
            (v?.duration ?: preview?.duration ?: 0).let { if (it > 0) Bili.formatDuration(it) else "" },
        ).filter { it.isNotEmpty() }.joinToString("   ")
        upRow.addView(TextView(this).apply {
            text = upMeta
            setTextSize(13f)
            setTextColor(Ui.TEXT_DIM)
            setPadding(dp(12), 0, 0, 0)
        })
        left.addView(hScroll(upRow))
        // 数据行：播放 / 弹幕 / 日期 / av / BV
        if (v != null) {
            left.addView(TextView(this).apply {
                text = listOf(
                    "▶ " + Bili.formatCount(v.views),
                    "💬 " + Bili.formatCount(v.danmaku),
                    if (v.pubdate > 0) java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA).format(java.util.Date(v.pubdate * 1000)) else "",
                    if (v.aid > 0) "av${v.aid}" else "",
                    v.bvid,
                ).filter { it.isNotEmpty() }.joinToString("    ")
                setTextSize(13f)
                setTextColor(Ui.TEXT_FAINT)
                setPadding(0, dp(10), 0, 0)
            })
            if (v.desc.isNotBlank()) left.addView(TextView(this).apply {
                text = v.desc.trim()
                setTextSize(14f)
                setTextColor(Ui.TEXT_DIM)
                maxLines = 4
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(12), 0, 0)
                setLineSpacing(0f, 1.15f)
            })
        } else {
            left.addView(TextView(this).apply {
                text = "正在加载详情…"
                setTextSize(13f)
                setTextColor(Ui.TEXT_FAINT)
                setPadding(0, dp(10), 0, 0)
            })
        }
        // 操作按钮：播放 / 点赞 / 投币 / 收藏 / 稍后再看
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(0, dp(18), 0, 0)
            clipChildren = false
            clipToPadding = false
        }
        fun actionBtn(icon: String, label: String, active: Boolean, primary: Boolean, key: String, onClick: () -> Unit): LinearLayout {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                clipChildren = false
            }
            val b = TextView(this).apply {
                text = icon
                setTextSize(if (primary) 22f else 20f)
                gravity = Gravity.CENTER
                isFocusable = true
                isFocusableInTouchMode = true
                tag = key
                setOnClickListener { onClick() }
            }
            applyFocusStyle(
                b,
                when {
                    primary -> 0xFFE8E8EC.toInt()
                    active -> BL_PINK
                    else -> 0x33FFFFFF
                },
                b,
                if (primary) 0xFF111114.toInt() else TEXT_COLOR,
                ACCENT,
                focusScale = 1.08f,
                inset = 0,
                radiusDp = 10,
                focusedText = INK,
            )
            box.addView(b, LinearLayout.LayoutParams(dp(if (primary) 92 else 72), dp(52)))
            box.addView(TextView(this).apply {
                text = label
                setTextSize(12f)
                setTextColor(Ui.TEXT_DIM)
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, 0)
            })
            box.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(14) }
            return box
        }
        val eps = v?.episodes.orEmpty()
        val resumeIdx = if (eps.isNotEmpty()) resumeIndexOf(eps) else -1
        val resumePos = if (resumeIdx >= 0) prefs.progressOf(eps[resumeIdx]) else 0L
        val playLabel = when {
            resumeIdx >= 0 && eps.size > 1 -> "继续 P${resumeIdx + 1}" + if (resumePos > 0) " ${formatTime(resumePos)}" else ""
            resumeIdx >= 0 && resumePos > 0 -> "继续 ${formatTime(resumePos)}"
            else -> "播放"
        }
        btnRow.addView(actionBtn("▶", playLabel, false, primary = true, key = "play") {
            if (v != null) blPlayView(v, resumeIdx.coerceAtLeast(0)) else preview?.let { playBili(it) }
        })
        if (v != null) {
            val liked = rel?.like == true
            btnRow.addView(actionBtn("👍", Bili.formatCount(v.likes), liked, false, "like") {
                blRequireLogin {
                    blAct("点赞") { Bili.like(v.aid, !liked) }.invoke {
                        val nv = v.copy(likes = (v.likes + if (liked) -1 else 1).coerceAtLeast(0))
                        renderBiliVideo(bvid, detail!!.copy(view = nv), (rel ?: Bili.Relation(false, 0, false, false)).copy(like = !liked), preview, keepFocus = true)
                    }
                }
            })
            val coins = rel?.coins ?: 0
            btnRow.addView(actionBtn("Ⓑ", Bili.formatCount(v.coins), coins > 0, false, "coin") {
                blRequireLogin { blCoin(bvid, detail!!, rel, preview) }
            })
            btnRow.addView(actionBtn("★", Bili.formatCount(v.favorites), rel?.favorite == true, false, "fav") {
                blRequireLogin { blFavorite(bvid, detail!!, rel, preview) }
            })
            btnRow.addView(actionBtn("🕒", "稍后再看", false, false, "toview") {
                blRequireLogin { blAct("加入稍后再看") { Bili.addToView(v.aid) }.invoke { toast("已加入稍后再看") } }
            })
        }
        left.addView(hScroll(btnRow))
        if (phone) {
            top.addView(left)
        } else {
            top.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            top.addView(coverView, LinearLayout.LayoutParams(coverW, coverH).apply { leftMargin = dp(32); topMargin = dp(40) })
        }
        col.addView(top)

        fun sectionTitle(text: String) = TextView(this).apply {
            this.text = text
            setTextSize(20f)
            setTextColor(TEXT_COLOR)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(28), 0, dp(12))
        }
        // 分 P
        if (v != null && v.parts.size > 1) {
            col.addView(sectionTitle("选集（${v.parts.size}P）"))
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            v.parts.forEachIndexed { i, p ->
                val watched = prefs.isWatched(eps[i])
                val chip = TextView(this).apply {
                    text = "P${i + 1}  ${p.title}"
                    setTextSize(14f)
                    isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), 0, dp(14), 0)
                    isFocusable = true
                    isFocusableInTouchMode = true
                    tag = "p$i"
                    setOnClickListener { blPlayView(v, i) }
                }
                applyFocusStyle(chip, if (i == resumeIdx) 0x33FB7299 else 0x22FFFFFF, chip, if (watched) Ui.TEXT_FAINT else TEXT_COLOR, ACCENT, focusScale = 1.04f, inset = 0, radiusDp = Ui.R_BTN, focusedText = INK)
                row.addView(chip, LinearLayout.LayoutParams(dp(200), dp(48)).apply { rightMargin = dp(12) })
            }
            col.addView(hScroll(row))
        }
        // 标签
        val tags = detail?.tags.orEmpty()
        if (tags.isNotEmpty()) {
            col.addView(sectionTitle("标签"))
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            tags.forEach { tg ->
                val chip = TextView(this).apply {
                    text = tg
                    setTextSize(14f)
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), 0, dp(14), 0)
                    isFocusable = true
                    isFocusableInTouchMode = true
                    setOnClickListener { submitBiliSearch(tg) }
                }
                applyFocusStyle(chip, 0x22FFFFFF, chip, TEXT_COLOR, ACCENT, focusScale = 1.04f, inset = 0, radiusDp = Ui.R_PILL, focusedText = INK)
                row.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply { rightMargin = dp(12) })
            }
            col.addView(hScroll(row))
        }
        // 推荐视频
        val related = detail?.related.orEmpty()
        if (related.isNotEmpty()) {
            col.addView(sectionTitle("推荐视频"))
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false
                clipToPadding = false
                setPadding(dp(4), dp(8), dp(4), dp(16))
            }
            related.forEach { r ->
                row.addView(biliVideoCard(r, if (phone) 160 else 210, onFocus = {}) { showBiliVideo(r.bvid, r) })
            }
            col.addView(hScroll(row).apply { clipChildren = false })
        }
        val sc = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = false
            setBackgroundColor(Ui.BG)
            addView(col)
        }
        setScreen(sc, focusFirst = false)
        val target = focusedTag?.let { t -> sc.findViewWithTag<View>(t) } ?: sc.findViewWithTag<View>("play")
        target?.requestFocus()
    }

    /** 需要登录的操作：没登录就提示并带去「我的」 */
    private fun blRequireLogin(action: () -> Unit) {
        if (Bili.loggedIn) {
            action()
        } else {
            toast("先登录 B 站")
            blTab = "me"
            blResetList()
            showBili()
        }
    }

    /** 后台做一个写操作，成功回调在主线程；失败弹提示 */
    private fun blAct(name: String, work: () -> Unit): (() -> Unit) -> Unit = { onOk ->
        scope.launch {
            val err = withContext(Dispatchers.IO) { runCatching { work() }.exceptionOrNull() }
            if (err == null) onOk() else toast(Bili.readableFailure(err, name))
        }
    }

    private fun blCoin(bvid: String, detail: Bili.VideoDetail, rel: Bili.Relation?, preview: Bili.Video?) {
        val v = detail.view
        val already = rel?.coins ?: 0
        if (already >= 2) {
            toast("这个视频已经投满 2 枚硬币了")
            return
        }
        val options = if (already == 1) listOf(1 to true, 1 to false) else listOf(1 to true, 2 to true, 1 to false, 2 to false)
        AlertDialog.Builder(this)
            .setTitle("投币（剩余 ${Bili.userCoins.toInt()} 枚）")
            .setItems(options.map { (n, like) -> "投 $n 枚" + if (like) "，同时点赞" else "" }.toTypedArray()) { _, which ->
                val (n, like) = options[which]
                blAct("投币") { Bili.coin(v.aid, n, like) }.invoke {
                    toast("投币成功 +$n")
                    val nr = (rel ?: Bili.Relation(false, 0, false, false)).let { it.copy(coins = it.coins + n, like = it.like || like) }
                    val nv = v.copy(coins = v.coins + n, likes = v.likes + if (like && rel?.like != true) 1 else 0)
                    renderBiliVideo(bvid, detail.copy(view = nv), nr, preview, keepFocus = true)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun blFavorite(bvid: String, detail: Bili.VideoDetail, rel: Bili.Relation?, preview: Bili.Video?) {
        val v = detail.view
        scope.launch {
            val states = withContext(Dispatchers.IO) { runCatching { Bili.favStates(v.aid) }.getOrDefault(emptyList()) }
            if (states.isEmpty()) {
                toast("拿不到收藏夹列表")
                return@launch
            }
            val checked = states.map { it.contains }.toBooleanArray()
            AlertDialog.Builder(this@MainActivity)
                .setTitle("收藏到")
                .setMultiChoiceItems(states.map { "${it.folder.title}（${it.folder.count}）" }.toTypedArray(), checked) { _, i, on -> checked[i] = on }
                .setPositiveButton("确定") { _, _ ->
                    val add = states.indices.filter { checked[it] && !states[it].contains }.map { states[it].folder.id }
                    val del = states.indices.filter { !checked[it] && states[it].contains }.map { states[it].folder.id }
                    if (add.isEmpty() && del.isEmpty()) return@setPositiveButton
                    blAct("收藏") { Bili.setFavorite(v.aid, add, del) }.invoke {
                        val fav = checked.any { it }
                        toast(if (fav) "已收藏" else "已取消收藏")
                        Bili.invalidateFavFolders()
                        val nv = v.copy(favorites = (v.favorites + (if (fav && rel?.favorite != true) 1 else if (!fav && rel?.favorite == true) -1 else 0)).coerceAtLeast(0))
                        renderBiliVideo(bvid, detail.copy(view = nv), (rel ?: Bili.Relation(false, 0, false, false)).copy(favorite = fav), preview, keepFocus = true)
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    /** 从详情页播：整组分 P 交给播放器 */
    private fun blPlayView(v: Bili.ViewInfo, index: Int) {
        playFromList(
            urls = v.episodes,
            index = index.coerceIn(0, (v.parts.size - 1).coerceAtLeast(0)),
            title = v.title,
            cover = v.cover,
            itemTitles = v.partTitles,
            seriesKey = Bili.seriesKey(v.bvid),
            sourceName = Bili.SOURCE_NAME,
            sourceUrl = Bili.SOURCE_URL,
            vodId = v.bvid,
        )
    }

    /** 长按卡片 / 没有详情时：直接播（多 P 的从上次看到的那 P 接着放） */
    private fun playBili(v: Bili.Video) {
        blPlayJob?.cancel()
        toast("正在打开「${v.title.take(20)}」…")
        blPlayJob = scope.launch {
            try {
                val info = withContext(Dispatchers.IO) { Bili.view(v.bvid) }
                blPlayView(info, resumeIndexOf(info.episodes).coerceAtLeast(0))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                toast(Bili.readableFailure(e, "打开视频"))
            }
        }
    }

    /** 直播：把这一页的直播间整组交给播放器（左右键换台），地址在播放器里现场取 */
    private fun playBiliLive(index: Int) {
        val rooms = blItems.filter { it.live > 0 }
        val target = blItems.getOrNull(index) ?: return
        val idx = rooms.indexOfFirst { it.live == target.live }.coerceAtLeast(0)
        if (rooms.isEmpty()) return
        playFromList(
            urls = rooms.map { Bili.liveUrl(it.live) },
            index = idx,
            title = target.title,
            cover = target.cover,
            isLive = true,
            itemTitles = rooms.map { r -> if (r.author.isNotEmpty()) "${r.author} · ${r.title}" else r.title },
        )
    }

    /* ---- 番剧详情 ---- */

    private var blSeasonJob: Job? = null

    private fun showBiliSeason(seasonId: Long, preview: Bili.Video? = null) {
        currentScreen = "biliseason"
        renderBiliSeason(null, preview)
        blSeasonJob?.cancel()
        blSeasonJob = scope.launch {
            try {
                val s = withContext(Dispatchers.IO) { Bili.season(seasonId) }
                if (currentScreen == "biliseason") renderBiliSeason(s, preview)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (currentScreen == "biliseason") toast(Bili.readableFailure(e, "打开番剧"))
            }
        }
    }

    private fun renderBiliSeason(s: Bili.SeasonInfo?, preview: Bili.Video?, keepFocus: Boolean = false) {
        val focusedTag = if (keepFocus) root.findFocus()?.tag else null
        val phone = isPhone
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(if (phone) 14 else 56), dp(if (phone) 14 else 32), dp(if (phone) 14 else 56), dp(40))
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val posterW = dp(if (phone) 110 else 170)
        val posterH = posterW * 4 / 3
        val poster = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = Ui.bg(this@MainActivity, Ui.SURFACE_HI, Ui.R_CARD)
        }
        roundClip(poster)
        val coverUrl = s?.cover ?: preview?.cover.orEmpty()
        if (coverUrl.isNotEmpty()) {
            poster.tag = coverUrl
            imageLoader.load(coverUrl, posterW, posterH) { bmp -> if (poster.tag == coverUrl && bmp != null) poster.setImageBitmap(bmp) }
        }
        top.addView(poster, LinearLayout.LayoutParams(posterW, posterH))
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(if (phone) 14 else 28), 0, 0, 0)
        }
        info.addView(TextView(this).apply {
            text = s?.title ?: preview?.title.orEmpty()
            setTextSize(if (phone) 20f else 28f)
            setTextColor(TEXT_COLOR)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        if (s != null) {
            info.addView(TextView(this).apply {
                text = listOf(s.meta, if (s.score.isNotEmpty()) "★ ${s.score}" else "").filter { it.isNotEmpty() }.joinToString("    ")
                setTextSize(14f)
                setTextColor(Ui.TEXT_DIM)
                setPadding(0, dp(8), 0, 0)
            })
            info.addView(TextView(this).apply {
                text = listOf(
                    s.total,
                    if (s.views > 0) Bili.formatCount(s.views) + "播放" else "",
                    if (s.follows > 0) Bili.formatCount(s.follows) + (if (s.isDrama) "追剧" else "追番") else "",
                    if (s.danmaku > 0) Bili.formatCount(s.danmaku) + "弹幕" else "",
                ).filter { it.isNotEmpty() }.joinToString("  ·  ")
                setTextSize(13f)
                setTextColor(Ui.TEXT_FAINT)
                setPadding(0, dp(6), 0, 0)
            })
            if (s.desc.isNotBlank()) info.addView(TextView(this).apply {
                text = s.desc.trim()
                setTextSize(14f)
                setTextColor(Ui.TEXT_DIM)
                maxLines = if (phone) 3 else 4
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(12), 0, 0)
                setLineSpacing(0f, 1.15f)
            })
        } else {
            info.addView(TextView(this).apply {
                text = "正在加载…"
                setTextColor(Ui.TEXT_FAINT)
                setPadding(0, dp(10), 0, 0)
            })
        }
        top.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(top)

        if (s != null) {
            val urls = s.episodes.map { Bili.epUrl(it.id, it.cid) }
            var resume = if (urls.isNotEmpty()) resumeIndexOf(urls) else -1
            if (resume < 0 && s.lastEp > 0) resume = s.episodes.indexOfFirst { it.id == s.lastEp }
            fun play(i: Int) {
                if (urls.isEmpty()) return
                playFromList(
                    urls = urls,
                    index = i.coerceIn(0, urls.lastIndex),
                    title = s.title,
                    cover = s.cover,
                    itemTitles = s.episodes.map { it.label },
                    seriesKey = Bili.seasonSeriesKey(s.id),
                    sourceName = Bili.SOURCE_NAME,
                    sourceUrl = Bili.SOURCE_URL,
                    vodId = "ss${s.id}",
                )
            }
            val btns = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(20), 0, 0)
            }
            val playLabel = if (resume >= 0) "▶  继续 " + s.episodes[resume].label.take(16) else "▶  播放"
            btns.addView(button(playLabel, primary = true) { play(resume.coerceAtLeast(0)) }.apply { tag = "play" },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(50)))
            val followWord = if (s.isDrama) "追剧" else "追番"
            btns.addView(button(if (s.following) "✓ 已$followWord" else "♡ $followWord") {
                blRequireLogin {
                    blAct(followWord) { Bili.followSeason(s.id, !s.following) }.invoke {
                        toast(if (s.following) "已取消$followWord" else "已$followWord")
                        renderBiliSeason(s.copy(following = !s.following), preview, keepFocus = true)
                    }
                }
            }.apply { tag = "follow" }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(50)).apply { leftMargin = dp(12) })
            col.addView(btns)

            col.addView(TextView(this).apply {
                text = "选集（${s.episodes.size}）"
                setTextSize(20f)
                setTextColor(TEXT_COLOR)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, dp(28), 0, dp(12))
            })
            val grid = FlowRow(this).apply { rowSpacing = dp(10) }
            val chipW = if (phone) (resources.displayMetrics.widthPixels - dp(28) - dp(10)) / 2 else dp(220)
            s.episodes.forEachIndexed { i, ep ->
                val watched = prefs.isWatched(urls[i])
                val chip = TextView(this).apply {
                    text = ep.label + if (ep.badge.isNotEmpty()) "  ${ep.badge}" else ""
                    setTextSize(14f)
                    isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), 0, dp(14), 0)
                    isFocusable = true
                    isFocusableInTouchMode = true
                    tag = "ep$i"
                    setOnClickListener { play(i) }
                }
                applyFocusStyle(chip, if (i == resume) 0x33FB7299 else 0x22FFFFFF, chip, if (watched) Ui.TEXT_FAINT else TEXT_COLOR, ACCENT, focusScale = 1.04f, inset = 0, radiusDp = Ui.R_BTN, focusedText = INK)
                grid.addView(chip, ViewGroup.MarginLayoutParams(chipW, dp(48)).apply { rightMargin = dp(10) })
            }
            col.addView(grid)
        }
        val sc = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            setBackgroundColor(Ui.BG)
            addView(col)
        }
        setScreen(sc, focusFirst = false)
        (focusedTag?.let { t -> sc.findViewWithTag<View>(t) } ?: sc.findViewWithTag<View>("play"))?.requestFocus()
    }

    private fun backFromBiliSeason() {
        blSeasonJob?.cancel()
        blBackToPrevious()
    }

    /* --------------------------------------------------------------- 夸克网盘 */

    private val REQ_QUARK_LOGIN = 1004
    /** 从设置页的「账号」进来：返回 / 登录成功后都回到设置页 */
    private var qkFromSetup = false
    /** 左栏页签：all / 某个分类名 / search / share / account */
    private var qkTab = "all"
    private var qkQuery = ""
    private var qkSelection = 0
    private var qkCards = ArrayList<View>()
    private var qkStatus: TextView? = null
    /** 后台任务（扫描、豆瓣分类、转存分享）：一次只跑一个 */
    private var qkJob: Job? = null
    private var qkProgress = ""
    private var qkError = ""

    /**
     * 夸克网盘页：和红果短剧页同一套布局。左栏是分类（按豆瓣归类：电影 / 美剧 / 日剧 / 动漫……）、
     * 搜索、分享链接、账号；右栏是海报网格。点海报进 ZYTV 的详情页，看过的会出现在首页最近观看 / 收藏 / 追剧。
     */
    private fun showQuark() {
        currentScreen = "quark"
        val phone = isPhone
        val logged = Quark.loggedIn
        val entries = if (logged) QuarkLibrary.entries(this) else emptyList()
        val cats = QuarkLibrary.categories(entries)
        if (!logged) qkTab = "account"
        else if (qkTab !in setOf("all", "search", "share", "account") && qkTab !in cats) qkTab = "all"

        val rowRoot = LinearLayout(this).apply {
            orientation = if (phone) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            setPadding(dp(if (phone) 12 else 40), dp(if (phone) 12 else 22), dp(if (phone) 12 else 40), dp(16))
            setBackgroundColor(Ui.BG)
        }

        /* ---- 左栏 ---- */
        val left = LinearLayout(this).apply {
            orientation = if (phone) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            gravity = if (phone) Gravity.CENTER_VERTICAL else Gravity.NO_GRAVITY
        }
        // 手机上有底部 Tab，不需要返回按钮
        if (!phone) left.addView(button("返回") { showRecommend() }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)))
        if (!phone) left.addView(TextView(this).apply {
            text = "夸克网盘"
            setTextSize(24f)
            setTextColor(TEXT_COLOR)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            setPadding(dp(4), dp(14), 0, dp(2))
        })
        if (!phone && logged && prefs.quarkName.isNotEmpty()) left.addView(TextView(this).apply {
            text = prefs.quarkName
            setTextSize(12f)
            setTextColor(Ui.TEXT_FAINT)
            setPadding(dp(4), 0, 0, dp(6))
        })
        val tabs = ArrayList<Pair<String, String>>()
        if (logged) {
            tabs += "all" to "全部 ${entries.size}"
            cats.forEach { c -> tabs += c to "$c ${entries.count { it.displayCategory == c }}" }
            tabs += "search" to "搜索"
            tabs += "share" to "分享链接"
            tabs += "account" to "账号 / 扫描"
        } else {
            tabs += "account" to "登录"
        }
        var activeRow: View? = null
        val tabBox = LinearLayout(this).apply {
            orientation = if (phone) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        }
        tabs.forEach { (id, label) ->
            val active = id == qkTab
            val tv = TextView(this).apply {
                text = label
                setTextSize(16f)
                isSingleLine = true
                setPadding(dp(16), 0, dp(12), 0)
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = true
                isFocusableInTouchMode = true
                setTextColor(if (active) TEXT_COLOR else Ui.TEXT_DIM)
                if (active) setTypeface(typeface, Typeface.BOLD)
                setOnClickListener { selectQuarkTab(id) }
            }
            applyFocusStyle(
                tv,
                if (active) Ui.SURFACE_HI else Color.TRANSPARENT,
                tv,
                if (active) TEXT_COLOR else Ui.TEXT_DIM,
                Ui.FOCUS,
                focusScale = 1.03f,
                inset = 2,
                focusedText = Ui.BG,
            )
            tabBox.addView(tv, if (phone) {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)).apply { leftMargin = dp(4) }
            } else {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44))
            })
            if (active) activeRow = tv
        }
        if (phone) {
            left.addView(tabBox)
            rowRoot.addView(hScroll(left))
        } else {
            // 分类多的时候左栏也要能滚
            left.addView(ScrollView(this).apply {
                isVerticalScrollBarEnabled = false
                isFocusable = false
                addView(tabBox)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            rowRoot.addView(left, LinearLayout.LayoutParams(dp(190), ViewGroup.LayoutParams.MATCH_PARENT))
        }

        /* ---- 右栏 ---- */
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(if (phone) 0 else 28), dp(if (phone) 8 else 0), 0, 0)
        }
        val status = TextView(this).apply {
            setTextSize(13f)
            setPadding(dp(4), dp(6), 0, dp(4))
        }
        qkStatus = status
        var firstFocus: View? = null
        qkCards = ArrayList()
        when (qkTab) {
            "account" -> {
                right.addView(status)
                firstFocus = buildQuarkAccount(right, logged)
            }
            "share" -> {
                right.addView(status)
                firstFocus = buildQuarkShares(right)
            }
            "search" -> {
                val kw = field("按 OK 输入片名（只搜你网盘里扫到的）", qkQuery, autoIme = false)
                (kw as? NoScrollEditText)?.kbSuggest = true
                kw.imeOptions = EditorInfo.IME_ACTION_SEARCH or
                    EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
                val submit = {
                    (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                        ?.hideSoftInputFromWindow(root.windowToken, 0)
                    qkQuery = kw.text.toString().trim()
                    qkSelection = 0
                    showQuark()
                }
                kw.setOnEditorActionListener { _, actionId, _ ->
                    if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                        submit()
                        true
                    } else {
                        false
                    }
                }
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                row.addView(kw, LinearLayout.LayoutParams(0, dp(56), 1f))
                val btn = button("搜索", primary = true) { submit() }
                row.addView(btn, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(56)).apply { leftMargin = dp(10) })
                right.addView(row)
                right.addView(status)
                val hits = QuarkLibrary.search(entries, qkQuery)
                right.addView(quarkGrid(hits, phone), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
                firstFocus = qkCards.getOrNull(qkSelection.coerceIn(0, (qkCards.size - 1).coerceAtLeast(0)))
                    ?: if (qkQuery.isBlank()) kw else btn
            }
            else -> {
                right.addView(status)
                val list = if (qkTab == "all") entries else entries.filter { it.displayCategory == qkTab }
                right.addView(quarkGrid(list.sortedByDescending { it.updatedAt }, phone),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
                firstFocus = qkCards.getOrNull(qkSelection.coerceIn(0, (qkCards.size - 1).coerceAtLeast(0)))
            }
        }
        rowRoot.addView(right, if (phone) {
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        } else {
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        })

        setScreen(rowRoot, focusFirst = false)
        updateQuarkStatus()
        val target = firstFocus ?: activeRow
        rowRoot.post { target?.requestFocus() }

        // 登录后第一次进来：自动扫一遍网盘；之后 12 小时自动重扫一次（顺带检查分享订阅的更新）
        if (logged && qkJob?.isActive != true) {
            val age = System.currentTimeMillis() - prefs.quarkScanAt
            if (prefs.quarkScanAt == 0L || age > 12 * 60 * 60_000L) startQuarkScan(quiet = entries.isNotEmpty())
        }
    }

    private fun selectQuarkTab(id: String) {
        if (id == qkTab) {
            qkCards.getOrNull(0)?.requestFocus()
            return
        }
        qkTab = id
        qkSelection = 0
        showQuark()
    }

    /** 海报网格（一次画完：网盘里的片子数量有限，不需要续页） */
    private fun quarkGrid(list: List<QuarkLibrary.Entry>, phone: Boolean): ScrollView {
        val dm = resources.displayMetrics
        val rightDp = dm.widthPixels / dm.density - (if (phone) 40f else 80f + 190f + 28f)
        val cols = ((rightDp + 22f) / 154f).toInt().coerceIn(3, 12)
        val rowsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(8), dp(8), dp(8), dp(40))
        }
        val sc = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFocusable = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            addView(rowsBox)
        }
        var row: LinearLayout? = null
        list.take(800).forEachIndexed { i, e ->
            if (i % cols == 0) {
                row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    clipChildren = false
                    clipToPadding = false
                    setPadding(0, dp(14), 0, dp(10))
                }
                rowsBox.addView(row)
            }
            val card = posterCard(
                cover = e.poster,
                title = e.title,
                rating = e.rating,
                sub = if (e.series) "${e.displayCategory} · ${e.episodes.size} 集" else e.displayCategory + if (e.year.isNotEmpty()) " · ${e.year}" else "",
                onFocus = { qkSelection = i },
                onClick = {
                    qkSelection = i
                    openDetail(Quark.toSearchItem(e), from = "quark")
                },
            )
            row?.addView(card)
            qkCards.add(card)
        }
        val sel = qkSelection
        if (sel > 0) sc.post {
            val card = qkCards.getOrNull(sel) ?: return@post
            (card.parent as? View)?.let { r -> sc.scrollTo(0, (r.top - dp(40)).coerceAtLeast(0)) }
        }
        return sc
    }

    private fun updateQuarkStatus() {
        val st = qkStatus ?: return
        val busy = qkJob?.isActive == true
        val entries = if (Quark.loggedIn) QuarkLibrary.entries(this) else emptyList()
        st.text = when {
            busy && qkProgress.isNotEmpty() -> qkProgress
            qkError.isNotEmpty() -> qkError
            !Quark.loggedIn -> "还没登录夸克网盘"
            qkTab == "search" -> when {
                qkQuery.isBlank() -> "在网盘里已扫描到的 ${entries.size} 部里找"
                else -> "「$qkQuery」：${QuarkLibrary.search(entries, qkQuery).size} 部"
            }
            qkTab == "share" -> "贴一个夸克分享链接：转存到你网盘的 /ZYTV 目录，之后分享里有新集会自动跟进"
            qkTab == "account" -> if (prefs.quarkScanAt > 0) "上次扫描：${fmtTime(prefs.quarkScanAt)}" else "还没扫描过网盘"
            entries.isEmpty() -> "网盘里还没扫到视频：到「账号 / 扫描」重新扫描，或在「分享链接」里转存"
            else -> "共 ${entries.size} 部 · 上次扫描 ${fmtTime(prefs.quarkScanAt)}" +
                QuarkLibrary.pendingLookups(this).let { if (it > 0) " · $it 部待查豆瓣分类" else "" }
        }
        st.setTextColor(if (qkError.isNotEmpty() && !busy) Ui.DANGER else Ui.TEXT_FAINT)
    }

    private fun fmtTime(t: Long): String =
        if (t <= 0) "—" else java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA).format(java.util.Date(t))

    private fun quarkProgress(msg: String) = runOnUiThread {
        qkProgress = msg
        if (currentScreen == "quark") updateQuarkStatus()
    }

    /** 跑一个夸克后台任务；结束后（还在夸克页的话）重画页面 */
    private fun runQuarkTask(block: suspend () -> Unit) {
        if (qkJob?.isActive == true) {
            toast("夸克网盘还有任务在进行：${qkProgress.ifEmpty { "请稍等" }}")
            return
        }
        qkError = ""
        qkJob = scope.launch {
            try {
                block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                qkError = Quark.readableFailure(e, "操作")
            }
            qkProgress = ""
            qkJob = null
            if (currentScreen == "quark") showQuark()
        }
        updateQuarkStatus()
    }

    /** 扫描整个网盘 → 归类 → 查豆瓣分类。先把分享订阅的更新拉过来，扫描结果就是最新的 */
    private fun startQuarkScan(quiet: Boolean = false) {
        if (quiet && qkJob?.isActive == true) return
        runQuarkTask {
            val n = withContext(Dispatchers.IO) {
                quarkProgress("检查分享订阅有没有更新…")
                runCatching { QuarkShares.checkDue(this@MainActivity, prefs, Quark.api) }
                QuarkLibrary.scan(this@MainActivity, Quark.api) { quarkProgress(it) }.size
            }
            prefs.quarkScanAt = System.currentTimeMillis()
            if (!quiet && currentScreen != "quark") toast("夸克网盘扫描完成：$n 部")
            if (currentScreen == "quark" && qkTab != "account") showQuark()
            classifyQuark()
        }
    }

    /** 给还没分类的条目查豆瓣（走 LibreTV 服务器的代理）；网络问题时留着下次再查 */
    private suspend fun classifyQuark() {
        if (QuarkLibrary.pendingLookups(this) == 0) return
        try {
            withContext(Dispatchers.IO) { QuarkLibrary.classify(this@MainActivity, api) { quarkProgress(it) } }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            qkError = "豆瓣分类没查完（${describe(e)}），先按「电影 / 电视剧」显示，下次扫描时接着查"
        }
    }

    /** 账号区：登录 / 当前账号、重新扫描、补豆瓣分类、退出 */
    private fun buildQuarkAccount(right: LinearLayout, logged: Boolean): View? {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(10), dp(4), dp(24))
        }
        fun note(t: String) = box.addView(TextView(this).apply {
            text = t
            setTextSize(14f)
            setTextColor(Ui.TEXT_DIM)
            setPadding(0, dp(6), 0, dp(6))
            setLineSpacing(0f, 1.25f)
        })
        fun btn(label: String, primary: Boolean = false, onClick: () -> Unit): View {
            val b = button(label, primary) { onClick() }
            box.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(52)).apply { topMargin = dp(10) })
            return b
        }
        val first: View
        if (!logged) {
            note(if (isPhone) "点下面的按钮，再点「打开夸克 App 授权」，在夸克 App 里确认登录后回到 ZYTV 即可。没装夸克 App 的话可以改用网页登录（手机号验证码）。"
                else "会显示夸克官方的登录二维码，用手机夸克 App 扫一扫并确认即可；也可以改用网页登录。")
            note("手机和电视已经配对同步的话，在任意一端登录，另一端会自动同步登录态。")
            first = btn(if (isPhone) "用夸克 App 登录" else "扫码登录", primary = true) { openQuarkLogin() }
        } else {
            note("已登录：${prefs.quarkName.ifEmpty { "夸克用户" }}")
            val entries = QuarkLibrary.entries(this)
            note("媒体库：${entries.size} 部（剧 ${entries.count { it.series }} · 电影 ${entries.count { !it.series }}）" +
                QuarkLibrary.pendingLookups(this).let { if (it > 0) "，$it 部还没查豆瓣分类" else "" })
            first = btn("重新扫描网盘", primary = true) { startQuarkScan() }
            if (QuarkLibrary.pendingLookups(this) > 0) btn("补查豆瓣分类") { runQuarkTask { classifyQuark() } }
            btn("重新登录 / 换账号") { openQuarkLogin() }
            btn("退出登录") {
                AlertDialog.Builder(this)
                    .setTitle("退出夸克网盘？")
                    .setMessage("会清掉本机的登录态和媒体库（网盘里的文件不受影响）。配对的另一端同步后也会退出。")
                    .setPositiveButton("退出") { _, _ ->
                        qkJob?.cancel()
                        qkJob = null
                        Quark.logout(this)
                        requestSync()
                        showQuark()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
            note("扫描规则：一个文件夹里多数文件名带集数（S01E02、EP02、第2集、02）就当一部剧；「Season 2 / 第二季」这类文件夹按上一级的剧名 + 第 N 季；其余视频各算一部电影。分类按豆瓣：电影、国产剧、美剧、英剧、日剧、韩剧、港台剧、动漫、综艺、纪录片。")
        }
        right.addView(ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFocusable = false
            addView(box)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return first
    }

    private fun openQuarkLogin() {
        startActivityForResult(Intent(this, QuarkLoginActivity::class.java), REQ_QUARK_LOGIN)
    }

    private fun onQuarkLogin(data: Intent?) {
        val cookie = data?.getStringExtra(QuarkLoginActivity.EXTRA_COOKIE).orEmpty()
        if (cookie.isEmpty()) return
        val name = data?.getStringExtra(QuarkLoginActivity.EXTRA_NAME).orEmpty()
        val sameAccount = name.isNotEmpty() && name == prefs.quarkName
        if (!sameAccount) QuarkLibrary.clear(this)
        prefs.quarkCookie = cookie
        prefs.quarkName = name
        if (!sameAccount) prefs.quarkScanAt = 0L
        toast("已登录夸克：${name.ifEmpty { "夸克用户" }}")
        requestSync()
        qkTab = "all"
        qkError = ""
        if (qkFromSetup) {
            qkFromSetup = false
            showSetup()
            return
        }
        // showQuark 发现还没扫描过会自动开始扫描
        showQuark()
    }

    /** 分享链接区：输入框 + 订阅列表 */
    private fun buildQuarkShares(right: LinearLayout): View? {
        val kw = field("粘贴分享链接，例如 https://pan.quark.cn/s/abcd 提取码 1234", "", autoIme = false)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(kw, LinearLayout.LayoutParams(0, dp(56), 1f))
        val add = button("转存并订阅", primary = true) { addQuarkShare(kw.text.toString()) }
        row.addView(add, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(56)).apply { leftMargin = dp(10) })
        if (isPhone) {
            row.addView(button("扫码") { startScan() }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(56)).apply { leftMargin = dp(8) })
        }
        right.addView(row)

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, dp(24))
        }
        val subs = QuarkShares.list(prefs).sortedByDescending { it.addedAt }
        box.addView(sectionLabel(if (subs.isEmpty()) "还没有订阅的分享" else "已订阅 ${subs.size} 个分享（每 6 小时自动检查更新）"))
        subs.forEach { s ->
            val line = buildString {
                append(s.title)
                append("  ·  ")
                append(if (s.lastCheck > 0) "检查于 ${fmtTime(s.lastCheck)}" else "未检查")
                if (s.lastNew > 0) append("，新增 ${s.lastNew} 个")
                if (s.error.isNotEmpty()) append("  ·  ⚠ ${s.error}")
            }
            box.addView(button(line) { quarkShareMenu(s) }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52)).apply { topMargin = dp(8) })
        }
        if (subs.isNotEmpty()) {
            box.addView(button("全部立即检查更新") {
                runQuarkTask {
                    val n = withContext(Dispatchers.IO) {
                        quarkProgress("正在检查 ${subs.size} 个分享…")
                        QuarkShares.checkDue(this@MainActivity, prefs, Quark.api, force = true)
                    }
                    toast(if (n > 0) "转存了 $n 个新文件" else "分享都没有更新")
                    classifyQuark()
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(52)).apply { topMargin = dp(16) })
        }
        box.addView(TextView(this).apply {
            text = "电视上输入链接不方便的话：在手机 ZYTV 里粘贴或扫码添加，配对同步后电视这边的媒体库会在下次扫描时出现。" +
                "转存会占用你自己网盘的空间。"
            setTextSize(12f)
            setTextColor(Ui.TEXT_FAINT)
            setPadding(0, dp(16), 0, 0)
        })
        right.addView(ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFocusable = false
            addView(box)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return kw
    }

    /** 从一段文字里取出分享链接和提取码（「链接 提取码：xxxx」「链接?pwd=xxxx」都行） */
    private fun normalizeQuarkShare(raw: String): String? {
        val url = Regex("https?://pan\\.quark\\.cn/s/[^\\s，。]+").find(raw)?.value ?: return null
        if (url.contains("pwd=")) return url
        val code = Regex("(?:提取码|密码|pwd|code)\\s*[:：=]?\\s*([A-Za-z0-9]{4})").find(raw)?.groupValues?.get(1)
        return if (code == null) url else url + (if (url.contains('?')) "&" else "?") + "pwd=" + code
    }

    private fun addQuarkShare(raw: String) {
        val url = normalizeQuarkShare(raw)
        if (url == null) {
            toast("没找到夸克分享链接（https://pan.quark.cn/s/…）")
            return
        }
        if (!Quark.loggedIn) {
            toast("先登录夸克网盘")
            return
        }
        (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(root.windowToken, 0)
        runQuarkTask {
            val (sub, list) = withContext(Dispatchers.IO) {
                QuarkShares.add(this@MainActivity, prefs, Quark.api, url) { quarkProgress(it) }
            }
            requestSync()
            toast("已转存到 ${sub.dirPath}" + if (list.isEmpty()) "（没找到视频文件）" else "，${list.size} 部")
            classifyQuark()
            if (list.size == 1 && currentScreen == "quark") {
                val e = QuarkLibrary.entry(this@MainActivity, list[0].id) ?: list[0]
                qkJob = null
                openDetail(Quark.toSearchItem(e), from = "quark")
            } else {
                qkTab = "all"
            }
        }
    }

    private fun quarkShareMenu(s: QuarkShares.Sub) {
        AlertDialog.Builder(this)
            .setTitle(s.title)
            .setItems(arrayOf("打开", "立即检查更新", "取消订阅（已转存的文件保留）")) { _, which ->
                when (which) {
                    0 -> {
                        val e = QuarkLibrary.entries(this).firstOrNull { it.path.startsWith(s.dirPath) }
                        if (e != null) openDetail(Quark.toSearchItem(e), from = "quark") else toast("媒体库里还没有，先检查更新或重新扫描")
                    }
                    1 -> runQuarkTask {
                        quarkProgress("正在检查「${s.title}」…")
                        val n = withContext(Dispatchers.IO) { QuarkShares.check(this@MainActivity, prefs, Quark.api, s) }
                        toast(if (n > 0) "转存了 $n 个新文件" else "没有更新")
                    }
                    else -> {
                        QuarkShares.remove(prefs, s.id)
                        requestSync()
                        showQuark()
                    }
                }
            }
            .show()
    }

    /* --------------------------------------------------------------- 手机端 ⇄ 电视：配对、同步、遥控 */

    /**
     * 是不是手机（或平板）：电视（leanback / UI 模式为电视）走原来的界面，其余按手机适配。
     * 手机上竖屏、触摸操作；电视上横屏、遥控器操作。
     */
    /** 手机 / 电视界面：设置里可手动切换（「设备模式」），默认自动识别。切换后整个页面重建 */
    private val isPhone: Boolean by lazy { Ui.isPhoneMode(this) }

    /** 页面左右留白：电视按原值，手机统一收窄 */
    private fun sidePad(tv: Int): Int = if (isPhone) 16 else tv

    private val REQ_SCAN = 1003

    /** 电视设置页顶部的二维码内容：手机 ZYTV 扫它完成配对（地址 + 端口 + 口令） */
    private fun pairUri(): String {
        val ip = QrAddServer(this) { 0 }.localIp()
        val name = java.net.URLEncoder.encode(android.os.Build.MODEL ?: "电视", "UTF-8")
        return "zytv://pair?h=$ip&p=$REMOTE_PORT&t=${prefs.remoteToken}&n=$name"
    }

    /** 电视设置页顶部：「手机扫码同步」卡片（二维码 + 说明） */
    private fun syncQrCard(): LinearLayout {
        val running = ensureRemoteServer()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(18), dp(24), dp(18))
            background = Ui.bg(this@MainActivity, Ui.SURFACE, 20, 0, 1, Ui.STROKE)
        }
        val size = dp(150)
        card.addView(ImageView(this).apply {
            background = Ui.bg(this@MainActivity, 0xFFFFFFFF.toInt(), 12)
            setPadding(dp(7), dp(7), dp(7), dp(7))
            qrBitmap(pairUri(), size)?.let { setImageBitmap(it) }
        }, LinearLayout.LayoutParams(size + dp(14), size + dp(14)))
        val text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), 0, 0, 0)
        }
        text.addView(TextView(this).apply {
            setText("手机扫码同步")
            setTextSize(19f)
            setTextColor(TEXT_COLOR)
            setTypeface(typeface, Typeface.BOLD)
        })
        text.addView(TextView(this).apply {
            setText(
                "手机上装 ZYTV，打开「设置 → 扫码同步电视」扫这个码。\n" +
                    "配对后两边自动互相同步：看剧记录、播放进度、收藏、追剧、\n" +
                    "服务器、片源、直播源、播放设置、首页按钮，都以最近改的为准。\n" +
                    "手机上还能当遥控器用。",
            )
            setTextSize(13f)
            setTextColor(Ui.TEXT_DIM)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(6), 0, dp(6))
        })
        text.addView(TextView(this).apply {
            setText(if (running) "手机和电视要连同一个路由器" else "同步服务没启动（端口被占用），重开 App 试试")
            setTextSize(12f)
            setTextColor(if (running) Ui.TEXT_FAINT else Ui.DANGER)
        })
        card.addView(text, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return card
    }

    /** 手机设置页顶部：配对状态 + 扫码 / 立即同步 / 遥控 / 取消配对 */
    private fun phoneSyncCard(): LinearLayout {
        val card = card()
        val paired = prefs.isPaired
        card.addView(settingRow(
            if (paired) "已配对：${prefs.pairName.ifEmpty { prefs.pairHost }}" else "扫码同步电视",
            if (paired) syncSummary() else "扫电视「设置」页顶部的二维码",
        ) { startScan() })
        if (paired) {
            card.addView(divider())
            card.addView(settingRow("立即同步") { syncNow(silent = false) })
            card.addView(divider())
            card.addView(settingRow("遥控电视") { showRemote() })
            card.addView(divider())
            card.addView(settingRow("取消配对") {
                AlertDialog.Builder(this)
                    .setTitle("取消和「${prefs.pairName.ifEmpty { prefs.pairHost }}」的配对？")
                    .setMessage("两边已经同步的数据都保留，只是以后不再自动同步。")
                    .setPositiveButton("取消配对") { _, _ ->
                        prefs.clearPairing()
                        showSetup()
                    }
                    .setNegativeButton("返回", null)
                    .show()
            })
        }
        return card
    }

    private fun syncSummary(): String {
        val t = prefs.lastSyncAt
        if (t <= 0L) return "还没同步过"
        val min = (System.currentTimeMillis() - t) / 60_000
        return when {
            min < 1 -> "刚刚同步"
            min < 60 -> "$min 分钟前同步"
            min < 24 * 60 -> "${min / 60} 小时前同步"
            else -> "${min / 1440} 天前同步"
        }
    }

    private fun startScan() {
        startActivityForResult(Intent(this, ScanActivity::class.java), REQ_SCAN)
    }

    /** 扫到了电视的二维码：记下配对信息，马上同步一次 */
    private fun onScanned(text: String) {
        // 夸克网盘页里扫的是分享链接二维码
        if (text.contains("pan.quark.cn/s/")) {
            addQuarkShare(text)
            return
        }
        val pair = SyncClient.parsePair(text)
        if (pair == null) {
            toast("这不是 ZYTV 电视设置页的二维码")
            return
        }
        prefs.pairHost = pair.host
        prefs.pairPort = pair.port
        prefs.pairToken = pair.token
        prefs.pairName = pair.name
        toast("已配对「${pair.name.ifEmpty { pair.host }}」，正在同步…")
        syncNow(silent = false)
    }

    @Volatile
    private var syncing = false

    /**
     * 手机端和电视同步一次：把本机数据发给电视，电视合并后回传它那边的数据，本机再合并。
     * silent = 自动同步（回到前台、改了收藏/追剧之后），失败不打扰。
     */
    private fun syncNow(silent: Boolean) {
        if (!prefs.isPaired || syncing) return
        syncing = true
        val serverBefore = prefs.serverUrl
        scope.launch {
            val result = withContext(Dispatchers.IO) { SyncClient.sync(prefs) }
            syncing = false
            if (result.ok) {
                prefs.lastSyncAt = System.currentTimeMillis()
                if (result.name.isNotEmpty() && result.name != prefs.pairName) prefs.pairName = result.name
                if (result.changed) afterSyncApplied(serverBefore)
                if (!silent) toast(if (result.changed) "已同步：两边的数据合并好了" else "已同步：两边一致")
                if (!silent && currentScreen == "setup") showSetup()
            } else if (!silent) {
                toast("同步失败：${result.message}")
            }
        }
    }

    private var lastAutoSync = 0L

    /** 自动同步：回到前台时触发，20 秒内不重复 */
    private fun autoSync() {
        if (!isPhone || !prefs.isPaired) return
        val now = System.currentTimeMillis()
        if (now - lastAutoSync < 20_000L) return
        lastAutoSync = now
        syncNow(silent = true)
    }

    /** 改了收藏 / 追剧这类数据：稍等一下再同步（连着点几下只同步一次） */
    private val pendingSync = Runnable { syncNow(silent = true) }

    private fun requestSync() {
        if (!isPhone || !prefs.isPaired) return
        root.removeCallbacks(pendingSync)
        root.postDelayed(pendingSync, 3_000L)
    }

    /**
     * 同步改了本地数据之后：服务器地址变了就重新连接；否则把当前页面刷新成最新数据。
     * 电视端（被手机同步）和手机端（同步回来）都走这里。
     */
    private fun afterSyncApplied(serverBefore: String) {
        if (prefs.serverUrl.isNotEmpty() && prefs.serverUrl != serverBefore) {
            api = Api(prefs.serverUrl)
            imageLoader = ImageLoader(api)
            connectServer()
        }
        when (currentScreen) {
            "recommend" -> fillContinueRow()
            "history" -> showHistoryCards()
            "detail" -> {
                val item = openItem
                val d = lastDetail
                if (item != null && d != null) showDetail(item, d)
            }
        }
    }

    /* ---- 手机遥控器 ---- */

    private var remoteLoopGen = 0

    private fun showRemote() {
        currentScreen = "remote"
        val col = screen()
        col.addView(topBar("遥控电视", back = { showRecommend() }, tail = prefs.pairName.ifEmpty { prefs.pairHost }))
        val status = hintText("正在连接电视…")
        col.addView(status)

        fun send(k: String) {
            scope.launch(Dispatchers.IO) { SyncClient.key(prefs, k) }
        }
        fun bigButton(label: String, primary: Boolean = false, k: String): Button =
            button(label, primary) { send(k) }.apply {
                setTextSize(20f)
                minWidth = dp(96)
                minimumWidth = dp(96)
            }

        val pad = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(24), 0, dp(12))
        }
        fun row(vararg views: View): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            views.forEach { v ->
                addView(v, LinearLayout.LayoutParams(dp(104), dp(76)).apply { setMargins(dp(6), dp(6), dp(6), dp(6)) })
            }
        }
        fun spacer(): View = View(this)
        pad.addView(row(spacer(), bigButton("▲", k = "up"), spacer()))
        pad.addView(row(bigButton("◀", k = "left"), bigButton("OK", primary = true, k = "ok"), bigButton("▶", k = "right")))
        pad.addView(row(spacer(), bigButton("▼", k = "down"), spacer()))
        pad.addView(row(bigButton("返回", k = "back"), bigButton("菜单", k = "menu"), bigButton("⏯", k = "playpause")))
        // 电视在输入状态时出现：手机打字实时写进电视的输入框，「完成」= 电视上按确认 / 搜索
        val inputCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = Ui.bg(this@MainActivity, Ui.SURFACE, 16, 0, 1, ACCENT)
            visibility = View.GONE
        }
        val inputLabel = TextView(this).apply {
            setTextColor(ACCENT)
            setTextSize(14f)
            setPadding(0, 0, 0, dp(8))
        }
        inputCard.addView(inputLabel)
        val inputField = field("在这里打字，电视上同步显示", autoIme = false)
        inputCard.addView(inputField)
        var applyingRemote = false
        var lastTvText = ""
        var sendJob: Job? = null
        inputField.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) {
                if (applyingRemote) return
                val text = s?.toString().orEmpty()
                sendJob?.cancel()
                sendJob = scope.launch {
                    kotlinx.coroutines.delay(180)
                    withContext(Dispatchers.IO) { SyncClient.input(prefs, text, false) }
                }
            }
        })
        val submitInput = {
            sendJob?.cancel()
            val text = inputField.text.toString()
            scope.launch {
                val err = withContext(Dispatchers.IO) { SyncClient.input(prefs, text, true) }
                toast(err ?: "已在电视上确认")
                if (err == null) {
                    (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                        ?.hideSoftInputFromWindow(inputField.windowToken, 0)
                    inputField.clearFocus()
                }
            }
            Unit
        }
        inputField.imeOptions = EditorInfo.IME_ACTION_DONE
        inputField.setOnEditorActionListener { _, _, _ ->
            submitInput()
            true
        }
        val inputBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        inputBar.addView(button("完成", primary = true) { submitInput() })
        inputBar.addView(button("清空") { inputField.setText("") })
        inputCard.addView(inputBar)
        col.addView(inputCard, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })

        col.addView(pad)
        col.addView(hintText("电视上的 ZYTV 要在前台；看剧时：OK 暂停 / 播放，◀ ▶ 快退快进，▲ 快捷菜单，▼ 操作栏；电视在输入时，上方会出现输入框"))
        col.addView(button("同步数据") { syncNow(silent = false) }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply { topMargin = dp(8) })
        setScreen(ScrollView(this).apply { addView(col) }, focusFirst = false)

        // 每 1.5 秒问一次电视在干什么：在哪一页、有没有在输入。
        // 用代号防止「离开遥控页又马上回来」时新旧两个轮询同时跑
        val gen = ++remoteLoopGen
        scope.launch {
            var wasActive = false
            while (currentScreen == "remote" && gen == remoteLoopGen) {
                val st = withContext(Dispatchers.IO) { SyncClient.status(prefs) }
                if (currentScreen != "remote" || gen != remoteLoopGen) break
                status.text = when {
                    st == null -> "连不上电视：确认电视上 ZYTV 开着、两边在同一个路由器下"
                    st.optString("screen") == "player" -> "电视正在播放" + st.optString("title").let { if (it.isNotEmpty()) "：$it" else "" }
                    else -> "已连接「${prefs.pairName.ifEmpty { prefs.pairHost }}」"
                }
                status.setTextColor(if (st == null) Ui.DANGER else Ui.TEXT_DIM)
                val inp = st?.optJSONObject("input")
                val active = inp?.optBoolean("active") == true
                if (active) {
                    val pwd = inp!!.optBoolean("password")
                    inputLabel.text = "电视正在输入：" + inp.optString("label").ifEmpty { "文字" }
                    val wantType = when {
                        pwd -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                        inp.optBoolean("url") -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                        else -> InputType.TYPE_CLASS_TEXT
                    }
                    // 只在类型真的变了时才改：每次都设会让手机输入法重启、光标乱跳
                    if (inputField.inputType != wantType) inputField.inputType = wantType
                    val tvText = inp.optString("text")
                    // 电视那边内容变了（用遥控器打的），且手机没在打字：同步过来
                    if (!wasActive || (!inputField.hasFocus() && tvText != lastTvText)) {
                        applyingRemote = true
                        inputField.setText(tvText)
                        inputField.setSelection(tvText.length)
                        applyingRemote = false
                    }
                    lastTvText = tvText
                    if (inputCard.visibility != View.VISIBLE) {
                        inputCard.visibility = View.VISIBLE
                        inputField.requestFocus()
                        inputField.postDelayed({
                            (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                                ?.showSoftInput(inputField, InputMethodManager.SHOW_IMPLICIT)
                        }, 150)
                    }
                } else if (inputCard.visibility == View.VISIBLE) {
                    inputCard.visibility = View.GONE
                    (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                        ?.hideSoftInputFromWindow(inputField.windowToken, 0)
                }
                wasActive = active
                kotlinx.coroutines.delay(1_500)
            }
        }
    }

    /* --------------------------------------------------------------- 手机遥控 */

    /** MainActivity 是否在前台（播放器盖在上面时为 false） */
    @Volatile
    private var foreground = false

    /** 最近一次搜索词：手机页打开时回显 */
    private var lastQuery = ""

    private fun ensureRemoteServer(): Boolean {
        if (remoteServer != null) return true
        val srv = RemoteServer(REMOTE_PORT, prefs.remoteToken, remoteHandler)
        return if (srv.start()) {
            remoteServer = srv
            true
        } else {
            false
        }
    }

    /** 在主线程上执行并等结果（遥控请求跑在服务线程里，界面只能在主线程动） */
    private fun <T> onMain(timeoutMs: Long = 8_000L, block: () -> T): T? {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return block()
        val latch = java.util.concurrent.CountDownLatch(1)
        var out: T? = null
        var err: Throwable? = null
        runOnUiThread {
            try {
                out = block()
            } catch (t: Throwable) {
                err = t
            } finally {
                latch.countDown()
            }
        }
        latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        err?.let { throw it }
        return out
    }

    /** 手机上发起了搜索 / 打开详情：电视正在播放的话先回到主界面（播放进度在播放器 onStop 里已保存） */
    private fun bringToFront() {
        if (foreground) return
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
    }

    private fun remoteGroups(): List<Pair<String, List<SearchItem>>> =
        lastResults.groupBy { it.name }.map { it.key to it.value }

    private fun resultsJson(): org.json.JSONArray {
        val arr = org.json.JSONArray()
        remoteGroups().forEachIndexed { i, (title, items) ->
            val first = items.first()
            val srcs = items.map { it.sourceName }.distinct()
            arr.put(
                org.json.JSONObject()
                    .put("i", i)
                    .put("title", title)
                    .put("pic", first.pic)
                    .put("meta", listOfNotNull(
                        first.year.takeIf { it.isNotEmpty() },
                        if (srcs.size > 1) "${srcs.size} 个来源" else srcs.firstOrNull(),
                    ).joinToString(" · ")),
            )
        }
        return arr
    }

    private fun detailJson(): org.json.JSONObject {
        val item = openItem
            ?: return org.json.JSONObject().put("ok", false).put("state", "error").put("error", "电视上没有打开的详情")
        val d = lastDetail
        val o = org.json.JSONObject().put("ok", true)
        o.put("state", if (d != null) "ready" else if (detailState == "error") "error" else "loading")
        o.put("error", detailError)
        o.put("title", d?.info?.title?.takeIf { it.isNotEmpty() } ?: item.name)
        o.put("pic", d?.info?.cover?.takeIf { it.isNotEmpty() } ?: item.pic)
        o.put("meta", listOfNotNull(
            (d?.info?.year ?: item.year).takeIf { it.isNotEmpty() },
            d?.info?.area?.takeIf { it.isNotEmpty() },
            (d?.info?.remarks ?: item.remarks).takeIf { it.isNotEmpty() },
            item.sourceName.takeIf { it.isNotEmpty() },
        ).joinToString(" · "))
        o.put("desc", stripHtml(d?.info?.desc.orEmpty()))
        val eps = d?.episodes.orEmpty()
        val resume = resumeIndexOf(eps)
        o.put("playLabel", if (eps.isNotEmpty()) "在电视上" + primaryPlayLabel(eps, resume) else "")
        val arr = org.json.JSONArray()
        eps.forEachIndexed { i, u ->
            arr.put(org.json.JSONObject().put("i", i).put("status", when {
                i == resume -> "cur"
                prefs.isWatched(u) -> "done"
                prefs.progressOf(u) > 0 -> "part"
                else -> ""
            }))
        }
        o.put("episodes", arr)
        val sa = org.json.JSONArray()
        lastResults.filter { it.name == item.name }.distinctBy { it.sourceUrl }.forEachIndexed { i, a ->
            sa.put(org.json.JSONObject().put("i", i).put("name", a.sourceName.ifEmpty { "来源" })
                .put("current", a.sourceUrl == item.sourceUrl))
        }
        o.put("sources", sa)
        return o
    }

    /** 等电视上的详情加载完（最多 25 秒），再把详情回给手机 */
    private fun waitDetail(): org.json.JSONObject {
        val deadline = System.currentTimeMillis() + 25_000L
        while (System.currentTimeMillis() < deadline) {
            val st = onMain {
                when {
                    currentScreen != "detail" -> "gone"
                    lastDetail != null -> "ready"
                    else -> detailState
                }
            }
            if (st != "loading") break
            Thread.sleep(250)
        }
        return onMain { detailJson() } ?: org.json.JSONObject().put("ok", false).put("error", "电视没有响应")
    }

    private fun fail(msg: String): org.json.JSONObject = org.json.JSONObject().put("ok", false).put("error", msg)

    private val remoteHandler = object : RemoteServer.Handler {
        override fun state(): org.json.JSONObject = onMain {
            val o = org.json.JSONObject().put("ok", true).put("screen", currentScreen)
            o.put("query", lastQuery)
            o.put("input", inputJson())
            o.put("server", org.json.JSONObject()
                .put("url", prefs.serverUrl)
                .put("needed", prefs.serverUrl.isEmpty() || currentScreen == "serversettings"))
            o.put("recent", org.json.JSONArray(prefs.searchHistory().take(8)))
            o.put("hot", org.json.JSONArray(hotWords()))
            o.put("results", resultsJson())
            if (currentScreen == "detail") o.put("detail", detailJson())
            o
        } ?: fail("电视没有响应")

        override fun search(keyword: String): org.json.JSONObject {
            val kw = keyword.trim()
            if (kw.isEmpty()) return fail("请输入片名")
            val sources = onMain {
                bringToFront()
                searchDraft = kw
                lastQuery = kw
                searchField?.takeIf { it.isAttachedToWindow }?.setText(kw)
                toast("手机搜索：$kw")
                searchSources()
            }.orEmpty()
            if (sources.isEmpty()) return fail("电视上没有启用的片源，先去「片源管理」添加")
            val result = searchBlocking(kw, sources)
            onMain {
                prefs.addSearchHistory(kw)
                lastResults = result.items
                sourceFilter = ""
                resultsFrom = "home"
                job?.cancel()
                dismissProgress()
                if (result.items.isEmpty()) {
                    toast("没有找到「$kw」")
                    showHome()
                } else {
                    searchDraft = ""
                    showResults()
                }
            }
            return org.json.JSONObject().put("ok", true).put("query", kw)
                .put("failures", result.failures)
                .put("results", onMain { resultsJson() } ?: org.json.JSONArray())
        }

        override fun open(index: Int): org.json.JSONObject {
            val ok = onMain {
                val g = remoteGroups().getOrNull(index) ?: return@onMain false
                bringToFront()
                openDetail(g.second.first(), from = "results")
                true
            } ?: false
            return if (ok) waitDetail() else fail("结果已过期，请重新搜索")
        }

        override fun switchSource(index: Int): org.json.JSONObject {
            val ok = onMain {
                val item = openItem ?: return@onMain false
                val alt = lastResults.filter { it.name == item.name }.distinctBy { it.sourceUrl }
                    .getOrNull(index) ?: return@onMain false
                bringToFront()
                openDetail(alt)
                true
            } ?: false
            return if (ok) waitDetail() else fail("没有这个来源")
        }

        override fun play(episode: Int): org.json.JSONObject = onMain {
            val item = openItem
            val d = lastDetail
            if (item == null || d == null || d.episodes.isEmpty()) return@onMain fail("详情还没加载好")
            val idx = if (episode < 0) resumeIndexOf(d.episodes).coerceAtLeast(0) else episode.coerceIn(0, d.episodes.lastIndex)
            bringToFront()
            playEpisode(item, d, idx)
            org.json.JSONObject().put("ok", true)
                .put("message", if (d.episodes.size > 1) "电视开始播放第 ${idx + 1} 集" else "电视开始播放")
        } ?: fail("电视没有响应")

        override fun history(): org.json.JSONArray = onMain {
            val arr = org.json.JSONArray()
            prefs.history().take(30).forEachIndexed { i, h ->
                arr.put(org.json.JSONObject().put("i", i).put("title", h.title).put("pic", h.cover)
                    .put("sub", historySubtitle(h)))
            }
            arr
        } ?: org.json.JSONArray()

        override fun resume(index: Int): org.json.JSONObject = onMain {
            val h = prefs.history().take(30).getOrNull(index) ?: return@onMain fail("这条记录不存在了")
            bringToFront()
            resumeHistory(h)
            org.json.JSONObject().put("ok", true).put("message", "电视开始续播：" + h.title)
        } ?: fail("电视没有响应")

        override fun server(url: String, password: String): org.json.JSONObject {
            val u = url.trim().trimEnd('/').let { if (it.isNotEmpty() && !it.contains("://")) "http://$it" else it }
            if (u.isEmpty()) return fail("请填服务器地址")
            onMain {
                bringToFront()
                if (currentScreen != "serversettings") showServerSettings()
                serverUrlField?.setText(u)
                serverPwdField?.setText(password)
                toast("手机正在连接 $u …")
            }
            return try {
                val (st, a) = connectBlocking(u, password)
                onMain { applyConnected(u, password, st, a) }
                org.json.JSONObject().put("ok", true).put("message", "电视已连上服务器 v${st.version}")
            } catch (e: Exception) {
                val msg = onMain { describe(e) } ?: (e.message ?: "连接失败")
                onMain { toast("连接失败：$msg") }
                fail("连接失败：$msg")
            }
        }

        override fun input(text: String, done: Boolean): org.json.JSONObject =
            onMain { applyRemoteInput(text, done) } ?: fail("电视界面没有响应")

        override fun draft(text: String) {
            onMain(1_000L) {
                searchDraft = text
                val f = searchField
                if (currentScreen == "home" && f != null && f.isAttachedToWindow && f.text.toString() != text) {
                    f.setText(text)
                    f.setSelection(text.length)
                }
            }
        }

        override fun key(code: String) {
            val kc = when (code) {
                "up" -> KeyEvent.KEYCODE_DPAD_UP
                "down" -> KeyEvent.KEYCODE_DPAD_DOWN
                "left" -> KeyEvent.KEYCODE_DPAD_LEFT
                "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
                "ok" -> KeyEvent.KEYCODE_DPAD_CENTER
                "back" -> KeyEvent.KEYCODE_BACK
                "menu" -> KeyEvent.KEYCODE_MENU
                "playpause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                else -> return
            }
            // 只能注入到本 App 自己的窗口（App 在前台时有效），不需要额外权限
            runCatching { android.app.Instrumentation().sendKeyDownUpSync(kc) }
        }

        override fun image(url: String): ByteArray? {
            if (!url.startsWith("http://") && !url.startsWith("https://")) return null
            return api.imageBytes(url)
        }

        /** 手机发来同步：合并进电视本地，回传电视这边合并后的全部数据 */
        override fun sync(body: String): org.json.JSONObject {
            val remote = runCatching { org.json.JSONObject(body).optJSONObject("data") }.getOrNull()
                ?: return fail("同步数据格式不对")
            val serverBefore = prefs.serverUrl
            val changed = prefs.mergeSync(remote)
            if (changed) onMain { afterSyncApplied(serverBefore) }
            return org.json.JSONObject()
                .put("ok", true)
                .put("name", android.os.Build.MODEL ?: "电视")
                .put("data", prefs.exportSync())
        }

        override fun remoteStatus(): org.json.JSONObject = onMain {
            org.json.JSONObject()
                .put("ok", true)
                .put("screen", if (foreground) currentScreen else "player")
                .put("title", openItem?.name.orEmpty())
                .put("input", inputJson())
        } ?: fail("电视界面没有响应")
    }

    /** 采集站的简介常带 <p>/<br>/&nbsp; 这类标记，直接显示会很脏。 */
    private fun stripHtml(text: String): String =
        text.replace(Regex("<[^>]{0,40}>"), " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace(Regex("\\s+"), " ")
            .trim()

    /** 去掉括号注记、年份与标点，得到更可能被采集站命中的片名。 */
    private fun cleanKeyword(keyword: String): String =
        keyword
            .replace(Regex("[（(\\[【][^）)\\]】]*[）)\\]】]"), "")
            .replace(Regex("[·:：!！?？,，.。\\-—_~、|]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    /* --------------------------------------------------------------- 详情页 */

    /** 详情页状态：detail 还在路上时先画骨架，拿到数据再原地补全 */
    private var detailState = ""            // "" 已就绪 / "loading" / "error"
    private var detailError = ""
    /** 当前详情页对应的搜索结果，用于「换源 / 重试」原地重绘时比对请求是否已经过期 */
    private var openItem: SearchItem? = null
    /** 最近一次拿到的详情：从播放器回来时用它原地刷新「看到第几集」 */
    private var lastDetail: Detail? = null
    /** 详情页从哪进来：results / recommend / history，决定返回键回哪 */
    private var detailFrom = "results"

    private fun openDetail(item: SearchItem, from: String? = null) {
        // B 站的视频 / 番剧：用 B 站自己的详情页（Miao 样式），返回时回到来的地方
        if (Bili.isBiliItem(item) && item.vodId.isNotEmpty()) {
            blBackTo = from ?: currentScreen
            blVideoStack.clear()
            if (item.vodId.startsWith("ss")) {
                showBiliSeason(item.vodId.removePrefix("ss").toLongOrNull() ?: 0L)
            } else {
                showBiliVideo(item.vodId)
            }
            return
        }
        if (from != null) detailFrom = from
        openItem = item
        lastDetail = null
        detailError = ""
        detailState = "loading"
        // 先出骨架：点一下立刻有反应
        showDetail(item, null)

        val source = prefs.sources().firstOrNull { it.url == item.sourceUrl }
            ?: SourceConfig(item.sourceName, item.sourceUrl)
        job?.cancel()
        job = scope.launch {
            try {
                val detail = withContext(Dispatchers.IO) {
                    // 红果短剧不走 LibreTV / 采集站：直接用上游核心拿分集
                    when {
                        Hongguo.isHongguoItem(item) -> Hongguo.detail(item)
                        Quark.isQuarkItem(item) -> Quark.detail(this@MainActivity, item)
                        Bili.isBiliItem(item) -> Bili.detail(item)
                        else -> api.detail(item.vodId, source)
                    }
                }
                // 用户可能已经按返回或换了来源（data class 的相等性刚好够用）
                if (currentScreen != "detail" || openItem != item) return@launch
                if (detail.episodes.isEmpty()) {
                    detailState = "error"
                    detailError = "这个来源没有可播放地址"
                    showDetail(item, null)
                } else {
                    detailState = ""
                    showDetail(item, detail)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (currentScreen != "detail" || openItem != item) return@launch
                detailState = "error"
                detailError = when {
                    Hongguo.isHongguoItem(item) -> Hongguo.readableFailure(e, "获取选集")
                    Quark.isQuarkItem(item) -> Quark.readableFailure(e, "获取选集")
                    Bili.isBiliItem(item) -> Bili.readableFailure(e, "获取分 P")
                    else -> describe(e)
                }
                showDetail(item, null)
            }
        }
    }

    /** 某部剧「接着看」的位置：以观看历史的时间戳为准（用户可能回头重看过某一集） */
    private fun resumeIndexOf(episodes: List<String>): Int {
        val last = prefs.history().firstOrNull { h -> episodes.contains(h.playUrl) } ?: return -1
        var idx = episodes.indexOf(last.playUrl)
        // 那一集已经看完：接着看就是下一集
        if (prefs.isWatched(last.playUrl)) idx = if (idx < episodes.lastIndex) idx + 1 else -1
        return idx
    }

    private fun seriesKeyFor(item: SearchItem, title: String): String =
        when {
            Hongguo.isHongguoItem(item) -> Hongguo.seriesKey(item.vodId)
            Quark.isQuarkItem(item) -> Quark.seriesKey(item.vodId)
            Bili.isBiliItem(item) -> Bili.seriesKey(item.vodId)
            else -> HistoryEntry.seriesKeyOf(title, item.sourceUrl)
        }

    /**
     * 红果短剧：本地「追剧 / 收藏」只要还有一个在，红果账号里就保留追剧；
     * 两个都取消时再从账号里移除。
     */
    private fun syncHongguoFavorite(sourceUrl: String, vodId: String) {
        if (sourceUrl != Hongguo.SOURCE_URL || !HongguoAccount.loggedIn) return
        if (!vodId.matches(Regex("[0-9]{1,30}"))) return
        val want = prefs.followOf(sourceUrl, vodId) != null || prefs.isFavShow(sourceUrl, vodId)
        scope.launch {
            val err = withContext(Dispatchers.IO) { runCatching { HongguoAccount.setFavorite(vodId, want) }.exceptionOrNull() }
            toast(
                if (err == null) (if (want) "已同步到红果账号的追剧" else "已从红果账号的追剧移除")
                else HongguoAccount.readableFailure(err, "同步到红果账号"),
            )
        }
    }

    /** 从详情页起播：带上剧集标识和来源，最近播放才能按剧记录、点开回到详情 */
    private fun playEpisode(item: SearchItem, detail: Detail, index: Int, fromStart: Boolean = false) {
        val title = detail.info.title.ifEmpty { item.name }
        val cover = detail.info.cover.ifEmpty { item.pic }
        playFromList(
            urls = detail.episodes,
            index = index,
            title = title,
            cover = cover,
            fromStart = fromStart,
            seriesKey = seriesKeyFor(item, title),
            sourceName = item.sourceName,
            sourceUrl = item.sourceUrl,
            vodId = item.vodId,
        )
    }

    /** 详情页主按钮的文案：继续 / 播放 / 第几集 */
    private fun primaryPlayLabel(episodes: List<String>, resumeIndex: Int): String {
        val pos = if (resumeIndex >= 0) prefs.progressOf(episodes[resumeIndex]) else 0L
        return when {
            resumeIndex >= 0 && episodes.size > 1 && pos > 0 -> "继续观看 · 第 ${resumeIndex + 1} 集 · ${formatTime(pos)}"
            resumeIndex >= 0 && episodes.size > 1 -> "播放第 ${resumeIndex + 1} 集"
            resumeIndex >= 0 && pos > 0 -> "继续观看 · ${formatTime(pos)}"
            episodes.size == 1 -> "播放"
            else -> "从第 1 集播放"
        }
    }

    /**
     * 详情页（Infuse 风格）：整屏模糊海报做背景，左边大封面，右边片名 / 信息 / 简介 / 操作按钮，
     * 下面是来源切换和横向的选集条（看完的集压暗打勾，看到一半的显示进度）。
     */
    private fun showDetail(item: SearchItem, detail: Detail?) {
        currentScreen = "detail"
        lastDetail = detail
        val episodes = detail?.episodes.orEmpty()
        val title = detail?.info?.title?.takeIf { it.isNotEmpty() } ?: item.name
        val coverUrl = detail?.info?.cover?.takeIf { it.isNotEmpty() } ?: item.pic
        val compact = resources.displayMetrics.heightPixels / resources.displayMetrics.density < 620f

        val frame = FrameLayout(this)
        val bd = addBackdropLayers(frame)
        backdropUrl = ""
        val col = screen(padH = 56, padV = if (compact) 14 else 24)
        val phone = isPhone
        frame.addView(col, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        col.addView(topBar(
            "",
            back = { backFromDetail() },
            tail = when {
                episodes.size > 1 -> "共 ${episodes.size} 集"
                detailState == "loading" -> "加载中…"
                detailState == "error" -> "加载失败"
                else -> item.sourceName
            },
        ))

        /* ---- 头部：大封面 + 信息 ---- */
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
        }
        val pw = dp(if (phone) 96 else if (compact) 124 else 156)
        val cover = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Ui.SURFACE_HI)
            roundClip(this)
            elevation = dp(12).toFloat()
        }
        header.addView(cover, LinearLayout.LayoutParams(pw, pw * 3 / 2))

        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(if (phone) 14 else 32), 0, 0, 0)
        }
        info.addView(TextView(this).apply {
            text = title
            setTextSize(if (phone) 20f else if (compact) 26f else 32f)
            setTextColor(TEXT_COLOR)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        info.addView(TextView(this).apply {
            text = listOfNotNull(
                (detail?.info?.year ?: item.year).takeIf { it.isNotEmpty() },
                detail?.info?.area?.takeIf { it.isNotEmpty() },
                (detail?.info?.remarks ?: item.remarks).takeIf { it.isNotEmpty() },
                item.sourceName.takeIf { it.isNotEmpty() },
            ).joinToString("   ·   ").ifEmpty { " " }
            setTextSize(14f)
            setTextColor(Ui.TEXT_DIM)
            setPadding(0, dp(8), 0, 0)
        })
        val actor = detail?.info?.actor.orEmpty()
        val desc = stripHtml(detail?.info?.desc.orEmpty())
        if (actor.isNotEmpty()) {
            info.addView(TextView(this).apply {
                text = "主演  $actor"
                setTextSize(13f)
                setTextColor(Ui.TEXT_FAINT)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(6), 0, 0)
            })
        }
        if (desc.isNotEmpty()) {
            info.addView(TextView(this).apply {
                setText(desc)
                setTextColor(Ui.TEXT_DIM)
                setTextSize(14f)
                setLineSpacing(dp(4).toFloat(), 1f)
                maxLines = if (compact) 2 else 3
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(10), 0, 0)
            })
        }

        val resumeIndex = resumeIndexOf(episodes)
        val watchedCount = episodes.count { prefs.isStarted(it) }
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(16), 0, 0)
            clipChildren = false
        }
        var primaryAction: View? = null
        if (detail != null && episodes.isNotEmpty()) {
            val playBtn = button("▶   " + primaryPlayLabel(episodes, resumeIndex), primary = true) {
                playEpisode(item, detail, resumeIndex.coerceAtLeast(0))
            }
            primaryAction = playBtn
            actionRow.addView(playBtn)
            if (resumeIndex >= 0) {
                actionRow.addView(button("从头播放") { playEpisode(item, detail, 0, fromStart = true) })
            }
        }
        if (desc.length > 60) actionRow.addView(button("简介") { showDescDialog(title, desc) })
        // 收藏：收了的剧出现在首页「我的收藏」一行，点开回到这个详情页
        if (item.vodId.isNotEmpty() && item.sourceUrl.isNotEmpty()) {
            fun favLabel() = if (prefs.isFavShow(item.sourceUrl, item.vodId)) "★ 已收藏" else "☆ 收藏"
            lateinit var favBtn: Button
            favBtn = button(favLabel()) {
                val on = prefs.toggleFavShow(FavShow.of(item, title, coverUrl))
                favBtn.text = favLabel()
                requestSync()
                toast(if (on) "已收藏，首页「我的收藏」里能找到" else "已取消收藏")
                // 红果：收藏也同步到红果账号的追剧（收藏）
                syncHongguoFavorite(item.sourceUrl, item.vodId)
            }
            actionRow.addView(favBtn)
        }
        // 追剧：追了的剧出现在首页「追剧」行，有新集数时排最前、标「新 N 集」
        if (item.vodId.isNotEmpty() && item.sourceUrl.isNotEmpty() && episodes.size > 1) {
            fun followLabel() = if (prefs.followOf(item.sourceUrl, item.vodId) != null) "✓ 已追剧" else "＋ 追剧"
            lateinit var followBtn: Button
            followBtn = button(followLabel()) {
                val on = prefs.toggleFollow(
                    FollowShow(
                        title = title,
                        cover = coverUrl,
                        vodId = item.vodId,
                        sourceName = item.sourceName,
                        sourceUrl = item.sourceUrl,
                        episodeCount = episodes.size,
                        seenCount = episodes.size,
                    ),
                )
                followBtn.text = followLabel()
                requestSync()
                toast(if (on) "已追剧：有新集数时会出现在首页「追剧」最前面" else "已取消追剧")
                // 红果：登录了账号就同步到红果 App 的追剧（收藏）
                syncHongguoFavorite(item.sourceUrl, item.vodId)
            }
            actionRow.addView(followBtn)
        }
        // 打开了已追的剧的详情：看到了最新集数，「新 N 集」标记清掉
        if (detail != null && episodes.isNotEmpty()) prefs.ackFollow(item.sourceUrl, item.vodId, episodes.size, coverUrl)
        if (actionRow.childCount > 0) info.addView(hScroll(actionRow).apply { clipChildren = false })

        header.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(header)

        if (coverUrl.isNotEmpty()) {
            imageLoader.load(coverUrl, dp(240), dp(360)) { bmp -> bmp?.let { cover.setImageBitmap(it) } }
            setBackdrop(bd, coverUrl, delayMs = 0L)
        }

        /* ---- 来源：一个源挂了立刻换下一个，这是聚合客户端的核心操作 ---- */
        val alternatives = lastResults
            .filter { it.name == item.name }
            .distinctBy { it.sourceUrl }
        if (alternatives.size > 1) {
            val sourceRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(if (compact) 8 else 14), 0, 0)
            }
            sourceRow.addView(TextView(this).apply {
                text = "来源"
                setTextSize(13f)
                setTextColor(Ui.TEXT_FAINT)
                setPadding(0, 0, dp(12), 0)
            })
            alternatives.take(10).forEach { alt ->
                val current = alt.sourceUrl == item.sourceUrl
                sourceRow.addView(chip(
                    (if (current) "● " else "") + alt.sourceName.ifEmpty { "来源" },
                    active = current,
                ) {
                    if (!current) openDetail(alt)
                })
            }
            col.addView(hScroll(sourceRow))
        }

        /* ---- 选季（红果短剧：每一季是一部独立的剧，这里把同名的各季串起来） ---- */
        if (Hongguo.isHongguoItem(item)) {
            val host = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(if (compact) 8 else 14), 0, 0)
                visibility = View.GONE
            }
            col.addView(host)
            seasonHost = host
            val cached = hgSeasons[item.vodId]
            if (cached != null) fillSeasonRow(host, item, cached) else loadSeasons(item, title)
        } else {
            seasonHost = null
        }

        if (episodes.isEmpty()) {
            col.addView(TextView(this).apply {
                text = when (detailState) {
                    "loading" -> "正在获取选集…"
                    "error" -> "获取失败：$detailError"
                    else -> ""
                }
                setTextSize(15f)
                setTextColor(if (detailState == "error") Ui.DANGER else Ui.TEXT_DIM)
                setPadding(0, dp(18), 0, 0)
            })
            if (detailState == "error") {
                val retry = button("重试", primary = true) { openDetail(item) }
                col.addView(retry, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply { topMargin = dp(10) })
                if (primaryAction == null) primaryAction = retry
            }
            setScreen(frame, focusFirst = false)
            col.post { (primaryAction ?: firstFocusable(col))?.requestFocus() }
            return
        }

        /* ---- 选集：多行网格（单集电影不需要） ---- */
        val tiles = ArrayList<View>()
        var gridScroll: ScrollView? = null
        if (episodes.size > 1 && detail != null) {
            val labelRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(if (compact) 8 else 14), 0, 0)
            }
            labelRow.addView(TextView(this).apply {
                text = buildString {
                    append("选集  ·  共 ${episodes.size} 集")
                    if (watchedCount > 0) append("  ·  看过 $watchedCount")
                }
                setTextSize(14f)
                setTextColor(TEXT_COLOR)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, 0, dp(16), 0)
            })
            // 集数多时给区段跳转：「1-50」「51-100」…… 遥控器不用一行一行按下去
            if (episodes.size > 50) {
                val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                for (start in episodes.indices step 50) {
                    val end = minOf(start + 50, episodes.size)
                    chips.addView(chip("${start + 1}-$end") { tiles.getOrNull(start)?.requestFocus() })
                }
                labelRow.addView(hScroll(chips), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            col.addView(labelRow)

            // 每行放几集：按屏宽算（格子 108dp + 间距 10dp，左右各留 56dp 页边距）
            val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
            val sidePadDp = 2f * sidePad(56)
            val columns = ((widthDp - sidePadDp + 10f) / 118f).toInt().coerceIn(if (phone) 2 else 4, 14)
            val rowsBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
                setPadding(dp(4), dp(8), dp(4), dp(24))
            }
            var row: LinearLayout? = null
            episodes.forEachIndexed { i, url ->
                if (i % columns == 0) {
                    val r = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        clipChildren = false
                        clipToPadding = false
                        setPadding(0, dp(5), 0, dp(5))
                    }
                    rowsBox.addView(r)
                    row = r
                }
                val tile = episodeTile(i, url, i == resumeIndex) { playEpisode(item, detail, i) }
                row?.addView(tile)
                tiles.add(tile)
            }
            val sc = ScrollView(this).apply {
                isVerticalScrollBarEnabled = false
                isFocusable = false
                descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
                clipChildren = false
                clipToPadding = false
                addView(rowsBox)
            }
            col.addView(sc, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            gridScroll = sc
        }

        setScreen(frame, focusFirst = false)
        val target = primaryAction
        col.post {
            // 默认焦点落在「继续观看」上：一进详情页按 OK 就接着看
            target?.requestFocus()
            // 接着看的那一集不在第一屏：把它所在的那一行滚上来
            val resumeTile = if (resumeIndex > 0) tiles.getOrNull(resumeIndex) else null
            val resumeRow = resumeTile?.parent as? View
            if (resumeRow != null) gridScroll?.scrollTo(0, (resumeRow.top - dp(8)).coerceAtLeast(0))
        }
    }

    /* ---- 红果分季 ---- */

    /** 当前详情页上「选季」那一行的容器；季列表异步回来时就地填进去，不重建整页（不抢焦点） */
    private var seasonHost: LinearLayout? = null
    /** 剧 ID → 它所在那部剧的全部季。同一部剧的每一季都指向同一个列表 */
    private val hgSeasons = HashMap<String, List<Hongguo.Season>>()
    private val hgSeasonsLoading = HashSet<String>()

    private fun loadSeasons(item: SearchItem, title: String) {
        if (!hgSeasonsLoading.add(item.vodId)) return
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { Hongguo.seasons(item.vodId, title) }.getOrNull()
            }
            hgSeasonsLoading.remove(item.vodId)
            // 请求失败不缓存：下次进详情页再试
            val list = result ?: emptyList()
            if (result != null) {
                list.forEach { hgSeasons[it.id] = list }
                if (list.isEmpty()) hgSeasons[item.vodId] = emptyList()
            }
            val host = seasonHost ?: return@launch
            if (currentScreen != "detail" || openItem?.vodId != item.vodId) return@launch
            fillSeasonRow(host, item, list)
        }
    }

    private fun fillSeasonRow(host: LinearLayout, item: SearchItem, seasons: List<Hongguo.Season>) {
        host.removeAllViews()
        if (seasons.size < 2) {
            host.visibility = View.GONE
            return
        }
        host.addView(TextView(this).apply {
            text = "选季"
            setTextSize(14f)
            setTextColor(TEXT_COLOR)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, dp(16), 0)
        })
        val cards = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(4), dp(6), dp(24), dp(6))
        }
        // 当前这一季的封面：接口不会把自己列进「相关作品」，用详情页的封面
        val ownCover = lastDetail?.info?.cover?.takeIf { it.isNotEmpty() } ?: item.pic
        seasons.forEach { season ->
            val current = season.id == item.vodId
            cards.addView(seasonCard(season, current, if (current) ownCover else season.cover) {
                if (!current) openDetail(season.toSearchItem())
            })
        }
        host.addView(hScroll(cards).apply { clipChildren = false }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        host.visibility = View.VISIBLE
    }

    /** 选季卡片：小封面 + 「第二季」+ 集数；当前这一季底色偏暖、写「正在看」 */
    private fun seasonCard(season: Hongguo.Season, current: Boolean, cover: String, onClick: () -> Unit): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            setPadding(dp(6), dp(6), dp(16), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(84),
            ).apply { rightMargin = dp(10) }
            setOnClickListener { onClick() }
        }
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Ui.SURFACE_HI)
        }
        roundClip(img, 8)
        card.addView(img, LinearLayout.LayoutParams(dp(54), dp(72)))
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, 0, 0)
        }
        val label = TextView(this).apply {
            text = season.label
            setTextSize(15f)
            setTypeface(typeface, Typeface.BOLD)
            isSingleLine = true
        }
        texts.addView(label)
        texts.addView(TextView(this).apply {
            text = when {
                current -> "正在看"
                season.episodeCount > 0 -> "${season.episodeCount} 集"
                else -> ""
            }
            setTextSize(12f)
            setTextColor(if (current) ACCENT else Ui.TEXT_FAINT)
            isSingleLine = true
            setPadding(0, dp(3), 0, 0)
        })
        card.addView(texts)
        applyFocusStyle(
            card,
            normalBg = if (current) 0xFF2A1E16.toInt() else Ui.SURFACE,
            textView = label,
            normalText = TEXT_COLOR,
            focusedBg = Ui.FOCUS,
            focusScale = 1.05f,
            inset = 0,
            radiusDp = Ui.R_BTN,
            focusedText = Ui.BG,
        )
        img.tag = cover
        imageLoader.load(cover, dp(108), dp(144)) { bmp ->
            if (img.tag == cover && bmp != null) img.setImageBitmap(bmp)
        }
        return card
    }

    /** 选集格：「第 N 集」+ 状态（看完 / 看到几分几秒 / 上次看到这），聚焦反白 */
    private fun episodeTile(index: Int, url: String, isResume: Boolean, onClick: () -> Unit): LinearLayout {
        val watched = prefs.isWatched(url)
        val pos = prefs.progressOf(url)
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isFocusable = true
            isFocusableInTouchMode = true
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(dp(108), dp(62)).apply { rightMargin = dp(10) }
            setOnClickListener { onClick() }
        }
        val num = TextView(this).apply {
            text = "第 ${index + 1} 集"
            setTextSize(15f)
            gravity = Gravity.CENTER
            isSingleLine = true
        }
        val status = TextView(this).apply {
            text = when {
                watched -> "✓ 看完"
                pos > 0 -> "看到 " + formatTime(pos)
                isResume -> "接着看这集"
                else -> ""
            }
            setTextSize(11f)
            gravity = Gravity.CENTER
            setTextColor(if (watched) Ui.TEXT_FAINT else ACCENT)
            visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        }
        tile.addView(num)
        tile.addView(status)
        val normalText = if (watched) Ui.TEXT_FAINT else TEXT_COLOR
        num.setTextColor(normalText)
        applyFocusStyle(
            tile,
            normalBg = if (watched) 0xFF111115.toInt() else if (isResume) 0xFF2A1E16.toInt() else Ui.SURFACE,
            textView = num,
            normalText = normalText,
            focusedBg = Ui.FOCUS,
            focusScale = 1.08f,
            inset = 0,
            radiusDp = Ui.R_BTN,
            focusedText = Ui.BG,
            onFocusChanged = { has -> if (has) revealInRow(tile) },
        )
        return tile
    }

    /** 完整简介：详情页只留 3 行，全文放弹窗里 */
    private fun showDescDialog(title: String, text: String) {
        val box = ScrollView(this).apply {
            setPadding(dp(24), dp(8), dp(24), dp(8))
            addView(TextView(this@MainActivity).apply {
                setText(text)
                setTextSize(15f)
                setTextColor(Ui.TEXT_DIM)
                setLineSpacing(dp(6).toFloat(), 1f)
            })
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("关闭", null)
            .show()
    }

    /** 详情页的返回目标：从哪来回哪去 */
    private fun backFromDetail() {
        when (detailFrom) {
            "history" -> showHistoryCards()
            "recommend" -> showRecommend()
            "browse" -> showBrowse()
            "hongguo" -> showHongguo()
            "quark" -> showQuark()
            "bili" -> showBili()
            else -> if (lastResults.isNotEmpty()) showResults() else showRecommend()
        }
    }

    /** 结果页的返回目标：从搜索页搜的回搜索页，从首页海报搜的直接回首页 */
    private fun backFromResults() {
        if (resultsFrom == "home") showHome() else showRecommend()
    }

    /** 从 m3u8 路径里取一个可读标签，例如 .../HD国语版/index.m3u8 → HD国语版 */
    private fun labelOf(url: String): String {
        val parts = url.substringBefore('?').split('/')
        return when {
            parts.size >= 2 -> parts[parts.size - 2]
            else -> ""
        }
    }

    /** 单集播放（老版本的历史记录用这个） */
    private fun play(url: String, title: String, isLive: Boolean = false, cover: String = "") =
        playFromList(listOf(url), 0, title, cover = cover, isLive = isLive)

    /**
     * 直播：把整个频道列表交给播放器，而不是只传当前这一个。
     * 播放器据此提供「上一频道 / 下一频道」，切台时不用退回列表重选。
     */
    private fun playLive(channels: List<Channel>, index: Int) {
        if (channels.isEmpty()) return
        val idx = index.coerceIn(0, channels.lastIndex)
        playFromList(
            urls = channels.map { it.url },
            index = idx,
            title = channels[idx].name,
            isLive = true,
            itemTitles = channels.map { it.name },
        )
    }

    /** 整季播放：把整个集数列表交给播放器，一集放完自动进下一集 */
    private fun playFromList(
        urls: List<String>,
        index: Int,
        title: String,
        cover: String = "",
        fromStart: Boolean = false,
        isLive: Boolean = false,
        itemTitles: List<String> = emptyList(),
        seriesKey: String = "",
        sourceName: String = "",
        sourceUrl: String = "",
        vodId: String = "",
    ) {
        if (urls.isEmpty()) return
        CrashLog.breadcrumb("打开播放：$title（${if (isLive) "直播" else sourceName.ifEmpty { "点播" }}，第 ${index + 1}/${urls.size} 项）")
        // 直播统一走服务端代理：地方台直连经常被地区限制或断流，网页版就是靠代理播的
        // B 站直播间（bililive://）不走代理：播放器现场取地址
        val finalUrls = if (isLive) urls.map { if (Bili.isLive(it)) it else api.proxyUrl(it) } else urls
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            putStringArrayListExtra(PlayerActivity.EXTRA_URLS, ArrayList(finalUrls))
            if (isLive) putExtra(PlayerActivity.EXTRA_COOKIE, api.sessionCookie)
            // 每一集/每个频道各自的标题：切台后片名要跟着变，不能一直显示进来时的那个
            if (itemTitles.isNotEmpty()) {
                putStringArrayListExtra(PlayerActivity.EXTRA_ITEM_TITLES, ArrayList(itemTitles))
            }
            putExtra(PlayerActivity.EXTRA_INDEX, index.coerceIn(0, urls.size - 1))
            putExtra(PlayerActivity.EXTRA_TITLE, title)
            putExtra(PlayerActivity.EXTRA_COVER, cover)
            // 「从头播放」要忽略续播记录，否则点它会接着上次的位置放
            putExtra(PlayerActivity.EXTRA_FROM_START, fromStart)
            putExtra(PlayerActivity.EXTRA_IS_LIVE, isLive)
            putExtra(PlayerActivity.EXTRA_SERIES_KEY, seriesKey)
            putExtra(PlayerActivity.EXTRA_SOURCE_NAME, sourceName)
            putExtra(PlayerActivity.EXTRA_SOURCE_URL, sourceUrl)
            putExtra(PlayerActivity.EXTRA_VOD_ID, vodId)
        })
    }

    /* ------------------------------------------------------------ 简易适配器 */

    /* --------------------------------------------------------------- 直播页 */

    private fun showLive() {
        currentScreen = "live"
        val sources = prefs.liveSources()
        if (sources.isEmpty() && !liveShowFavorites) {
            addLiveDialog()
            return
        }
        val active = prefs.activeLiveUrl.ifEmpty { sources.firstOrNull()?.url.orEmpty() }
        val activeLabel = sources.firstOrNull { it.url == active }?.label ?: "未命名"

        // 收藏夹：不分直播源，直接铺收藏列表
        if (liveShowFavorites) {
            val favs = favoritesAsChannels()
            renderLivePage(
                shown = favs,
                title = "收藏夹",
                tail = if (favs.isEmpty()) "还没有收藏" else "${favs.size} 个频道 · 不分直播源",
                activeLabel = activeLabel,
            )
            return
        }

        if (liveChannelSource != active || liveChannels.isEmpty()) {
            // 源变了（或首次进入）就清掉上一次的分组/可用筛选，否则可能筛出空列表
            liveGroupFilter = ""
            liveOnlyAlive = false
            runApi("正在加载频道…", { api.liveChannels(active) }, { list ->
                liveChannels = list
                liveChannelSource = active
                liveProbeResult.clear()
                if (list.isEmpty()) toast("没解析到频道，换个直播源试试") else showLive()
            })
            return
        }

        // 有的 m3u 没有 group-title（iptv-org 的 streams/cn.m3u 就是），服务端只能全给「其他」，
        // 这种时候按频道名兜底归类，总比 500 行挤在一起强
        val channels = if (hasUsableGroups()) liveChannels else liveChannels.map { c ->
            c.copy(group = inferLiveGroup(c.name))
        }
        var shown = channels
        if (liveGroupFilter.isNotEmpty()) shown = shown.filter { it.group == liveGroupFilter }
        if (liveOnlyAlive) shown = shown.filter { liveProbeResult[it.url] == true }

        val dead = liveProbeResult.count { !it.value }
        val tail = buildString {
            append("${shown.size}/${channels.size} 个频道")
            if (liveProbeResult.isNotEmpty()) append(" · 死链 $dead")
        }
        renderLivePage(shown, "直播", tail, activeLabel)
    }

    /** 直播页统一的渲染：频道列表 + 顶部操作条，两种模式（当前源 / 收藏夹）共用 */
    private fun renderLivePage(shown: List<Channel>, title: String, tail: String, activeLabel: String) {
        liveShown = shown
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(40), dp(20), dp(40), dp(16))
        }
        col.addView(topBar(title, back = { showRecommend() }, tail = tail))

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        if (liveShowFavorites) {
            bar.addView(button("返回频道") { liveShowFavorites = false; showLive() })
        } else {
            bar.addView(button("源：" + activeLabel.take(12)) { pickLiveSource() })
            bar.addView(button("添加直播源") { addLiveDialog() })
            bar.addView(button("删除") { removeLiveSourceDialog() })
            bar.addView(
                button(if (liveGroupFilter.isEmpty()) "分组" else "分组：" + liveGroupFilter.take(10)) {
                    val groups = listOf("全部分组") + liveShown.map { it.group }.distinct().sorted()
                    AlertDialog.Builder(this)
                        .setTitle("按分组筛选")
                        .setItems(groups.toTypedArray()) { _, which ->
                            liveGroupFilter = if (which == 0) "" else groups[which]
                            showLive()
                        }
                        .show()
                },
            )
        }
        bar.addView(button(if (liveShowFavorites) "收藏夹中" else "收藏夹") {
            if (!liveShowFavorites) liveShowFavorites = true
            showLive()
        })
        bar.addView(button("测活") { probeLiveChannels(liveShown) })
        if (!liveShowFavorites) {
            bar.addView(button(if (liveOnlyAlive) "只看可用 ✓" else "只看可用") {
                if (!liveOnlyAlive && liveProbeResult.isEmpty()) {
                    // 还没测过就开筛选只会得到空列表，先提示去测活
                    toast("还没有测活结果，先点「测活」")
                } else {
                    liveOnlyAlive = !liveOnlyAlive
                    showLive()
                }
            })
        }
        col.addView(hScroll(bar))

        col.addView(hintText("选中频道后：按右键收藏 ★，按左键取消收藏"))

        val sorted = shown.sortedWith(compareBy({ it.group }, { it.name }))
        liveSorted = sorted
        val listView = newList()
        liveListView = listView
        // 单焦点遥控器上「先选中行、再挪到按钮点收藏」根本走不通，
        // 所以收藏/取消收藏直接绑在列表的左右键上，按完原地刷新星标
        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = liveSorted.size
            override fun getItem(position: Int): Any = liveSorted[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = (convertView as? TextView) ?: TextView(this@MainActivity).apply {
                    setTextSize(17f)
                    setPadding(dp(18), dp(12), dp(18), dp(12))
                    isFocusable = true
                    isFocusableInTouchMode = true
                }
                val ch = liveSorted[position]
                tv.text = liveRowLabel(ch)
                tv.setOnClickListener { playLive(liveSorted, position) }
                applyFocusStyle(tv, Color.TRANSPARENT, tv)
                return tv
            }
        }
        listView.adapter = adapter
        listView.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                livePos = position
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        // 原地刷新某一行的文字：既保留焦点，也避免 notifyDataSetChanged 把选中位置打回 0
        fun refreshRow(pos: Int) {
            val child = listView.getChildAt(pos - listView.firstVisiblePosition) as? TextView
            liveSorted.getOrNull(pos)?.let { child?.text = liveRowLabel(it) }
        }
        listView.setOnItemClickListener { _, _, position, _ ->
            playLive(liveSorted, position)
        }
        listView.setOnKeyListener { v, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            // 用自己记的 livePos：selectedItemPosition 在数据刷新后会失效
            val pos = livePos
            val isOk = keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
            when {
                // 有些遥控器的 OK 不走 onItemClick，这里兜一下
                isOk -> {
                    playLive(liveSorted, pos)
                    true
                }
                keyCode == KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val ch = liveSorted.getOrNull(pos) ?: return@setOnKeyListener false
                    if (!prefs.isFavorite(ch.url)) {
                        prefs.toggleFavorite(FavLive(ch.name, ch.url, ch.group))
                        toast("已收藏：${ch.name}")
                        refreshRow(pos)
                    } else {
                        toast("已经在收藏夹里了")
                    }
                    true
                }
                keyCode == KeyEvent.KEYCODE_DPAD_LEFT -> {
                    val ch = liveSorted.getOrNull(pos) ?: return@setOnKeyListener false
                    if (prefs.isFavorite(ch.url)) {
                        prefs.toggleFavorite(FavLive(ch.name, ch.url, ch.group))
                        toast("已取消收藏：${ch.name}")
                        if (liveShowFavorites) showLive() else refreshRow(pos)
                    } else {
                        toast("这个频道还没收藏")
                    }
                    true
                }
                else -> false
            }
        }
        col.addView(listView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setScreen(col)
        listView.requestFocus()
    }

    /** 行首色点：绿=测活通过，红=连不上，没有点=还没测；收藏的再加一颗星 */
    private fun liveRowLabel(c: Channel): CharSequence {
        val fav = prefs.isFavorite(c.url)
        val color = when (liveProbeResult[c.url]) {
            true -> 0xFF22C55E.toInt()
            false -> 0xFFEF4444.toInt()
            null -> 0
        }
        val text = "${c.group}  ·  ${c.name}"
        if (color == 0 && !fav) return text
        val prefix = StringBuilder()
        if (fav) prefix.append("★ ")
        val dotIndex = if (color != 0) { prefix.append("● "); prefix.length - 2 } else -1
        val sp = SpannableString(prefix.toString() + text)
        if (dotIndex >= 0) {
            sp.setSpan(ForegroundColorSpan(color), dotIndex, dotIndex + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (fav) {
            sp.setSpan(ForegroundColorSpan(0xFFFBBF24.toInt()), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sp
    }

    private fun favoritesAsChannels(): List<Channel> =
        prefs.favorites().map { Channel(it.name, it.url, it.group.ifEmpty { "收藏" }, "") }

    /** 换源时把「分组筛选」和「只看可用」一起清掉，否则新源里可能一个都筛不出来 */
    private fun resetLiveFilters() {
        liveGroupFilter = ""
        liveOnlyAlive = false
        liveProbeResult.clear()
        liveChannels = emptyList()
        liveChannelSource = ""
    }

    /** 当前源的分组信息是否可用：全都空或全是一个「其他」就说明 m3u 里没带分组 */
    private fun hasUsableGroups(): Boolean =
        liveChannels.map { it.group.trim() }.filter { it.isNotEmpty() && it != "其他" }.distinct().size > 1

    /** 没有分组的源，按频道名粗分类 —— 只是让列表能看，不追求精确 */
    private fun inferLiveGroup(name: String): String = when {
        name.contains("CCTV", true) || name.contains("央视", true) -> "央视"
        name.contains("卫视") -> "卫视"
        name.contains("春晚") -> "春晚"
        name.contains("4K", true) || name.contains("8K", true) -> "4K/8K"
        name.contains("电影") || name.contains("影视") || name.contains("剧场") -> "影视"
        name.contains("少儿") || name.contains("动画") || name.contains("卡通") -> "少儿"
        name.contains("纪录") || name.contains("纪实") -> "纪录"
        name.contains("体育") || name.contains("足球") || name.contains("篮球") -> "体育"
        name.contains("新闻") -> "新闻"
        name.contains("音乐") || name.contains("MV", true) -> "音乐"
        name.contains("地方") || name.contains("都市") -> "地方"
        else -> {
            // 关键词都没命中时：中文名归「其他」，英文名按首字母分桶
            // （iptv-org 的 cn.m3u 全是英文台名，不这么做就是 500 多行挤在一个「其他」里）
            val c = name.firstOrNull()
            if (c != null && c.code < 128 && c.isLetter()) c.uppercaseChar().toString() else "其他"
        }
    }

    /**
     * 给当前列表逐个探活（并发 8 路，单个 4 秒超时）。
     * 一次最多测 80 个：500 多个频道全测要等太久，先把当前分组测明白更实用。
     */
    private fun probeLiveChannels(list: List<Channel>) {
        if (list.isEmpty()) {
            toast("没有可测的频道")
            return
        }
        val target = list.take(80)
        scope.launch {
            progress("正在测活 ${target.size} 个频道…")
            val results = withContext(Dispatchers.IO) {
                val out = mutableListOf<Pair<Channel, Boolean>>()
                for (chunk in target.chunked(8)) {
                    out += chunk.map { ch ->
                        async(Dispatchers.IO) { ch to runCatching { api.probe(ch.url) }.getOrDefault(false) }
                    }.awaitAll()
                }
                out
            }
            dismissProgress()
            results.forEach { (ch, ok) -> liveProbeResult[ch.url] = ok }
            val ok = results.count { it.second }
            toast("测活完成：$ok/${results.size} 个能连上")
            showLive()
        }
    }

    private fun pickLiveSource() {
        val sources = prefs.liveSources()
        if (sources.isEmpty()) {
            addLiveDialog()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("选择直播源")
            .setItems(sources.map { it.label }.toTypedArray()) { _, which ->
                prefs.activeLiveUrl = sources[which].url
                resetLiveFilters()
                showLive()
            }
            .setPositiveButton("添加新的", { _, _ -> addLiveDialog() })
            .show()
    }

    private fun addLiveDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), 0)
        }
        box.addView(hintText("填 M3U 播放列表地址。服务端会去抓这个地址，所以必须是公网可访问的（内网地址会被拒）。"))
        val nameField = field("名称（可留空）")
        box.addView(nameField)
        val urlField = field("https://iptv-org.github.io/iptv/countries/cn.m3u")
        box.addView(urlField)
        AlertDialog.Builder(this)
            .setTitle("添加直播源")
            .setView(box)
            .setPositiveButton("添加") { _, _ ->
                val u = urlField.text.toString().trim()
                if (u.isEmpty()) return@setPositiveButton
                val name = nameField.text.toString().trim()
                val list = prefs.liveSources()
                if (list.none { it.url == u }) list.add(LiveSource(name, u))
                prefs.saveLiveSources(list)
                prefs.activeLiveUrl = u
                resetLiveFilters()
                showLive()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /* ------------------------------------------------------------ 最近播放 */

    /**
     * 「最近播放」里接着放：一部剧带上整季进播放器，自动下一集、跳片头片尾都照常生效。
     * 上次那集已经看完的话，直接从下一集开始。老版本留下的单集记录按单个地址播。
     */
    private fun scrapeSummary(): String {
        val key = MediaLibrary.tmdbKey
        return if (key.isEmpty()) "TMDB 未配置 · 本地 nfo + 豆瓣" else "TMDB 优先 · 豆瓣兜底"
    }

    /** 刮削设置：媒体库和夸克网盘共用（本地 nfo → TMDB → 豆瓣） */
    private fun showScrapeSettings() {
        MediaLibrary.initSettings(this)
        val key = MediaLibrary.tmdbKey
        val rows = listOf(
            "TMDB API Key：" + if (key.isEmpty()) "未填写" else key.take(6) + "…" + key.takeLast(4),
            "TMDB 接口地址：" + MediaLibrary.tmdbApi,
            "TMDB 图片地址：" + MediaLibrary.tmdbImage,
            "有 nfo 时联网补齐缺的海报 / 简介：" + if (MediaLibrary.fillMissing) "开" else "关",
            "在线字幕 OpenSubtitles API Key：" + MediaLibrary.osKey.let { if (it.isEmpty()) "未填写" else it.take(4) + "…" + it.takeLast(3) },
            "在线字幕语言：" + MediaLibrary.osLangs,
            "豆瓣兜底：" + if (prefs.serverUrl.isNotEmpty()) "走 LibreTV 服务器代理" else "没配置服务器，不可用",
            "清空海报 / 背景图缓存",
        )
        fun back() {
            showScrapeSettings()
            if (currentScreen == "setup") showSetup()
        }
        fun edit(title: String, value: String, hint: String, onSet: (String) -> Unit) {
            val et = EditText(this).apply {
                setText(value)
                setSelection(value.length)
                setHint(hint)
                setSingleLine(true)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            }
            AlertDialog.Builder(this)
                .setTitle(title)
                .setView(FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(et) })
                .setPositiveButton("确定") { _, _ -> onSet(et.text.toString()); back() }
                .setNegativeButton("取消") { _, _ -> back() }
                .show()
        }
        AlertDialog.Builder(this)
            .setTitle("资料刮削与在线字幕（媒体库 / 夸克网盘）")
            .setItems(rows.toTypedArray()) { _, which ->
                when (which) {
                    0 -> edit("TMDB API Key（v3 Key 或 v4 读取令牌）", MediaLibrary.tmdbKey, "themoviedb.org → 设置 → API") { MediaLibrary.tmdbKey = it }
                    1 -> edit("TMDB 接口地址（国内可填反代）", MediaLibrary.tmdbApi, "https://api.themoviedb.org/3") { MediaLibrary.tmdbApi = it }
                    2 -> edit("TMDB 图片地址（国内可填反代）", MediaLibrary.tmdbImage, "https://image.tmdb.org/t/p") {
                        MediaLibrary.tmdbImage = it
                        LibImages.clearDisk()
                    }
                    3 -> { MediaLibrary.fillMissing = !MediaLibrary.fillMissing; back() }
                    4 -> edit("OpenSubtitles API Key（opensubtitles.com → API consumers 免费申请）", MediaLibrary.osKey, "") { MediaLibrary.osKey = it }
                    5 -> edit("在线字幕语言（逗号分隔，按优先级）", MediaLibrary.osLangs, "zh-cn,zh-tw,en") { MediaLibrary.osLangs = it }
                    6 -> back()
                    else -> { LibImages.clearDisk(); toast("已清空"); back() }
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 媒体库（局域网 SMB / WebDAV / FTP / SFTP 共享）：单独一个页面 */
    private fun openLibrary(titleId: String = "", resume: Boolean = false) {
        startActivity(Intent(this, LibraryActivity::class.java).apply {
            if (titleId.isNotEmpty()) putExtra(LibraryActivity.EXTRA_TITLE_ID, titleId)
            putExtra(LibraryActivity.EXTRA_RESUME, resume)
        })
    }

    private fun resumeHistory(h: HistoryEntry) {
        // 媒体库里的片：交给媒体库续播（外挂字幕、分集标题都在库里）
        if (h.sourceName == MediaLibrary.SOURCE_NAME && h.vodId.isNotEmpty()) {
            openLibrary(h.vodId, resume = true)
            return
        }
        val eps = prefs.seriesEpisodes(h.seriesKey)
        if (h.seriesKey.isNotEmpty() && eps.isNotEmpty()) {
            var idx = eps.indexOf(h.playUrl).takeIf { it >= 0 } ?: h.episodeIndex.coerceIn(0, eps.lastIndex)
            if (prefs.isWatched(eps[idx]) && idx < eps.lastIndex) idx++
            playFromList(
                urls = eps,
                index = idx,
                title = h.title,
                cover = h.cover,
                seriesKey = h.seriesKey,
                sourceName = h.sourceName,
                sourceUrl = h.sourceUrl,
                vodId = h.vodId,
            )
        } else {
            play(h.playUrl, h.title, cover = h.cover)
        }
    }

    /** 历史条目的副标题：「第 3 集 · 剩 23:10」/「看到 12:34」 */
    private fun historySubtitle(h: HistoryEntry): String {
        val parts = ArrayList<String>()
        if (h.episodeLabel.isNotEmpty()) parts += h.episodeLabel
        val left = h.durationMs - h.positionMs
        parts += if (h.durationMs > 0 && left > 0) "剩 " + formatTime(left) else "看到 " + formatTime(h.positionMs)
        return parts.joinToString(" · ")
    }

    private fun historyAsSearchItem(h: HistoryEntry) = SearchItem(
        sourceName = h.sourceName,
        vodId = h.vodId,
        name = h.title,
        pic = h.cover,
        typeName = "",
        year = "",
        remarks = "",
        sourceUrl = h.sourceUrl,
    )

    /** 历史条目的操作：继续播放 / 选集与详情 / 删除（长按或菜单键呼出） */
    private fun historyActions(h: HistoryEntry) {
        val labels = mutableListOf("继续播放")
        if (h.vodId.isNotEmpty() && h.sourceUrl.isNotEmpty()) labels += "选集与详情"
        labels += "从最近播放中删除"
        AlertDialog.Builder(this)
            .setTitle(h.title + if (h.episodeLabel.isNotEmpty()) "  ·  " + h.episodeLabel else "")
            .setItems(labels.toTypedArray()) { _, which ->
                when (labels[which]) {
                    "继续播放" -> resumeHistory(h)
                    "选集与详情" -> if (h.sourceName == MediaLibrary.SOURCE_NAME) openLibrary(h.vodId) else openDetail(historyAsSearchItem(h), from = currentScreen)
                    else -> {
                        prefs.removeHistory(h.identity)
                        toast("已删除")
                        if (currentScreen == "history") showHistoryCards() else fillContinueRow()
                    }
                }
            }
            .show()
    }

    /** 最近播放：海报网格（封面 + 片名 + 第几集 / 剩多少） */
    private fun showHistoryCards() {
        // 历史里缺封面的记录：用片名反查一次，拿到海报就写回（最多补 5 条）
        prefs.history().filter { it.cover.isEmpty() }.take(5).forEach { h ->
            scope.launch {
                val items = withContext(Dispatchers.IO) {
                    runCatching {
                        api.search(h.title, prefs.sources().filter { it.enabled }).items
                    }.getOrDefault(emptyList())
                }
                val cover = items.firstOrNull { it.name == h.title }?.pic
                    ?: items.firstOrNull()?.pic.orEmpty()
                if (cover.isNotEmpty()) {
                    prefs.updateHistoryCover(h.playUrl, cover)
                    if (currentScreen == "history") showHistoryCards()
                }
            }
        }
        currentScreen = "history"
        val items2 = prefs.history()
        val col = screen()
        col.addView(topBar(
            "最近播放",
            back = { showRecommend() },
            tail = "${items2.size} 部",
        ))

        if (items2.isEmpty()) {
            col.addView(hintText("还没有播放记录。看过的剧和电影会出现在这里，选中就能接着看。"))
            setScreen(col)
            return
        }

        col.addView(sectionLabel("OK 从上次的那一集、那个位置接着播  ·  菜单键 / 长按：选集、删除"))
        val grid = posterGrid(6)
        grid.adapter = object : BaseAdapter() {
            override fun getCount() = items2.size
            override fun getItem(position: Int): Any = items2[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val holder = (convertView?.tag as? PosterHolder) ?: buildPoster()
                val h = items2[position]
                bindPoster(holder, h.cover, h.title, meta = historySubtitle(h))
                holder.cell.setOnClickListener { resumeHistory(h) }
                return holder.cell
            }
        }
        grid.setOnItemClickListener { _, _, pos, _ ->
            items2.getOrNull(pos)?.let { resumeHistory(it) }
        }
        grid.setOnItemLongClickListener { _, _, pos, _ ->
            items2.getOrNull(pos)?.let { historyActions(it) }
            true
        }
        grid.setOnKeyListener { _, code, ev ->
            if (code == KeyEvent.KEYCODE_MENU && ev.action == KeyEvent.ACTION_DOWN) {
                items2.getOrNull(grid.selectedItemPosition)?.let { historyActions(it) }
                true
            } else {
                false
            }
        }
        col.addView(grid, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        col.addView(
            button("清空播放记录") {
                AlertDialog.Builder(this)
                    .setTitle("清空全部播放记录？")
                    .setMessage("只清「最近播放」列表，各集的播放进度保留。")
                    .setPositiveButton("清空") { _, _ ->
                        prefs.clearHistory()
                        toast("已清空")
                        showHistoryCards()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44),
            ).apply { topMargin = dp(10) },
        )

        setScreen(col, focusFirst = false)
        grid.requestFocus()
    }

    private fun formatTime(ms: Long): String {
        val total = ms.coerceAtLeast(0L) / 1000
        val h = total / 3600
        return if (h > 0) {
            "%d:%02d:%02d".format(h, (total % 3600) / 60, total % 60)
        } else {
            "%d:%02d".format(total / 60, total % 60)
        }
    }

    /* ------------------------------------------------------------ 背景大图 */

    private var backdropTask: Runnable? = null
    private var backdropUrl = ""

    /**
     * 整屏背景：取当前焦点海报，缩成几十像素再做两遍盒式模糊，交给 ImageView 放大铺满 ——
     * 放大时的双线性插值本身就是一层模糊，成本几乎为零，老盒子也跑得动（不依赖 API 31 的 RenderEffect）。
     * 焦点快速划过时只认最后一个（延迟 220ms），避免背景跟着闪。
     */
    private fun setBackdrop(target: ImageView?, url: String, delayMs: Long = 220L) {
        if (target == null || url.isEmpty()) return
        if (url == backdropUrl && target.drawable != null) return
        backdropTask?.let { target.removeCallbacks(it) }
        val task = Runnable {
            backdropUrl = url
            imageLoader.load(url, dp(48), dp(72)) { bmp ->
                if (bmp == null || !target.isAttachedToWindow || backdropUrl != url) return@load
                val soft = softBitmap(bmp)
                target.animate().cancel()
                target.animate().alpha(0f).setDuration(110).withEndAction {
                    target.setImageBitmap(soft)
                    target.animate().alpha(0.62f).setDuration(360).start()
                }.start()
            }
        }
        backdropTask = task
        target.postDelayed(task, delayMs)
    }

    private fun softBitmap(src: android.graphics.Bitmap): android.graphics.Bitmap {
        val w = 40
        val h = (src.height * w / src.width.toFloat()).toInt().coerceIn(1, 120)
        val small = android.graphics.Bitmap.createScaledBitmap(src, w, h, true)
            .copy(android.graphics.Bitmap.Config.ARGB_8888, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        repeat(2) { boxBlur(px, w, h, 2) }
        small.setPixels(px, 0, w, 0, 0, w, h)
        return small
    }

    /** 半径 r 的盒式模糊（横、竖各一遍），像素量只有几千，直接在主线程做 */
    private fun boxBlur(px: IntArray, w: Int, h: Int, r: Int) {
        val tmp = IntArray(px.size)
        for (pass in 0..1) {
            val src = if (pass == 0) px else tmp
            val dst = if (pass == 0) tmp else px
            for (y in 0 until h) for (x in 0 until w) {
                var a = 0; var rr = 0; var g = 0; var b = 0; var n = 0
                for (k in -r..r) {
                    val xx = if (pass == 0) (x + k).coerceIn(0, w - 1) else x
                    val yy = if (pass == 0) y else (y + k).coerceIn(0, h - 1)
                    val c = src[yy * w + xx]
                    a += c ushr 24; rr += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF
                    n++
                }
                dst[y * w + x] = ((a / n) shl 24) or ((rr / n) shl 16) or ((g / n) shl 8) or (b / n)
            }
        }
    }

    /** 背景大图上的压暗层：左侧和底部更暗，保证文字和海报行始终清楚 */
    private fun scrimView(): View = View(this).apply {
        background = android.graphics.drawable.LayerDrawable(arrayOf<android.graphics.drawable.Drawable>(
            GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0xF20A0A0D.toInt(), 0xB30A0A0D.toInt(), 0x660A0A0D),
            ),
            GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x330A0A0D, 0x990A0A0D.toInt(), 0xFF0A0A0D.toInt()),
            ),
        ))
    }

    /** 一层背景图 + 压暗层，返回背景 ImageView 方便后面换图 */
    private fun addBackdropLayers(frame: FrameLayout): ImageView {
        val bd = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            alpha = 0f
        }
        frame.addView(bd, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        frame.addView(scrimView(), FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        return bd
    }

    /* ------------------------------------------------------------ 首页卡片 */

    private fun focusRing(radiusDp: Int = Ui.R_CARD): android.graphics.drawable.Drawable =
        Ui.bg(this, Color.TRANSPARENT, radiusDp, 0, 3, Ui.FOCUS)

    /** 卡片聚焦时让所在的横向行平滑滚到能看见它（后面再露出半张卡） */
    private fun revealInRow(v: View) {
        val row = v.parent?.parent as? SmoothHScroll ?: return
        row.reveal(v, (v.width * 0.55f).toInt() + dp(22))
    }

    /** 横向片单里左右到头就停住：否则焦点会斜着跳进上一行 / 下一行的某张卡 */
    private fun guardRowEdges(card: View, strip: LinearLayout, extra: ((Int) -> Boolean)? = null) {
        card.setOnKeyListener { v, code, ev ->
            if (ev.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            if (extra?.invoke(code) == true) return@setOnKeyListener true
            val idx = strip.indexOfChild(v)
            (code == KeyEvent.KEYCODE_DPAD_LEFT && idx == 0) ||
                (code == KeyEvent.KEYCODE_DPAD_RIGHT && idx == strip.childCount - 1)
        }
    }

    /**
     * Infuse 式竖版海报卡：圆角封面 + 评分角标 + 一行片名。
     * 聚焦时封面放大 1.1 倍并浮起（阴影）、套一圈白框、片名变亮；没有封面时显示片名占位。
     */
    private fun posterCard(
        cover: String,
        title: String,
        rating: String = "",
        sub: String = "",
        /** 左上角的醒目角标（追剧的「新 3 集」），空 = 不显示 */
        badge: String = "",
        /** 卡片尺寸（dp）：默认竖版海报；B 站用 16:9 横版 */
        wDp: Int = 132,
        hDp: Int = 198,
        onFocus: () -> Unit,
        onClick: () -> Unit,
    ): LinearLayout {
        val w = dp(wDp)
        val h = dp(hDp)
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            clipChildren = false
            clipToPadding = false
        }
        val frame = FrameLayout(this).apply {
            background = Ui.bg(this@MainActivity, Ui.SURFACE_HI, Ui.R_CARD)
            pivotX = w / 2f
            pivotY = h * 0.62f
        }
        val placeholder = TextView(this).apply {
            text = title
            setTextColor(Ui.TEXT_FAINT)
            setTextSize(14f)
            gravity = Gravity.CENTER
            setPadding(dp(10), 0, dp(10), 0)
        }
        frame.addView(placeholder, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        roundClip(img)
        frame.addView(img, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        if (rating.isNotEmpty() && rating != "0" && rating != "0.0") {
            frame.addView(TextView(this).apply {
                text = "★ $rating"
                setTextSize(11f)
                setTextColor(Ui.STAR)
                setPadding(dp(7), dp(2), dp(7), dp(3))
                background = Ui.bg(this@MainActivity, 0xB3000000.toInt(), 6)
            }, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply {
                topMargin = dp(6)
                rightMargin = dp(6)
            })
        }
        if (badge.isNotEmpty()) {
            frame.addView(TextView(this).apply {
                text = badge
                setTextSize(12f)
                setTextColor(INK)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(8), dp(3), dp(8), dp(4))
                background = Ui.bg(this@MainActivity, ACCENT, 6)
            }, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            ).apply {
                topMargin = dp(6)
                leftMargin = dp(6)
            })
        }
        cell.addView(frame, LinearLayout.LayoutParams(w, h))
        val t = TextView(this).apply {
            text = title
            setTextSize(14f)
            setTextColor(Ui.TEXT_DIM)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(2), dp(14), dp(2), 0)
        }
        cell.addView(t, LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT))
        if (sub.isNotEmpty()) {
            cell.addView(TextView(this).apply {
                text = sub
                setTextSize(12f)
                setTextColor(Ui.TEXT_FAINT)
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(dp(2), dp(2), dp(2), 0)
            }, LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        cell.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { rightMargin = dp(22) }
        val ring = focusRing()
        cell.setOnFocusChangeListener { _, has ->
            frame.foreground = if (has) ring else null
            frame.animate().scaleX(if (has) 1.1f else 1f).scaleY(if (has) 1.1f else 1f)
                .translationZ(if (has) dp(14).toFloat() else 0f).setDuration(200)
                .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
            t.setTextColor(if (has) TEXT_COLOR else Ui.TEXT_DIM)
            if (has) {
                revealInRow(cell)
                onFocus()
            }
        }
        cell.setOnClickListener { onClick() }
        img.tag = cover
        imageLoader.load(cover, w, h) { bmp ->
            if (img.tag == cover && bmp != null) {
                img.setImageBitmap(bmp)
                placeholder.visibility = View.GONE
            }
        }
        return cell
    }

    /** 「继续观看」横版卡：封面裁成 16:9，底部压暗写片名和集数，最下面一条播放进度 */
    private fun continueCard(h: HistoryEntry, onFocus: () -> Unit): FrameLayout {
        val w = dp(248)
        val ht = dp(140)
        val card = FrameLayout(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            background = Ui.bg(this@MainActivity, Ui.SURFACE_HI, Ui.R_CARD)
            pivotX = w / 2f
            pivotY = ht / 2f
            layoutParams = LinearLayout.LayoutParams(w, ht).apply { rightMargin = dp(24) }
        }
        val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        roundClip(img)
        card.addView(img, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        card.addView(View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x00000000, 0x66000000, 0xE6000000.toInt()),
            ).apply { cornerRadius = dp(Ui.R_CARD).toFloat() }
        }, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, dp(14), dp(14))
        }
        text.addView(TextView(this).apply {
            this.text = h.title
            setTextSize(16f)
            setTextColor(TEXT_COLOR)
            setTypeface(typeface, Typeface.BOLD)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        text.addView(TextView(this).apply {
            this.text = historySubtitle(h)
            setTextSize(12f)
            setTextColor(Ui.TEXT_DIM)
            isSingleLine = true
        })
        card.addView(text, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        val frac = if (h.durationMs > 0) (h.positionMs.toFloat() / h.durationMs).coerceIn(0.02f, 1f) else 0f
        if (frac > 0f) {
            val track = FrameLayout(this).apply {
                background = Ui.bg(this@MainActivity, 0x55FFFFFF, 2)
            }
            track.addView(View(this).apply { background = Ui.accentGradient(this@MainActivity, 2) },
                FrameLayout.LayoutParams(((w - dp(28)) * frac).toInt(), ViewGroup.LayoutParams.MATCH_PARENT))
            card.addView(track, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(3), Gravity.BOTTOM,
            ).apply {
                leftMargin = dp(14); rightMargin = dp(14); bottomMargin = dp(7)
            })
        }
        val ring = focusRing()
        card.setOnFocusChangeListener { _, has ->
            card.foreground = if (has) ring else null
            card.animate().scaleX(if (has) 1.08f else 1f).scaleY(if (has) 1.08f else 1f)
                .translationZ(if (has) dp(14).toFloat() else 0f).setDuration(200)
                .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
            if (has) {
                revealInRow(card)
                onFocus()
            }
        }
        card.setOnClickListener { resumeHistory(h) }
        card.setOnLongClickListener {
            historyActions(h)
            true
        }
        img.tag = h.cover
        imageLoader.load(h.cover, dp(200), dp(300)) { bmp ->
            if (img.tag == h.cover && bmp != null) img.setImageBitmap(bmp)
        }
        return card
    }

    /** 一条片单：小标题 + 横向滚动的卡片条。返回（整块，卡片条） */
    private fun shelfRow(label: String): Pair<LinearLayout, LinearLayout> {
        val block = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        block.addView(TextView(this).apply {
            text = label
            setTextSize(17f)
            setTextColor(TEXT_COLOR)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(10), dp(6), 0, 0)
        })
        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
            // 上下左右留出放大 1.1 倍和阴影的空间，否则焦点卡会被滚动容器裁掉
            setPadding(dp(12), dp(16), dp(48), dp(14))
        }
        block.addView(SmoothHScroll(this).apply {
            clipChildren = false
            clipToPadding = false
            addView(strip)
        })
        return block to strip
    }

    /* ------------------------------------------------------------ 推荐首页 */

    /** 首页的一条横向片单：豆瓣的类型 + 标签 */
    private class Shelf(val type: String, val tag: String, val label: String) {
        val key: String get() = "$type|$tag"
    }

    private class ShelfState {
        val items = ArrayList<DoubanItem>()
        var page = 0
        var loading = false
        var done = false
    }

    private val shelfStates = mutableMapOf<String, ShelfState>()
    private val shelfStrips = mutableMapOf<String, LinearLayout>()
    private val shelfBlocks = mutableMapOf<String, View>()
    private var continueHost: LinearLayout? = null
    private var homeScroll: SmoothVScroll? = null
    private var homeBackdrop: ImageView? = null
    private var heroTitle: TextView? = null
    private var heroMeta: TextView? = null
    private var heroHint: TextView? = null
    /** 首页刚建好、片单还在路上：第一条片单到了就把焦点交给它的第一张卡 */
    private var homeAutoFocusPending = false

    private fun shelvesFor(type: String): List<Shelf> = when (type) {
        "tv" -> listOf(
            Shelf("tv", "热门", "热门剧集"),
            Shelf("tv", "国产剧", "国产剧"),
            Shelf("tv", "美剧", "美剧"),
            Shelf("tv", "韩剧", "韩剧"),
            Shelf("tv", "日剧", "日剧"),
            Shelf("tv", "英剧", "英剧"),
            Shelf("tv", "港剧", "港剧"),
            Shelf("tv", "纪录片", "纪录片"),
        )
        "anime" -> listOf(
            Shelf("anime", "动漫", "热门动漫"),
            Shelf("tv", "日本动画", "日本动画"),
        )
        "show" -> listOf(Shelf("show", "综艺", "热门综艺"))
        else -> listOf(
            Shelf("movie", "热门", "热门电影"),
            Shelf("movie", "最新", "最新上映"),
            Shelf("movie", "豆瓣高分", "豆瓣高分"),
            Shelf("movie", "华语", "华语电影"),
            Shelf("movie", "欧美", "欧美电影"),
            Shelf("movie", "韩国", "韩国电影"),
            Shelf("movie", "日本", "日本电影"),
            Shelf("movie", "冷门佳片", "冷门佳片"),
        )
    }

    private fun categoryName(type: String): String = when (type) {
        "tv" -> "剧集"
        "anime" -> "动漫"
        "show" -> "综艺"
        else -> "电影"
    }

    /**
     * 首页的返回层级：卡片 → 顶部导航 → 退出确认。
     * 遥控器的返回键和方向键挨得很近，焦点在卡片上误按返回不能直接退出。
     */
    private fun backFromRecommend() {
        val bar = homeBar
        val focused = currentFocus
        if (bar != null && (focused == null || !isInBar(focused, bar))) {
            homeScroll?.animateTo(0)
            val target = bar.findViewWithTag<View>(TAG_ACTIVE_TAB) ?: firstFocusable(bar)
            if (target != null) {
                target.requestFocus()
                return
            }
        }
        confirmExit()
    }

    /** 焦点是否落在顶部按钮栏内。按钮在 HorizontalScrollView 里，只比 parent 不够 */
    private fun isInBar(view: View, bar: ViewGroup): Boolean {
        var p: android.view.ViewParent? = view.parent
        while (p != null) {
            if (p === bar) return true
            p = p.parent
        }
        return false
    }

    /** 退出确认：多一层确认，避免遥控器误触直接结束应用 */
    private fun confirmExit() {
        val dialog = AlertDialog.Builder(this)
            .setTitle("退出 ZYTV？")
            .setMessage("播放进度已经保存，下次打开可以接着看。")
            .setPositiveButton("退出") { _, _ -> finish() }
            .setNegativeButton("取消", null)
            .create()
        // 默认焦点给「取消」：这个弹窗存在的意义就是防误触
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
        }
        dialog.show()
    }

    /** 顶部大标题区：跟着焦点走，显示当前这张卡是什么 */
    private fun showHero(title: String, meta: String, hint: String, cover: String) {
        heroTitle?.text = title
        heroMeta?.text = meta
        heroHint?.text = hint
        setBackdrop(homeBackdrop, cover)
    }

    /** 焦点所在的那一行滚到片单区顶部（Infuse 的行是「一格一格」翻上去的） */
    private fun scrollShelfIntoView(block: View) {
        val sv = homeScroll ?: return
        block.post {
            var top = 0
            var v: View? = block
            while (v != null && v !== sv) {
                top += v.top
                v = v.parent as? View
                if (v != null && v.parent === sv) {
                    top += v.top
                    break
                }
            }
            sv.animateTo((top - dp(4)).coerceAtLeast(0))
        }
    }

    /**
     * 首页（Infuse 风格）：
     *   · 整屏背景 = 当前焦点海报的模糊大图，左侧和底部压暗
     *   · 顶部：字标 + 文字导航（分类 / 搜索 / 直播 / 最近播放 / 片源 / 设置）
     *   · 大标题区：焦点卡的片名、评分、操作提示
     *   · 下方纵向排列多条横向片单：继续观看 → 热门 → 各个标签
     */
    private fun showRecommend(autoFocus: Boolean = true) {
        currentScreen = "recommend"
        blFromSetup = false
        qkFromSetup = false
        val frame = FrameLayout(this)
        homeBackdrop = addBackdropLayers(frame)
        backdropUrl = ""

        val padL = sidePad(48)
        val padR = sidePad(36)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(padL), dp(20), dp(padR), 0)
            // 片单区上滑时，卡片不能画出自己的区域、盖到顶栏和大标题上（之前滚动时界面错乱的原因）
            clipChildren = true
            clipToPadding = false
        }

        /* ---- 顶栏：字标 + 导航 + 更新胶囊 ---- */
        // 顶栏铺一层不透明的底色（横向撑满整屏），并抬高一层：下面的内容滚上来时从它底下过
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(padL), dp(14), dp(padR), dp(10))
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xF7000000.toInt() or (Ui.BG and 0x00FFFFFF), 0xE6000000.toInt() or (Ui.BG and 0x00FFFFFF)),
            )
            elevation = dp(6).toFloat()
        }
        // 手机顶部空间不够：不放字标
        if (!isPhone) top.addView(brandRow(false))
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        val hiddenIds = prefs.homeBarHidden()
        val order = HomeBar.merge(prefs.homeBarOrder())
        var toolsDividerAdded = false
        for (id in order) {
            if (hiddenIds.contains(id)) continue
            // 手机：这几个在底部 Tab 栏里
            if (isPhone && id in setOf("hongguo", "quark", "search", "setup")) continue
            val isCategory = id == "movie" || id == "tv" || id == "anime" || id == "show"
            if (!isCategory && !toolsDividerAdded && bar.childCount > 0) {
                bar.addView(View(this).apply {
                    setBackgroundColor(0x33FFFFFF)
                    layoutParams = LinearLayout.LayoutParams(dp(1), dp(18)).apply {
                        leftMargin = dp(6)
                        rightMargin = dp(12)
                    }
                })
                toolsDividerAdded = true
            }
            when (id) {
                "movie" -> bar.addView(navTab("电影", mediaType == "movie") { switchCategory("movie") })
                "tv" -> bar.addView(navTab("剧集", mediaType == "tv") { switchCategory("tv") })
                "anime" -> bar.addView(navTab("动漫", mediaType == "anime") { switchCategory("anime") })
                "show" -> bar.addView(navTab("综艺", mediaType == "show") { switchCategory("show") })
                "hongguo" -> bar.addView(navTab("红果短剧", false) { showHongguo() })
                "quark" -> bar.addView(navTab("夸克网盘", false) { openQuarkHome() })
                "bili" -> bar.addView(navTab("哔哩哔哩", false) { blFromSetup = false; showBili() })
                "search" -> bar.addView(navTab("搜索", false) { showHome() })
                "browse" -> bar.addView(navTab("片源", false) { showBrowse() })
                "live" -> bar.addView(navTab("直播", false) {
                    liveChannels = emptyList()
                    showLive()
                })
                "history" -> bar.addView(navTab("最近播放", false) { showHistoryCards() })
                "library" -> bar.addView(navTab("媒体库", false) { openLibrary() })
                "setup" -> bar.addView(navTab("设置", false) { showSetup() })
            }
        }
        // 手机：配对过电视的话，顶栏多一个「遥控」
        if (isPhone && prefs.isPaired) bar.addView(navTab("遥控", false) { showRemote() })
        top.addView(hScroll(bar), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            .apply { leftMargin = dp(if (isPhone) 0 else 18) })
        capsuleHost = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        updateCapsule()?.let { capsuleHost?.addView(it) }
        top.addView(capsuleHost)
        col.addView(top, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            // 抵消 col 的内边距，底色才能从屏幕最左铺到最右、贴住屏幕顶
            leftMargin = -dp(padL)
            rightMargin = -dp(padR)
            topMargin = -dp(20)
        })
        homeBar = bar

        /* ---- 大标题区 ---- */
        val compact = isPhone || resources.displayMetrics.heightPixels / resources.displayMetrics.density < 620f
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM
            setPadding(dp(10), 0, 0, dp(4))
        }
        heroTitle = TextView(this).apply {
            text = categoryName(mediaType)
            setTextSize(if (compact) 30f else 36f)
            setTextColor(TEXT_COLOR)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        heroMeta = TextView(this).apply {
            text = "豆瓣片单 · 按 ↓ 开始浏览"
            setTextSize(15f)
            setTextColor(Ui.TEXT)
            alpha = 0.85f
            setPadding(0, dp(4), 0, 0)
        }
        heroHint = TextView(this).apply {
            text = "菜单键：设置"
            setTextSize(13f)
            setTextColor(Ui.TEXT_DIM)
            setPadding(0, dp(4), 0, 0)
        }
        hero.addView(heroTitle)
        hero.addView(heroMeta)
        hero.addView(heroHint)
        // 大标题区是给遥控器用的（焦点停在哪张卡就显示哪部的片名）；手机上是手指点，
        // 这块固定不动、字又大，只会占掉半屏，所以手机上不显示
        if (!isPhone) {
            col.addView(hero, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(if (compact) 112 else 150)))
        }

        /* ---- 片单区 ---- */
        val rows = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        val vs = SmoothVScroll(this).apply {
            clipChildren = false
            clipToPadding = false
            // 底部留白：最后一行也能滚到片单区顶部
            setPadding(0, 0, 0, dp(260))
            addView(rows)
        }
        homeScroll = vs
        col.addView(vs, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        continueHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        rows.addView(continueHost)

        shelfStrips.clear()
        shelfBlocks.clear()
        homeAutoFocusPending = autoFocus
        val shelves = shelvesFor(mediaType)
        for (shelf in shelves) {
            val (block, strip) = shelfRow(shelf.label)
            block.visibility = View.GONE
            shelfStrips[shelf.key] = strip
            shelfBlocks[shelf.key] = block
            rows.addView(block)
        }

        // 导航栏按 ↓ 直接进第一条片单（导航在 HorizontalScrollView 里，系统焦点搜索经常找偏）
        for (bi in 0 until bar.childCount) {
            bar.getChildAt(bi).setOnKeyListener { _, code, ev ->
                if (code == KeyEvent.KEYCODE_DPAD_DOWN && ev.action == KeyEvent.ACTION_DOWN) {
                    focusFirstCard()
                    true
                } else {
                    false
                }
            }
        }

        frame.addView(col, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setScreen(frame, focusFirst = false)

        fillContinueRow()
        refreshFollows()
        for (shelf in shelves) {
            val st = shelfStates.getOrPut(shelf.key) { ShelfState() }
            if (st.items.isEmpty()) loadShelf(shelf) else appendShelfCards(shelf, 0)
        }
        frame.post {
            if (!autoFocus) {
                bar.findViewWithTag<View>(TAG_ACTIVE_TAB)?.requestFocus()
            } else if (root.findFocus() == null && !focusFirstCard()) {
                (bar.findViewWithTag<View>(TAG_ACTIVE_TAB) ?: firstFocusable(bar))?.requestFocus()
            }
        }
    }

    /** 焦点交给第一条可见片单的第一张卡；没有可见的片单返回 false */
    private fun focusFirstCard(): Boolean {
        val firstContinue = (continueHost?.getChildAt(0) as? ViewGroup)?.let { findStrip(it) }
        val strip = firstContinue?.takeIf { it.childCount > 0 }
            ?: shelfBlocks.entries
                .filter { it.value.visibility == View.VISIBLE }
                .sortedBy { (it.value.parent as? ViewGroup)?.indexOfChild(it.value) ?: 0 }
                .firstNotNullOfOrNull { shelfStrips[it.key]?.takeIf { s -> s.childCount > 0 } }
            ?: return false
        homeScroll?.animateTo(0)
        return strip.getChildAt(0).requestFocus()
    }

    private fun findStrip(block: ViewGroup): LinearLayout? {
        for (i in 0 until block.childCount) {
            val c = block.getChildAt(i)
            if (c is HorizontalScrollView) return c.getChildAt(0) as? LinearLayout
        }
        return null
    }

    /**
     * 首页片单区最上面的几行：继续观看 → 追剧 → 我的收藏。
     * 每次回到首页（包括从播放器回来、追剧刷新完）都按本地最新数据重建；焦点交给第一行。
     */
    private fun fillContinueRow() {
        val host = continueHost ?: return
        if (currentScreen != "recommend") return
        val hadFocus = host.findFocus() != null
        host.removeAllViews()
        val strips = listOfNotNull(
            fillHistoryRow(host),
            fillFollowRow(host),
            fillFavoriteRow(host),
        )
        val first = strips.firstOrNull() ?: return
        if (hadFocus) first.getChildAt(0)?.requestFocus()
        if (homeAutoFocusPending) {
            homeAutoFocusPending = false
            first.post { if (currentScreen == "recommend") first.getChildAt(0)?.requestFocus() }
        }
    }

    /** 「继续观看」行；没有历史返回 null */
    private fun fillHistoryRow(host: LinearLayout): LinearLayout? {
        val list = prefs.history().take(15)
        if (list.isEmpty()) return null
        val (block, strip) = shelfRow("继续观看")
        list.forEach { h ->
            val card = continueCard(h) {
                showHero(
                    h.title,
                    listOf(h.episodeLabel.ifEmpty { "电影" }, historySubtitle(h).substringAfter(" · ", historySubtitle(h)))
                        .distinct().joinToString("  ·  "),
                    "OK 接着播  ·  菜单键 选集 / 删除",
                    h.cover,
                )
                scrollShelfIntoView(block)
            }
            guardRowEdges(card, strip) { code ->
                if (code == KeyEvent.KEYCODE_MENU) {
                    historyActions(h)
                    true
                } else {
                    false
                }
            }
            strip.addView(card)
        }
        host.addView(block)
        return strip
    }

    /**
     * 首页「追剧」行：详情页点过「追剧」的剧。有更新的排最前面、封面左上角标「新 N 集」，
     * 打开详情页就算看到了，标记清掉。菜单键 / 长按：取消追剧。
     */
    private fun fillFollowRow(host: LinearLayout): LinearLayout? {
        val all = prefs.follows()
        if (all.isEmpty()) return null
        val list = all.sortedWith(
            compareByDescending<FollowShow> { if (it.newCount > 0) it.updatedAt else 0L }
                .thenByDescending { it.addedAt },
        )
        val updated = list.count { it.newCount > 0 }
        val (block, strip) = shelfRow(if (updated > 0) "追剧  ·  $updated 部有更新" else "追剧")
        list.forEach { f ->
            val total = if (f.episodeCount > 0) "共 ${f.episodeCount} 集" else ""
            val card = posterCard(
                cover = f.cover,
                title = f.title,
                sub = listOf(if (f.newCount > 0) "更新至第 ${f.episodeCount} 集" else total, f.sourceName)
                    .filter { it.isNotEmpty() }.joinToString(" · "),
                badge = if (f.newCount > 0) "新 ${f.newCount} 集" else "",
                onFocus = {
                    showHero(
                        f.title,
                        listOf(
                            if (f.newCount > 0) "更新了 ${f.newCount} 集，现在共 ${f.episodeCount} 集" else total,
                            f.sourceName,
                        ).filter { it.isNotEmpty() }.joinToString("  ·  "),
                        "OK 打开详情  ·  菜单键 取消追剧",
                        f.cover,
                    )
                    scrollShelfIntoView(block)
                },
                onClick = { openDetail(f.toSearchItem(), from = "recommend") },
            )
            card.setOnLongClickListener {
                confirmUnfollow(f)
                true
            }
            guardRowEdges(card, strip) { code ->
                if (code == KeyEvent.KEYCODE_MENU) {
                    confirmUnfollow(f)
                    true
                } else {
                    false
                }
            }
            strip.addView(card)
        }
        host.addView(block)
        return strip
    }

    private fun confirmUnfollow(f: FollowShow) {
        AlertDialog.Builder(this)
            .setTitle(f.title)
            .setItems(arrayOf("打开详情", "取消追剧")) { _, which ->
                if (which == 0) {
                    openDetail(f.toSearchItem(), from = currentScreen)
                } else {
                    prefs.removeFollow(f.identity)
                    toast("已取消追剧")
                    fillContinueRow()
                    syncHongguoFavorite(f.sourceUrl, f.vodId)
                }
            }
            .show()
    }

    /** 追剧后台刷新的进行中标记：一次只跑一轮 */
    private var followsRefreshing = false

    /**
     * 后台刷新追的剧有没有更新：红果短剧走上游的批量接口（每 20 部一次请求），
     * 采集站的剧集逐部拉详情数集数。回到首页时触发，15 分钟内最多一轮。
     */
    private fun refreshFollows(force: Boolean = false) {
        if (followsRefreshing) return
        val follows = prefs.follows()
        if (follows.isEmpty()) return
        if (!force && System.currentTimeMillis() - prefs.followsRefreshedAt < 15 * 60_000L) return
        followsRefreshing = true
        scope.launch {
            val counts = withContext(Dispatchers.IO) {
                val out = HashMap<String, Int>()
                val hg = follows.filter { it.sourceUrl == Hongguo.SOURCE_URL }
                if (hg.isNotEmpty() && hongguoReady) {
                    runCatching { Hongguo.episodeCounts(hg.map { it.vodId }) }.getOrNull()
                        ?.forEach { (id, n) -> out["${Hongguo.SOURCE_URL}#$id"] = n }
                }
                // 夸克网盘：先把分享订阅的新集转存过来，再按网盘目录数集数
                val qk = follows.filter { it.sourceUrl == Quark.SOURCE_URL }
                if (qk.isNotEmpty() && Quark.loggedIn) {
                    runCatching { QuarkShares.checkDue(this@MainActivity, prefs, Quark.api) }
                    runCatching { Quark.episodeCounts(this@MainActivity, qk.map { it.vodId }) }.getOrNull()
                        ?.forEach { (id, n) -> out["${Quark.SOURCE_URL}#$id"] = n }
                }
                val sources = prefs.sources()
                // 采集站：4 部一组并发，单部失败不影响别的
                follows.filter { it.sourceUrl != Hongguo.SOURCE_URL && it.sourceUrl != Quark.SOURCE_URL }.chunked(4).forEach { group ->
                    group.map { f ->
                        async {
                            val src = sources.firstOrNull { it.url == f.sourceUrl } ?: SourceConfig(f.sourceName, f.sourceUrl)
                            runCatching { api.detail(f.vodId, src).episodes.size }.getOrNull()
                                ?.takeIf { it > 0 }?.let { f.identity to it }
                        }
                    }.awaitAll().filterNotNull().forEach { (k, v) -> out[k] = v }
                }
                out
            }
            followsRefreshing = false
            prefs.followsRefreshedAt = System.currentTimeMillis()
            val fresh = prefs.applyFollowCounts(counts)
            if (currentScreen == "recommend") {
                fillContinueRow()
                if (fresh > 0) toast("追剧：$fresh 部有更新")
            }
        }
    }

    /**
     * 首页「我的收藏」行：紧跟在「继续观看」后面。没看过、只收藏了的剧也能从首页一键进详情。
     * 菜单键 / 长按：取消收藏。
     */
    private fun fillFavoriteRow(host: LinearLayout): LinearLayout? {
        val favs = prefs.favShows().take(30)
        if (favs.isEmpty()) return null
        val (block, strip) = shelfRow("我的收藏")
        favs.forEach { f ->
            val card = posterCard(
                cover = f.cover,
                title = f.title,
                sub = f.sourceName,
                onFocus = {
                    showHero(f.title, f.sourceName.ifEmpty { "收藏" }, "OK 打开详情  ·  菜单键 取消收藏", f.cover)
                    scrollShelfIntoView(block)
                },
                onClick = { openDetail(f.toSearchItem(), from = "recommend") },
            )
            card.setOnLongClickListener {
                confirmRemoveFav(f)
                true
            }
            guardRowEdges(card, strip) { code ->
                if (code == KeyEvent.KEYCODE_MENU) {
                    confirmRemoveFav(f)
                    true
                } else {
                    false
                }
            }
            strip.addView(card)
        }
        host.addView(block)
        return strip
    }

    private fun confirmRemoveFav(f: FavShow) {
        AlertDialog.Builder(this)
            .setTitle(f.title)
            .setItems(arrayOf("打开详情", "取消收藏")) { _, which ->
                if (which == 0) {
                    openDetail(f.toSearchItem(), from = currentScreen)
                } else {
                    prefs.removeFavShow(f.identity)
                    toast("已取消收藏")
                    fillContinueRow()
                    syncHongguoFavorite(f.sourceUrl, f.vodId)
                }
            }
            .show()
    }

    private fun loadShelf(shelf: Shelf) {
        val st = shelfStates.getOrPut(shelf.key) { ShelfState() }
        if (st.loading || st.done) return
        st.loading = true
        val page = if (st.items.isEmpty()) 0 else st.page + 1
        scope.launch {
            val items = withContext(Dispatchers.IO) {
                runCatching { api.douban(shelf.type, shelf.tag, page * 24, 24) }.getOrNull()
            }
            st.loading = false
            // 网络失败：这一行先不出现，下次回到首页再试
            if (items == null) {
                if (currentScreen == "recommend" && shelfStates.values.all { it.items.isEmpty() && !it.loading }) {
                    heroMeta?.text = "推荐片单加载失败 · 检查服务器连接，或直接去「搜索」"
                }
                return@launch
            }
            val fresh = items.filter { n -> n.title.isNotBlank() && st.items.none { it.title == n.title } }
            if (fresh.isEmpty()) {
                st.done = true
                return@launch
            }
            val start = st.items.size
            st.items.addAll(fresh)
            st.page = page
            if (currentScreen == "recommend") appendShelfCards(shelf, start)
        }
    }

    private fun appendShelfCards(shelf: Shelf, from: Int) {
        val strip = shelfStrips[shelf.key] ?: return
        val block = shelfBlocks[shelf.key] ?: return
        val st = shelfStates[shelf.key] ?: return
        block.visibility = View.VISIBLE
        for (i in from until st.items.size) {
            val item = st.items[i]
            val card = posterCard(
                cover = item.cover,
                title = item.title,
                rating = item.rating,
                onFocus = {
                    showHero(
                        item.title,
                        listOfNotNull(
                            item.rating.takeIf { it.isNotEmpty() && it != "0" }?.let { "豆瓣 ★ $it" },
                            shelf.label,
                        ).joinToString("  ·  "),
                        "OK 查找片源并播放",
                        item.cover,
                    )
                    scrollShelfIntoView(block)
                    // 快到这一行末尾了：悄悄加载下一批接在后面
                    if (i >= st.items.size - 6) loadShelf(shelf)
                },
                onClick = { doSearch(item.title, autoOpen = true) },
            )
            guardRowEdges(card, strip)
            strip.addView(card)
        }
        if (homeAutoFocusPending) {
            val f = root.findFocus()
            val bar = homeBar
            if (f == null || (bar != null && isInBar(f, bar))) {
                homeAutoFocusPending = false
                strip.post { if (currentScreen == "recommend") focusFirstCard() }
            }
        }
    }

    /** 切换首页分类：只换片单，已经拉过的片单留在内存里，来回切不用重新加载 */
    private fun switchCategory(type: String) {
        if (type == mediaType && currentScreen == "recommend") return
        mediaType = type
        // 从导航切分类：焦点留在页签上（Infuse 也是这样），按 ↓ 再进片单
        showRecommend(autoFocus = false)
    }

    private fun simpleAdapter(items: List<CharSequence>, onItem: (Int) -> Unit): BaseAdapter =
        object : BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(position: Int) = items[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = (convertView as? TextView) ?: TextView(this@MainActivity).apply {
                    setTextSize(17f)
                    setPadding(dp(18), dp(12), dp(18), dp(12))
                    isFocusable = true
                    isFocusableInTouchMode = true
                }
                tv.text = items[position]
                tv.setOnClickListener { onItem(position) }
                applyFocusStyle(tv, Color.TRANSPARENT, tv)
                return tv
            }
        }
}

package com.zytv.client

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.MediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

/**
 * 原生播放页（Media3 / ExoPlayer）。
 *
 * 按键逻辑（电视遥控器）：
 *   · OK           暂停 / 播放
 *   · 上           快捷菜单：设为片头 / 设为片尾（按剧记住、每集自动跳过）/ 自动跳过开关 / 倍速
 *   · 下 / 菜单键   呼出底部操作栏（选集/上下集/倍速/解码/画幅/重播/刷新）
 *   · 左右         按设置里的步长快退 / 快进，按住连发
 *   · 返回         退出播放
 *
 * 操作栏出现时，按键交给操作栏自己处理（左右移动、OK 执行），不再触发 seek。
 * 选集面板打开时，按键交给网格（方向键选择、OK 跳转、返回关闭）。
 *
 * 片名默认隐藏，只在暂停、操作栏打开、或出错时出现；切集时会短暂闪一下。
 * 缓冲时在「缓冲中…」下面显示实时网速（DataSource 层实测网络吞吐，见 NetSpeed.kt）。
 */
class PlayerActivity : Activity() {

    private var coverUrl: String = ""

    companion object {
        const val EXTRA_URLS = "urls"
        const val EXTRA_INDEX = "index"
        const val EXTRA_TITLE = "title"
        const val EXTRA_COVER = "cover"

        /** 「从头播放」：忽略续播记录，从 0 开始 */
        const val EXTRA_FROM_START = "from_start"

        /** 直播频道：不走磁盘缓存，出错自动重连 */
        const val EXTRA_IS_LIVE = "is_live"

        /** 直播走服务端代理时要带的会话 cookie */
        const val EXTRA_COOKIE = "cookie"

        /** 每一集 / 每个频道各自的标题，切台后片名跟着变 */
        const val EXTRA_ITEM_TITLES = "item_titles"

        /** 整部剧的标识与来源：「最近播放」靠它们一部剧只记一条、点开能接着播、能回详情页 */
        const val EXTRA_SERIES_KEY = "series_key"
        const val EXTRA_SOURCE_NAME = "source_name"
        const val EXTRA_SOURCE_URL = "source_url"
        const val EXTRA_VOD_ID = "vod_id"

        /** 长按临时倍速 */
        private const val HOLD_SPEED = 1.25f

        /** 片尾前多少毫秒开始显示「即将播放下一集」倒计时 */
        private const val UP_NEXT_LEAD_MS = 10_000L

        private const val SAVE_INTERVAL_MS = 5_000L
        private const val HIDE_UI_DELAY_MS = 4_000L
        private const val HIDE_ACTIONS_DELAY_MS = 6_000L
        private const val TITLE_HOLD_MS = 3_000L
    }

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var titleText: TextView
    private lateinit var speedBadge: TextView
    private lateinit var progressRow: LinearLayout
    private lateinit var playPauseIcon: ImageView
    private lateinit var seekBar: ProgressBar
    private lateinit var timeText: TextView
    private lateinit var bufferingBox: LinearLayout
    private lateinit var bufferingText: TextView
    private lateinit var speedText: TextView
    private lateinit var actionBar: FlowRow
    private lateinit var speedActionBtn: TextView
    private lateinit var decodeActionBtn: TextView
    private lateinit var aspectActionBtn: TextView
    private lateinit var actionScroll: FrameLayout
    /** 暂停时出现的关闭按钮（手机） */
    private var closeBtn: TextView? = null
    private lateinit var seekHint: TextView
    private lateinit var pickerOverlay: FrameLayout
    private lateinit var pickerGrid: GridView
    private lateinit var pickerTitle: TextView
    /* ---- 选集面板里的「选季」（红果） ---- */
    private var pickerSeasonRow: LinearLayout? = null
    private var pickerSeasonScroll: View? = null
    private var pickerSeasons: List<Hongguo.Season> = emptyList()
    private var pickerSeasonsLoaded = false
    /** 面板里正在显示哪一季（剧 ID）；默认就是正在播的这一季 */
    private var pickerShownSeason = ""
    private var pickerUrls: List<String> = emptyList()
    private lateinit var prefs: Prefs

    private var urls: List<String> = emptyList()
    private var itemTitles: List<String> = emptyList()
    private var currentIndex = 0
    /** 当前这一集最近一次拿到的时长（红果看完时用来上报满进度） */
    private var lastKnownDurationMs = 0L
    private var seriesTitle = ""
    private var baseText = ""
    private var pendingSeek = -1L
    private var hasError = false
    private var aspectMode = 0
    private var fromStart = false
    private var isLive = false
    /** 直播流断流后自动重连的次数，连上就清零 */
    private var liveRetry = 0
    private var cookieHeader = ""
    private var seekStepMs = 15_000L
    private var pickerVisible = false

    private var seriesKey = ""
    /** 播放列表里有红果短剧的分集（伪地址 hongguo://…）：要挂弹幕层、退出时释放片源会话 */
    private var hasHongguo = false
    private var rootFrame: FrameLayout? = null
    /** ↓ 键的 Infuse 式信息面板（媒体库 / 网络共享的片） */
    private var infoPanel: View? = null

    /** 在线字幕等后台任务（退出播放页时取消） */
    private val uiScope = kotlinx.coroutines.MainScope()
    /** 播放列表里有媒体库 / 网络共享的文件 */
    private var hasNas = false
    /** 手机上：触摸操作（单击呼出 / 收起控制条，双击左右快退快进、中间暂停），画面跟随旋转 */
    private var isPhone = false

    /* ---- 手机横竖屏 ---- */
    /** 手动切换后锁定的方向：0 = 跟随传感器，1 = 锁横屏，2 = 锁竖屏 */
    private var forcedOrientation = 0
    private var orientationListener: android.view.OrientationEventListener? = null
    private var rotateActionBtn: TextView? = null
    private var danmaku: DanmakuLayer? = null
    private var danmakuActionBtn: TextView? = null

    /** 红果下一季：播到本季最后一集时在后台查好（片名、封面、分集地址），放完直接进 */
    private class NextSeason(val id: String, val title: String, val cover: String, val urls: List<String>)
    private var nextSeason: NextSeason? = null
    private var nextSeasonLoading = false
    private var nextSeasonChecked = false
    /** 本季已经放完、下一季还在查：查到就立刻进 */
    private var pendingSeasonJump = false
    /** 分季 / 下一季查询用多线程：选集里的分季查询不会被后台预取下一季堵住 */
    private val seasonExecutor = java.util.concurrent.Executors.newFixedThreadPool(3)
    private var sourceName = ""
    private var sourceUrl = ""
    private var vodId = ""

    /* ---- 跳过片头片尾 ---- */
    /** 当前生效的片头 / 片尾时长（毫秒），0 = 不跳 */
    private var introMs = 0L
    private var outroMs = 0L
    /** 这两个值来自「本剧单独设置」还是「全局默认」，菜单标题里要说清楚 */
    private var skipFromSeries = false
    /** 每一集只自动跳一次：用户自己往回拖进片头，不该又被弹走 */
    private var introHandledFor = -1
    private var outroHandledFor = -1
    /** 用户在倒计时里按了返回：这一集放完就停，不自动进下一集 */
    private var upNextCancelledFor = -1
    private lateinit var skipNotice: TextView
    private lateinit var upNextBox: LinearLayout
    private lateinit var upNextTitle: TextView
    private lateinit var upNextCount: TextView

    private val handler = Handler(Looper.getMainLooper())

    /** 网速实测：统计真正走网络（缓存未命中）的读取吞吐，见 NetSpeed.kt */
    private val netSpeedMeter = NetSpeedMeter()

    private val saveTick = object : Runnable {
        override fun run() {
            persistProgress()
            player?.let { p ->
                CrashLog.setContext(
                    "进度",
                    formatTime(p.currentPosition.coerceAtLeast(0L)) + " / " + formatTime(p.duration.coerceAtLeast(0L)) +
                        "  ·  缓冲到 " + formatTime(p.bufferedPosition.coerceAtLeast(0L)) +
                        "  ·  倍速 " + p.playbackParameters.speed,
                )
            }
            handler.postDelayed(this, SAVE_INTERVAL_MS)
        }
    }

    private val uiTick = object : Runnable {
        override fun run() {
            updateProgress()
            handler.postDelayed(this, 500)
        }
    }

    private val speedTick = object : Runnable {
        override fun run() {
            if (!::speedText.isInitialized || speedText.visibility != View.VISIBLE) return
            val bps = netSpeedMeter.bitsPerSecond()
            speedText.text = if (bps != null) "网速 " + formatSpeed(bps) else "测速中…"
            handler.postDelayed(this, 500)
        }
    }

    private val clearPendingSeek = Runnable { pendingSeek = -1L }

    /** 真的卡住 250ms 以上才亮「缓冲中」：瞬间的缓冲（切集、拖动）不闪一下 */
    private val showBuffering = Runnable {
        val p = player ?: return@Runnable
        if (p.playbackState == Player.STATE_BUFFERING && !p.isPlaying) {
            bufferingBox.visibility = View.VISIBLE
            speedText.visibility = View.VISIBLE
            handler.removeCallbacks(speedTick)
            handler.post(speedTick)
        }
    }

    /**
     * 「缓冲中」只跟播放器的实际状态走：正在缓冲才显示，一开始播放（就绪 / 播放中）立刻收起。
     * 以前切集时直接把它设成可见，等「缓冲结束」回调去关；可下一集早已预加载好时播放器根本不进缓冲状态，
     * 这个回调就不会来，于是一边播一边挂着「缓冲中」。
     */
    private fun syncBuffering() {
        if (!::bufferingBox.isInitialized) return
        val p = player
        val buffering = p != null && p.playbackState == Player.STATE_BUFFERING && !p.isPlaying
        handler.removeCallbacks(showBuffering)
        if (buffering) {
            if (bufferingBox.visibility != View.VISIBLE) handler.postDelayed(showBuffering, 250L)
        } else {
            bufferingBox.visibility = View.GONE
            speedText.visibility = View.GONE
            handler.removeCallbacks(speedTick)
        }
    }

    /** 片头片尾 / 下一集倒计时的巡检：和控制条刷新分开，控制条收起时也得一直跑 */
    private val skipTick = object : Runnable {
        override fun run() {
            checkSkipAndUpNext()
            handler.postDelayed(this, 400)
        }
    }

    private val hideSkipNotice = Runnable {
        if (::skipNotice.isInitialized) skipNotice.visibility = View.GONE
    }

    /** 片名胶囊的「临时展示」计时：切集时闪 3 秒，之后跟着暂停/控制条状态走 */
    private var titleHold = 0L

    private val hideTitle = Runnable {
        titleHold = 0L
        updateChrome()
    }

    private val hideSeekHint = Runnable {
        if (::seekHint.isInitialized) seekHint.visibility = View.GONE
    }

    private val hideUi = Runnable {
        val p = player
        val paused = p != null && !p.playWhenReady && p.playbackState != Player.STATE_IDLE
        // 暂停时控制条常驻；操作栏/选集中也不隐藏
        if (!paused && !isActionBarVisible() && !pickerVisible) {
            progressRow.visibility = View.GONE
            // 只有进度条真的收起来，500ms 刷新循环才能停 ——
            // 暂停时条子常驻，后台还在继续缓冲，secondaryProgress 得跟着长
            handler.removeCallbacks(uiTick)
        }
        updateChrome()
    }

    private val hideActions = Runnable {
        // 操作栏到点只收自己；进度条/标题走 collapseToProgress() 再挂 4 秒
        if (isActionBarVisible()) collapseToProgress()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 闪退记录（幂等；进程被回收后直接恢复到播放页时主界面那次不存在）
        CrashLog.install(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemUi()
        // 和主界面同一个口径：设置里的「设备模式」优先，其次自动识别
        isPhone = Ui.isPhoneMode(this)
        // 电视固定横屏；手机跟着手机的实际方向转 —— 用 FULL_SENSOR：就算手机开了「方向锁定」，
        // 横过来也会自动横屏（短剧是竖屏视频，竖着拿就竖屏看）。操作栏里还有「横屏 / 竖屏」手动切换
        requestedOrientation = if (isPhone) {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        } else {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }

        prefs = Prefs(this)
        urls = intent.getStringArrayListExtra(EXTRA_URLS)?.toList().orEmpty()
        currentIndex = intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, (urls.size - 1).coerceAtLeast(0))
        seriesTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        itemTitles = intent.getStringArrayListExtra(EXTRA_ITEM_TITLES)?.toList().orEmpty()
        coverUrl = intent.getStringExtra(EXTRA_COVER).orEmpty()
        fromStart = intent.getBooleanExtra(EXTRA_FROM_START, false)
        isLive = intent.getBooleanExtra(EXTRA_IS_LIVE, false)
        cookieHeader = intent.getStringExtra(EXTRA_COOKIE).orEmpty()
        seekStepMs = prefs.seekStepSeconds.coerceIn(5, 120) * 1000L
        sourceName = intent.getStringExtra(EXTRA_SOURCE_NAME).orEmpty()
        sourceUrl = intent.getStringExtra(EXTRA_SOURCE_URL).orEmpty()
        vodId = intent.getStringExtra(EXTRA_VOD_ID).orEmpty()
        seriesKey = intent.getStringExtra(EXTRA_SERIES_KEY).orEmpty()
        hasHongguo = !isLive && urls.any { Hongguo.isHongguo(it) }
        if (hasHongguo) {
            // 进程被回收后直接恢复到播放页时，首页那次初始化不存在，这里再做一次（幂等）
            runCatching { Hongguo.init(this) }
            // 旧入口 / 历史记录可能没带剧 ID 或片名：从分集地址和详情缓存里补出来，选集才能查分季
            if (vodId.isEmpty()) {
                vodId = Hongguo.parseEpisodeUrl(urls.firstOrNull().orEmpty())?.first.orEmpty()
            }
            if (seriesTitle.isEmpty() && vodId.isNotEmpty()) {
                seriesTitle = HongguoCache.detail(vodId)?.detail?.info?.title.orEmpty()
            }
        }
        if (!isLive && urls.any { Quark.isQuark(it) }) Quark.init(this)
        if (urls.any { Bili.isBili(it) || Bili.isLive(it) }) Bili.init(this)
        // 媒体库 / 网络共享：外挂字幕在库里；进程被回收后恢复时也要能读到共享配置
        hasNas = urls.any { NetFs.isNas(it) || Quark.isQuark(it) }
        if (hasNas) MediaLibrary.init(this)
        CrashLog.clearContext("")
        CrashLog.setContext("页面", "播放页")
        CrashLog.setContext("片名", seriesTitle)
        CrashLog.setContext("来源", listOf(sourceName, sourceUrl).filter { it.isNotEmpty() }.joinToString(" · "))
        CrashLog.setContext("类型", (if (isLive) "直播" else "点播") + " · 共 ${urls.size} 项")
        CrashLog.setContext("解码设置", when (prefs.decodeMode) { 1 -> "软解"; 2 -> "硬解"; else -> "自动" })
        CrashLog.breadcrumb("打开播放页：$seriesTitle（${urls.size} 项，从第 ${currentIndex + 1} 项开始）")
        crashContextEpisode()
        if (!isLive) {
            // 没带剧集标识但确实是一整季（老入口）：用片名 + 首集地址兜一个，照样能按剧记历史
            if (seriesKey.isEmpty() && urls.size > 1) {
                seriesKey = HistoryEntry.seriesKeyOf(seriesTitle, urls.first().substringBefore('?'))
            }
            // 整季地址存一份：「最近播放」续播时要靠它把整季带回播放器
            if (seriesKey.isNotEmpty()) prefs.saveSeriesEpisodes(seriesKey, urls)
            loadSkipSettings()
        }
        if (com.zytv.client.BuildConfig.DEBUG) {
            android.util.Log.d("ZYTV", "onCreate urls=$urls live=$isLive cookie=${cookieHeader.isNotEmpty()}")
        }

        val root = FrameLayout(this)
        rootFrame = root
        root.setBackgroundColor(android.graphics.Color.BLACK)
        playerView = PlayerView(this).apply {
            useController = false
            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
            // 字幕：Infuse 式的大号白字 + 投影，不要黑底框
            subtitleView?.apply {
                setStyle(
                    androidx.media3.ui.CaptionStyleCompat(
                        0xFFFFFFFF.toInt(), 0x00000000, 0x00000000,
                        androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW, 0xCC000000.toInt(), null,
                    ),
                )
                setFractionalTextSize(androidx.media3.ui.SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * 1.2f)
                setBottomPaddingFraction(0.06f)
            }
        }
        root.addView(
            playerView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        // 弹幕层：盖在画面上、压在控制条下面（后加的控件在上层）
        // 弹幕：红果短剧、B 站视频（XML 弹幕）、B 站直播（实时弹幕 + 醒目留言）
        if (hasHongguo || urls.any { Bili.isBili(it) || Bili.isLive(it) }) danmaku = DanmakuLayer(this, root, prefs)
        // 手机触摸层：在画面和弹幕之上、控制条之下，控制条上的按钮照样能点
        if (isPhone) root.addView(buildTouchLayer(), FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        // 片名：默认隐藏，暂停 / 操作栏 / 出错时才显示。做成半透明胶囊，
        // 直接铺白字在亮画面上会看不清（原来的做法）。
        titleText = TextView(this).apply {
            baseText = labelFor(currentIndex)
            setText(baseText)
            setTextColor(Ui.TEXT)
            setTextSize(15f)
            setPadding(dp(18), dp(9), dp(18), dp(9))
            background = Ui.bg(this@PlayerActivity, 0x99000000.toInt(), Ui.R_BTN)
            visibility = View.GONE
        }
        val titleWrap = FrameLayout(this).apply {
            isFocusable = false
            setPadding(dp(36), dp(28), dp(36), dp(28))
            addView(titleText, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        root.addView(
            titleWrap,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            ),
        )

        // 右上角倍速角标：非 1.0 倍速时常驻，避免用户忘了自己开过倍速
        speedBadge = TextView(this).apply {
            setTextColor(Ui.ACCENT)
            setTextSize(13f)
            setPadding(dp(14), dp(7), dp(14), dp(7))
            background = Ui.bg(this@PlayerActivity, 0x99000000.toInt(), Ui.R_BTN)
            visibility = View.GONE
        }
        root.addView(
            speedBadge,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.RIGHT,
            ).apply {
                topMargin = dp(24)
                // 手机右上角留给关闭按钮，倍速角标往左让
                rightMargin = dp(if (isPhone) 84 else 28)
            },
        )

        // 手机：点一下呼出控件时，右上角跟着出现「✕」关闭按钮（手机没有遥控器的返回键）
        if (isPhone) {
            val close = TextView(this).apply {
                text = "✕"
                setTextColor(Ui.TEXT)
                setTextSize(20f)
                gravity = Gravity.CENTER
                background = Ui.bg(this@PlayerActivity, 0x99000000.toInt(), 22)
                visibility = View.GONE
                isClickable = true
                setOnClickListener { finish() }
            }
            closeBtn = close
            root.addView(close, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or Gravity.RIGHT).apply {
                topMargin = dp(20)
                rightMargin = dp(24)
            })
        }

        // 进度条：左播放/暂停图标 + 进度 + 时间 + 倍速标签（都不可聚焦）
        progressRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(36), dp(36), dp(36), dp(22))
            // Infuse 式的底部渐隐，而不是一条生硬的黑条
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0xE6000000.toInt(), 0x99000000.toInt(), 0x00000000),
            )
            visibility = View.GONE
        }
        playPauseIcon = ImageView(this).apply {
            setPadding(0, 0, dp(12), 0)
        }
        seekBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressDrawable = getDrawable(R.drawable.player_progress)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        timeText = TextView(this).apply {
            setTextColor(android.graphics.Color.WHITE)
            setTextSize(14f)
            setPadding(24, 0, 0, 0)
        }
        progressRow.addView(
            playPauseIcon,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        progressRow.addView(seekBar)
        progressRow.addView(timeText)
        if (isPhone) {
            // 进度条右边：红果多一个「选集」（弹窗选季 + 选集），最右是「全屏 / 退出全屏」
            if (hasHongguo) {
                progressRow.addView(barButton("选集") { showEpisodePicker() })
            }
            val fs = barButton(rotateLabel()) {
                toggleOrientation()
                showProgress()
            }
            rotateActionBtn = fs
            progressRow.addView(fs)
        }
        root.addView(
            progressRow,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ),
        )

        // 底部操作栏（默认隐藏）。单集影片没有「选集/上下集」，只留播放相关的项，
        // 免得点了一圈都是「已是最后一集」的提示。
        // 多层布局：一行放不下自动折行，所有按钮一眼看全，不用左右滑
        actionBar = FlowRow(this).apply {
            rowSpacing = dp(10)
            centerRows = isPhone
            clipChildren = false
            clipToPadding = false
        }
        if (isPhone) {
            // 手机没有遥控器的 OK / 返回键：操作栏最前面放「暂停 / 播放」和「退出」
            actionBar.addView(actionButton("⏯ 播放/暂停") {
                player?.let { if (it.isPlaying) it.pause() else it.play() }
                showActions()
            })
            actionBar.addView(actionButton("退出") { finish() })
        }
        if (urls.size > 1) {
            if (isLive) {
                // 直播没有「集」，逐项就是频道。选集面板也不给：频道列表在直播页，
                // 播放器里只需要前后切
                actionBar.addView(actionButton("上一频道") {
                    switchLiveChannel(-1)
                    showActions()
                })
                actionBar.addView(actionButton("下一频道") {
                    switchLiveChannel(1)
                    showActions()
                })
            } else {
                actionBar.addView(actionButton("选集") { showEpisodePicker() })
                actionBar.addView(actionButton("上集") {
                    if (player?.hasPreviousMediaItem() == true) {
                        player?.seekToPreviousMediaItem()
                    } else {
                        toast("已是第一集")
                    }
                    showActions()
                })
                actionBar.addView(actionButton("下集") {
                    if (player?.hasNextMediaItem() == true) {
                        player?.let { pl -> markWatchedAndSync(pl.currentMediaItemIndex) }
                        player?.seekToNextMediaItem()
                    } else {
                        toast("已是最后一集")
                    }
                    showActions()
                })
            }
        }
        if (hasHongguo && urls.size <= 1) {
            actionBar.addView(actionButton("选集") { showEpisodePicker() })
        }
        // 直播不生成倍速按钮：直播流倍速没有意义（有些台还会因此音画不同步/直接断）
        if (!isLive) {
            speedActionBtn = actionButton("倍速 X1.00") { showSpeedMenu() }
            actionBar.addView(speedActionBtn)
        }
        if (!isLive) {
            actionBar.addView(actionButton("片头片尾") { showSkipMenu() })
        }
        if (danmaku != null) {
            danmakuActionBtn = actionButton(danmakuLabel()) {
                toggleDanmaku()
                showActions()
            }
            actionBar.addView(danmakuActionBtn)
            actionBar.addView(actionButton("弹幕设置") { showDanmakuSettings() })
        }
        decodeActionBtn = actionButton(decodeLabel()) { showDecodeMenu() }
        actionBar.addView(decodeActionBtn)
        aspectActionBtn = actionButton(aspectLabel()) { showAspectMenu() }
        actionBar.addView(aspectActionBtn)
        actionBar.addView(actionButton("重播") {
            player?.seekTo(currentIndex, 0L)
            player?.play()
            showActions()
        })
        actionBar.addView(actionButton("刷新") {
            // 红果分集：丢掉这一集已解析的片源（签名地址可能过期），刷新时重新解析
            Hongguo.parseEpisodeUrl(currentUrl())?.let { HongguoPlayback.evict(it.second) }
            player?.let {
                it.seekTo(currentIndex, it.currentPosition)
                it.prepare()
            }
            toast("已重新加载")
            showActions()
        })

        actionScroll = FrameLayout(this).apply {
            isFocusable = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            setPadding(dp(if (isPhone) 16 else 28), dp(10), dp(if (isPhone) 16 else 28), 0)
            clipChildren = false
            clipToPadding = false
            addView(actionBar, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
            visibility = View.GONE
        }
        root.addView(
            actionScroll,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ).apply { bottomMargin = dp(70) },
        )

        // 缓冲提示：转圈 + 文案 + 网速。原来只有一行字，看不出「是在转还是卡死了」
        bufferingText = TextView(this).apply {
            setText("缓冲中…")
            setTextColor(Ui.TEXT)
            setTextSize(17f)
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.VISIBLE
        }
        speedText = TextView(this).apply {
            setText("测速中…")
            setTextColor(Ui.TEXT_DIM)
            setTextSize(13f)
            setPadding(0, dp(6), 0, 0)
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.VISIBLE
        }
        bufferingBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(
                ProgressBar(this@PlayerActivity).apply {
                    indeterminateTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
                },
                LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(10)
                },
            )
            // 必须显式给 WRAP_CONTENT：LinearLayout 竖直方向的默认 LayoutParams 宽度是
            // MATCH_PARENT，会让两行文字被按上面转圈的 40dp 宽度裁掉（实测只剩两个字）
            val wrap = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            addView(bufferingText, wrap)
            addView(speedText, LinearLayout.LayoutParams(wrap))
        }
        root.addView(
            bufferingBox,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )

        // 快进/快退提示：屏幕正中的大号气泡
        seekHint = TextView(this).apply {
            setTextSize(22f)
            setTextColor(Ui.BRIGHT)
            setPadding(dp(30), dp(16), dp(30), dp(16))
            background = Ui.bg(this@PlayerActivity, 0xCC0A0A0D.toInt(), Ui.R_CARD)
            visibility = View.GONE
        }
        root.addView(
            seekHint,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ).apply { bottomMargin = dp(90) },   // 抬高一点，别和中央的「缓冲中」叠在一起
        )

        buildSkipViews(root)
        buildPicker(root)

        setContentView(root)
        // 鼠标 / 触屏点一下就生效（不用先点一下拿焦点）：手机如此，电视接上鼠标也要这样
        Ui.clickOnFirstTap(root)

        if (urls.isEmpty()) {
            Toast.makeText(this, "没有播放地址", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        // 直播和点播的缓冲目标不能共用一套。点播 20s/60s 是「多缓一点更稳」，
        // 但芒果这类直播 HLS 的窗口只有 3 个分片（6 秒一段 ≈ 18 秒）：
        // 缓冲目标比整个窗口还大，播放器永远追不上，还得被窗口一路推着走。
        // 直播改成小缓冲（约两个分片），贴着直播边缘走，回边/换台也更快。
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                if (isLive) 3_000 else 20_000,
                if (isLive) 15_000 else 60_000,
                if (isLive) 800 else 1_500,
                if (isLive) 1_500 else 3_000,
            )
            .build()

        // 分片级磁盘缓存：看过的片段落盘，回拖/重看不再重复下载
        val httpFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
            .setUserAgent("ZYTV-Android")
            .setConnectTimeoutMs(if (isLive) 20_000 else 15_000)
            .setReadTimeoutMs(if (isLive) 30_000 else 15_000)
            // 直播地址大量存在 http→https 的 302 跳转，Media3 默认禁止跨协议重定向，
            // 被拒绝时抛的就是 ERROR_CODE_IO_UNSPECIFIED —— 这是这个错误最常见的一种来源
            .setAllowCrossProtocolRedirects(true)
            .apply {
                // 直播分片走 /api/proxy，需要会话 cookie
                if (cookieHeader.isNotEmpty()) {
                    setDefaultRequestProperties(mapOf("Cookie" to cookieHeader))
                }
            }
        val cacheFactory = androidx.media3.datasource.cache.CacheDataSource.Factory()
            .setCache(PlaybackCache.get(this))
            .setUpstreamDataSourceFactory(MeteredDataSource.Factory(httpFactory, netSpeedMeter))
            .setFlags(androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        // 直播不挂磁盘缓存：直播分片写进缓存既没用，分片被回收/304 时还会抛 IO 错，
        // 表现出来就是正在看的时候突然 ERROR_CODE_IO_UNSPECIFIED
        // 红果分集（hongguo://）走 HongguoDataSource：加载线程里解析片源、读解密后的 MP4；
        // 其它地址原样交给 HTTP + 磁盘缓存
        val routedDataSource = HongguoDataSource.Factory(
            if (isLive) MeteredDataSource.Factory(httpFactory, netSpeedMeter) else cacheFactory,
        )
        val defaultSourceFactory = androidx.media3.exoplayer.source.DefaultMediaSourceFactory(routedDataSource).apply {
            if (isLive) {
                // HlsMediaSource 默认把播放起点放在「窗口最老端 + 3×分片时长」，
                // 6 秒分片就是 18 秒 —— 恰好是短窗口的全部内容。一刷新清单就掉出窗口。
                // 改成离直播边缘 2 秒，并允许以 1.5 倍速追赶、0.9 倍速退让
                setLiveTargetOffsetMs(2_000L)
                setLiveMinOffsetMs(1_000L)
                setLiveMaxOffsetMs(8_000L)
                setLiveMinSpeed(0.9f)
                setLiveMaxSpeed(1.5f)
            }
        }

        // 蓝光原盘（.mpls 正片 = 几段 m2ts 接起来）和单个 m2ts 走专门的解析；其余照旧
        val mediaSourceFactory = BdMediaSourceFactory(defaultSourceFactory, routedDataSource)

        player = ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .setRenderersFactory(buildRenderers())
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
            .also { exo ->
                playerView.player = exo
                PlayerBridge.attach(bridge)
                // 倍速只在这一次播放页里生效：每次打开都从 1.0 开始，关掉播放页就失效
                exo.setPlaybackSpeed(1f)
                exo.pauseAtEndOfMediaItems = !prefs.autoNext
                // 调试包挂 EventLogger：直播这种短窗口源出问题时，光一个错误码没法定位，
                // 得知道出错前发生了什么（清单刷新 / 分片加载 / 时间轴变化 / seek）。
                if (com.zytv.client.BuildConfig.DEBUG) {
                    exo.addAnalyticsListener(androidx.media3.exoplayer.util.EventLogger())
                }
                // 运行日志：起播耗时、卡顿、加载失败、码率、解码器、轨道、播放错误（见 PlayerLog.kt）
                exo.addAnalyticsListener(PlayerLog(seriesTitle))
                // 闪退现场：解码器名字、音视频格式（原生崩溃多半出在某个解码器 + 某种格式上）、掉帧和解码器报错
                exo.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
                    override fun onVideoDecoderInitialized(
                        eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                        decoderName: String,
                        initializedTimestampMs: Long,
                        initializationDurationMs: Long,
                    ) {
                        CrashLog.setContext("视频解码器", decoderName)
                        CrashLog.breadcrumb("视频解码器：$decoderName")
                    }

                    override fun onAudioDecoderInitialized(
                        eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                        decoderName: String,
                        initializedTimestampMs: Long,
                        initializationDurationMs: Long,
                    ) {
                        CrashLog.setContext("音频解码器", decoderName)
                    }

                    override fun onVideoInputFormatChanged(
                        eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                        format: androidx.media3.common.Format,
                        decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
                    ) {
                        CrashLog.setContext(
                            "视频格式",
                            "${format.sampleMimeType} ${format.codecs.orEmpty()} ${format.width}x${format.height}" +
                                " ${if (format.frameRate > 0) "%.2ffps".format(format.frameRate) else ""} ${format.bitrate / 1000}kbps",
                        )
                    }

                    override fun onAudioInputFormatChanged(
                        eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                        format: androidx.media3.common.Format,
                        decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
                    ) {
                        CrashLog.setContext(
                            "音频格式",
                            "${format.sampleMimeType} ${format.codecs.orEmpty()} ${format.sampleRate}Hz ${format.channelCount}ch",
                        )
                    }

                    override fun onDroppedVideoFrames(
                        eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                        droppedFrames: Int,
                        elapsedMs: Long,
                    ) {
                        if (droppedFrames >= 10) CrashLog.breadcrumb("掉帧 $droppedFrames（$elapsedMs ms 内）")
                    }

                    override fun onVideoCodecError(
                        eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                        videoCodecError: Exception,
                    ) {
                        CrashLog.breadcrumb("视频解码器报错：${videoCodecError.javaClass.simpleName}: ${videoCodecError.message.orEmpty().take(160)}")
                    }

                    override fun onAudioCodecError(
                        eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                        audioCodecError: Exception,
                    ) {
                        CrashLog.breadcrumb("音频解码器报错：${audioCodecError.javaClass.simpleName}: ${audioCodecError.message.orEmpty().take(160)}")
                    }
                })

                exo.addListener(object : Player.Listener {
                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        val previous = currentIndex
                        // 自然放完进到下一集：上一集算看完了（清进度、打「已看」标）
                        if (!isLive && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                            markWatchedAndSync(previous)
                        }
                        lastKnownDurationMs = 0L
                        // 倒计时里按过「取消」只管那一集；换集后恢复「放完自动下一集」
                        if (!isLive) exo.pauseAtEndOfMediaItems = !prefs.autoNext
                        hideUpNext()
                        currentIndex = exo.currentMediaItemIndex
                        crashContextEpisode()
                        CrashLog.breadcrumb("换到第 ${currentIndex + 1} 项（原因 $reason）")
                        hasError = false
                        baseText = labelFor(currentIndex)
                        if (!hasError) {
                            titleText.text = baseText
                            titleText.setTextColor(Ui.TEXT)
                        }
                        syncBuffering()
                        updateChrome()
                        // 切集时把片名闪一下：不然自动连播时用户不知道放到第几集了
                        flashTitle()
                        if (!isLive && urls.size > 1 && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                            showSkipNotice("自动播放 · 第 ${currentIndex + 1} 集")
                        }
                        danmaku?.sync(exo, currentUrl())
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        CrashLog.breadcrumb(
                            "播放状态：" + when (playbackState) {
                                Player.STATE_BUFFERING -> "缓冲"
                                Player.STATE_READY -> "就绪"
                                Player.STATE_ENDED -> "结束"
                                else -> "空闲"
                            } + " @ " + formatTime(exo.currentPosition.coerceAtLeast(0L)),
                        )
                        if (playbackState == Player.STATE_READY) liveRetry = 0
                        // 时长要等首帧格式出来才知道，弹幕的分段加载依赖它
                        if (playbackState == Player.STATE_READY) danmaku?.sync(exo, currentUrl())
                        syncBuffering()
                        if (playbackState == Player.STATE_ENDED) {
                            if (!isLive) markWatchedAndSync(exo.currentMediaItemIndex) else prefs.clearProgress(currentUrl())
                            hideUpNext()
                            // 红果：本季最后一集放完，自动进下一季
                            if (wantsSeasonJump(exo.currentMediaItemIndex)) {
                                if (nextSeason != null) {
                                    startNextSeason("本季已看完 · 进入下一季")
                                    return
                                }
                                if (nextSeasonLoading || !nextSeasonChecked) {
                                    pendingSeasonJump = true
                                    prefetchNextSeason()
                                    showSkipNotice("本季已看完 · 正在找下一季…")
                                }
                            }
                            // 全部放完后把操作栏亮出来，直接就能选集/换片
                            showActions()
                        }
                        updateChrome()
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        // 开始播放的一刻一定收起「缓冲中」
                        syncBuffering()
                        updatePlayPauseIcon()
                        updateChrome()
                        // 缓冲时 isPlaying 同样会变 false：那种时刻只要中央的转圈 + 网速，
                        // 不要把进度条和标题也拉起来。只有用户主动暂停才展示控制条。
                        val pausedByUser = player?.playWhenReady == false
                        if (!isPlaying && pausedByUser) showProgress()
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        CrashLog.breadcrumb(
                            "播放出错：${error.errorCodeName}" +
                                generateSequence<Throwable>(error) { it.cause }.take(4)
                                    .joinToString(" ← ") { " ${it.javaClass.simpleName}: ${it.message.orEmpty().take(120)}" },
                        )
                        // B 站（视频 / 直播）：地址可能过期了，下次加载重新取（直播重连时也就拿到新地址）
                        if (Bili.isBili(currentUrl()) || Bili.isLive(currentUrl())) Bili.evict(currentUrl())
                        // 直播的错误基本都不是「台挂了」，而是分片层面的问题（短窗口滑走、
                        // 某个分片的编码数据让解析器翻车、临时抖动）。处理原则只有一条：
                        // 尽快回到直播边缘继续播，别把画面停在错误页上。
                        //
                        // 这里最容易搞错的是重连方式：只调 prepare() 会从「出错的那个位置」
                        // 重新来一遍，而坏分片每次都在同一个位置炸 —— 于是原地重试变成死循环，
                        // 用户看到的就是「一直在重连、就是连不上」。所以必须先 seekToDefaultPosition()
                        // 把位置挪到直播边缘，换个分片重来。
                        if (isLive && !error.errorCodeName.contains("DECODER", true)) {
                            if (liveRetry >= 8) {
                                showPlaybackError(error)
                                return
                            }
                            liveRetry++
                            // 前两次几乎无感（用户顶多看到一下缓冲圈），从第三次起才提示
                            if (liveRetry >= 3) toast("直播不稳，正在重连（$liveRetry/8）…")
                            val delay = if (liveRetry == 1) 250L else (600L * liveRetry).coerceAtMost(4_000L)
                            handler.postDelayed({
                                val p = player ?: return@postDelayed
                                // 不能 setMediaItem：那会把整条频道列表替换成单条，
                                // currentIndex 归零、片名跳回第一个台，上一/下一频道也随之失效
                                p.prepare()
                                runCatching { p.seekToDefaultPosition() }
                                p.playWhenReady = true
                            }, delay)
                            return
                        }
                        // 红果分集出错：丢掉这一集的片源缓存，用户按「刷新」或重进时重新解析
                        Hongguo.parseEpisodeUrl(currentUrl())?.let { HongguoPlayback.evict(it.second) }
                        Quark.parseFid(currentUrl())?.let { Quark.evict(it) }
                        showPlaybackError(error)
                    }

                    /** 直播重连次数用尽（或点播出错）：把错误摆到画面上 */
                    private fun showPlaybackError(error: PlaybackException) {
                        val hongguoMsg = generateSequence<Throwable>(error) { it.cause }.take(10)
                            .firstNotNullOfOrNull { it as? HongguoPlayback.HongguoPlaybackException }?.message
                        // 夸克：取直链失败（登录失效等）的原因直接显示
                        val quarkMsg = if (Quark.isQuark(currentUrl())) {
                            generateSequence<Throwable>(error) { it.cause }.take(10)
                                .firstOrNull { it is QuarkApi.QuarkException || (it is java.io.IOException && it.message?.contains("夸克") == true) }
                                ?.message
                        } else null
                        val biliMsg = if (Bili.isBili(currentUrl()) || Bili.isLive(currentUrl())) {
                            generateSequence<Throwable>(error) { it.cause }.take(10)
                                .firstOrNull { it is Bili.BiliException || it is java.net.UnknownHostException || it is java.net.SocketTimeoutException }
                                ?.let { Bili.readableFailure(it, "取播放地址") }
                        } else null
                        val msg = when {
                            hongguoMsg != null -> hongguoMsg
                            quarkMsg != null -> quarkMsg
                            biliMsg != null -> biliMsg
                            error.errorCodeName.contains("DECODER", true) ->
                                "解码失败：这个片源可能是 H.265 / 不支持的编码"
                            // 直播重试 8 次都连不上，基本就是台挂了/被地区限制，别甩错误码给用户。
                            // 带上频道名，用户才知道是哪个台的问题，切走了也认得回来
                            isLive -> "${nameOf(currentIndex)} 连不上 · 按左右键换台"
                            else -> "播放失败：${error.errorCodeName}"
                        }
                        hasError = true
                        // 直播已经有左右键切台，不再提「按菜单键换集」
                        baseText = if (isLive) msg else "$msg  ·  按菜单键换集或换源"
                        titleText.text = baseText
                        titleText.setTextColor(Ui.DANGER)
                        bufferingBox.visibility = View.GONE
                        speedText.visibility = View.GONE
                        updateChrome()
                        // 出错时把操作栏顶出来：用户不用先摸索按键就能换下一集
                        showActions()
                    }
                })

                val items = urls.map { liveItem(it) }
                // 「从头播放」要真的从头：清掉这一集的历史进度，否则下次还会续播
                if (fromStart) prefs.clearProgress(currentUrl())
                // 直播没有「上次位置」这回事，别弹「从上次位置继续」
                val resume = if (!isLive && prefs.resumeEnabled && !fromStart) prefs.progressOf(currentUrl()) else 0L
                val threshold = prefs.resumeThresholdSeconds * 1000L
                exo.setMediaItems(items, currentIndex, if (resume > threshold) resume else 0L)
                exo.prepare()
                if (resume > threshold) {
                    toast("从上次位置继续（${formatTime(resume)}）")
                }
                exo.playWhenReady = true
            }

        updateSpeedAction()
        handler.postDelayed(saveTick, SAVE_INTERVAL_MS)
        if (!isLive) handler.postDelayed(skipTick, 400)
        updatePlayPauseIcon()
        updateChrome()
        flashTitle()
    }

    /* ------------------------------------------------------------ 选集面板 */

    /**
     * 选集网格。原先只能靠「上集 / 下集」一个个跳，40 集的剧想直接看第 30 集
     * 要按 29 次遥控器。这里给一个可 D-pad 浏览的网格，OK 直接跳转、返回关闭。
     */
    private fun buildPicker(root: FrameLayout) {
        pickerOverlay = FrameLayout(this).apply {
            setBackgroundColor(0xCC000000.toInt())
            visibility = View.GONE
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(20), dp(28), dp(20))
            background = Ui.bg(this@PlayerActivity, Ui.BG, Ui.R_CARD, 0, 1, Ui.STROKE)
        }
        pickerTitle = TextView(this).apply {
            setTextSize(17f)
            setTextColor(Ui.TEXT)
            setPadding(0, 0, 0, dp(14))
        }
        panel.addView(pickerTitle)

        // 红果：选季一行（第一季 / 第二季 …），点了下面的格子就换成那一季的集数
        if (hasHongguo) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, dp(12))
            }
            pickerSeasonRow = row
            val sc = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                isFocusable = false
                addView(row)
                visibility = View.GONE
            }
            pickerSeasonScroll = sc
            panel.addView(sc)
        }

        pickerGrid = GridView(this).apply {
            numColumns = if (isPhone) 6 else 8
            horizontalSpacing = dp(6)
            verticalSpacing = dp(6)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            isFocusable = true
            isFocusableInTouchMode = true
            // 选中格：淡蓝填充 + 2dp 描边，和主界面列表同一套
            setSelector(Ui.bg(this@PlayerActivity, Ui.ACCENT_SOFT, Ui.R_BTN, 0, 2, Ui.FOCUS))
            adapter = object : BaseAdapter() {
                override fun getCount() = pickerUrls.size
                override fun getItem(position: Int): Any = position
                override fun getItemId(position: Int) = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val tv = (convertView as? TextView)
                        ?: TextView(this@PlayerActivity).apply {
                            gravity = Gravity.CENTER
                            setTextSize(15f)
                            layoutParams = android.widget.AbsListView.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, dp(40),
                            )
                        }
                    tv.text = "${position + 1}"
                    // 正在播放的这一集常亮，方便一眼看到自己在哪
                    val playingSeason = pickerShownSeason.isEmpty() || pickerShownSeason == vodId
                    tv.setTextColor(
                        when {
                            playingSeason && position == currentIndex -> Ui.ACCENT
                            prefs.isWatched(pickerUrls[position]) -> Ui.TEXT_FAINT
                            else -> Ui.TEXT_DIM
                        },
                    )
                    return tv
                }
            }
        }
        pickerGrid.setOnItemClickListener { _, _, position, _ ->
            val other = pickerSeasons.firstOrNull { it.id == pickerShownSeason && it.id != vodId }
            if (other != null) {
                // 选的是别的季：换成那一季的整季列表重新开播放页
                hideEpisodePicker()
                openSeason(other.id, other.title, other.cover, pickerUrls, position, "切换到${other.label}")
                return@setOnItemClickListener
            }
            if (position != currentIndex) {
                player?.seekTo(position, startPositionOf(position))
                player?.play()
            }
            hideEpisodePicker()
        }
        panel.addView(
            pickerGrid,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(40) * 3 + dp(12),
            ),
        )

        pickerOverlay.addView(
            panel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ).apply {
                leftMargin = dp(if (isPhone) 12 else 120)
                rightMargin = dp(if (isPhone) 12 else 120)
            },
        )
        // 手机：点面板外面的空白处关闭
        if (isPhone) pickerOverlay.setOnClickListener { hideEpisodePicker() }
        panel.isClickable = true
        root.addView(
            pickerOverlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    private fun showEpisodePicker() {
        if (urls.size <= 1 && !hasHongguo) return
        setActionBarVisible(false)
        pickerShownSeason = vodId
        pickerUrls = urls
        refreshPickerGrid()
        if (hasHongguo) {
            renderSeasonRow()
            if (!pickerSeasonsLoaded) loadPickerSeasons()
        }
        pickerOverlay.visibility = View.VISIBLE
        pickerVisible = true
        progressRow.visibility = View.VISIBLE
        handler.removeCallbacks(hideUi)
        pickerGrid.setSelection(currentIndex)
        pickerGrid.requestFocus()
        updateChrome()
    }

    /** 按当前显示的那一季刷新标题、网格高度和内容 */
    private fun refreshPickerGrid() {
        val shownOther = pickerSeasons.firstOrNull { it.id == pickerShownSeason && it.id != vodId }
        val name = shownOther?.title ?: seriesTitle.ifEmpty { "选集" }
        pickerTitle.text = "$name  ·  共 ${pickerUrls.size} 集" + if (isPhone) "" else "  ·  返回键关闭"
        // 高度跟着集数走：3 集就是一行，200 集就滚动，别让空面板占满屏幕
        val cols = if (isPhone) 6 else 8
        val rows = ((pickerUrls.size + cols - 1) / cols).coerceIn(1, if (isPhone) 7 else 5)
        pickerGrid.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, rows * dp(46),
        )
        (pickerGrid.adapter as? BaseAdapter)?.notifyDataSetChanged()
    }

    private fun loadPickerSeasons() {
        val sid = vodId.ifEmpty { Hongguo.parseEpisodeUrl(urls.firstOrNull().orEmpty())?.first.orEmpty() }
        if (sid.isEmpty()) {
            pickerSeasonsLoaded = true
            if (pickerVisible) renderSeasonRow()
            return
        }
        if (vodId.isEmpty()) vodId = sid
        val title = seriesTitle
        seasonExecutor.execute {
            val list = runCatching { Hongguo.seasons(sid, title) }.getOrDefault(emptyList())
            handler.post {
                if (isFinishing || isDestroyed) return@post
                pickerSeasons = list
                pickerSeasonsLoaded = true
                if (pickerVisible) renderSeasonRow()
            }
        }
    }

    /** 选季一行：只有一季时不显示。重建时把焦点还给正在选的那一季，避免焦点丢失后方向键没反应 */
    private fun renderSeasonRow() {
        val row = pickerSeasonRow ?: return
        val sc = pickerSeasonScroll ?: return
        val focused = row.findFocus()
        val focusedId = (focused as? View)?.let { pickerSeasons.getOrNull(row.indexOfChild(it))?.id }
        row.removeAllViews()
        if (pickerSeasons.size <= 1) {
            sc.visibility = if (!pickerSeasonsLoaded) View.VISIBLE else View.GONE
            if (!pickerSeasonsLoaded) {
                row.addView(TextView(this).apply {
                    text = "正在查找其它季…"
                    setTextColor(Ui.TEXT_FAINT)
                    setTextSize(13f)
                })
            }
            return
        }
        sc.visibility = View.VISIBLE
        var focusTarget: View? = null
        pickerSeasons.forEach { season ->
            val active = season.id == pickerShownSeason
            val playing = season.id == vodId
            // 正在播的这一季以播放器里的集数为准（接口返回的季列表里当前季可能没带集数）
            val count = if (playing) urls.size else season.episodeCount
            val label = season.label + (if (count > 0) " · $count 集" else "") + if (playing) " · 在看" else ""
            val normal = Ui.bg(this@PlayerActivity, if (active) Ui.ACCENT else 0x33FFFFFF, Ui.R_BTN)
            val focusedBg = Ui.bg(this@PlayerActivity, Ui.FOCUS, Ui.R_BTN)
            val normalText = if (active) Ui.ON_ACCENT else Ui.TEXT
            val btn = actionButton(label) {
                selectPickerSeason(season)
            }.apply {
                background = normal
                setTextColor(normalText)
                setOnFocusChangeListener { v, has ->
                    v.background = if (has) focusedBg else normal
                    (v as TextView).setTextColor(if (has) Ui.BG else normalText)
                    v.animate().scaleX(if (has) 1.06f else 1f).scaleY(if (has) 1.06f else 1f).setDuration(120).start()
                }
            }
            if (focused != null && (season.id == focusedId || (focusedId == null && active))) {
                focusTarget = btn
            }
            row.addView(btn)
        }
        if (focused != null) (focusTarget ?: row.getChildAt(0))?.requestFocus()
    }

    private fun selectPickerSeason(season: Hongguo.Season) {
        if (season.id == pickerShownSeason) return
        if (season.id == vodId) {
            pickerShownSeason = vodId
            pickerUrls = urls
            renderSeasonRow()
            refreshPickerGrid()
            pickerGrid.setSelection(currentIndex)
            return
        }
        pickerTitle.text = "正在打开${season.label}…"
        seasonExecutor.execute {
            val eps = runCatching { Hongguo.detail(season.toSearchItem()).episodes }.getOrDefault(emptyList())
            handler.post {
                if (isFinishing || isDestroyed || !pickerVisible) return@post
                if (eps.isEmpty()) {
                    toast("${season.label}暂时打不开，稍后再试")
                    refreshPickerGrid()
                    return@post
                }
                pickerShownSeason = season.id
                pickerUrls = eps
                renderSeasonRow()
                refreshPickerGrid()
                // 落在这一季第一集没看完的那集上
                pickerGrid.setSelection(eps.indexOfFirst { !prefs.isWatched(it) }.coerceAtLeast(0))
            }
        }
    }

    private fun hideEpisodePicker() {
        pickerOverlay.visibility = View.GONE
        pickerVisible = false
        showProgress()
    }

    /* ------------------------------------------------------------ 显示逻辑 */

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    /** 片名可见性：出错 / 暂停 / 控制条或操作栏显示中 / 切集后的 3 秒 */
    private fun updateChrome() {
        if (!::titleText.isInitialized) return
        val p = player
        val paused = p != null && !p.playWhenReady && p.playbackState != Player.STATE_IDLE
        val chromeVisible = (::progressRow.isInitialized && progressRow.visibility == View.VISIBLE) ||
            isActionBarVisible() || pickerVisible || titleHold > 0
        titleText.visibility = if (hasError || paused || chromeVisible) View.VISIBLE else View.GONE
        // 关闭按钮跟着「点一下呼出的整套控件」走（操作栏 / 选集面板），不是暂停就出现
        closeBtn?.visibility = if (isActionBarVisible() || pickerVisible) View.VISIBLE else View.GONE
        updateSpeedBadge()
    }

    /** 切集时把片名胶囊亮 3 秒，然后交回给 updateChrome 的常态判断 */
    private fun flashTitle() {
        if (!::titleText.isInitialized) return
        titleHold = TITLE_HOLD_MS
        titleText.visibility = View.VISIBLE
        handler.removeCallbacks(hideTitle)
        handler.postDelayed(hideTitle, TITLE_HOLD_MS)
    }

    private fun updateSpeedBadge() {
        if (!::speedBadge.isInitialized) return
        // 直播恒 1.0，不显示倍速角标
        if (isLive) {
            speedBadge.visibility = View.GONE
            return
        }
        val s = player?.playbackParameters?.speed ?: 1f
        val show = kotlin.math.abs(s - 1f) > 0.01f
        speedBadge.text = speedLabel(s)
        speedBadge.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun updateProgress() {
        val p = player ?: return
        if (isLive) {
            // 直播没有可跳转的时间轴：不画进度条，时间位改成「直播」。
            // 之前这里显示的是 m3u8 滑动窗口的长度（0:00/0:09），看着像能拖
            seekBar.visibility = View.GONE
            timeText.text = "直播"
            updatePlayPauseIcon()
            return
        }
        seekBar.visibility = View.VISIBLE
        val dur = p.duration
        // 连续快进时进度条要跟着目标点走，否则按三下右键、条子才挪一下
        val pos = if (pendingSeek >= 0) pendingSeek else p.currentPosition
        if (dur > 0) {
            seekBar.progress = (pos * 1000 / dur).toInt().coerceIn(0, 1000)
            // 已缓冲部分画在已播放之后（secondaryProgress）
            seekBar.secondaryProgress = (p.bufferedPosition * 1000 / dur).toInt().coerceIn(0, 1000)
            timeText.text = formatTime(pos) + " / " + formatTime(dur)
        } else {
            seekBar.progress = 0
            seekBar.secondaryProgress = 0
            timeText.text = formatTime(pos) + " / --:--"
        }
        updatePlayPauseIcon()
    }

    /** 用 Canvas 画播放/暂停图标，省掉两张 png */
    private fun drawPauseIcon(paused: Boolean): android.graphics.Bitmap {
        val size = dp(16)
        val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Ui.TEXT
            style = android.graphics.Paint.Style.FILL
        }
        if (paused) {
            val w = size * 0.20f
            val gap = size * 0.18f
            val top = size * 0.10f
            c.drawRect(size / 2f - gap / 2f - w, top, size / 2f - gap / 2f, size - top, paint)
            c.drawRect(size / 2f + gap / 2f, top, size / 2f + gap / 2f + w, size - top, paint)
        } else {
            val path = android.graphics.Path()
            path.moveTo(size * 0.26f, size * 0.12f)
            path.lineTo(size * 0.84f, size * 0.5f)
            path.lineTo(size * 0.26f, size * 0.88f)
            path.close()
            c.drawPath(path, paint)
        }
        return bmp
    }

    private fun updatePlayPauseIcon() {
        if (!::playPauseIcon.isInitialized) return
        val playing = player?.isPlaying == true
        playPauseIcon.setImageBitmap(drawPauseIcon(paused = playing))
    }

    private fun formatSpeed(bitsPerSecond: Long): String {
        if (bitsPerSecond <= 0L) return "测速中…"
        val kbps = bitsPerSecond / 1000.0
        return if (kbps < 1000) "${kbps.toInt()} KB/s"
        else String.format(java.util.Locale.US, "%.1f MB/s", kbps / 1000.0)
    }

    /* ------------------------------------------------------------ 控制条 */

    private fun showProgress() {
        progressRow.visibility = View.VISIBLE
        updateProgress()
        handler.removeCallbacks(hideUi)
        handler.removeCallbacks(uiTick)
        handler.post(uiTick)
        if (!isActionBarVisible() && !pickerVisible) {
            handler.postDelayed(hideUi, HIDE_UI_DELAY_MS)
        }
        updateChrome()
    }

    private fun isActionBarVisible(): Boolean =
        ::actionScroll.isInitialized && actionScroll.visibility == View.VISIBLE

    private fun setActionBarVisible(visible: Boolean) {
        if (!::actionScroll.isInitialized) return
        actionScroll.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) {
            actionBar.clearFocus()
        }
        updateChrome()
    }

    /** 下键 / 菜单键：呼出操作栏，焦点落到第一个按钮 */
    private fun showActions() {
        if (pickerVisible) return
        setActionBarVisible(true)
        progressRow.visibility = View.VISIBLE
        handler.removeCallbacks(hideUi)
        handler.removeCallbacks(uiTick)
        handler.post(uiTick)
        updateChrome()
        if (actionBar.childCount > 0) {
            actionBar.post {
                actionBar.getChildAt(0).requestFocus()
            }
        }
        handler.removeCallbacks(hideActions)
        handler.postDelayed(hideActions, HIDE_ACTIONS_DELAY_MS)
    }

    /**
     * 收起操作栏，控制条退到「只显示进度条」的中间态 —— 也就是按 OK 暂停后那种状态，
     * 4 秒后由 hideUi 把进度条和标题一起收掉。
     *
     * 之前的 bug：菜单键/返回键收起操作栏时只藏了操作栏，而 hideUi 在 showActions()
     * 里被移除后没人再排上，进度条和标题从此常驻屏幕（6 秒超时路径同样中招）。
     */
    private fun collapseToProgress() {
        setActionBarVisible(false)
        progressRow.visibility = View.VISIBLE
        handler.removeCallbacks(hideActions)
        handler.removeCallbacks(uiTick)
        handler.post(uiTick)
        handler.removeCallbacks(hideUi)
        handler.postDelayed(hideUi, HIDE_UI_DELAY_MS)
        updateChrome()
    }

    private fun actionButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(Ui.TEXT)
        setTextSize(14f)
        setPadding(dp(20), dp(11), dp(20), dp(11))
        // 常态深色胶囊，聚焦 = 亮蓝填充 + 深色文字。
        // 视频画面上背景是黑的，反色比细描边更容易在 3 米外看清焦点。
        val normal = Ui.bg(this@PlayerActivity, 0x33FFFFFF, Ui.R_BTN)
        val focused = Ui.bg(this@PlayerActivity, Ui.FOCUS, Ui.R_BTN)
        background = normal
        isFocusable = true
        isFocusableInTouchMode = true
        setOnFocusChangeListener { v, has ->
            v.background = if (has) focused else normal
            (v as TextView).setTextColor(if (has) Ui.BG else Ui.TEXT)
            v.animate().scaleX(if (has) 1.06f else 1f).scaleY(if (has) 1.06f else 1f).setDuration(120).start()
        }
        setOnClickListener { onClick() }
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        lp.rightMargin = dp(10)
        layoutParams = lp
    }

    /** 倍速显示成 X1.00 这种形式（大写 X + 两位小数） */
    private fun speedLabel(v: Float): String =
        "X" + String.format(java.util.Locale.US, "%.2f", v)

    private fun updateSpeedAction() {
        if (!::speedActionBtn.isInitialized) return
        val s = player?.playbackParameters?.speed ?: 1f
        speedActionBtn.text = "倍速 " + speedLabel(s)
        updateSpeedBadge()
    }

    /** 把当前值写进按钮标签：不点开菜单也知道现在是「自动解码、适应屏幕」 */
    private fun decodeLabel(): String = "解码 " + when (prefs.decodeMode) {
        1 -> "软解"
        2 -> "硬解"
        else -> "自动"
    }

    private fun aspectLabel(): String = "画幅 " + when (aspectMode) {
        1 -> "裁切"
        2 -> "拉伸"
        else -> "适应"
    }

    /** @param resumeAfter 从快捷菜单进来时播放器是暂停的，关掉倍速菜单要恢复播放 */
    private fun showSpeedMenu(resumeAfter: Boolean = false) {
        val speeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f)
        val labels = speeds.map { speedLabel(it) }
        val cur = speeds.indexOfFirst {
            kotlin.math.abs(it - (player?.playbackParameters?.speed ?: 1f)) < 0.01f
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("播放倍速（只对这次播放有效）")
            .setSingleChoiceItems(labels.toTypedArray(), cur.coerceAtLeast(-1)) { d, which ->
                player?.setPlaybackSpeed(speeds[which])
                updateSpeedAction()
                d.dismiss()
            }
            .setNegativeButton("取消", null)
            .setOnDismissListener {
                if (resumeAfter) player?.play()
                showProgress()
            }
            .show()
    }

    private fun showDecodeMenu() {
        val names = arrayOf("自动（推荐）", "强制软解", "强制硬解")
        android.app.AlertDialog.Builder(this)
            .setTitle("解码方式（下次打开视频生效）")
            .setSingleChoiceItems(names, prefs.decodeMode.coerceIn(0, 2)) { d, which ->
                prefs.decodeMode = which
                decodeActionBtn.text = decodeLabel()
                d.dismiss()
                toast("已设为：${names[which]}，重新打开视频生效")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showAspectMenu() {
        val names = arrayOf("适应屏幕", "裁切铺满", "拉伸铺满")
        android.app.AlertDialog.Builder(this)
            .setTitle("显示比例")
            .setSingleChoiceItems(names, aspectMode) { d, which ->
                aspectMode = which
                playerView.resizeMode = when (which) {
                    1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                    else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
                aspectActionBtn.text = aspectLabel()
                d.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /* ------------------------------------------------------------ 音画同步（见 AvSync.kt） */

    /** 当前播放器的音频输出：调音画同步就改它的 delayUs */
    private var avSink: AvSyncSink? = null

    /** 本剧单独记住的值优先，否则用所有片子的默认值 */
    private fun audioDelayMs(): Int = prefs.audioDelayFor(seriesKey) ?: prefs.audioDelayGlobal

    private fun audioDelayIsPerSeries(): Boolean = prefs.audioDelayFor(seriesKey) != null

    /** 改音画同步并立即生效；[perSeries] = 只记在本剧上（否则改所有片子的默认值） */
    private fun setAudioDelay(ms: Int, perSeries: Boolean = audioDelayIsPerSeries()) {
        val v = ms.coerceIn(-AvSync.LIMIT, AvSync.LIMIT)
        if (perSeries && seriesKey.isNotEmpty()) {
            prefs.setAudioDelayFor(seriesKey, v)
        } else {
            prefs.setAudioDelayFor(seriesKey, null)
            prefs.audioDelayGlobal = v
        }
        avSink?.delayUs = v * 1000L
        RunLog.i("player", "音画同步：${AvSync.label(v)}（${if (perSeries && seriesKey.isNotEmpty()) "只对本剧" else "所有片子"}）")
        CrashLog.setContext("音画同步", if (v == 0) null else AvSync.label(v))
    }

    /** 解码方式：0 自动 / 1 强制软解 / 2 强制硬解 */
    private fun buildRenderers(): DefaultRenderersFactory {
        val factory = object : DefaultRenderersFactory(this) {
            // 音频输出套一层：音画同步微调（所有片源、所有解码器包括 FFmpeg 都走这里）
            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): androidx.media3.exoplayer.audio.AudioSink? {
                val base = super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams) ?: return null
                return AvSyncSink(base).also {
                    it.delayUs = audioDelayMs() * 1000L
                    avSink = it
                    if (it.delayUs != 0L) RunLog.i("player", "音画同步：${AvSync.label(audioDelayMs())}")
                }
            }
        }
        factory
            .setEnableDecoderFallback(true)
            // FFmpeg 扩展（DTS / TrueHD / AC3 …）：系统解码器不支持某条音轨时才用它
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        val mode = prefs.decodeMode
        if (mode != 0) {
            factory.setMediaCodecSelector { mime, secure, tunneling ->
                val all = MediaCodecUtil.getDecoderInfos(mime, secure, tunneling)
                if (mode == 1) {
                    all.filterNot { it.hardwareAccelerated }
                } else {
                    all.filter { it.hardwareAccelerated }.ifEmpty { all }
                }
            }
        }
        return factory
    }

    /* ------------------------------------------------------------ 进度与退出 */

    private fun seekBy(deltaMs: Long) {
        val p = player ?: return
        val dur = p.duration.coerceAtLeast(0)
        val base = if (pendingSeek >= 0) pendingSeek else p.currentPosition
        val raw = base + deltaMs
        val target = if (dur > 0) raw.coerceIn(0, dur) else raw.coerceAtLeast(0)
        pendingSeek = target
        p.seekTo(target)
        handler.removeCallbacks(clearPendingSeek)
        handler.postDelayed(clearPendingSeek, 1_500)
        showProgress()
        flashSeekHint(target, deltaMs)
    }

    /** 快进/快退时在屏幕正中给出「跳了多少、落到几分几秒」——底部小字 3 米外看不清 */
    private fun flashSeekHint(targetMs: Long, deltaMs: Long) {
        if (!::seekHint.isInitialized) return
        val secs = kotlin.math.abs(deltaMs) / 1000
        val arrow = if (deltaMs >= 0) "▶▶" else "◀◀"
        val action = if (deltaMs >= 0) "快进" else "快退"
        seekHint.text = "$arrow  $action $secs 秒    " + formatTime(targetMs)
        seekHint.visibility = View.VISIBLE
        handler.removeCallbacks(hideSeekHint)
        handler.postDelayed(hideSeekHint, 900L)
    }

    /**
     * 构造播放条目。直播必须显式声明是 HLS：
     * 直播走 /api/proxy?url=... 之后地址里没有 .m3u8 后缀，ExoPlayer 判断不出格式，
     * 会当普通文件去解，报 UnrecognizedInputFormatException（表现就是一播就"流中断"）。
     */
    private fun liveItem(url: String): MediaItem {
        val builder = MediaItem.Builder().setUri(url)
        if (isLive) builder.setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
        // 红果分集是（解密后的）MP4，伪地址没有扩展名，显式声明格式
        if (Hongguo.isHongguo(url)) builder.setMimeType(androidx.media3.common.MimeTypes.VIDEO_MP4)
        // B 站分 P：数据源现场生成 DASH 清单（音视频分离、多清晰度自动切换）
        if (Bili.isBili(url)) builder.setMimeType(androidx.media3.common.MimeTypes.APPLICATION_MPD)
        // 媒体库：同目录的外挂字幕（xxx.chs.srt / xxx.ass）挂上去，中文优先作为默认
        if (hasNas) {
            val subs = MediaLibrary.subtitlesFor(url)
                .sortedBy { if (it.lang.startsWith("zh")) 0 else 1 }
            if (subs.isNotEmpty()) {
                builder.setSubtitleConfigurations(subs.mapIndexed { i, s ->
                    MediaItem.SubtitleConfiguration.Builder(android.net.Uri.parse(s.uri))
                        .setMimeType(s.mime)
                        .setLanguage(s.lang.ifEmpty { null })
                        .setLabel(s.label)
                        .setSelectionFlags(if (i == 0) androidx.media3.common.C.SELECTION_FLAG_DEFAULT else 0)
                        .build()
                })
            }
        }
        return builder.build()
    }

    private fun currentUrl(): String = urls.getOrNull(currentIndex).orEmpty()

    /** 闪退现场：当前是第几项、地址（太长截断） */
    private fun crashContextEpisode() {
        CrashLog.setContext("当前项", "${currentIndex + 1}/${urls.size}  ${labelFor(currentIndex)}")
        CrashLog.setContext("地址", currentUrl().take(300))
        CrashLog.setContext("视频格式", null)
        CrashLog.setContext("音频格式", null)
    }

    private fun labelFor(index: Int): String {
        // 有逐项标题（直播的频道名 / 分集标题）时优先用它，切台后片名才会跟着变
        val own = itemTitles.getOrNull(index)?.takeIf { it.isNotBlank() }
        if (own != null) {
            return if (urls.size > 1) "$own · ${index + 1}/${urls.size}" else own
        }
        if (urls.size <= 1) return seriesTitle.ifEmpty { "正在播放" }
        return "$seriesTitle · 第 ${index + 1}/${urls.size} 集"
    }

    /** 列表里某一项的纯名字（不加序号），切台 toast 用 */
    private fun nameOf(index: Int): String =
        itemTitles.getOrNull(index)?.takeIf { it.isNotBlank() } ?: seriesTitle

    /**
     * 直播切台。播放列表在直播场景下就是频道列表（MainActivity.playLive 传的整表），
     * 所以直接 seekTo + prepare 即可；切台后重试计数清零，别把上一个台的失败次数带过来。
     */
    private fun switchLiveChannel(delta: Int) {
        val p = player ?: return
        val target = currentIndex + delta
        if (target !in urls.indices) {
            toast(if (delta > 0) "已是最后一个频道" else "已是第一个频道")
            return
        }
        liveRetry = 0
        hasError = false
        titleText.setTextColor(Ui.TEXT)
        // 只 seekTo：播放器已 prepared，切 item 会自动重新准备。
        // 再补一次 prepare() 会把刚发起的加载取消掉重建，HLS 加载器会抛
        // UnexpectedLoaderException: IllegalArgumentException（表面又是「流中断」）
        p.playWhenReady = true
        p.seekTo(target, 0L)
        syncBuffering()
        toast(if (delta > 0) "下一个频道：${nameOf(target)}" else "上一个频道：${nameOf(target)}")
        showProgress()
    }

    /** 红果：这一集看完了 —— 本地打标并把满进度同步到红果账号 */
    private fun markWatchedAndSync(index: Int) {
        val url = urls.getOrNull(index) ?: return
        if (!Hongguo.isHongguo(url)) {
            prefs.markWatched(url)
            return
        }
        val duration = lastKnownDurationMs.takeIf { it > 0 } ?: prefs.progressOf(url)
        prefs.markWatched(url)
        if (duration > 0) {
            HongguoAccount.reportProgress(url, duration, duration, index, urls.size, force = true)
        }
    }

    private fun persistProgress() {
        // 直播不记进度/历史：位置对直播没有意义，还会让下次进来续播
        if (isLive) return
        val p = player ?: return
        if (p.isPlaying || p.playbackState == Player.STATE_READY) {
            val url = currentUrl()
            if (url.isEmpty()) return
            // 已经进入片尾区（或已标记看完）就不再写进度：否则下次「继续播放」会停在片尾字幕上
            val dur = p.duration
            if (dur > 0) lastKnownDurationMs = dur
            // 媒体库画进度条要知道片长
            if (dur > 0 && hasNas) prefs.saveDuration(url, dur)
            val inOutro = outroMs > 0 && dur > 0 && p.currentPosition >= dur - outroMs
            if (inOutro || prefs.isWatched(url) && p.currentPosition < 5_000L) return
            prefs.saveProgress(url, p.currentPosition)
            // B 站登录后：进度同步回账号（15 秒节流）
            if (Bili.isBili(url)) Bili.reportProgress(url, p.currentPosition)
            if (p.currentPosition > 5_000L) {
                prefs.upsertHistory(
                    HistoryEntry(
                        // 按剧记历史时标题就是剧名，第几集另存；老入口（单个地址）沿用带集数的标题
                        title = if (seriesKey.isNotEmpty()) seriesTitle.ifEmpty { labelFor(currentIndex) } else labelFor(currentIndex),
                        playUrl = url,
                        positionMs = p.currentPosition,
                        durationMs = dur.coerceAtLeast(0L),
                        updatedAt = System.currentTimeMillis(),
                        cover = coverUrl,
                        seriesKey = seriesKey,
                        episodeIndex = currentIndex,
                        episodeCount = urls.size,
                        sourceName = sourceName,
                        sourceUrl = sourceUrl,
                        vodId = vodId,
                    ),
                )
                // 红果：观看进度也同步到红果账号（手机 / 电视的「观看记录」都能看到）
                if (Hongguo.isHongguo(url)) {
                    HongguoAccount.reportProgress(
                        url, p.currentPosition, dur.coerceAtLeast(0L),
                        p.currentMediaItemIndex, urls.size,
                    )
                }
            }
        }
    }

    /* ------------------------------------------------------------ 跳过片头片尾 */

    /**
     * 跳过片头片尾只针对具体的剧：这部剧设置过才跳（并且没在菜单里单独关掉），
     * 没设置过的剧什么都不跳 —— 不再有全局默认时长。
     */
    private fun loadSkipSettings() {
        val own = prefs.seriesSkip(seriesTitle)
        skipFromSeries = own != null
        val on = own != null && prefs.seriesSkipEnabled(seriesTitle)
        introMs = if (on) own!!.first else 0L
        outroMs = if (on) own!!.second else 0L
    }

    private fun buildSkipViews(root: FrameLayout) {
        // 右下角的小提示：「已跳过片头 1:30」。Infuse / 各家视频 App 都放在这个位置
        skipNotice = TextView(this).apply {
            setTextColor(Ui.TEXT)
            setTextSize(15f)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = Ui.bg(this@PlayerActivity, 0xCC000000.toInt(), Ui.R_BTN, 0, 1, 0x40FFFFFF)
            visibility = View.GONE
        }
        root.addView(
            skipNotice,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END,
            ).apply {
                rightMargin = dp(36)
                bottomMargin = dp(96)
            },
        )

        // 「即将播放」卡片：片尾前 10 秒出现，倒计时结束自动进下一集
        upNextBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(16), dp(22), dp(16))
            background = Ui.bg(this@PlayerActivity, 0xE6141418.toInt(), Ui.R_CARD, 0, 1, 0x33FFFFFF)
            visibility = View.GONE
        }
        upNextBox.addView(TextView(this).apply {
            text = "即将播放"
            setTextColor(Ui.TEXT_DIM)
            setTextSize(13f)
        })
        upNextTitle = TextView(this).apply {
            setTextColor(Ui.TEXT)
            setTextSize(20f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(4), 0, dp(6))
        }
        upNextBox.addView(upNextTitle)
        upNextCount = TextView(this).apply {
            setTextColor(Ui.ACCENT)
            setTextSize(14f)
        }
        upNextBox.addView(upNextCount)
        root.addView(
            upNextBox,
            FrameLayout.LayoutParams(
                dp(300),
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END,
            ).apply {
                rightMargin = dp(36)
                bottomMargin = dp(96)
            },
        )
    }

    private fun showSkipNotice(text: String) {
        if (!::skipNotice.isInitialized) return
        if (isUpNextVisible()) return
        skipNotice.text = text
        skipNotice.visibility = View.VISIBLE
        handler.removeCallbacks(hideSkipNotice)
        handler.postDelayed(hideSkipNotice, 2_500L)
    }

    private fun isUpNextVisible(): Boolean = ::upNextBox.isInitialized && upNextBox.visibility == View.VISIBLE

    private fun hideUpNext() {
        if (::upNextBox.isInitialized) upNextBox.visibility = View.GONE
    }

    /** 下一集从哪开始：看过一半的接着看，否则从头（片头交给巡检去跳） */
    private fun startPositionOf(index: Int): Long {
        val url = urls.getOrNull(index) ?: return 0L
        if (!prefs.resumeEnabled || prefs.isWatched(url)) return 0L
        val pos = prefs.progressOf(url)
        return if (pos > prefs.resumeThresholdSeconds * 1000L) pos else 0L
    }

    /** 立刻进下一集（倒计时里按 OK、或者跳片尾时调用） */
    private fun playNextNow(note: String) {
        val p = player ?: return
        val idx = p.currentMediaItemIndex
        if (!p.hasNextMediaItem()) {
            // 本季最后一集：「立即播放」就是进下一季
            if (nextSeason != null) startNextSeason("进入下一季")
            return
        }
        markWatchedAndSync(idx)
        hideUpNext()
        p.seekTo(idx + 1, startPositionOf(idx + 1))
        p.playWhenReady = true
        showSkipNotice(note)
    }

    /**
     * 每 400ms 巡检一次：
     *  ① 每集开头（且还在片头范围内）→ 跳到片头结束
     *  ② 到了片尾开始的位置 → 有下一集就直接进下一集，没有就停下、亮出操作栏
     *  ③ 离切集还有 10 秒 → 亮出「即将播放」倒计时（红果短剧不弹，直接接着播）
     */
    private fun checkSkipAndUpNext() {
        val p = player ?: return
        if (isLive || hasError || p.playbackState != Player.STATE_READY) return
        val idx = p.currentMediaItemIndex
        val pos = p.currentPosition
        val dur = p.duration
        // 红果：播到本季最后一集就开始在后台找下一季，放完时不用干等
        if (hasHongguo && !p.hasNextMediaItem()) prefetchNextSeason()

        // ① 片头：只在这一集第一次就绪时判断。续播到片头之后的位置也算「处理过了」
        if (introHandledFor != idx) {
            introHandledFor = idx
            val sane = dur <= 0 || introMs < dur / 2
            if (introMs > 0 && sane && pos < introMs - 1_500L) {
                p.seekTo(introMs)
                showSkipNotice("已跳过片头 " + formatTime(introMs))
                return
            }
        }
        if (dur <= 0) return

        // ② 片尾
        val outroAt = if (outroMs > 0 && outroMs < dur / 2) dur - outroMs else -1L
        if (outroAt > 0 && outroHandledFor != idx && pos >= outroAt) {
            outroHandledFor = idx
            markWatchedAndSync(idx)
            if (p.hasNextMediaItem() && prefs.autoNext && upNextCancelledFor != idx) {
                playNextNow("已跳过片尾 · 第 ${idx + 2} 集")
            } else if (wantsSeasonJump(idx) && nextSeason != null) {
                startNextSeason("已跳过片尾 · 进入下一季")
            } else if (wantsSeasonJump(idx) && (nextSeasonLoading || !nextSeasonChecked)) {
                hideUpNext()
                p.pause()
                pendingSeasonJump = true
                prefetchNextSeason()
                showSkipNotice("本季已看完 · 正在找下一季…")
            } else {
                hideUpNext()
                p.pause()
                showSkipNotice(if (p.hasNextMediaItem()) "本集已看完" else "已看完 · 全剧终")
                showActions()
            }
            return
        }

        // ③ 下一集倒计时：切集点 = 片尾开始处（没设片尾就是本集结尾）
        val switchAt = if (outroAt > 0) outroAt else dur
        val remain = switchAt - pos
        val seasonNext = if (!p.hasNextMediaItem() && wantsSeasonJump(idx)) nextSeason else null
        // 红果（抖音）短剧一集就一两分钟，放完直接接下一集 / 下一季，不弹「即将播放」倒计时
        val wantUpNext = !hasHongguo && (p.hasNextMediaItem() || seasonNext != null) && prefs.autoNext && upNextCancelledFor != idx &&
            remain in 0..UP_NEXT_LEAD_MS && !pickerVisible
        if (wantUpNext) {
            if (!isUpNextVisible()) {
                skipNotice.visibility = View.GONE
                upNextTitle.text = if (seasonNext != null) {
                    "下一季：${seasonNext.title}"
                } else {
                    labelFor(idx + 1).let { if (itemTitles.isEmpty()) "第 ${idx + 2} 集" else it }
                }
                upNextBox.visibility = View.VISIBLE
            }
            upNextCount.text = "${(remain + 999) / 1000} 秒后自动播放 · OK 立即播放 · 返回 取消"
        } else if (isUpNextVisible()) {
            hideUpNext()
        }
    }

    /** 取消本集的自动下一集：放完就停在这一集 */
    private fun cancelUpNext() {
        val p = player ?: return
        upNextCancelledFor = p.currentMediaItemIndex
        p.pauseAtEndOfMediaItems = true
        hideUpNext()
        showSkipNotice("已取消自动播放下一集")
    }

    /**
     * 播放快捷菜单（遥控器 ↑ 键，操作栏「片头片尾」也是它）：
     * 用「当前播放位置」一键标记片头结束 / 片尾开始，按剧记住，这部剧以后每一集都自动跳过。
     * 打开菜单时先暂停，标记的就是用户看到的那一帧，不会因为菜单开着又往后走了几秒。
     */
    private fun showSkipMenu() {
        val p = player ?: return
        val wasPlaying = p.isPlaying
        p.pause()
        val pos = p.currentPosition.coerceAtLeast(0L)
        val dur = p.duration
        val remain = if (dur > 0) (dur - pos).coerceAtLeast(0L) else 0L
        val name = seriesTitle.trim()
        val own = if (name.isNotEmpty()) prefs.seriesSkip(name) else null
        val enabled = name.isNotEmpty() && prefs.seriesSkipEnabled(name)
        val title = (if (name.isNotEmpty()) "《$name》  " else "") + when {
            own == null -> "本剧还没设置片头片尾"
            else -> "片头 " + (if (own.first > 0) formatTime(own.first) else "不跳") +
                " · 片尾 " + (if (own.second > 0) formatTime(own.second) else "不跳") +
                if (enabled) "" else "（已关闭）"
        }
        val items = mutableListOf<Pair<String, () -> Unit>>()
        if (name.isNotEmpty()) {
            items += "⏮  设为片头：当前 ${formatTime(pos)} 之前都是片头" to {
                if (dur > 0 && pos > dur / 2) {
                    toast("当前位置已经过了一半，不像片头，没有保存")
                } else {
                    val outro = prefs.seriesSkip(name)?.second ?: 0L
                    prefs.saveSeriesSkip(name, pos, outro)
                    prefs.setSeriesSkipEnabled(name, true)
                    loadSkipSettings()
                    introHandledFor = p.currentMediaItemIndex
                    toast("已保存：《$name》每集自动跳过前 ${formatTime(pos)}")
                }
            }
            if (dur > 0) {
                items += "⏭  设为片尾：当前之后都是片尾（剩 ${formatTime(remain)}）" to {
                    if (remain > dur / 2) {
                        toast("离结尾还有一大半，不像片尾，没有保存")
                    } else {
                        val intro = prefs.seriesSkip(name)?.first ?: 0L
                        prefs.saveSeriesSkip(name, intro, remain)
                        prefs.setSeriesSkipEnabled(name, true)
                        loadSkipSettings()
                        // 刚标完就停在片尾点上：这一集不立刻弹走，从下一集开始生效
                        outroHandledFor = p.currentMediaItemIndex
                        toast("已保存：《$name》每集最后 ${formatTime(remain)} 自动跳过")
                    }
                }
            }
            if (own != null) {
                // 开关只管这一部剧
                items += ("本剧自动跳过：" + (if (enabled) "开" else "关")) to {
                    prefs.setSeriesSkipEnabled(name, !enabled)
                    loadSkipSettings()
                    introHandledFor = p.currentMediaItemIndex
                    toast(if (!enabled) "《$name》已开启自动跳过" else "《$name》已关闭自动跳过")
                }
                items += "↺  清除本剧的片头片尾" to {
                    prefs.clearSeriesSkip(name)
                    loadSkipSettings()
                    toast("已清除《$name》的片头片尾设置")
                }
            }
        }
        items += ("倍速：" + speedLabel(p.playbackParameters.speed)) to { showSpeedMenu(resumeAfter = wasPlaying) }
        items += ("音画同步：" + AvSync.label(audioDelayMs())) to { showInfoPanel("音频") }
        // 字幕 / 音轨（Infuse 下拉面板里的那两栏）：有可选的才出现
        if (trackOptions(androidx.media3.common.C.TRACK_TYPE_TEXT).isNotEmpty()) {
            items += ("字幕：" + selectedTrackLabel(androidx.media3.common.C.TRACK_TYPE_TEXT)) to {
                showTrackMenu(androidx.media3.common.C.TRACK_TYPE_TEXT, wasPlaying)
            }
        }
        if (trackOptions(androidx.media3.common.C.TRACK_TYPE_AUDIO).size > 1) {
            items += ("音轨：" + selectedTrackLabel(androidx.media3.common.C.TRACK_TYPE_AUDIO)) to {
                showTrackMenu(androidx.media3.common.C.TRACK_TYPE_AUDIO, wasPlaying)
            }
        }
        val chapters = if (hasNas) MediaLibrary.discChapters(currentUrl()) else emptyList()
        if (chapters.size > 1) items += "章节（${chapters.size}）" to { showChapterMenu(chapters, wasPlaying) }
        items += "节目信息（画质 / 音频 / 文件）" to { showMediaInfo(wasPlaying) }
        items += "在线搜字幕（OpenSubtitles）" to { searchOnlineSubs(wasPlaying) }
        if (danmaku != null) {
            items += danmakuLabel().replace("弹幕 ", "弹幕：") to { toggleDanmaku() }
            items += "弹幕设置（区域 / 位置 / 大小 / 数量 / 速度 / 透明度）" to { showDanmakuSettings(resumeAfter = wasPlaying) }
        }

        var reopened = false
        android.app.AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(items.map { it.first }.toTypedArray()) { d, which ->
                reopened = items[which].first.let {
                    // 「音画同步」不算：关掉菜单就恢复播放，边播边在信息面板里调
                    it.startsWith("倍速") || it.startsWith("弹幕设置") || it.startsWith("字幕") ||
                        it.startsWith("音轨") || it.startsWith("节目信息") || it.startsWith("在线搜字幕") || it.startsWith("章节")
                }
                items[which].second.invoke()
                d.dismiss()
            }
            .setNegativeButton("关闭", null)
            .setOnDismissListener {
                // 进倍速子菜单时别急着恢复播放，交给倍速菜单收尾
                if (!reopened && wasPlaying) player?.play()
                showProgress()
            }
            .show()
    }

    /* ------------------------------------------------------------ MCP / 遥控：读状态、控制播放 */

    private val bridge = object : PlayerBridge.Control {
        override fun status(): org.json.JSONObject =
            PlayerBridge.onMain { bridgeStatus() } ?: org.json.JSONObject().put("active", false)

        override fun command(action: String, args: org.json.JSONObject): org.json.JSONObject =
            PlayerBridge.onMain { bridgeCommand(action, args) }
                ?: org.json.JSONObject().put("ok", false).put("error", "播放页没有响应")
    }

    private fun trackJson(type: Int): org.json.JSONArray {
        val arr = org.json.JSONArray()
        trackOptions(type).forEachIndexed { i, t ->
            arr.put(org.json.JSONObject().put("index", i + 1).put("label", t.label)
                .put("selected", t.group.isTrackSelected(t.index)))
        }
        return arr
    }

    private fun bridgeStatus(): org.json.JSONObject {
        val p = player ?: return org.json.JSONObject().put("active", false)
        val idx = if (isLive) currentIndex else p.currentMediaItemIndex.coerceAtLeast(0)
        val dur = p.duration.takeIf { it > 0 } ?: 0L
        val pos = p.currentPosition.coerceAtLeast(0)
        val o = org.json.JSONObject()
            .put("active", true)
            .put("title", seriesTitle)
            .put("is_live", isLive)
            .put("item", labelFor(idx))
            .put("item_name", nameOf(idx))
            .put("index", idx + 1)
            .put("count", urls.size)
            .put("has_next", isLive && idx < urls.lastIndex || p.hasNextMediaItem() || nextSeason != null)
            .put("has_previous", if (isLive) idx > 0 else p.hasPreviousMediaItem())
            .put("playing", p.isPlaying)
            .put("paused", !p.playWhenReady)
            .put("state", when (p.playbackState) {
                Player.STATE_BUFFERING -> "buffering"
                Player.STATE_READY -> "ready"
                Player.STATE_ENDED -> "ended"
                else -> "idle"
            })
            .put("position_ms", pos)
            .put("duration_ms", dur)
            .put("position", formatTime(pos))
            .put("duration", if (dur > 0) formatTime(dur) else "")
            .put("speed", p.playbackParameters.speed.toDouble())
            .put("audio_delay_ms", audioDelayMs())
            .put("audio_delay", AvSync.label(audioDelayMs()) + if (audioDelayIsPerSeries()) "（只对本剧）" else "")
            .put("source_name", sourceName)
            .put("vod_id", vodId)
            .put("danmaku", prefs.danmakuEnabled)
            .put("audio_tracks", trackJson(androidx.media3.common.C.TRACK_TYPE_AUDIO))
            .put("subtitle_tracks", trackJson(androidx.media3.common.C.TRACK_TYPE_TEXT))
            .put("subtitles_off", p.trackSelectionParameters.disabledTrackTypes.contains(androidx.media3.common.C.TRACK_TYPE_TEXT))
        p.videoFormat?.let { f ->
            o.put("video", org.json.JSONObject()
                .put("width", f.width).put("height", f.height)
                .put("codec", f.codecs ?: f.sampleMimeType ?: "")
                .put("fps", if (f.frameRate > 0) f.frameRate.toDouble() else 0.0))
        }
        val chapters = if (hasNas) MediaLibrary.discChapters(currentUrl()) else emptyList()
        if (chapters.size > 1) {
            val arr = org.json.JSONArray()
            chapters.forEachIndexed { i, t -> arr.put(org.json.JSONObject().put("index", i + 1).put("start", formatTime(t)).put("start_ms", t)) }
            o.put("chapters", arr).put("chapter", chapterIndexAt(chapters, pos) + 1)
        }
        return o
    }

    private fun bridgeCommand(action: String, args: org.json.JSONObject): org.json.JSONObject {
        val p = player ?: return org.json.JSONObject().put("ok", false).put("error", "没有在播放")
        fun ok(msg: String) = org.json.JSONObject().put("ok", true).put("message", msg)
        fun no(msg: String) = org.json.JSONObject().put("ok", false).put("error", msg)
        val idx = if (isLive) currentIndex else p.currentMediaItemIndex.coerceAtLeast(0)
        when (action) {
            "play", "resume" -> { p.play(); showProgress(); return ok("继续播放") }
            "pause" -> { p.pause(); showProgress(); return ok("已暂停") }
            "toggle" -> {
                if (p.isPlaying) p.pause() else p.play()
                showProgress()
                return ok(if (p.playWhenReady) "继续播放" else "已暂停")
            }
            "stop" -> { finish(); return ok("已退出播放") }
            "next" -> {
                if (isLive) { switchLiveChannel(1); return ok("下一个频道") }
                if (!p.hasNextMediaItem() && nextSeason == null) return no("已经是最后一集")
                playNextNow("下一集")
                return ok("开始播放下一集")
            }
            "previous" -> {
                if (isLive) { switchLiveChannel(-1); return ok("上一个频道") }
                if (!p.hasPreviousMediaItem()) return no("已经是第一集")
                hideUpNext()
                p.seekTo(idx - 1, startPositionOf(idx - 1))
                p.playWhenReady = true
                return ok("开始播放上一集")
            }
            "episode" -> {
                val n = args.optInt("episode", 0)
                if (n !in 1..urls.size) return no("集数超出范围（共 ${urls.size} 集）")
                if (isLive) { switchLiveChannel(n - 1 - currentIndex); return ok("切到 ${nameOf(n - 1)}") }
                hideUpNext()
                p.seekTo(n - 1, startPositionOf(n - 1))
                p.playWhenReady = true
                return ok("开始播放第 $n 集")
            }
            "seek_forward", "seek_back" -> {
                val sec = args.optDouble("seconds", prefs.seekStepSeconds.toDouble()).coerceAtLeast(1.0)
                seekBy(((if (action == "seek_back") -sec else sec) * 1000).toLong())
                return ok((if (action == "seek_back") "后退 " else "快进 ") + sec.toLong() + " 秒")
            }
            "seek_to" -> {
                if (isLive) return no("直播不能跳转")
                val ms = (args.optDouble("seconds", -1.0) * 1000).toLong()
                if (ms < 0) return no("缺少 seconds")
                val dur = p.duration
                val target = if (dur > 0) ms.coerceIn(0, dur) else ms
                p.seekTo(target)
                showProgress()
                return ok("跳到 ${formatTime(target)}")
            }
            "restart" -> { p.seekTo(0); p.play(); showProgress(); return ok("从头播放") }
            "speed" -> {
                val v = args.optDouble("speed", 1.0).toFloat()
                if (v < 0.25f || v > 4f) return no("倍速范围 0.25 ~ 4")
                p.setPlaybackSpeed(v)
                updateSpeedAction()
                return ok("倍速 " + speedLabel(v))
            }
            "audio_delay" -> {
                val base = if (args.optBoolean("relative")) audioDelayMs() else 0
                val v = base + args.optInt("ms", 0)
                if (v < -AvSync.LIMIT || v > AvSync.LIMIT) return no("音画同步范围 ±${AvSync.LIMIT}ms")
                setAudioDelay(v, perSeries = if (args.has("series_only")) args.optBoolean("series_only") else audioDelayIsPerSeries())
                return ok("音画同步：" + AvSync.label(audioDelayMs()))
            }
            "audio" -> {
                val opts = trackOptions(androidx.media3.common.C.TRACK_TYPE_AUDIO)
                val n = args.optInt("index", 0)
                val opt = opts.getOrNull(n - 1) ?: return no("没有第 $n 条音轨（共 ${opts.size} 条）")
                applyTrack(androidx.media3.common.C.TRACK_TYPE_AUDIO, opt)
                return ok("音轨：" + opt.label)
            }
            "subtitle" -> {
                val opts = trackOptions(androidx.media3.common.C.TRACK_TYPE_TEXT)
                val n = args.optInt("index", -1)
                if (n == 0) {
                    applyTrack(androidx.media3.common.C.TRACK_TYPE_TEXT, null)
                    return ok("已关闭字幕")
                }
                val opt = opts.getOrNull(n - 1) ?: return no("没有第 $n 条字幕（共 ${opts.size} 条，0 = 关闭）")
                applyTrack(androidx.media3.common.C.TRACK_TYPE_TEXT, opt)
                return ok("字幕：" + opt.label)
            }
            "chapter" -> {
                val chapters = if (hasNas) MediaLibrary.discChapters(currentUrl()) else emptyList()
                val n = args.optInt("chapter", 0)
                if (n !in 1..chapters.size) return no(if (chapters.isEmpty()) "这个片子没有章节" else "章节超出范围（共 ${chapters.size} 章）")
                p.seekTo(chapters[n - 1])
                showProgress()
                return ok("跳到第 $n 章")
            }
            "duck" -> {
                // 语音输入时把声音压低（不暂停），说完恢复
                p.volume = if (args.optBoolean("on")) 0.2f else 1f
                return ok(if (args.optBoolean("on")) "已压低音量" else "已恢复音量")
            }
            "danmaku" -> {
                val on = args.optBoolean("on", !prefs.danmakuEnabled)
                if (on != prefs.danmakuEnabled) toggleDanmaku()
                return ok(if (on) "已开启弹幕" else "已关闭弹幕")
            }
        }
        return no("不支持的动作：$action")
    }

    /* ------------------------------------------------------------ 字幕 / 音轨 / 节目信息 */

    private data class TrackOpt(val label: String, val group: androidx.media3.common.Tracks.Group, val index: Int)

    private fun trackOptions(type: Int): List<TrackOpt> {
        val p = player ?: return emptyList()
        val out = ArrayList<TrackOpt>()
        var n = 0
        for (g in p.currentTracks.groups) {
            if (g.type != type) continue
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i)) continue
                n++
                out += TrackOpt(trackLabel(g.getTrackFormat(i), type, n), g, i)
            }
        }
        return out
    }

    private fun langName(code: String?): String {
        val c = code?.lowercase()?.substringBefore('-').orEmpty()
        return when (c) {
            "", "und", "unknown" -> ""
            "zh", "chi", "zho", "chs", "cht" -> when {
                code.orEmpty().contains("hant", true) || code.orEmpty().contains("tw", true) || code.orEmpty().contains("hk", true) -> "繁体中文"
                code.orEmpty().contains("hans", true) || code.orEmpty().contains("cn", true) -> "简体中文"
                else -> "中文"
            }
            "yue" -> "粤语"
            "en", "eng" -> "英语"
            "ja", "jpn" -> "日语"
            "ko", "kor" -> "韩语"
            else -> runCatching { java.util.Locale(c).getDisplayLanguage(java.util.Locale.CHINA) }.getOrDefault(c)
        }
    }

    private fun trackLabel(f: androidx.media3.common.Format, type: Int, n: Int): String {
        // 原盘：m2ts 里没有语言信息，按 PID 用播放列表里记下的语言 / 编码
        if (hasNas) {
            val pid = f.id?.split('/', ':')?.lastOrNull()?.toIntOrNull()
            val dt = if (pid != null) MediaLibrary.discTracks(currentUrl()).firstOrNull { it.pid == pid } else null
            if (dt != null) {
                val core = when (dt.codec) {
                    "TrueHD" -> "（AC3 核心）"
                    "DTS-HD MA", "DTS-HD HR", "DTS-HD" -> "（DTS 核心）"
                    else -> ""
                }
                return listOf(langName(dt.lang), dt.codec + core).filter { it.isNotEmpty() }.joinToString(" · ")
                    .ifEmpty { (if (type == androidx.media3.common.C.TRACK_TYPE_AUDIO) "音轨 " else "字幕 ") + n }
            }
        }
        val parts = ArrayList<String>()
        f.label?.takeIf { it.isNotBlank() }?.let { parts += it }
        langName(f.language).takeIf { it.isNotEmpty() && parts.none { p -> p.contains(it) } }?.let { parts += it }
        val mime = f.sampleMimeType.orEmpty()
        if (type == androidx.media3.common.C.TRACK_TYPE_AUDIO) {
            val codec = when {
                mime.contains("eac3-joc") -> "杜比全景声"
                mime.contains("eac3") -> "Dolby Digital+"
                mime.contains("ac3") -> "Dolby Digital"
                mime.contains("ac4") -> "Dolby AC-4"
                mime.contains("true-hd") || mime.contains("truehd") -> "TrueHD"
                mime.contains("dts") -> "DTS"
                mime.contains("mp4a") || mime.contains("aac") -> "AAC"
                mime.contains("flac") -> "FLAC"
                mime.contains("opus") -> "Opus"
                mime.contains("mpeg") -> "MP3"
                else -> ""
            }
            val ch = when (f.channelCount) {
                1 -> "单声道"
                2 -> "立体声"
                6 -> "5.1"
                8 -> "7.1"
                androidx.media3.common.Format.NO_VALUE -> ""
                else -> "${f.channelCount} 声道"
            }
            listOf(codec, ch).filter { it.isNotEmpty() }.joinToString(" ").takeIf { it.isNotEmpty() }?.let { parts += it }
        } else if (type == androidx.media3.common.C.TRACK_TYPE_TEXT) {
            val kind = when {
                mime.contains("ssa") -> "ASS"
                mime.contains("subrip") -> "SRT"
                mime.contains("pgs") -> "PGS 图形"
                mime.contains("vobsub") -> "VobSub 图形"
                mime.contains("vtt") -> "WebVTT"
                mime.contains("ttml") -> "TTML"
                else -> ""
            }
            if (kind.isNotEmpty()) parts += kind
            if ((f.selectionFlags and androidx.media3.common.C.SELECTION_FLAG_FORCED) != 0) parts += "强制"
        }
        return parts.joinToString(" · ").ifEmpty { (if (type == androidx.media3.common.C.TRACK_TYPE_AUDIO) "音轨 " else "字幕 ") + n }
    }

    private fun selectedTrackLabel(type: Int): String {
        val sel = trackOptions(type).firstOrNull { it.group.isTrackSelected(it.index) }
        return sel?.label ?: if (type == androidx.media3.common.C.TRACK_TYPE_TEXT) "关" else "默认"
    }

    private fun showTrackMenu(type: Int, resumeAfter: Boolean) {
        val p = player ?: return
        val opts = trackOptions(type)
        val isText = type == androidx.media3.common.C.TRACK_TYPE_TEXT
        val labels = (if (isText) listOf("关闭字幕") else emptyList()) + opts.map { it.label }
        val selected = opts.indexOfFirst { it.group.isTrackSelected(it.index) }
        val checked = if (isText) (if (selected < 0) 0 else selected + 1) else selected.coerceAtLeast(0)
        android.app.AlertDialog.Builder(this)
            .setTitle(if (isText) "字幕" else "音轨")
            .setSingleChoiceItems(labels.toTypedArray(), checked) { d, which ->
                val params = p.trackSelectionParameters.buildUpon()
                if (isText && which == 0) {
                    params.setTrackTypeDisabled(type, true)
                } else {
                    val o = opts[if (isText) which - 1 else which]
                    params.setTrackTypeDisabled(type, false)
                        .setOverrideForType(androidx.media3.common.TrackSelectionOverride(o.group.mediaTrackGroup, o.index))
                }
                p.trackSelectionParameters = params.build()
                toast((if (isText) "字幕：" else "音轨：") + labels[which])
                d.dismiss()
            }
            .setNegativeButton("关闭", null)
            .setOnDismissListener {
                if (resumeAfter) player?.play()
                showProgress()
            }
            .show()
    }

    private fun chapterIndexAt(chapters: List<Long>, pos: Long): Int = chapters.indexOfLast { it <= pos + 500 }.coerceAtLeast(0)

    private fun showChapterMenu(chapters: List<Long>, resumeAfter: Boolean) {
        val p = player ?: return
        val now = chapterIndexAt(chapters, p.currentPosition)
        val labels = chapters.mapIndexed { i, t -> "第 ${i + 1} 章  ·  ${formatTime(t)}" }
        android.app.AlertDialog.Builder(this)
            .setTitle("章节")
            .setSingleChoiceItems(labels.toTypedArray(), now) { d, i ->
                p.seekTo(chapters[i])
                d.dismiss()
            }
            .setNegativeButton("关闭", null)
            .setOnDismissListener {
                if (resumeAfter) player?.play()
                showProgress()
            }
            .show()
    }

    private fun applyTrack(type: Int, opt: TrackOpt?) {
        val p = player ?: return
        val params = p.trackSelectionParameters.buildUpon()
        if (opt == null) {
            params.setTrackTypeDisabled(type, true)
        } else {
            params.setTrackTypeDisabled(type, false)
                .setOverrideForType(androidx.media3.common.TrackSelectionOverride(opt.group.mediaTrackGroup, opt.index))
        }
        p.trackSelectionParameters = params.build()
    }

    /* ---- Infuse 式信息面板：顶部压暗的一条，页签 信息 / 字幕 / 音频 / 章节，焦点移到页签就切换 ---- */

    private fun panelPill(label: String, selected: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
        text = if (selected) "✓  $label" else label
        textSize = 16f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setTextColor(Ui.TEXT)
        setPadding(dp(18), dp(10), dp(18), dp(10))
        val normal = Ui.bg(this@PlayerActivity, if (selected) 0x40FFFFFF else 0x1FFFFFFF, Ui.R_PILL)
        background = normal
        isFocusable = true
        isClickable = true
        setOnClickListener { onClick() }
        setOnFocusChangeListener { v, has ->
            (v as TextView).background = if (has) Ui.bg(this@PlayerActivity, 0xFFFFFFFF.toInt(), Ui.R_PILL) else normal
            v.setTextColor(if (has) 0xFF000000.toInt() else Ui.TEXT)
        }
    }

    private fun showInfoPanel(startTab: String = "信息") {
        val root = rootFrame ?: return
        hideInfoPanel()
        handler.removeCallbacks(hideUi)
        val url = currentUrl()
        val lib = MediaLibrary.titleForFile(url)
        val chapters = MediaLibrary.discChapters(url)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(56), dp(28), dp(56), dp(40))
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xF2000000.toInt(), 0xD9000000.toInt(), 0x00000000),
            )
            isClickable = true
        }
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val content = FrameLayout(this)
        val names = arrayListOf("信息", "字幕", "音频")
        if (chapters.size > 1) names += "章节"
        var active = ""
        fun render(name: String) {
            active = name
            content.removeAllViews()
            when (name) {
                "信息" -> content.addView(infoTab(lib))
                "章节" -> content.addView(pillRow(chapters.mapIndexed { i, t ->
                    panelPill("${i + 1}  ·  ${formatTime(t)}", i == chapterIndexAt(chapters, player?.currentPosition ?: 0)) {
                        player?.seekTo(t)
                        hideInfoPanel()
                    }
                }))
                else -> {
                    val type = if (name == "字幕") androidx.media3.common.C.TRACK_TYPE_TEXT else androidx.media3.common.C.TRACK_TYPE_AUDIO
                    val opts = trackOptions(type)
                    val pills = ArrayList<View>()
                    if (type == androidx.media3.common.C.TRACK_TYPE_TEXT) {
                        pills += panelPill("关闭", opts.none { it.group.isTrackSelected(it.index) }) {
                            applyTrack(type, null)
                            handler.postDelayed({ if (infoPanel != null && active == name) render(name) }, 300)
                        }
                    }
                    opts.forEach { o ->
                        pills += panelPill(o.label, o.group.isTrackSelected(o.index)) {
                            applyTrack(type, o)
                            handler.postDelayed({ if (infoPanel != null && active == name) render(name) }, 300)
                        }
                    }
                    if (type == androidx.media3.common.C.TRACK_TYPE_TEXT) {
                        pills += panelPill("在线搜索…", false) {
                            hideInfoPanel()
                            searchOnlineSubs(player?.isPlaying == true)
                        }
                    }
                    val trackView: View = if (pills.isEmpty()) {
                        TextView(this).apply {
                            text = "没有可选的" + name
                            setTextColor(Ui.TEXT_DIM)
                            textSize = 15f
                        }
                    } else pillRow(pills)
                    if (type != androidx.media3.common.C.TRACK_TYPE_AUDIO) {
                        content.addView(trackView)
                    } else {
                        // 音频页：音轨 + 音画同步（边播边调，面板不暂停视频）
                        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                        col.addView(trackView)
                        val syncLabel = TextView(this).apply {
                            text = "音画同步：" + AvSync.label(audioDelayMs())
                            setTextColor(Ui.TEXT)
                            textSize = 16f
                            setPadding(dp(4), dp(18), 0, dp(2))
                        }
                        col.addView(syncLabel)
                        col.addView(TextView(this).apply {
                            text = "声音比画面早就「推后」，口型慢半拍就「提前」；调完马上生效"
                            setTextColor(Ui.TEXT_FAINT)
                            textSize = 13f
                            setPadding(dp(4), 0, 0, dp(4))
                        })
                        val steps = AvSync.STEPS.map { d ->
                            panelPill(if (d < 0) "提前 ${-d}" else "推后 $d", false) {
                                setAudioDelay(audioDelayMs() + d)
                                syncLabel.text = "音画同步：" + AvSync.label(audioDelayMs())
                            }
                        } + panelPill("归零", false) {
                            setAudioDelay(0)
                            syncLabel.text = "音画同步：" + AvSync.label(audioDelayMs())
                        }
                        col.addView(pillRow(steps))
                        if (seriesKey.isNotEmpty()) {
                            val per = audioDelayIsPerSeries()
                            col.addView(pillRow(listOf(
                                panelPill("所有片子都用这个", !per) {
                                    setAudioDelay(audioDelayMs(), perSeries = false)
                                    handler.postDelayed({ if (infoPanel != null && active == name) render(name) }, 100)
                                },
                                panelPill("只对本剧生效", per) {
                                    setAudioDelay(audioDelayMs(), perSeries = true)
                                    handler.postDelayed({ if (infoPanel != null && active == name) render(name) }, 100)
                                },
                            )))
                        }
                        content.addView(col)
                    }
                }
            }
        }
        names.forEach { n ->
            val tab = TextView(this).apply {
                text = n
                textSize = 18f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(Ui.TEXT_DIM)
                setPadding(dp(18), dp(8), dp(18), dp(8))
                isFocusable = true
                isClickable = true
                tag = "info_tab"
                setOnFocusChangeListener { v, has ->
                    (v as TextView).setTextColor(if (has) 0xFF000000.toInt() else if (active == n) Ui.TEXT else Ui.TEXT_DIM)
                    v.background = if (has) Ui.bg(this@PlayerActivity, 0xFFFFFFFF.toInt(), Ui.R_PILL) else null
                    if (has && active != n) {
                        render(n)
                        for (i in 0 until tabs.childCount) {
                            val t = tabs.getChildAt(i) as TextView
                            if (t !== v) t.setTextColor(if (t.text == n) Ui.TEXT else Ui.TEXT_DIM)
                        }
                    }
                }
            }
            tabs.addView(tab)
        }
        panel.addView(tabs)
        panel.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(18) })
        root.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        infoPanel = panel
        val first = names.indexOf(startTab).coerceAtLeast(0)
        render(names[first])
        tabs.getChildAt(first)?.requestFocus()
    }

    private fun pillRow(pills: List<View>): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }
        pills.forEachIndexed { i, v ->
            row.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (i > 0) leftMargin = dp(12)
            })
        }
        return HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipChildren = false
            addView(row)
        }
    }

    private fun infoTab(lib: LibTitle?): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        if (lib != null && lib.poster.isNotEmpty()) {
            val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
            row.addView(iv, LinearLayout.LayoutParams(dp(110), dp(165)).apply { rightMargin = dp(24) })
            LibImages.load(lib.poster, dp(110), dp(165)) { b -> if (b != null) iv.setImageBitmap(b) }
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(this).apply {
            text = lib?.title ?: seriesTitle.ifEmpty { labelFor(currentIndex) }
            textSize = 24f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(Ui.TEXT)
        })
        val ep = lib?.episodes?.firstOrNull { it.file.uri == currentUrl() }
        val meta = listOfNotNull(
            ep?.let { "${it.code}  ${it.title}" },
            lib?.year?.takeIf { it > 0 }?.toString(),
            lib?.rating?.takeIf { it > 0 }?.let { "★ %.1f".format(it) },
            lib?.genres?.take(3)?.joinToString(" / ")?.takeIf { it.isNotEmpty() },
        ).joinToString("  ·  ")
        if (meta.isNotEmpty()) col.addView(TextView(this).apply {
            text = meta
            textSize = 15f
            setTextColor(Ui.TEXT_DIM)
            setPadding(0, dp(6), 0, 0)
        })
        val overview = ep?.overview?.ifEmpty { null } ?: lib?.overview.orEmpty()
        if (overview.isNotEmpty()) col.addView(TextView(this).apply {
            text = overview
            textSize = 15f
            setTextColor(0xFFD4D4D8.toInt())
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(10), 0, 0)
        })
        val tech = player?.videoFormat?.let { v ->
            listOfNotNull(
                if (v.width > 0) "${v.width}×${v.height}" else null,
                when (v.colorInfo?.colorTransfer) {
                    androidx.media3.common.C.COLOR_TRANSFER_ST2084 -> "HDR10"
                    androidx.media3.common.C.COLOR_TRANSFER_HLG -> "HLG"
                    else -> null
                },
            ).joinToString("  ·  ")
        }.orEmpty()
        val audio = selectedTrackLabel(androidx.media3.common.C.TRACK_TYPE_AUDIO)
        col.addView(TextView(this).apply {
            text = listOf(tech, "音频 $audio").filter { it.isNotEmpty() }.joinToString("    ")
            textSize = 13f
            setTextColor(Ui.TEXT_FAINT)
            setPadding(0, dp(10), 0, 0)
        })
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return row
    }

    private fun hideInfoPanel() {
        val v = infoPanel ?: return
        rootFrame?.removeView(v)
        infoPanel = null
        showProgress()
    }

    /** 在线搜字幕：媒体库里的片按 TMDB id（剧集带季集号）搜，其余按片名 */
    private fun searchOnlineSubs(resumeAfter: Boolean) {
        val key = MediaLibrary.apply { initSettings(this@PlayerActivity) }.osKey
        if (key.isEmpty()) {
            toast("先到 设置 → 媒体库与刮削 → 在线字幕 填 OpenSubtitles API Key")
            if (resumeAfter) player?.play()
            return
        }
        val url = currentUrl()
        val lib = if (hasNas) MediaLibrary.titleForFile(url) else null
        val ep = lib?.episodes?.firstOrNull { it.file.uri == url }
        val query = lib?.let { it.originalTitle.ifEmpty { it.title } } ?: seriesTitle.ifEmpty { labelFor(currentIndex) }
        toast("正在搜「${lib?.title ?: query}」的字幕…")
        uiScope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    OnlineSubs.search(
                        key, query, lib?.year ?: 0, lib?.tmdbId ?: 0,
                        isEpisode = lib?.isTv == true, season = ep?.season ?: 0, episode = ep?.episode ?: 0,
                        langs = MediaLibrary.osLangs,
                    ).ifEmpty {
                        // 按 TMDB id 没搜到：再按片名搜一次
                        if ((lib?.tmdbId ?: 0) > 0) OnlineSubs.search(key, query, lib?.year ?: 0, 0, lib?.isTv == true, ep?.season ?: 0, ep?.episode ?: 0, MediaLibrary.osLangs) else emptyList()
                    }
                }
            }
            val hits = r.getOrNull()
            if (hits == null || hits.isEmpty()) {
                toast(if (hits == null) "搜索失败：${r.exceptionOrNull()?.message}" else "没找到字幕")
                if (resumeAfter) player?.play()
                return@launch
            }
            val labels = hits.take(30).map { "[${OnlineSubs.langLabel(it.lang)}] ${it.release.ifEmpty { it.fileName }} · ${it.downloads}" }
            android.app.AlertDialog.Builder(this@PlayerActivity)
                .setTitle("在线字幕（${hits.size}）")
                .setItems(labels.toTypedArray()) { _, i -> attachOnlineSub(key, hits[i], resumeAfter) }
                .setNegativeButton("取消") { _, _ -> if (resumeAfter) player?.play() }
                .show()
        }
    }

    private fun attachOnlineSub(key: String, hit: OnlineSubs.Hit, resumeAfter: Boolean) {
        val url = currentUrl()
        toast("正在下载字幕…")
        uiScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { OnlineSubs.download(this@PlayerActivity, key, hit) } }
            val file = r.getOrNull()
            val p = player
            if (file == null || p == null) {
                toast("字幕下载失败：${r.exceptionOrNull()?.message}")
                if (resumeAfter) player?.play()
                return@launch
            }
            val lang = if (hit.lang.startsWith("zh")) "zh" else hit.lang
            val label = "在线 · " + OnlineSubs.langLabel(hit.lang)
            val uri = android.net.Uri.fromFile(file)
            if (hasNas) MediaLibrary.addSub(url, LibSub(uri.toString(), label, lang, OnlineSubs.mimeOf(file)))
            val cur = p.currentMediaItem
            if (cur != null) {
                val cfg = MediaItem.SubtitleConfiguration.Builder(uri)
                    .setMimeType(OnlineSubs.mimeOf(file))
                    .setLanguage(lang)
                    .setLabel(label)
                    .setSelectionFlags(androidx.media3.common.C.SELECTION_FLAG_DEFAULT)
                    .build()
                val subs = cur.localConfiguration?.subtitleConfigurations.orEmpty() + cfg
                val idx = p.currentMediaItemIndex
                val pos = p.currentPosition
                p.replaceMediaItem(idx, cur.buildUpon().setSubtitleConfigurations(subs).build())
                p.seekTo(idx, pos)
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_TEXT, false)
                    .setPreferredTextLanguage(lang)
                    .build()
            }
            toast("已加载字幕：$label")
            if (resumeAfter) player?.play()
        }
    }

    /** Infuse 的「信息」栏：片名、文件、画面、音频、字幕 */
    private fun showMediaInfo(resumeAfter: Boolean) {
        val p = player ?: return
        val url = currentUrl()
        val lines = ArrayList<String>()
        lines += labelFor(currentIndex)
        val lib = if (hasNas) MediaLibrary.titleForFile(url) else null
        if (lib != null) {
            val meta = listOfNotNull(
                lib.year.takeIf { it > 0 }?.toString(),
                lib.rating.takeIf { it > 0 }?.let { "★ %.1f".format(it) },
                lib.genres.take(3).joinToString(" / ").takeIf { it.isNotEmpty() },
            ).joinToString("  ·  ")
            if (meta.isNotEmpty()) lines += meta
            if (lib.overview.isNotEmpty()) lines += "\n" + lib.overview.take(300)
        }
        lines += ""
        p.videoFormat?.let { v ->
            val res = if (v.width > 0) "${v.width}×${v.height}" else ""
            val codec = v.codecs?.substringBefore('.')?.let {
                when (it) {
                    "hvc1", "hev1" -> "HEVC"
                    "avc1", "avc3" -> "H.264"
                    "av01" -> "AV1"
                    "vp09" -> "VP9"
                    "dvh1", "dvhe" -> "杜比视界"
                    else -> it.uppercase()
                }
            } ?: v.sampleMimeType?.substringAfter('/')?.uppercase().orEmpty()
            val fps = if (v.frameRate > 0) "%.3g fps".format(v.frameRate) else ""
            val hdr = when (v.colorInfo?.colorTransfer) {
                androidx.media3.common.C.COLOR_TRANSFER_ST2084 -> "HDR10"
                androidx.media3.common.C.COLOR_TRANSFER_HLG -> "HLG"
                else -> ""
            }
            val br = if (v.bitrate > 0) "%.1f Mbps".format(v.bitrate / 1_000_000.0) else ""
            lines += "画面：" + listOf(res, codec, hdr, fps, br).filter { it.isNotEmpty() }.joinToString("  ·  ")
        }
        lines += "音频：" + selectedTrackLabel(androidx.media3.common.C.TRACK_TYPE_AUDIO)
        lines += "字幕：" + selectedTrackLabel(androidx.media3.common.C.TRACK_TYPE_TEXT) +
            trackOptions(androidx.media3.common.C.TRACK_TYPE_TEXT).size.let { if (it > 0) "（共 $it 条）" else "" }
        NetFs.parse(url)?.let { (id, path) ->
            lines += "文件：" + path.substringAfterLast('/')
            NetFs.share(id)?.let { lines += "位置：" + it.display + "/" + NetFs.parentOf(path) }
        }
        if (p.duration > 0) lines += "时长：" + formatTime(p.duration)
        android.app.AlertDialog.Builder(this)
            .setTitle(seriesTitle.ifEmpty { "节目信息" })
            .setMessage(lines.joinToString("\n"))
            .setPositiveButton("好", null)
            .setOnDismissListener {
                if (resumeAfter) player?.play()
                showProgress()
            }
            .show()
    }

    /* ------------------------------------------------------------ 手机触摸 */

    /*
     * 手机手势（只在手机模式下有）：
     *   单击      呼出 / 收起控制条
     *   双击      左 1/3 快退、右 1/3 快进、中间暂停 / 播放
     *   左右滑    拖动调进度：屏幕宽度 = min(片长, 2 分钟)，松手跳过去
     *   长按      按住期间 1.25 倍速；按住不放继续往下滑 → 固定 1.25 倍（这次播放有效）
     *   上下滑    只在红果短剧里：画面跟手走，上滑下一集、下滑上一集（同红果 App）
     */
    private var touchMode = 0              // 0 未定 / 1 拖进度 / 2 翻集 / 3 长按倍速 / -1 忽略本次
    private var scrubBase = 0L
    private var scrubTarget = -1L
    private var holdSpeedPrev = 1f
    private var holdLocked = false
    private var pageAnimating = false

    private fun buildTouchLayer(): View {
        val layer = View(this)
        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop * 1.5f
        var downX = 0f
        var downY = 0f
        var velocity: android.view.VelocityTracker? = null
        val detector = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: android.view.MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(e: android.view.MotionEvent): Boolean {
                when {
                    pickerVisible -> hideEpisodePicker()
                    isActionBarVisible() -> collapseToProgress()
                    else -> showActions()
                }
                return true
            }

            override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
                val p = player ?: return true
                val w = layer.width.coerceAtLeast(1)
                when {
                    e.x < w / 3f -> if (isLive) switchLiveChannel(-1) else seekBy(-seekStepMs)
                    e.x > w * 2f / 3f -> if (isLive) switchLiveChannel(1) else seekBy(seekStepMs)
                    else -> {
                        if (p.isPlaying) p.pause() else p.play()
                        showProgress()
                    }
                }
                return true
            }

            override fun onLongPress(e: android.view.MotionEvent) {
                if (touchMode != 0 || isLive || pageAnimating) return
                val p = player ?: return
                if (!p.isPlaying) return
                touchMode = 3
                holdLocked = false
                holdSpeedPrev = p.playbackParameters.speed
                p.setPlaybackSpeed(HOLD_SPEED)
                layer.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                showHoldHint()
                updateSpeedAction()
            }
        })
        layer.setOnTouchListener { _, ev ->
            detector.onTouchEvent(ev)
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    touchMode = 0
                    velocity?.recycle()
                    velocity = android.view.VelocityTracker.obtain().also { it.addMovement(ev) }
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    velocity?.addMovement(ev)
                    val dx = ev.x - downX
                    val dy = ev.y - downY
                    if (touchMode == 0 && (kotlin.math.abs(dx) > slop || kotlin.math.abs(dy) > slop)) {
                        val dur = player?.duration ?: 0L
                        touchMode = when {
                            pageAnimating -> -1
                            kotlin.math.abs(dx) > kotlin.math.abs(dy) -> if (!isLive && dur > 0) 1 else -1
                            hasHongguo && urls.isNotEmpty() -> 2
                            else -> -1
                        }
                        if (touchMode == 1) {
                            scrubBase = player?.currentPosition ?: 0L
                            scrubTarget = -1L
                            showProgress()
                        }
                    }
                    when (touchMode) {
                        1 -> scrubTo(dx, layer.width)
                        2 -> dragPage(dy)
                        3 -> if (!holdLocked && dy > dp(64)) {
                            holdLocked = true
                            layer.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                            showHoldHint()
                        }
                    }
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    velocity?.computeCurrentVelocity(1000)
                    val vy = velocity?.yVelocity ?: 0f
                    velocity?.recycle()
                    velocity = null
                    when (touchMode) {
                        1 -> finishScrub()
                        2 -> finishPage(ev.y - downY, vy)
                        3 -> finishHold()
                    }
                    touchMode = 0
                }
            }
            true
        }
        return layer
    }

    /* ---- 左右滑：拖进度 ---- */

    private fun scrubTo(dx: Float, width: Int) {
        val p = player ?: return
        val dur = p.duration.takeIf { it > 0 } ?: return
        val span = minOf(dur, 120_000L)
        val delta = (dx / width.coerceAtLeast(1) * span).toLong()
        scrubTarget = (scrubBase + delta).coerceIn(0L, dur)
        // 进度条跟着手指走（松手才真正 seek，拖动中不反复缓冲）
        if (::seekBar.isInitialized) seekBar.progress = (scrubTarget * 1000 / dur).toInt()
        if (::timeText.isInitialized) timeText.text = formatTime(scrubTarget) + " / " + formatTime(dur)
        handler.removeCallbacks(uiTick)
        val d = scrubTarget - scrubBase
        seekHint.text = (if (d >= 0) "▶▶  +" else "◀◀  -") + formatTime(kotlin.math.abs(d)) +
            "    " + formatTime(scrubTarget) + " / " + formatTime(dur)
        seekHint.visibility = View.VISIBLE
        handler.removeCallbacks(hideSeekHint)
    }

    private fun finishScrub() {
        val p = player ?: return
        if (scrubTarget >= 0) {
            p.seekTo(scrubTarget)
            pendingSeek = scrubTarget
            handler.removeCallbacks(clearPendingSeek)
            handler.postDelayed(clearPendingSeek, 1_500)
        }
        scrubTarget = -1L
        handler.postDelayed(hideSeekHint, 700L)
        showProgress()
    }

    /* ---- 长按：1.25 倍速 ---- */

    private fun showHoldHint() {
        seekHint.text = if (holdLocked) {
            "▶▶  已固定 " + speedLabel(HOLD_SPEED) + "（松手保持，可在「倍速」里改回）"
        } else {
            "▶▶  " + speedLabel(HOLD_SPEED) + " 快进中   ·   按住往下滑可固定"
        }
        seekHint.visibility = View.VISIBLE
        handler.removeCallbacks(hideSeekHint)
    }

    private fun finishHold() {
        val p = player
        if (!holdLocked) p?.setPlaybackSpeed(holdSpeedPrev)
        updateSpeedAction()
        if (holdLocked) toast("已固定 ${speedLabel(HOLD_SPEED)}，只对这次播放有效")
        handler.postDelayed(hideSeekHint, if (holdLocked) 1_200L else 200L)
    }

    /* ---- 红果：上下滑翻集（画面跟手走，和红果 App 一样） ---- */

    private fun canPage(dir: Int): Boolean {
        val p = player ?: return false
        return if (dir > 0) p.hasNextMediaItem() || (wantsSeasonJumpAny() && nextSeason != null)
        else p.hasPreviousMediaItem()
    }

    /** 最后一集往上滑进下一季：不要求开着自动连播（这是用户主动划的） */
    private fun wantsSeasonJumpAny(): Boolean =
        hasHongguo && vodId.isNotEmpty() && (player?.currentMediaItemIndex ?: 0) >= urls.lastIndex

    private fun dragPage(dy: Float) {
        if (pageAnimating) return
        val dir = if (dy < 0) 1 else -1
        // 到头了还往外拉：阻尼，拉不动
        val shown = if (canPage(dir)) dy else dy * 0.3f
        playerView.translationY = shown
        val h = playerView.height.coerceAtLeast(1)
        if (kotlin.math.abs(dy) > h * 0.12f) {
            val idx = player?.currentMediaItemIndex ?: 0
            seekHint.text = when {
                dir > 0 && player?.hasNextMediaItem() == true -> "松手看第 ${idx + 2} 集"
                dir > 0 && canPage(1) -> "松手进入下一季"
                dir > 0 -> "已经是最后一集"
                canPage(-1) -> "松手看第 $idx 集"
                else -> "已经是第一集"
            }
            seekHint.visibility = View.VISIBLE
            handler.removeCallbacks(hideSeekHint)
        }
        // 第一次触发时预取下一季，划到最后一集时就能直接进
        if (dir > 0 && hasHongguo) prefetchNextSeason()
    }

    private fun finishPage(dy: Float, vy: Float) {
        val h = playerView.height.coerceAtLeast(1).toFloat()
        val dir = if (dy < 0) 1 else -1
        val passed = kotlin.math.abs(dy) > h * 0.2f || (kotlin.math.abs(vy) > 1_800f && kotlin.math.abs(dy) > h * 0.05f && (vy < 0) == (dy < 0))
        handler.postDelayed(hideSeekHint, 300L)
        if (!passed || !canPage(dir)) {
            if (passed) {
                toast(when {
                    dir < 0 -> "已经是第一集"
                    nextSeasonLoading -> "正在查找下一季，稍等再划"
                    else -> "已经是最后一集"
                })
            }
            playerView.animate().translationY(0f).setDuration(220)
                .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
            return
        }
        pageAnimating = true
        // 旧画面顺着手势方向滑出去，再从另一头把新一集滑进来
        playerView.animate().translationY(if (dir > 0) -h else h).setDuration(180)
            .setInterpolator(android.view.animation.AccelerateInterpolator())
            .withEndAction {
                val p = player
                if (p == null) {
                    pageAnimating = false
                    return@withEndAction
                }
                val idx = p.currentMediaItemIndex
                if (dir > 0 && !p.hasNextMediaItem()) {
                    pageAnimating = false
                    startNextSeason("进入下一季")
                    return@withEndAction
                }
                if (dir > 0) markWatchedAndSync(idx)
                val target = idx + dir
                p.seekTo(target, startPositionOf(target))
                p.playWhenReady = true
                hideUpNext()
                flashTitle()
                playerView.translationY = if (dir > 0) h else -h
                playerView.animate().translationY(0f).setDuration(260)
                    .setInterpolator(android.view.animation.DecelerateInterpolator())
                    .withEndAction { pageAnimating = false }
                    .start()
            }
            .start()
    }

    /* ------------------------------------------------------------ 红果：自动进下一季 */

    /** 这一集放完要不要接着进下一季：红果、开着自动连播、倒计时里没按过取消、确实是本季最后一集 */
    private fun wantsSeasonJump(idx: Int): Boolean =
        hasHongguo && vodId.isNotEmpty() && prefs.autoNext && upNextCancelledFor != idx && idx >= urls.lastIndex

    private fun prefetchNextSeason() {
        if (!hasHongguo || vodId.isEmpty() || nextSeasonLoading || nextSeasonChecked) return
        nextSeasonLoading = true
        val sid = vodId
        val title = seriesTitle
        seasonExecutor.execute {
            val found = runCatching {
                val season = Hongguo.nextSeason(sid, title) ?: return@runCatching null
                val detail = Hongguo.detail(season.toSearchItem())
                NextSeason(
                    season.id,
                    detail.info.title.ifEmpty { season.title },
                    detail.info.cover.ifEmpty { season.cover },
                    detail.episodes,
                )
            }.getOrNull()
            handler.post {
                if (isFinishing || isDestroyed) return@post
                nextSeasonLoading = false
                nextSeasonChecked = true
                nextSeason = found
                if (pendingSeasonJump) {
                    pendingSeasonJump = false
                    if (found != null) startNextSeason("本季已看完 · 进入下一季") else showSkipNotice("已看完 · 全剧终")
                }
            }
        }
    }

    /** 换成下一季的整季列表开一个新的播放页（选集、历史、片头片尾都按新的一季来），本页关掉 */
    private fun startNextSeason(note: String) {
        val next = nextSeason ?: return
        // 本季最后一集算看完
        markWatchedAndSync(currentIndex)
        // 下一季之前看过几集：从第一集没看完的开始
        val start = next.urls.indexOfFirst { !prefs.isWatched(it) }.coerceAtLeast(0)
        openSeason(next.id, next.title, next.cover, next.urls, start, note)
    }

    /** 打开红果的另一季（下一季 / 选集面板里选的季），从 [start] 集开始 */
    private fun openSeason(id: String, title: String, cover: String, eps: List<String>, start: Int, note: String) {
        if (isFinishing || eps.isEmpty()) return
        persistProgress()
        // 「继续观看」里一部剧只留一条：让位给新打开的这一季
        if (seriesKey.isNotEmpty()) prefs.removeHistory(seriesKey)
        Toast.makeText(this, "$note：$title", Toast.LENGTH_SHORT).show()
        startActivity(android.content.Intent(this, PlayerActivity::class.java).apply {
            putStringArrayListExtra(EXTRA_URLS, ArrayList(eps))
            putExtra(EXTRA_INDEX, start.coerceIn(0, eps.lastIndex))
            putExtra(EXTRA_TITLE, title)
            putExtra(EXTRA_COVER, cover)
            putExtra(EXTRA_SERIES_KEY, Hongguo.seriesKey(id))
            putExtra(EXTRA_SOURCE_NAME, Hongguo.SOURCE_NAME)
            putExtra(EXTRA_SOURCE_URL, Hongguo.SOURCE_URL)
            putExtra(EXTRA_VOD_ID, id)
        })
        finish()
    }

    /* ------------------------------------------------------------ 弹幕 */

    private fun danmakuLabel(): String = "弹幕 " + if (prefs.danmakuEnabled) "开" else "关"

    private fun toggleDanmaku() {
        prefs.danmakuEnabled = !prefs.danmakuEnabled
        danmakuActionBtn?.text = danmakuLabel()
        danmaku?.applySettings(player, currentUrl())
        toast(if (prefs.danmakuEnabled) "已开启弹幕" else "已关闭弹幕")
    }

    /** 弹幕设置：一级列出四项当前值，选中后进对应的单选 */
    private fun showDanmakuSettings(resumeAfter: Boolean = false) {
        val p = player
        val wasPlaying = resumeAfter || p?.isPlaying == true
        p?.pause()
        val D = com.hongguo.android.danmaku.DanmakuPrefs
        val rows = listOf(
            "显示区域：" + D.coverageLabel(prefs.danmakuCoverage),
            "位置：" + D.positionLabel(prefs.danmakuPosition),
            "大小：" + D.fontLabel(prefs.danmakuFont),
            "同屏数量：" + D.maxLabel(prefs.danmakuMax),
            "速度：" + D.speedLabel(prefs.danmakuSpeed),
            "透明度：" + D.opacityLabel(prefs.danmakuOpacity),
            "行距：" + D.densityLabel(prefs.danmakuDensity) + "（卡的话选「稀疏」）",
        )
        var sub = false
        android.app.AlertDialog.Builder(this)
            .setTitle("弹幕设置" + if (prefs.danmakuEnabled) "" else "（弹幕当前关闭）")
            .setItems(rows.toTypedArray()) { d, which ->
                sub = true
                d.dismiss()
                when (which) {
                    0 -> pickDanmakuOption("显示区域（占屏幕多高）", D.COVERAGE_LABELS, D.coverage(prefs.danmakuCoverage), wasPlaying) {
                        prefs.danmakuCoverage = it
                    }
                    1 -> pickDanmakuOption("位置", D.POSITION_LABELS, D.position(prefs.danmakuPosition), wasPlaying) {
                        prefs.danmakuPosition = it
                    }
                    2 -> pickDanmakuOption("大小", D.FONT_LABELS, D.font(prefs.danmakuFont), wasPlaying) {
                        prefs.danmakuFont = it
                    }
                    3 -> pickDanmakuOption("同屏数量", D.MAX_LABELS, D.maxIndex(prefs.danmakuMax), wasPlaying) {
                        prefs.danmakuMax = it
                    }
                    4 -> pickDanmakuOption("速度", D.SPEED_LABELS, D.speed(prefs.danmakuSpeed), wasPlaying) {
                        prefs.danmakuSpeed = it
                    }
                    5 -> pickDanmakuOption("透明度", D.OPACITY_LABELS, D.opacityIndex(prefs.danmakuOpacity), wasPlaying) {
                        prefs.danmakuOpacity = D.OPACITY_STEPS[it]
                    }
                    else -> pickDanmakuOption("行距", D.DENSITY_LABELS, D.density(prefs.danmakuDensity), wasPlaying) {
                        prefs.danmakuDensity = it
                    }
                }
            }
            .setNegativeButton("关闭", null)
            .setOnDismissListener {
                if (!sub && wasPlaying) player?.play()
                showProgress()
            }
            .show()
    }

    private fun pickDanmakuOption(
        title: String,
        labels: List<String>,
        current: Int,
        resumeAfter: Boolean,
        onPick: (Int) -> Unit,
    ) {
        android.app.AlertDialog.Builder(this)
            .setTitle("弹幕$title")
            .setSingleChoiceItems(labels.toTypedArray(), current) { d, which ->
                onPick(which)
                danmaku?.applySettings(player, currentUrl())
                d.dismiss()
            }
            .setNegativeButton("取消", null)
            .setOnDismissListener {
                if (resumeAfter) player?.play()
                showProgress()
            }
            .show()
    }

    /** 超过一小时要显示 1:23:20，否则「83:20」这种分钟数会让人读不出来 */
    private fun formatTime(ms: Long): String {
        val total = ms.coerceAtLeast(0L) / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) {
            String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(java.util.Locale.US, "%d:%02d", m, s)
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
        // 选集面板打开时：返回键收起，其余（方向键 / OK）全部交给网格
        if (pickerVisible) {
            if (event.action == KeyEvent.ACTION_DOWN &&
                (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_MENU ||
                    keyCode == KeyEvent.KEYCODE_M)
            ) {
                hideEpisodePicker()
                return true
            }
            return super.onKeyDown(keyCode, event)
        }

        // 信息面板打开时：返回 / 菜单收起；在页签上按 ↑ 也收起；其余交给焦点导航
        if (infoPanel != null) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_M) {
                    hideInfoPanel()
                    return true
                }
                if (keyCode == KeyEvent.KEYCODE_DPAD_UP && currentFocus?.tag == "info_tab") {
                    hideInfoPanel()
                    return true
                }
            }
            return super.onKeyDown(keyCode, event)
        }

        val p = player ?: return super.onKeyDown(keyCode, event)

        // 「即将播放」倒计时出现时：OK = 立刻下一集，返回 = 这集放完就停
        if (isUpNextVisible() && !isActionBarVisible()) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    playNextNow("第 ${p.currentMediaItemIndex + 2} 集")
                    return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    cancelUpNext()
                    return true
                }
            }
        }

        // 操作栏打开时：按键全部交给菜单（按钮可聚焦、可点击）
        if (isActionBarVisible()) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                handler.removeCallbacks(hideActions)
                handler.postDelayed(hideActions, HIDE_ACTIONS_DELAY_MS)
                when (keyCode) {
                    KeyEvent.KEYCODE_BACK,
                    KeyEvent.KEYCODE_MENU,
                    KeyEvent.KEYCODE_M,
                    -> {
                        collapseToProgress()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        // 已经在操作栏上，再按下键就收起
                        collapseToProgress()
                        return true
                    }
                }
            }
            return false
        }

        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE,
            -> {
                if (p.isPlaying) p.pause() else p.play()
                showProgress()
                true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                // 点播：↑ 打开快捷菜单（设片头 / 设片尾 / 自动跳过 / 倍速）；
                // 直播没有片头片尾和倍速，和「呼出操作栏」一样用
                if (isLive) showActions() else showSkipMenu()
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                // 媒体库 / 网络共享的片：↓ 是 Infuse 那样的信息面板（信息 / 字幕 / 音频 / 章节），操作栏用菜单键
                if (!isLive && hasNas) showInfoPanel() else showActions()
                true
            }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_M -> {
                showActions()
                true
            }
            // 步长取自「播放设置」：原来这里写死 10/15 秒，那个设置项其实一直是失效的
            // 直播不能跳转（没有可比对的时间轴），左右键改成切台，正好对上电视遥控器的习惯
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (isLive) switchLiveChannel(1) else seekBy(seekStepMs)
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (isLive) switchLiveChannel(-1) else seekBy(-seekStepMs)
                true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (isLive) switchLiveChannel(1) else seekBy(seekStepMs * 3)
                true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (isLive) switchLiveChannel(-1) else seekBy(-seekStepMs * 3)
                true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                if (p.hasNextMediaItem()) {
                    markWatchedAndSync(p.currentMediaItemIndex)
                    p.seekToNextMediaItem()
                    showProgress()
                }
                true
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (p.hasPreviousMediaItem()) {
                    p.seekToPreviousMediaItem()
                    showProgress()
                }
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    /** 遥控器语音键：在播放页也能用，语音界面盖在视频上面，视频继续播 */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 键盘：空格 = 确认（转发成回车，和 OK / 回车一致）
        KeyNav.remapSpace(event, this)?.let { return dispatchKeyEvent(it) }
        if (Voice.handleKey(this, event)) return true
        return super.dispatchKeyEvent(event)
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

    override fun onStop() {
        super.onStop()
        persistProgress()
        // B 站 / 红果：离开播放页时把最后的位置立刻报上去（平时 15 秒一次）
        player?.let { p ->
            val url = currentUrl()
            if (Bili.isBili(url) && p.currentPosition > 5_000L) Bili.reportProgress(url, p.currentPosition, force = true)
            if (Hongguo.isHongguo(url) && p.currentPosition > 5_000L) {
                HongguoAccount.reportProgress(
                    url, p.currentPosition, p.duration.coerceAtLeast(0L),
                    p.currentMediaItemIndex, urls.size, force = true,
                )
            }
        }
        player?.pause()
    }

    private fun isLandscapeNow(): Boolean =
        resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE

    private fun rotateLabel(): String = if (isLandscapeNow()) "⤓ 退出全屏" else "⛶ 全屏"

    /** 进度条右侧的小按钮（手机）：半透明胶囊，点一下生效 */
    private fun barButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(Ui.TEXT)
        setTextSize(13f)
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(6), dp(12), dp(6))
        background = Ui.bg(this@PlayerActivity, 0x33FFFFFF, Ui.R_BTN)
        isClickable = true
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { leftMargin = dp(10) }
    }

    /**
     * 点「横屏 / 竖屏」：先强制转过去；等手机真的被转到那个方向后，再交还给传感器 ——
     * 这样之后转手机依然会自动横竖切换（和视频 App 的全屏按钮一样的手感）。
     */
    private fun toggleOrientation() {
        val toLandscape = !isLandscapeNow()
        forcedOrientation = if (toLandscape) 1 else 2
        requestedOrientation = if (toLandscape) {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        if (orientationListener == null) {
            orientationListener = object : android.view.OrientationEventListener(this) {
                override fun onOrientationChanged(deg: Int) {
                    if (deg == android.view.OrientationEventListener.ORIENTATION_UNKNOWN || forcedOrientation == 0) return
                    val physLandscape = deg in 60..120 || deg in 240..300
                    val physPortrait = deg <= 25 || deg >= 335 || deg in 155..205
                    if ((forcedOrientation == 1 && physLandscape) || (forcedOrientation == 2 && physPortrait)) {
                        forcedOrientation = 0
                        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
                    }
                }
            }.also { if (it.canDetectOrientation()) it.enable() }
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        rotateActionBtn?.text = rotateLabel()
        hideSystemUi()
    }

    override fun onDestroy() {
        PlayerBridge.detach(bridge)
        uiScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        CrashLog.breadcrumb("关闭播放页")
        CrashLog.clearContext("")
        CrashLog.setContext("页面", "主界面")
        orientationListener?.disable()
        orientationListener = null
        handler.removeCallbacks(saveTick)
        handler.removeCallbacks(uiTick)
        handler.removeCallbacks(hideUi)
        handler.removeCallbacks(speedTick)
        handler.removeCallbacks(hideActions)
        handler.removeCallbacks(clearPendingSeek)
        handler.removeCallbacks(hideSeekHint)
        handler.removeCallbacks(hideTitle)
        handler.removeCallbacks(skipTick)
        handler.removeCallbacks(hideSkipNotice)
        danmaku?.release()
        danmaku = null
        player?.release()
        player = null
        // 边下边读的会话占着网络和磁盘：离开播放器就关掉（已经下完的分集缓存保留）
        if (hasHongguo) HongguoPlayback.release(urls.mapNotNull { Hongguo.parseEpisodeUrl(it)?.second })
        seasonExecutor.shutdownNow()
        super.onDestroy()
    }
}

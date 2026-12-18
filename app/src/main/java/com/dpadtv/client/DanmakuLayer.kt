package com.dpadtv.client

import android.content.Context
import android.util.Log
import android.view.View
import android.widget.FrameLayout
import androidx.media3.exoplayer.ExoPlayer
import com.hongguo.android.danmaku.DanmakuApi
import com.hongguo.android.danmaku.DanmakuLoader
import com.hongguo.android.danmaku.DanmakuPrefs
import com.hongguo.android.danmaku.DanmakuView
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 播放器上的弹幕层：红果短剧分集、B 站视频（XML 弹幕，按屏蔽等级过滤）、B 站直播（WebSocket 实时弹幕 + 醒目留言）。
 *
 * 弹幕的拉取、节流、风控冷却（DanmakuRepository / DanmakuLoader）和绘制（DanmakuView）
 * 都是上游原样代码；这里只负责把它们挂到 ZYTV 的 PlayerActivity 上：
 *   · 换集时按「剧ID + 分集vid」重建 loader 并绑定到当前播放器
 *   · 时长要等首帧格式出来才知道，拿到后再补一次加载
 *   · 拉取放在单独的后台线程，绝不碰界面线程
 */
class DanmakuLayer(context: Context, root: FrameLayout, private val prefs: Prefs) {

    // 弹幕字号基准：电视 28dp、手机 22dp（原来 18dp，大屏上偏小；设置里的「字号」在这个基础上再缩放）
    private val view = DanmakuView(context, textSizeSp = if (Ui.isPhoneMode(context)) 22f else 28f)
    private val io: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "zytv-danmaku").apply { isDaemon = true }
    }
    private var loader: DanmakuLoader? = null
    private var boundVid = ""
    /** 当前绑定的是不是 B 站弹幕（视频 / 直播），以及直播连接 */
    private var biliBound = false
    private var live: BiliLiveDanmaku? = null
    /** 醒目留言（SC）显示区：左上角，按金额底色，到时间自动消失 */
    private val scBox = android.widget.LinearLayout(context).apply {
        orientation = android.widget.LinearLayout.VERTICAL
        isFocusable = false
    }

    init {
        view.visibility = View.GONE
        // 不抢焦点、不吃按键：遥控器操作全部还是播放器的
        view.isFocusable = false
        root.addView(
            view,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
        )
        root.addView(
            scBox,
            FrameLayout.LayoutParams(
                (context.resources.displayMetrics.density * 300).toInt(),
                FrameLayout.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.TOP or android.view.Gravity.START,
            ).apply {
                val d = context.resources.displayMetrics.density
                topMargin = (d * 24).toInt()
                leftMargin = (d * 24).toInt()
            },
        )
        root.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) applyBand()
        }
        applyStyle()
    }

    /** 当前播放条目变了 / 播放器准备好了（时长有了）都调一次；不是红果分集就收起来 */
    fun sync(player: ExoPlayer?, url: String) {
        if (player != null && prefs.danmakuEnabled && (Bili.isBili(url) || Bili.isLive(url))) {
            syncBili(player, url)
            return
        }
        if (biliBound) unbind()
        val ids = Hongguo.parseEpisodeUrl(url)
        if (player == null || ids == null || !prefs.danmakuEnabled) {
            unbind()
            return
        }
        val (sid, vid) = ids
        val duration = player.duration.takeIf { it > 0 } ?: 0L
        var current = loader
        if (current == null || boundVid != vid) {
            current = DanmakuLoader(
                DanmakuApi.repository, sid, vid, duration,
                onFailure = { Log.w(TAG, "window failed: ${it.javaClass.simpleName} ${it.message}") },
            )
            loader = current
            boundVid = vid
            val target = current
            view.bind(
                loader = target,
                position = { player.currentPosition.coerceAtLeast(0) },
                needMore = { position -> io.execute { runCatching { target.loadUpTo(position) } } },
                isPlaying = { player.isPlaying },
                playbackSpeed = { player.playbackParameters.speed.coerceAtLeast(0.25f) },
            )
            applyBand()
        }
        if (duration > 0 && current.durationMs != duration) current.durationMs = duration
        val target = current
        val start = player.currentPosition.coerceAtLeast(0)
        io.execute { runCatching { target.loadUpTo(start) } }
    }

    /** B 站：视频整段弹幕一次拉完；直播连弹幕服务器 */
    private fun syncBili(player: ExoPlayer, url: String) {
        val key = "bili:$url"
        if (biliBound && boundVid == key) return
        unbind()
        biliBound = true
        boundVid = key
        val room = Bili.parseRoom(url)
        if (room != null) {
            val src = BiliLiveDanmaku(room, { BiliLiveDanmaku.monotonicMs() }, ::showSuperChat)
            live = src
            view.bind(
                loader = src,
                position = { BiliLiveDanmaku.monotonicMs() },
                isPlaying = { player.isPlaying },
                playbackSpeed = { 1f },
            )
            applyBand()
            io.execute { runCatching { src.start() } }
            return
        }
        val cid = Bili.parseEpisode(url)?.second ?: Bili.parseEp(url)?.second ?: return
        val src = BiliVideoDanmaku(cid, Bili.danmakuLevel)
        io.execute {
            runCatching { src.load() }
            view.post {
                if (boundVid != key) return@post
                view.bind(
                    loader = src,
                    position = { player.currentPosition.coerceAtLeast(0) },
                    isPlaying = { player.isPlaying },
                    playbackSpeed = { player.playbackParameters.speed.coerceAtLeast(0.25f) },
                )
                applyBand()
            }
        }
    }

    private fun showSuperChat(sc: BiliLiveDanmaku.SuperChat) {
        val ctx = view.context
        val d = ctx.resources.displayMetrics.density
        val card = android.widget.TextView(ctx).apply {
            text = "${sc.user}  ¥${sc.price}\n${sc.message}"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 14f
            setPadding((d * 12).toInt(), (d * 8).toInt(), (d * 12).toInt(), (d * 9).toInt())
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(sc.color)
                cornerRadius = d * 10
            }
            alpha = 0.92f
        }
        scBox.addView(card, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = (d * 8).toInt() })
        // 同时最多显示 3 条；每条按 SC 时长显示（最多 60 秒）
        while (scBox.childCount > 3) scBox.removeViewAt(0)
        scBox.postDelayed({ scBox.removeView(card) }, sc.seconds.coerceIn(10, 60) * 1000L)
    }

    fun unbind() {
        if (loader != null || biliBound) view.unbind()
        loader = null
        boundVid = ""
        biliBound = false
        live?.stop()
        live = null
        scBox.removeAllViews()
    }

    /** 设置改了：重新套样式；开关关掉时直接收起 */
    fun applySettings(player: ExoPlayer?, url: String) {
        applyStyle()
        applyBand()
        if (!prefs.danmakuEnabled) unbind() else sync(player, url)
    }

    fun release() {
        unbind()
        io.shutdownNow()
    }

    private fun applyStyle() {
        view.maxActive = DanmakuPrefs.maxCount(prefs.danmakuMax)
        view.fromBottom = DanmakuPrefs.position(prefs.danmakuPosition) == 1
        view.applyPrefs(
            prefs.danmakuOpacity,
            prefs.danmakuFont,
            prefs.danmakuSpeed,
            DanmakuPrefs.EFFECT_DEFAULT,
            DanmakuPrefs.density(prefs.danmakuDensity),
        )
    }

    private fun applyBand() {
        val h = (view.parent as? View)?.height ?: 0
        if (h <= 0) return
        view.setBandHeight(h * DanmakuPrefs.coverageFraction(prefs.danmakuCoverage))
    }

    private companion object {
        const val TAG = "ZYTV-Danmaku"
    }
}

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
 * 播放器上的弹幕层（只对红果短剧的分集生效）。
 *
 * 弹幕的拉取、节流、风控冷却（DanmakuRepository / DanmakuLoader）和绘制（DanmakuView）
 * 都是上游原样代码；这里只负责把它们挂到 ZYTV 的 PlayerActivity 上：
 *   · 换集时按「剧ID + 分集vid」重建 loader 并绑定到当前播放器
 *   · 时长要等首帧格式出来才知道，拿到后再补一次加载
 *   · 拉取放在单独的后台线程，绝不碰界面线程
 */
class DanmakuLayer(context: Context, root: FrameLayout, private val prefs: Prefs) {

    private val view = DanmakuView(context)
    private val io: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "zytv-danmaku").apply { isDaemon = true }
    }
    private var loader: DanmakuLoader? = null
    private var boundVid = ""

    init {
        view.visibility = View.GONE
        // 不抢焦点、不吃按键：遥控器操作全部还是播放器的
        view.isFocusable = false
        root.addView(
            view,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
        )
        root.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) applyBand()
        }
        applyStyle()
    }

    /** 当前播放条目变了 / 播放器准备好了（时长有了）都调一次；不是红果分集就收起来 */
    fun sync(player: ExoPlayer?, url: String) {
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

    fun unbind() {
        if (loader != null) view.unbind()
        loader = null
        boundVid = ""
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

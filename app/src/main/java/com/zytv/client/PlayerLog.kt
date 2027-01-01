package com.zytv.client

import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import java.io.IOException
import java.util.Locale

/**
 * 播放器的运行日志（分类 player）：分析「起播慢、卡、播不了、花屏、没声音」用。
 *
 *   · 起播耗时：换集 / 打开到第一帧画面
 *   · 卡顿：播放中途进缓冲算一次卡顿，记时长和累计次数
 *   · 加载：清单（m3u8 / mpd）加载完成和耗时；任何加载失败记地址（打码）和原因；慢分片（> 3 秒）
 *   · 码率估计（每 30 秒一条）、分辨率变化、掉帧、音频断流、解码器初始化、选中的音视频字幕轨
 *   · 跳转、倍速、完整的播放错误（错误码 + cause 链 + 调用栈）
 *   · 播放器释放时记一份汇总
 */
class PlayerLog(private val title: String) : AnalyticsListener {
    private val cat = "player"
    private var openAt = SystemClock.elapsedRealtime()
    private var firstFrameLogged = false
    private var everReady = false
    private var stallAt = 0L
    private var seekAt = 0L
    private var stalls = 0
    private var stallMs = 0L
    private var dropped = 0L
    private var underruns = 0
    private var loadErrors = 0
    private var lastBwLogAt = 0L
    private var lastBitrate = 0L
    private var lastVideo = ""
    private var lastAudio = ""
    private var lastState = Player.STATE_IDLE
    private val createdAt = SystemClock.elapsedRealtime()

    private fun now() = SystemClock.elapsedRealtime()

    private fun t(ms: Long): String {
        if (ms < 0 || ms == C.TIME_UNSET) return "?"
        val s = ms / 1000
        return if (s >= 3600) String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
        else String.format(Locale.US, "%d:%02d", s / 60, s % 60)
    }

    private fun pos(e: AnalyticsListener.EventTime) = "@" + t(e.eventPlaybackPositionMs)

    private fun fmt(f: Format?): String {
        if (f == null) return "?"
        val parts = ArrayList<String>()
        (f.sampleMimeType ?: f.containerMimeType)?.let { parts += it.substringAfter('/') }
        f.codecs?.takeIf { it.isNotEmpty() }?.let { parts += it }
        if (f.width > 0 && f.height > 0) parts += "${f.width}×${f.height}"
        if (f.frameRate > 0) parts += String.format(Locale.US, "%.0ffps", f.frameRate)
        if (f.channelCount > 0) parts += "${f.channelCount}ch"
        if (f.sampleRate > 0) parts += "${f.sampleRate}Hz"
        if (f.bitrate > 0) parts += "${f.bitrate / 1000}kbps"
        f.language?.takeIf { it.isNotEmpty() && it != "und" }?.let { parts += it }
        f.label?.takeIf { it.isNotEmpty() }?.let { parts += it }
        return parts.joinToString(" ")
    }

    override fun onMediaItemTransition(eventTime: AnalyticsListener.EventTime, mediaItem: MediaItem?, reason: Int) {
        openAt = now()
        firstFrameLogged = false
        everReady = false
        stallAt = 0L
        val why = when (reason) {
            Player.MEDIA_ITEM_TRANSITION_REASON_AUTO -> "自动下一集"
            Player.MEDIA_ITEM_TRANSITION_REASON_SEEK -> "选集"
            Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT -> "重复"
            else -> "换源 / 重新加载"
        }
        RunLog.i(cat, "开始加载《$title》第 ${eventTime.windowIndex + 1} 项（$why）：" +
            RunLog.url(mediaItem?.localConfiguration?.uri?.toString()))
    }

    override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
        val name = when (state) {
            Player.STATE_IDLE -> "空闲"
            Player.STATE_BUFFERING -> "缓冲"
            Player.STATE_READY -> "就绪"
            Player.STATE_ENDED -> "播完"
            else -> "$state"
        }
        when {
            state == Player.STATE_BUFFERING && everReady && lastState == Player.STATE_READY && now() - seekAt > 1500L -> {
                stallAt = now()
                RunLog.d(cat, "进入缓冲 ${pos(eventTime)}")
            }
            state == Player.STATE_READY && stallAt > 0L -> {
                val ms = now() - stallAt
                stallAt = 0L
                stalls++
                stallMs += ms
                RunLog.log(if (ms >= 1000) RunLog.W else RunLog.D, cat,
                    "卡顿缓冲 ${ms}ms ${pos(eventTime)}（第 $stalls 次，累计 ${stallMs / 1000}s）· 估计带宽 ${lastBitrate / 1000}kbps", null)
            }
            state == Player.STATE_READY && !everReady -> {
                everReady = true
                RunLog.i(cat, "就绪：加载用了 ${now() - openAt}ms ${pos(eventTime)}")
            }
            else -> RunLog.d(cat, "状态：$name ${pos(eventTime)}")
        }
        lastState = state
    }

    override fun onIsPlayingChanged(eventTime: AnalyticsListener.EventTime, isPlaying: Boolean) {
        RunLog.d(cat, (if (isPlaying) "播放" else "停下") + " ${pos(eventTime)}")
    }

    override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
        if (firstFrameLogged) return
        firstFrameLogged = true
        val ms = now() - openAt
        RunLog.log(if (ms > 8000) RunLog.W else RunLog.I, cat, "首帧：起播用了 ${ms}ms ${pos(eventTime)}" +
            if (ms > 8000) "（慢）" else "", null)
    }

    override fun onVideoSizeChanged(eventTime: AnalyticsListener.EventTime, videoSize: VideoSize) {
        if (videoSize.width > 0) RunLog.d(cat, "画面尺寸：${videoSize.width}×${videoSize.height}")
    }

    override fun onLoadCompleted(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData) {
        if (mediaLoadData.dataType == C.DATA_TYPE_MANIFEST) {
            RunLog.d(cat, "清单加载：${loadEventInfo.loadDurationMs}ms · ${RunLog.size(loadEventInfo.bytesLoaded)} · " +
                RunLog.url(loadEventInfo.uri.toString()))
        } else if (loadEventInfo.loadDurationMs > 3000 && mediaLoadData.dataType == C.DATA_TYPE_MEDIA) {
            val kbps = if (loadEventInfo.loadDurationMs > 0) loadEventInfo.bytesLoaded * 8 / loadEventInfo.loadDurationMs else 0
            RunLog.w(cat, "慢分片：${loadEventInfo.loadDurationMs}ms · ${RunLog.size(loadEventInfo.bytesLoaded)}（约 ${kbps}kbps）· " +
                RunLog.url(loadEventInfo.uri.toString()))
        }
    }

    override fun onLoadError(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData,
        error: IOException,
        wasCanceled: Boolean,
    ) {
        loadErrors++
        val what = when (mediaLoadData.dataType) {
            C.DATA_TYPE_MANIFEST -> "清单"
            C.DATA_TYPE_MEDIA -> "分片"
            C.DATA_TYPE_MEDIA_INITIALIZATION -> "初始化分片"
            C.DATA_TYPE_DRM -> "DRM"
            else -> "数据"
        }
        val track = when (mediaLoadData.trackType) {
            C.TRACK_TYPE_VIDEO -> "视频"
            C.TRACK_TYPE_AUDIO -> "音频"
            C.TRACK_TYPE_TEXT -> "字幕"
            else -> ""
        }
        RunLog.w(cat, "加载失败（$track$what，第 $loadErrors 次${if (wasCanceled) "，已放弃" else "，会重试"}）${pos(eventTime)}：" +
            RunLog.brief(error) + "\n  地址：" + RunLog.url(loadEventInfo.uri.toString()))
    }

    override fun onBandwidthEstimate(eventTime: AnalyticsListener.EventTime, totalLoadTimeMs: Int, totalBytesLoaded: Long, bitrateEstimate: Long) {
        lastBitrate = bitrateEstimate
        if (now() - lastBwLogAt < 30_000L) return
        lastBwLogAt = now()
        RunLog.d(cat, "带宽估计 ${bitrateEstimate / 1000}kbps（最近 ${totalLoadTimeMs}ms 下了 ${RunLog.size(totalBytesLoaded)}）${pos(eventTime)}")
    }

    override fun onDownstreamFormatChanged(eventTime: AnalyticsListener.EventTime, mediaLoadData: MediaLoadData) {
        val f = mediaLoadData.trackFormat ?: return
        val s = fmt(f)
        when (mediaLoadData.trackType) {
            C.TRACK_TYPE_VIDEO -> if (s != lastVideo) { lastVideo = s; RunLog.i(cat, "视频流：$s") }
            C.TRACK_TYPE_AUDIO -> if (s != lastAudio) { lastAudio = s; RunLog.i(cat, "音频流：$s") }
            C.TRACK_TYPE_DEFAULT -> if (s != lastVideo) { lastVideo = s; RunLog.i(cat, "媒体流：$s") }
        }
    }

    override fun onTracksChanged(eventTime: AnalyticsListener.EventTime, tracks: Tracks) {
        val counts = HashMap<Int, Int>()
        val selected = ArrayList<String>()
        for (g in tracks.groups) {
            counts[g.type] = (counts[g.type] ?: 0) + g.length
            for (i in 0 until g.length) {
                if (!g.isTrackSelected(i)) continue
                val kind = when (g.type) { C.TRACK_TYPE_VIDEO -> "视频"; C.TRACK_TYPE_AUDIO -> "音频"; C.TRACK_TYPE_TEXT -> "字幕"; else -> continue }
                selected += "$kind ${fmt(g.getTrackFormat(i))}" + if (!g.isTrackSupported(i)) "（不支持！）" else ""
            }
        }
        RunLog.i(cat, "轨道：视频 ${counts[C.TRACK_TYPE_VIDEO] ?: 0} · 音频 ${counts[C.TRACK_TYPE_AUDIO] ?: 0} · 字幕 ${counts[C.TRACK_TYPE_TEXT] ?: 0}" +
            if (selected.isEmpty()) " · 没有选中任何轨道" else "\n  选中：" + selected.joinToString("；"))
    }

    override fun onPositionDiscontinuity(
        eventTime: AnalyticsListener.EventTime,
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) {
            // 跳转后的缓冲不算卡顿
            stallAt = 0L
            seekAt = now()
            RunLog.d(cat, "跳转 ${t(oldPosition.positionMs)} → ${t(newPosition.positionMs)}")
        }
    }

    override fun onPlaybackParametersChanged(eventTime: AnalyticsListener.EventTime, playbackParameters: PlaybackParameters) {
        RunLog.d(cat, "倍速 ${playbackParameters.speed}")
    }

    override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
        dropped += droppedFrames
        RunLog.log(if (droppedFrames >= 30) RunLog.W else RunLog.D, cat,
            "掉帧 $droppedFrames（${elapsedMs}ms 内，累计 $dropped）${pos(eventTime)} · $lastVideo", null)
    }

    override fun onAudioUnderrun(eventTime: AnalyticsListener.EventTime, bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
        underruns++
        RunLog.w(cat, "音频断流（第 $underruns 次）：缓冲 ${bufferSizeMs}ms，距上次喂数据 ${elapsedSinceLastFeedMs}ms ${pos(eventTime)}")
    }

    override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
        RunLog.i(cat, "视频解码器：$decoderName（初始化 ${initializationDurationMs}ms）")
    }

    override fun onAudioDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
        RunLog.i(cat, "音频解码器：$decoderName（初始化 ${initializationDurationMs}ms）")
    }

    override fun onVideoCodecError(eventTime: AnalyticsListener.EventTime, videoCodecError: Exception) {
        RunLog.e(cat, "视频解码器出错 ${pos(eventTime)} · $lastVideo", videoCodecError)
    }

    override fun onAudioCodecError(eventTime: AnalyticsListener.EventTime, audioCodecError: Exception) {
        RunLog.e(cat, "音频解码器出错 ${pos(eventTime)} · $lastAudio", audioCodecError)
    }

    override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) {
        RunLog.e(cat, "音频输出出错 ${pos(eventTime)} · $lastAudio", audioSinkError)
    }

    override fun onPlayerError(eventTime: AnalyticsListener.EventTime, error: PlaybackException) {
        RunLog.e(cat, "播放出错 ${error.errorCodeName}（${error.errorCode}）${pos(eventTime)}\n  视频 $lastVideo · 音频 $lastAudio", error)
    }

    override fun onPlayerReleased(eventTime: AnalyticsListener.EventTime) {
        RunLog.i(cat, "播放器释放《$title》：这次播放 ${(now() - createdAt) / 1000}s · 卡顿 $stalls 次共 ${stallMs / 1000}s · " +
            "掉帧 $dropped · 音频断流 $underruns · 加载失败 $loadErrors · 最后带宽 ${lastBitrate / 1000}kbps")
    }
}

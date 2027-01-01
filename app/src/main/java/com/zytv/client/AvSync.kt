package com.zytv.client

import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink

/**
 * 音画同步微调：对所有片源生效（在线、媒体库、夸克、红果、B 站都走同一个播放器）。
 *
 * 原理：有音轨时，播放器按「音频播到哪」决定画面该显示哪一帧（音频是主时钟）。
 * 把音频上报的位置整体加上 [delayUs]：
 *   · delayUs > 0：时钟跑在真实声音前面，画面提前出，相当于**声音推后**（声音比画面早时用）
 *   · delayUs < 0：画面推后出，相当于**声音提前**（声音比画面晚、口型对不上时用）
 * 调整时画面会轻微跳一下（丢几帧或等几帧），声音不中断。
 */
class AvSyncSink(sink: AudioSink) : ForwardingAudioSink(sink) {
    @Volatile
    var delayUs: Long = 0L

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        val p = super.getCurrentPositionUs(sourceEnded)
        if (p == AudioSink.CURRENT_POSITION_NOT_SET) return p
        return (p + delayUs).coerceAtLeast(0L)
    }
}

object AvSync {
    /** 调整步长和范围（毫秒） */
    val STEPS = listOf(-100, -50, 50, 100)
    const val LIMIT = 2000

    /** 给人看的说明：「声音推后 200ms」/「声音提前 150ms」/「未调整」 */
    fun label(ms: Int): String = when {
        ms > 0 -> "声音推后 ${ms}ms"
        ms < 0 -> "声音提前 ${-ms}ms"
        else -> "未调整"
    }
}

package com.zytv.client

import android.app.Activity
import android.view.KeyEvent
import android.widget.EditText

/**
 * 键盘 / 鼠标输入支持。
 *
 * 电视应用默认只认遥控器：上下左右 = D-pad 方向键，OK（DPAD_CENTER）/ 回车（KEYCODE_ENTER）
 * 会被可点击控件当成「确认」。接上 USB 键盘后，方向键在 Android 里天然映射成 D-pad（无需处理），
 * 回车也能用，唯独**空格键**不会触发点击 —— 这里把空格也映射成确认，和回车 / OK 保持一致。
 *
 * 用法：在每个 Activity 的 [android.app.Activity.dispatchKeyEvent] 最前面调 [remapSpace]。
 */
object KeyNav {

    /**
     * 把空格键转发成回车：焦点落在可点击控件 / 列表上时，空格 = 回车 = 确认。
     * 正在输入文字（焦点在输入框）时不转发，空格仍是空格。
     *
     * 返回非 null 时表示本次事件已被转发成回车，调用方要 return 掉（不要再按原事件往下走）：
     * ```
     * KeyNav.remapSpace(event, this)?.let { return dispatchKeyEvent(it) }
     * ```
     * 转发的回车键码不是空格，所以不会再次命中这里，不会无限递归。
     */
    fun remapSpace(event: KeyEvent, activity: Activity): KeyEvent? {
        if (event.keyCode != KeyEvent.KEYCODE_SPACE) return null
        if (activity.currentFocus is EditText) return null
        return KeyEvent(
            event.downTime,
            event.eventTime,
            event.action,
            KeyEvent.KEYCODE_ENTER,
            event.repeatCount,
            event.metaState,
            event.deviceId,
            event.scanCode,
            event.flags,
            event.source,
        )
    }
}

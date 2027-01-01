package com.zytv.client

import android.app.Activity
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 电视上的「输入一段文字」弹窗：全屏压暗 + 标题 + 输入框 + ZYTV 自带键盘（不弹系统输入法）。
 * 任何页面都能用（刮削设置这类以前用系统输入法弹窗的地方）。左边照样有手机扫码输入，
 * 手机遥控页会自动弹出输入框，长 Key 用手机粘贴最方便。
 *
 * 页面的 dispatchKeyEvent 里要先调 [handleKey]（返回键关弹窗、数字键直接输入）。
 * 手机（isPhoneMode）不要用它，继续用系统输入法。
 */
object TvPrompt {
    private var current: Handle? = null

    private class Handle(val act: Activity, val close: (Boolean) -> Unit, val kb: TvKeyboard)

    val isOpen: Boolean get() = current?.let { !it.act.isFinishing } == true

    /** 页面的 dispatchKeyEvent 最前面调用 */
    fun handleKey(act: Activity, e: KeyEvent): Boolean {
        val h = current ?: return false
        if (h.act !== act) return false
        if (h.kb.handleKey(e)) return true
        // 键盘已经收起（比如切去了系统输入法）：返回键关掉弹窗
        if (e.keyCode == KeyEvent.KEYCODE_BACK) {
            if (e.action == KeyEvent.ACTION_UP) h.close(false)
            return true
        }
        return false
    }

    fun show(
        act: Activity,
        title: String,
        initial: String,
        hint: String = "",
        password: Boolean = false,
        url: Boolean = false,
        onCancel: () -> Unit = {},
        onDone: (String) -> Unit,
    ) {
        current?.close?.invoke(false)
        val host = act.findViewById<FrameLayout>(android.R.id.content) ?: return
        val dp = { v: Int -> Ui.dp(act, v) }
        val returnFocus = act.currentFocus
        RunLog.d("kb", "输入弹窗：$title（${act.javaClass.simpleName}）")

        val layer = FrameLayout(act).apply {
            setBackgroundColor(0xF20A0A0D.toInt())
            isClickable = true
            isFocusable = false
        }
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(56), dp(44), dp(56), 0)
        }
        box.addView(TextView(act).apply {
            text = title
            textSize = 24f
            setTextColor(Ui.TEXT)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        })
        val et = NoScrollEditText(act).apply {
            setText(initial)
            setSelection(initial.length)
            setHint(hint)
            setSingleLine(true)
            textSize = 20f
            setTextColor(Ui.TEXT)
            setHintTextColor(Ui.TEXT_FAINT)
            background = Ui.bg(act, Ui.SURFACE, 12)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            showSoftInputOnFocus = false
            imeOptions = EditorInfo.IME_ACTION_DONE
            inputType = when {
                password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                url -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                else -> InputType.TYPE_CLASS_TEXT
            }
        }
        box.addView(et, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)).apply { topMargin = dp(16) })
        box.addView(TextView(act).apply {
            text = "方向键选字、OK 输入，按「完成」保存，返回键取消。长的 Key 用手机扫码粘贴最方便"
            textSize = 13f
            setTextColor(Ui.TEXT_FAINT)
            setPadding(0, dp(10), 0, 0)
        })
        layer.addView(box, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        host.addView(layer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val kb = TvKeyboard(
            act,
            layer,
            qrUrl = { "" },
            qrBitmap = { _, _ -> null },
            suggest = { _, cb -> cb(emptyList()) },
            onSystemIme = { e ->
                e.showSoftInputOnFocus = true
                e.requestFocus()
                e.postDelayed({ (act.getSystemService(Activity.INPUT_METHOD_SERVICE) as? InputMethodManager)?.showSoftInput(e, 0) }, 120)
            },
        )
        var finished = false
        lateinit var handle: Handle
        val finish = { ok: Boolean ->
            if (!finished) {
                finished = true
                if (current === handle) current = null
                kb.onClosed = null
                kb.dismissSilently()
                (act.getSystemService(Activity.INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(et.windowToken, 0)
                host.removeView(layer)
                returnFocus?.takeIf { it.isAttachedToWindow }?.requestFocus()
                if (ok) onDone(et.text.toString()) else onCancel()
            }
        }
        handle = Handle(act, finish, kb)
        current = handle
        // 按了完成：键盘先收起（onClosed = submit），再触发输入框的「完成」动作
        et.setOnEditorActionListener { _, _, _ -> finish(true); true }
        kb.onClosed = { reason -> if (reason == "back") finish(false) }
        et.setOnKeyListener { v, code, ev ->
            val confirm = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER
            if (!confirm || (v as NoScrollEditText).showSoftInputOnFocus) return@setOnKeyListener false
            if (ev.action == KeyEvent.ACTION_UP && !kb.isOpen) kb.open(et)
            true
        }
        kb.open(et)
    }

    /** 电视用自带键盘弹窗，手机用系统输入法的对话框 */
    fun isTv(act: Activity): Boolean = !Ui.isPhoneMode(act)
}

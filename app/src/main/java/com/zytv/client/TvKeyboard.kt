package com.zytv.client

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * ZYTV 自带的电视键盘（只在电视上用；手机仍然用系统输入法）。
 *
 * 为什么要自己做：电视的系统输入法占半屏，左边那块「历史」面板 App 改不了。
 * 自带键盘把那块换成了**手机扫码输入**的二维码 —— 扫一下就能用手机打字，电视同步。
 *
 * 布局（贴底部，标准键盘排列）：
 *   ┌──────────┬──────────────────────────────────────────────┐
 *   │  二维码   │ 服务器地址：http://192.168.50.171:8899▏        │
 *   │ 手机扫码  │ [狂飙] [狂飙（2023）] …   ← 联想（搜索框才有）   │
 *   │  输入     │  1 2 3 4 5 6 7 8 9 0 ⌫                        │
 *   │ ●手机已连接│   Q W E R T Y U I O P                         │
 *   │          │    A S D F G H J K L '   （地址框是 :）          │
 *   │          │  ⇧ Z X C V B N M , . ?   （地址框是 . / -）      │
 *   │          │  符号  空格  清空  系统输入法  完成               │
 *   └──────────┴──────────────────────────────────────────────┘
 *   地址框底行：符号 http:// .com 空格 清空 系统输入法 完成；「符号」切到 ! @ # $ … 那一页。
 *
 * 手机协助：任何页面的键盘打开时都登记为 [active]，手机遥控页轮询到「电视正在输入」就自动弹出输入框，
 * 手机上打的字直接写进这个输入框（主界面的 applyRemoteInput）。
 *
 * 拼音也能搜：输入「kuangbiao」或首字母「kb」，联想行会给出豆瓣里对应的中文片名，选一个直接搜。
 * 打开期间页面其余部分不接收焦点；返回键关闭键盘，焦点回到输入框。
 */
class TvKeyboard(
    private val act: Activity,
    private val host: FrameLayout,
    private val qrUrl: () -> String,
    private val qrBitmap: (String, Int) -> Bitmap?,
    /** 联想：给一段输入（拼音 / 中文都行），异步回调最多 8 个片名 */
    private val suggest: (String, (List<String>) -> Unit) -> Unit,
    /** 「系统输入法」：关掉自带键盘后，交给系统输入法（手写 / 拼音整句） */
    private val onSystemIme: (EditText) -> Unit,
) {
    var target: EditText? = null
        private set
    private var panel: View? = null
    private var blocked: ViewGroup? = null
    private var blockedMode = ViewGroup.FOCUS_BEFORE_DESCENDANTS
    private var preview: TextView? = null
    private var suggestRow: LinearLayout? = null
    private var suggestHint: TextView? = null
    private val letterKeys = ArrayList<TextView>()
    private var upper = false
    private var suggestSeq = 0
    private val suggestTask = Runnable { runSuggest() }

    val isOpen: Boolean get() = panel != null

    companion object {
        private var activeRef: java.lang.ref.WeakReference<TvKeyboard>? = null

        /** 当前开着的键盘（不管在哪个页面）：手机遥控输入、MCP 的 input_text 往它里面写 */
        fun active(): TvKeyboard? = activeRef?.get()?.takeIf { it.isOpen && !it.act.isFinishing && !it.act.isDestroyed }

        /** 手机遥控地址和二维码：主界面启动时设置，媒体库 / 红果等页面的键盘也能显示扫码区 */
        var remoteUrl: (() -> String)? = null
        var remoteQr: ((String, Int) -> Bitmap?)? = null

        /** 手机遥控页最近一次来请求的时间（uptimeMillis）：键盘上显示「手机已连接」 */
        @Volatile
        var phoneSeenAt = 0L
    }

    /** 键盘收起时回调：reason = submit（按了完成 / 搜索）/ back（返回键）/ ime（改用系统输入法）/ reopen（换了输入框） */
    var onClosed: ((String) -> Unit)? = null

    private var sym = false
    private var symKey: View? = null
    private var shiftKey: TextView? = null
    private var phoneBadge: TextView? = null
    private var remoteTypingUntil = 0L
    private val badgeTick = object : Runnable {
        override fun run() {
            updateBadge()
            if (isOpen) host.postDelayed(this, 2000)
        }
    }

    private fun dp(v: Int) = (v * act.resources.displayMetrics.density).toInt()

    private fun isPassword(t: EditText): Boolean {
        val v = t.inputType and InputType.TYPE_MASK_VARIATION
        return v == InputType.TYPE_TEXT_VARIATION_PASSWORD || v == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
    }

    private fun isUrl(t: EditText): Boolean {
        val v = t.inputType and InputType.TYPE_MASK_VARIATION
        val h = t.hint?.toString().orEmpty()
        return v == InputType.TYPE_TEXT_VARIATION_URI || h.contains("http") || h.contains("://")
    }

    private fun wantsSuggest(t: EditText): Boolean = (t as? NoScrollEditText)?.kbSuggest == true

    /** 输入框的「名字」：提示文字去掉「按 OK …」这类操作说明 */
    fun labelOf(t: EditText): String =
        t.hint?.toString().orEmpty()
            .removePrefix("按 OK 用遥控器输入，或用手机扫右边的二维码").removePrefix("按 OK ")
            .substringBefore('（').substringBefore('，').trim()
            .ifEmpty { "输入" }

    /* ------------------------------------------------------------ 打开 / 关闭 */

    fun open(t: EditText) {
        if (isOpen) close(returnFocus = false, reason = "reopen")
        target = t
        upper = false
        sym = false
        letterKeys.clear()
        activeRef = java.lang.ref.WeakReference(this)
        RunLog.d("kb", "打开键盘：${labelOf(t)}（${act.javaClass.simpleName}）")
        val content = host.getChildAt(0) as? ViewGroup
        val view = build(t)
        host.addView(view, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        panel = view
        // 键盘开着时页面其余部分不接焦点：方向键不会跑出键盘
        if (content != null && content !== view) {
            blocked = content
            blockedMode = content.descendantFocusability
        }
        refresh()
        view.post {
            val first = if (isUrl(t) || isPassword(t)) digitFirst else letterFirst
            first?.requestFocus()
            blocked?.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        if (wantsSuggest(t)) scheduleSuggest()
        host.removeCallbacks(badgeTick)
        host.postDelayed(badgeTick, 2000)
    }

    /** 切符号页：原地换掉键盘面板，焦点留在「符号 / abc」键上 */
    private fun rebuild() {
        val t = target ?: return
        val old = panel ?: return
        val idx = host.indexOfChild(old)
        host.removeView(old)
        letterKeys.clear()
        val view = build(t)
        host.addView(view, idx, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        panel = view
        refresh()
        view.post { symKey?.requestFocus() }
    }

    fun close(returnFocus: Boolean = true, reason: String = "back") {
        val v = panel ?: return
        host.removeCallbacks(suggestTask)
        host.removeCallbacks(badgeTick)
        if (activeRef?.get() === this) activeRef = null
        blocked?.descendantFocusability = blockedMode
        blocked = null
        host.removeView(v)
        panel = null
        val t = target
        if (returnFocus) t?.requestFocus()
        onClosed?.invoke(reason)
    }

    /** 页面整体被替换时调用：键盘随页面一起消失，不再把焦点还回旧页面 */
    fun dismissSilently() {
        host.removeCallbacks(suggestTask)
        host.removeCallbacks(badgeTick)
        if (activeRef?.get() === this) activeRef = null
        panel = null
        blocked = null
        target = null
    }

    /** 外部（比如手机遥控）改了输入框内容后，同步预览与联想 */
    fun refresh() {
        val t = target ?: return
        val text = t.text?.toString().orEmpty()
        val shown = if (isPassword(t)) "•".repeat(text.length) else text
        val typing = android.os.SystemClock.uptimeMillis() < remoteTypingUntil
        preview?.text = labelOf(t) + "：" + shown + "▏" + if (typing) "    📱 手机正在输入…" else ""
        if (wantsSuggest(t)) scheduleSuggest()
    }

    /** 手机遥控刚写进来一段字：预览行提示「手机正在输入」1.5 秒 */
    fun noteRemoteTyping() {
        remoteTypingUntil = android.os.SystemClock.uptimeMillis() + 1500
        phoneSeenAt = android.os.SystemClock.uptimeMillis()
        refresh()
        updateBadge()
        host.postDelayed({ if (isOpen) refresh() }, 1600)
    }

    private fun updateBadge() {
        val b = phoneBadge ?: return
        val on = android.os.SystemClock.uptimeMillis() - phoneSeenAt < 8000
        b.text = if (on) "● 手机已连接" else "○ 手机未连接"
        b.setTextColor(if (on) Ui.OK else Ui.TEXT_FAINT)
    }

    /** 「完成」：有输入法动作（比如搜索）就执行它；否则收起键盘、焦点移到下一个控件 */
    fun submit() {
        val t = target ?: return
        val action = t.imeOptions and EditorInfo.IME_MASK_ACTION
        close(returnFocus = true, reason = "submit")
        if (action != EditorInfo.IME_ACTION_UNSPECIFIED && action != EditorInfo.IME_ACTION_NONE) {
            t.onEditorAction(action)
        } else {
            t.focusSearch(View.FOCUS_DOWN)?.requestFocus()
        }
    }

    /** 遥控器上的实体键：返回 = 关键盘；数字键 / 删除键直接输入 */
    fun handleKey(e: KeyEvent): Boolean {
        if (!isOpen) return false
        val code = e.keyCode
        when {
            code == KeyEvent.KEYCODE_BACK -> {
                if (e.action == KeyEvent.ACTION_UP) close()
                return true
            }
            code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                if (e.action == KeyEvent.ACTION_DOWN) insert(('0' + (code - KeyEvent.KEYCODE_0)).toString())
                return true
            }
            code in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> {
                if (e.action == KeyEvent.ACTION_DOWN) {
                    val c = 'a' + (code - KeyEvent.KEYCODE_A)
                    insert(if (upper || e.isShiftPressed) c.uppercaseChar().toString() else c.toString())
                }
                return true
            }
            code == KeyEvent.KEYCODE_DEL -> {
                if (e.action == KeyEvent.ACTION_DOWN) backspace()
                return true
            }
        }
        return false
    }

    /* ------------------------------------------------------------ 编辑 */

    private fun insert(s: String) {
        val t = target ?: return
        val ed = t.text ?: return
        val a = t.selectionStart.coerceAtLeast(0)
        val b = t.selectionEnd.coerceAtLeast(0)
        ed.replace(minOf(a, b), maxOf(a, b), s)
        t.setSelection((minOf(a, b) + s.length).coerceAtMost(ed.length))
        refresh()
    }

    private fun backspace() {
        val t = target ?: return
        val ed = t.text ?: return
        val a = t.selectionStart.coerceAtLeast(0)
        val b = t.selectionEnd.coerceAtLeast(0)
        if (a != b) {
            ed.delete(minOf(a, b), maxOf(a, b))
        } else if (a > 0) {
            ed.delete(a - 1, a)
        }
        refresh()
    }

    private fun setUpper(v: Boolean) {
        upper = v
        letterKeys.forEach { k -> k.text = if (v) k.text.toString().uppercase() else k.text.toString().lowercase() }
        shiftKey?.text = if (v) "⇧ 大写" else "⇧"
    }

    private fun clearText() {
        target?.setText("")
        refresh()
    }

    /* ------------------------------------------------------------ 联想 */

    private fun scheduleSuggest() {
        host.removeCallbacks(suggestTask)
        host.postDelayed(suggestTask, 320)
    }

    private fun runSuggest() {
        val t = target ?: return
        val row = suggestRow ?: return
        val q = t.text?.toString().orEmpty().trim()
        val seq = ++suggestSeq
        if (q.isEmpty()) {
            row.removeAllViews()
            suggestHint?.visibility = View.VISIBLE
            return
        }
        suggest(q) { titles ->
            if (seq != suggestSeq || !isOpen) return@suggest
            row.removeAllViews()
            suggestHint?.visibility = if (titles.isEmpty()) View.VISIBLE else View.GONE
            suggestHint?.text = if (titles.isEmpty()) "没有联想结果，直接按「搜索」也可以" else ""
            titles.take(8).forEach { title ->
                row.addView(key(title, weight = 0f, small = true) {
                    target?.setText(title)
                    target?.setSelection(title.length)
                    submit()
                }.apply {
                    setPadding(dp(14), 0, dp(14), 0)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)).apply { rightMargin = dp(8) }
                })
            }
        }
    }

    /* ------------------------------------------------------------ 界面 */

    private var letterFirst: View? = null
    private var digitFirst: View? = null

    private fun key(label: String, weight: Float = 1f, small: Boolean = false, primary: Boolean = false,
                    onClick: () -> Unit): TextView =
        TextView(act).apply {
            text = label
            gravity = Gravity.CENTER
            isSingleLine = true
            setTextSize(if (small || label.length > 2) 15f else 19f)
            isFocusable = true
            isFocusableInTouchMode = true
            val normalBg = if (primary) Ui.ACCENT else Ui.SURFACE_HI
            val normalText = if (primary) Ui.ON_ACCENT else Ui.TEXT
            setTextColor(normalText)
            background = Ui.bg(act, normalBg, 10)
            setOnClickListener { onClick() }
            setOnFocusChangeListener { v, has ->
                v.background = Ui.bg(act, if (has) Ui.FOCUS else normalBg, 10)
                (v as TextView).setTextColor(if (has) Ui.BG else normalText)
                v.animate().scaleX(if (has) 1.08f else 1f).scaleY(if (has) 1.08f else 1f).setDuration(110).start()
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(40), weight).apply {
                leftMargin = dp(3); rightMargin = dp(3)
            }
        }

    private fun row(vararg keys: View): LinearLayout = LinearLayout(act).apply {
        orientation = LinearLayout.HORIZONTAL
        clipChildren = false
        setPadding(0, dp(3), 0, dp(3))
        keys.forEach { addView(it) }
    }

    private fun build(t: EditText): View {
        val url = isUrl(t)
        val pwd = isPassword(t)
        val root = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(32), dp(14), dp(32), dp(16))
            background = Ui.bg(act, 0xF20E0E12.toInt(), 0, 0, 1, Ui.STROKE)
            elevation = dp(24).toFloat()
            isClickable = true
            clipChildren = false
        }

        /* ---- 左：手机扫码 ---- */
        val qrBox = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = Ui.bg(act, Ui.SURFACE, 16, 0, 1, Ui.STROKE)
        }
        val qrSize = dp(150)
        // 这个页面自己没给地址（媒体库、红果页）就用主界面登记的手机遥控地址
        val remote = qrUrl().ifEmpty { runCatching { remoteUrl?.invoke() }.getOrNull().orEmpty() }
        qrBox.addView(ImageView(act).apply {
            background = Ui.bg(act, 0xFFFFFFFF.toInt(), 10)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            if (remote.isNotEmpty()) {
                (qrBitmap(remote, qrSize) ?: runCatching { remoteQr?.invoke(remote, qrSize) }.getOrNull())?.let { setImageBitmap(it) }
            }
        }, LinearLayout.LayoutParams(qrSize + dp(12), qrSize + dp(12)))
        qrBox.addView(TextView(act).apply {
            text = "手机扫码输入"
            setTextColor(Ui.TEXT)
            setTextSize(15f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(10), 0, dp(2))
        })
        qrBox.addView(TextView(act).apply {
            text = "手机上打字，电视同步"
            setTextColor(Ui.TEXT_FAINT)
            setTextSize(12f)
        })
        phoneBadge = TextView(act).apply {
            setTextSize(12f)
            setPadding(dp(10), dp(3), dp(10), dp(3))
            background = Ui.bg(act, Ui.SURFACE_HI, Ui.R_PILL)
        }
        qrBox.addView(phoneBadge, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
        updateBadge()
        // 手机遥控服务没起来（拿不到地址）时不显示扫码区
        if (remote.isNotEmpty()) root.addView(qrBox, LinearLayout.LayoutParams(dp(196), ViewGroup.LayoutParams.WRAP_CONTENT))

        /* ---- 右：预览 + 联想 + 键位 ---- */
        val right = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), 0, 0, 0)
            clipChildren = false
        }
        preview = TextView(act).apply {
            setTextColor(Ui.TEXT)
            setTextSize(17f)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.START
            setPadding(dp(6), 0, 0, dp(6))
        }
        right.addView(preview)

        if (wantsSuggest(t)) {
            val wrap = FrameLayout(act)
            suggestHint = TextView(act).apply {
                text = "输入片名拼音或首字母（如 kb），这里会联想出中文片名"
                setTextColor(Ui.TEXT_FAINT)
                setTextSize(13f)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), 0, 0, 0)
            }
            wrap.addView(suggestHint, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(36)))
            val sr = LinearLayout(act).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false
                setPadding(dp(3), 0, dp(24), 0)
            }
            suggestRow = sr
            wrap.addView(HorizontalScrollView(act).apply {
                isHorizontalScrollBarEnabled = false
                isFocusable = false
                clipChildren = false
                addView(sr)
            })
            right.addView(wrap, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44)))
        } else {
            suggestRow = null
            suggestHint = null
        }

        /* 标准排列：每行按「键宽」算总宽 11.5，靠两侧的空白让字母行错开（和实体键盘一样） */
        fun spacer(w: Float) = View(act).apply {
            isFocusable = false
            layoutParams = LinearLayout.LayoutParams(0, dp(40), w)
        }
        fun charKey(c: String) = key(c) { insert(c) }
        fun letterKey(c: Char): TextView = key(if (upper) c.uppercaseChar().toString() else c.toString()) {
            insert(if (upper) c.uppercaseChar().toString() else c.toString())
        }.also { letterKeys += it }

        val r1 = row(*("1234567890".map { charKey(it.toString()) } +
            key("⌫", weight = 1.5f, small = true) { backspace() }).toTypedArray())
        val r2: LinearLayout
        val r3: LinearLayout
        val r4: LinearLayout
        if (!sym) {
            r2 = row(spacer(0.5f), *"qwertyuiop".map { letterKey(it) }.toTypedArray(), spacer(1f))
            r3 = row(spacer(0.75f), *"asdfghjkl".map { letterKey(it) }.toTypedArray(), charKey(if (url) ":" else "'"), spacer(0.75f))
            val shift = key(if (upper) "⇧ 大写" else "⇧", weight = 1.5f, small = true) { setUpper(!upper) }
            shiftKey = shift
            val punct = if (url) listOf(".", "/", "-") else listOf(",", ".", "?")
            r4 = row(shift, *"zxcvbnm".map { letterKey(it) }.toTypedArray(), *punct.map { charKey(it) }.toTypedArray())
        } else {
            shiftKey = null
            r2 = row(spacer(0.5f), *"!@#$%^&*()".map { charKey(it.toString()) }.toTypedArray(), spacer(1f))
            r3 = row(spacer(0.75f), *listOf("-", "_", "=", "+", ":", ";", "\"", "~", "`", "|").map { charKey(it) }.toTypedArray(), spacer(0.75f))
            r4 = row(key("abc", weight = 1.5f, small = true) { sym = false; rebuild() },
                *listOf("/", "\\", "<", ">", "[", "]", "{", "}", "'").map { charKey(it) }.toTypedArray(), spacer(1f))
        }
        letterFirst = (r2.getChildAt(1))
        digitFirst = r1.getChildAt(0)
        val doneLabel = when (t.imeOptions and EditorInfo.IME_MASK_ACTION) {
            EditorInfo.IME_ACTION_SEARCH -> "搜索"
            EditorInfo.IME_ACTION_GO -> "前往"
            else -> "完成"
        }
        val symToggle = key(if (sym) "abc" else "符号", weight = 1.5f, small = true) { sym = !sym; rebuild() }
        symKey = symToggle
        val middle = if (url) listOf(
            key("http://", weight = 2f, small = true) { insert("http://") },
            key(".com", weight = 1.5f, small = true) { insert(".com") },
            key("空格", weight = 1f, small = true) { insert(" ") },
        ) else listOf(key("空格", weight = 4.5f, small = true) { insert(" ") })
        val r5 = row(
            symToggle,
            *middle.toTypedArray(),
            key("清空", weight = 1.5f, small = true) { clearText() },
            key("系统输入法", weight = 2f, small = true) {
                val tt = target
                close(returnFocus = false, reason = "ime")
                if (tt != null) onSystemIme(tt)
            },
            key(doneLabel, weight = 2f, small = true, primary = true) { submit() },
        )
        listOf(r1, r2, r3, r4, r5).forEach { right.addView(it) }
        right.addView(TextView(act).apply {
            text = "返回键：收起键盘   ·   遥控器的数字键 / 删除键直接输入   ·   要打中文或粘贴：手机扫左边的二维码"
            setTextColor(Ui.TEXT_FAINT)
            setTextSize(11f)
            setPadding(dp(6), dp(6), 0, 0)
        })
        root.addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return root
    }
}

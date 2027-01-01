package com.zytv.client

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * 遥控器语音键 → 全屏语音输入（不暂停播放）→ 理解成指令 → 执行。
 *
 *  · 语音键：KEYCODE_SEARCH（索尼等电视的遥控器语音键发这个）、KEYCODE_VOICE_ASSIST、KEYCODE_ASSIST
 *  · 识别：系统的语音识别服务（SpeechRecognizer，用遥控器上的麦克风），边说边出字
 *  · 理解：VoiceCommands 本地规则；执行：MCP 那套工具（[exec]，由 MainActivity 接上）
 *  · 听写时把正在播的视频音量压低，说完恢复；视频不暂停
 *
 * 各个页面在 dispatchKeyEvent 里先调 [handleKey]，在 onRequestPermissionsResult 里调 [onPermissionResult]，
 * 在 onPause 里调 [onPause]。
 */
object Voice {

    const val REQ_MIC = 7731

    /** 执行一个工具，返回（是否成功，给用户看的一句话）；阻塞，在后台线程调用 */
    @Volatile
    var exec: ((String, JSONObject) -> Pair<Boolean, String>)? = null

    private var session: Session? = null

    fun isVoiceKey(code: Int): Boolean =
        code == KeyEvent.KEYCODE_SEARCH || code == KeyEvent.KEYCODE_VOICE_ASSIST || code == KeyEvent.KEYCODE_ASSIST

    /** 返回 true = 这个按键被语音功能用掉了 */
    fun handleKey(act: Activity, e: KeyEvent): Boolean {
        val s = session
        if (s != null && s.act === act) return s.onKey(e)
        if (!isVoiceKey(e.keyCode)) return false
        if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) start(act)
        return true
    }

    fun start(act: Activity) {
        if (act.isFinishing) return
        RunLog.i("voice", "按下语音键（页面 ${act.javaClass.simpleName}）")
        if (!SpeechRecognizer.isRecognitionAvailable(act)) {
            RunLog.w("voice", "没有可用的语音识别服务")
            toast(act, "这台电视没有可用的语音识别服务。可以用手机遥控页的输入框，用手机输入法说话")
            return
        }
        if (act.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            act.requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        session?.close()
        session = Session(act).also { it.open() }
    }

    fun onPermissionResult(act: Activity, requestCode: Int, grants: IntArray): Boolean {
        if (requestCode != REQ_MIC) return false
        if (grants.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            start(act)
        } else {
            toast(act, "没有麦克风权限，用不了语音。可以在电视「设置 → 应用 → ZYTV → 权限」里打开")
        }
        return true
    }

    fun onPause(act: Activity) {
        val s = session
        if (s != null && s.act === act) s.close()
    }

    private fun toast(ctx: Context, msg: String) =
        Toast.makeText(ctx.applicationContext, msg, Toast.LENGTH_LONG).show()

    /* ================================================================ 一次语音输入 */

    private class Session(val act: Activity) {
        private val main = Handler(Looper.getMainLooper())
        private val ctx: Context = act
        private fun dp(v: Int) = Ui.dp(ctx, v)

        private var phase = "listening"   // listening / partial / thinking / done / error / closed
        private var recognizer: SpeechRecognizer? = null
        private var retries = 0
        private var pending: VoiceIntent? = null
        private val anims = ArrayList<ValueAnimator>()

        private lateinit var layer: FrameLayout
        private lateinit var orb: View
        private lateinit var mic: MicView
        private lateinit var rings: List<View>
        private lateinit var stateLabel: TextView
        private lateinit var transcript: TextView
        private lateinit var card: LinearLayout
        private lateinit var cardTitle: TextView
        private lateinit var cardSub: TextView
        private lateinit var hints: LinearLayout
        private lateinit var footer: TextView

        fun open() {
            buildUi()
            (act.window.decorView as ViewGroup).addView(layer, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            duck(true)
            listen()
        }

        fun close() {
            if (phase == "closed") return
            phase = "closed"
            main.removeCallbacksAndMessages(null)
            anims.forEach { it.cancel() }
            runCatching { recognizer?.cancel() }
            runCatching { recognizer?.destroy() }
            recognizer = null
            (layer.parent as? ViewGroup)?.removeView(layer)
            duck(false)
            if (Voice.session === this) Voice.session = null
        }

        /** 界面开着时，所有按键都归语音：返回键关闭，语音键重新听，其它键吞掉（别让播放器快进） */
        fun onKey(e: KeyEvent): Boolean {
            if (e.action != KeyEvent.ACTION_DOWN || e.repeatCount != 0) return true
            when {
                e.keyCode == KeyEvent.KEYCODE_BACK || e.keyCode == KeyEvent.KEYCODE_ESCAPE -> close()
                Voice.isVoiceKey(e.keyCode) -> { retries = 0; pending = null; restart() }
                e.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || e.keyCode == KeyEvent.KEYCODE_ENTER -> {
                    // 「马上执行」阶段按确定：不等了，立刻执行
                    if (phase == "done") pending?.let { main.removeCallbacksAndMessages(null); execute(it) }
                }
            }
            return true
        }

        /* ---------------------------------------------------------- 识别 */

        private fun listen() {
            val r = recognizer ?: SpeechRecognizer.createSpeechRecognizer(act).also {
                it.setRecognitionListener(listener)
                recognizer = it
            }
            setPhase("listening", "")
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, act.packageName)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 700L)
            try {
                r.startListening(intent)
            } catch (e: Exception) {
                RunLog.w("voice", "语音识别启动失败", e)
                fail("语音识别启动失败：${e.message ?: e.javaClass.simpleName}", retry = false)
            }
        }

        private fun restart() {
            runCatching { recognizer?.cancel() }
            main.postDelayed({ if (phase != "closed") listen() }, 150)
        }

        private val listener = object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { if (phase == "listening") setPhase("listening", "") }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) { if (::mic.isInitialized) mic.level = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f) }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { if (phase == "partial" || phase == "listening") setPhase("thinking", transcript.text.toString()) }
            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onPartialResults(partial: Bundle?) {
                if (phase == "closed" || phase == "done") return
                val t = partial?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                if (t.isNotBlank()) setPhase("partial", t)
            }

            override fun onResults(results: Bundle?) {
                if (phase == "closed") return
                val all = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                val t = all.firstOrNull().orEmpty().trim()
                RunLog.i("voice", "识别结果：" + if (all.isEmpty()) "（空）" else all.joinToString(" | "))
                if (t.isEmpty()) fail("没听清，再说一次", retry = true) else understand(t)
            }

            override fun onError(error: Int) {
                RunLog.w("voice", "识别出错：代码 $error（阶段 $phase，已重试 $retries 次）")
                if (phase == "closed" || phase == "done") return
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> fail("没听清，再说一次", retry = true)
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> main.postDelayed({ if (phase != "closed") restart() }, 400)
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> fail("没有麦克风权限", retry = false)
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> fail("语音服务连不上网络，稍后再试", retry = false)
                    else -> fail("语音识别出错（代码 $error）。如果一直这样：先在电视上按一次语音键，同意索尼语音助手的隐私协议", retry = false)
                }
            }
        }

        private fun fail(msg: String, retry: Boolean) {
            setPhase("error", msg)
            if (retry && retries < 2) {
                retries++
                main.postDelayed({ if (phase == "error") restart() }, 1500)
            } else {
                main.postDelayed({ close() }, if (retry) 1800 else 4500)
            }
        }

        /* ---------------------------------------------------------- 理解 + 执行 */

        private fun understand(text: String) {
            setPhase("thinking", text)
            val playback = PlayerBridge.current?.status()?.takeIf { it.optBoolean("active") }
            val live = runCatching { Prefs(act).favorites().map { it.name } }.getOrDefault(emptyList())
            val intent = VoiceCommands.parse(text, playback, live)
            RunLog.i("voice", "理解「$text」→ " + if (intent == null) "听不懂" else "${intent.tool} ${intent.args} · ${intent.label}")
            if (intent == null) {
                fail("没听清，再说一次", retry = true)
                return
            }
            pending = intent
            cardTitle.text = intent.label
            cardSub.text = intent.sub
            setPhase("done", text)
            main.postDelayed({ if (phase == "done") execute(intent) }, 1300)
        }

        private fun execute(intent: VoiceIntent) {
            val appCtx = act.applicationContext
            close()
            val runner = Voice.exec
            if (runner == null) {
                Voice.toast(appCtx, "ZYTV 主界面还没准备好，稍后再试")
                return
            }
            val slow = intent.tool == "search_and_play" || intent.args.has("query") || intent.tool == "resume_history"
            if (slow) Voice.toast(appCtx, intent.label.removePrefix("▶ ").removePrefix("🔍 ") + "…")
            thread(name = "voice-exec") {
                val (ok, msg) = try {
                    runner(intent.tool, intent.args)
                } catch (e: Exception) {
                    RunLog.w("voice", "执行 ${intent.tool} 抛异常", e)
                    false to (e.message ?: "执行失败")
                }
                RunLog.log(if (ok) RunLog.I else RunLog.W, "voice", "执行 ${intent.tool} → ${if (ok) "成功" else "失败"}：$msg", null)
                main.post { Voice.toast(appCtx, if (ok) msg.ifEmpty { "好了" } else "没办成：$msg") }
            }
        }

        /** 听写时把视频音量压低，提高识别率；说完恢复。视频本身不暂停 */
        private fun duck(on: Boolean) {
            runCatching { PlayerBridge.current?.command("duck", JSONObject().put("on", on)) }
        }

        /* ---------------------------------------------------------- 界面 */

        private fun setPhase(p: String, text: String) {
            if (phase == "closed") return
            phase = p
            transcript.text = text
            val listening = p == "listening" || p == "partial"
            stateLabel.text = when (p) {
                "listening" -> "请说…"
                "partial" -> "正在听…"
                "thinking" -> "正在理解…"
                "done" -> "马上执行"
                else -> ""
            }
            (orb.background as GradientDrawable).setColor(when (p) { "error" -> Ui.SURFACE_HI; "done" -> Ui.OK; else -> Ui.ACCENT })
            mic.color = if (p == "error") Ui.TEXT_DIM else Ui.ON_ACCENT
            mic.invalidate()
            rings.forEach { it.visibility = if (listening && ValueAnimator.areAnimatorsEnabled()) View.VISIBLE else View.INVISIBLE }
            card.visibility = if (p == "done") View.VISIBLE else View.GONE
            hints.visibility = if (p == "listening" || p == "error") View.VISIBLE else View.GONE
            transcript.setTextColor(if (p == "error") Ui.TEXT_DIM else Ui.TEXT)
            footer.text = if (p == "done") "按确定立即执行 · 按返回键取消" else "说完自动执行 · 按返回键关闭 · 视频不会暂停"
        }

        private fun buildUi() {
            layer = FrameLayout(ctx).apply {
                setBackgroundColor(0xC8060609.toInt())
                isClickable = true
                isFocusable = true
                setOnClickListener { close() }
            }
            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(40), dp(80), dp(40), 0)
            }
            layer.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            val size = dp(88)
            val orbBox = FrameLayout(ctx).apply { clipChildren = false; clipToPadding = false }
            rings = (0..1).map { i ->
                View(ctx).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setStroke(dp(2), Ui.ACCENT)
                    }
                    orbBox.addView(this, FrameLayout.LayoutParams(size, size))
                    val a = ValueAnimator.ofFloat(0f, 1f).apply {
                        duration = 1600
                        startDelay = i * 800L
                        repeatCount = ValueAnimator.INFINITE
                        addUpdateListener { v ->
                            val f = v.animatedValue as Float
                            scaleX = 1f + f * 0.9f
                            scaleY = 1f + f * 0.9f
                            alpha = 0.55f * (1f - f)
                        }
                    }
                    anims += a
                    if (ValueAnimator.areAnimatorsEnabled()) a.start()
                }
            }
            orb = View(ctx).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Ui.ACCENT) } }
            orbBox.addView(orb, FrameLayout.LayoutParams(size, size))
            mic = MicView(ctx)
            orbBox.addView(mic, FrameLayout.LayoutParams(size, size))
            (col.parent as? ViewGroup)?.clipChildren = false
            col.clipChildren = false
            col.addView(orbBox, LinearLayout.LayoutParams(size, size))

            stateLabel = label(13f, Ui.TEXT_DIM).apply { setPadding(0, dp(20), 0, 0); letterSpacing = 0.08f }
            col.addView(stateLabel)
            transcript = label(32f, Ui.TEXT).apply {
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                minHeight = dp(44)
                setPadding(0, dp(14), 0, 0)
                maxLines = 3
            }
            col.addView(transcript, LinearLayout.LayoutParams(dp(760).coerceAtMost(ctx.resources.displayMetrics.widthPixels - dp(80)), ViewGroup.LayoutParams.WRAP_CONTENT))

            card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(14), dp(18), dp(14))
                background = GradientDrawable().apply {
                    cornerRadius = dp(Ui.R_CARD).toFloat()
                    setColor(Ui.SURFACE)
                    setStroke(dp(1), Ui.STROKE)
                }
                visibility = View.GONE
            }
            cardTitle = label(18f, Ui.TEXT).apply { setTypeface(typeface, android.graphics.Typeface.BOLD) }
            cardSub = label(12f, Ui.TEXT_DIM).apply { setPadding(0, dp(4), 0, 0) }
            card.addView(cardTitle)
            card.addView(cardSub)
            col.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(20)
            })

            hints = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, dp(22), 0, 0)
            }
            hints.addView(label(12f, Ui.TEXT_FAINT).apply { text = "试试说" })
            hints.addView(label(15f, 0xFFD4D4D8.toInt()).apply {
                text = if (PlayerBridge.current != null) "“快进三十秒”  ·  “换成英文字幕”  ·  “下一集”  ·  “播放繁花第三集”"
                else "“播放繁花第三集”  ·  “我想看沙丘”  ·  “打开媒体库”  ·  “继续看三体”"
                setPadding(0, dp(8), 0, 0)
                gravity = Gravity.CENTER
            })
            col.addView(hints)

            footer = label(12f, Ui.TEXT_FAINT)
            layer.addView(footer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(24) })
        }

        private fun label(sp: Float, color: Int) = TextView(ctx).apply {
            textSize = sp
            setTextColor(color)
            gravity = Gravity.CENTER_HORIZONTAL
        }
    }

    /** 麦克风图标：线条画的，跟着音量轻微放大 */
    private class MicView(ctx: Context) : View(ctx) {
        var color = Ui.ON_ACCENT
        var level = 0f
            set(v) { field = v; invalidate() }
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val r = RectF()

        override fun onDraw(c: Canvas) {
            val s = minOf(width, height) / 24f * 0.45f * (1f + level * 0.12f)
            val cx = width / 2f
            val cy = height / 2f
            p.color = color
            p.strokeWidth = 2f * s
            c.save()
            c.translate(cx - 12f * s, cy - 12f * s)
            r.set(9f * s, 3f * s, 15f * s, 14f * s)
            c.drawRoundRect(r, 3f * s, 3f * s, p)
            r.set(5f * s, 4f * s, 19f * s, 18f * s)
            c.drawArc(r, 0f, 180f, false, p)
            c.drawLine(12f * s, 18f * s, 12f * s, 21f * s, p)
            c.restore()
        }
    }
}

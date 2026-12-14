package com.dpadtv.client

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 夸克官网的扫码登录（网页版 pan.quark.cn 用的同一套）：
 *   1. getTokenForQrcodeLogin 拿 token → 二维码内容是 su.quark.cn 的确认页地址
 *   2. 轮询 getServiceTicketByQrcodeToken，用户在夸克 App 里点「确认登录」后返回 service_ticket
 *   3. 用 service_ticket 访问 account/info?st=…&lw=scan 等页面，收集 Set-Cookie 得到登录态（__puus / __pus）
 *
 * 流程参考 kongwufang/openlist-quark-scan 的公开实现，代码是重新写的。
 */
object QuarkQr {
    private const val CAS = "https://uop.quark.cn/cas/ajax"
    private const val CLIENT_ID = "532"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    class Expired : IOException("二维码已过期")

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private fun rid() = UUID.randomUUID().toString()

    private fun getJson(url: String): JSONObject {
        val req = Request.Builder().url(url).header("User-Agent", UA).header("Referer", "https://pan.quark.cn/").get().build()
        http.newCall(req).execute().use { res ->
            return runCatching { JSONObject(res.body?.string().orEmpty()) }.getOrNull()
                ?: throw IOException("夸克登录服务返回异常（HTTP ${res.code}）")
        }
    }

    /** 新的二维码 token */
    fun token(): String {
        val o = getJson("$CAS/getTokenForQrcodeLogin?client_id=$CLIENT_ID&v=1.2&request_id=${rid()}")
        return o.optJSONObject("data")?.optJSONObject("members")?.optString("token").orEmpty()
            .ifEmpty { throw IOException("拿不到登录二维码：${o.optString("message", "未知错误")}") }
    }

    /** 二维码内容：夸克 App 扫它（或在夸克 App 里打开它）就是「确认登录」页 */
    fun qrContent(token: String): String =
        "https://su.quark.cn/4_eMHBJ?token=$token&client_id=$CLIENT_ID&ssb=weblogin" +
            "&uc_param_str=&uc_biz_str=S:custom|OPT:SAREA@0|OPT:IMMERSIVE@1|OPT:BACK_BTN_STYLE@0"

    /** 已确认 → service_ticket；还没确认 → null；过期 → 抛 [Expired] */
    fun poll(token: String): String? {
        val o = getJson("$CAS/getServiceTicketByQrcodeToken?client_id=$CLIENT_ID&v=1.2&request_id=${rid()}&token=$token")
        val status = o.optInt("status")
        if (status == 2000000) {
            return o.optJSONObject("data")?.optJSONObject("members")?.optString("service_ticket")?.ifEmpty { null }
        }
        if (status == 50004002) throw Expired()
        return null
    }

    /** service_ticket 换登录态 Cookie（ticket 只能用一次） */
    fun exchange(ticket: String): String {
        val jar = LinkedHashMap<String, String>()
        fun collect(res: Response) {
            var r: Response? = res
            while (r != null) {
                r.headers("Set-Cookie").forEach { line ->
                    val kv = line.substringBefore(';')
                    val name = kv.substringBefore('=').trim()
                    val value = kv.substringAfter('=', "").trim()
                    if (name.isNotEmpty() && value.isNotEmpty()) jar[name] = value
                }
                r = r.priorResponse
            }
        }
        listOf(
            "https://uop.quark.cn/",
            "https://pan.quark.cn/",
            "https://pan.quark.cn/account/info?st=$ticket&lw=scan",
            "https://pan.quark.cn/account/user_login_method_info?fr=pc&platform=pc",
            "https://drive-pc.quark.cn/1/clouddrive/auth/pc/flush?pr=ucpro&fr=pc&uc_param_str=",
        ).forEach { url ->
            val b = Request.Builder().url(url).header("User-Agent", UA).header("Referer", "https://pan.quark.cn/")
            if (jar.isNotEmpty()) b.header("Cookie", jar.entries.joinToString("; ") { "${it.key}=${it.value}" })
            runCatching { http.newCall(b.get().build()).execute().use { collect(it) } }
        }
        if (!jar.containsKey("__puus") && !jar.containsKey("__pus")) throw IOException("确认登录后没拿到登录态，请重试")
        return jar.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }
}

/**
 * 夸克网盘登录页。
 *   · 电视：显示二维码，用手机夸克 App 扫码 → 在 App 里点确认
 *   · 手机：点「打开夸克 App 授权」直接跳到夸克 App 的确认页（同一部手机扫不了自己屏幕上的码），确认后回到 ZYTV 自动完成
 *   · 都不行时：「改用网页登录」内嵌夸克网页版（手机号验证码等方式）
 * 登录态之后存在 Prefs（手机 ⇄ 电视会同步）。
 */
class QuarkLoginActivity : Activity() {

    companion object {
        const val EXTRA_COOKIE = "cookie"
        const val EXTRA_NAME = "nickname"
        private const val QUARK_APP = "com.quark.browser"
        private const val PAGE = "https://pan.quark.cn/"
        /** 电脑版页面才有登录框；手机 UA 会被引去下载 App */
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    }

    private val handler = Handler(Looper.getMainLooper())
    private var isPhone = false
    @Volatile
    private var done = false
    @Volatile
    private var token = ""
    private var qrText = ""
    private var pollThread: Thread? = null

    private lateinit var qrView: ImageView
    private lateinit var status: TextView
    private var web: WebView? = null

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ui = (getSystemService(UI_MODE_SERVICE) as? android.app.UiModeManager)?.currentModeType
        val tv = ui == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
        isPhone = !tv && resources.configuration.smallestScreenWidthDp < 600
        showQr()
    }

    /* ------------------------------------------------------------ 扫码 / App 授权 */

    private fun showQr() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(if (isPhone) 36 else 28), dp(24), dp(24))
        }
        box.addView(TextView(this).apply {
            text = "登录夸克网盘"
            setTextColor(Ui.TEXT)
            textSize = 22f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
        })
        box.addView(TextView(this).apply {
            text = if (isPhone) {
                "点下面的按钮会打开夸克 App，在 App 里点「确认登录」，再回到 ZYTV 即可。\n也可以用另一台手机的夸克 App 扫这个二维码。"
            } else {
                "打开手机夸克 App → 扫一扫，扫下面的二维码，在手机上点「确认登录」"
            }
            setTextColor(Ui.TEXT_DIM)
            textSize = 14f
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.2f)
            setPadding(0, dp(10), 0, dp(14))
        })
        val qrSize = if (isPhone) dp(200) else (minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels) * 0.45f).toInt()
        qrView = ImageView(this).apply {
            setBackgroundColor(Color.WHITE)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        box.addView(qrView, LinearLayout.LayoutParams(qrSize, qrSize))
        status = TextView(this).apply {
            text = "正在获取二维码…"
            setTextColor(Ui.TEXT_FAINT)
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(6))
        }
        box.addView(status)
        if (isPhone) {
            box.addView(actionButton("打开夸克 App 授权", primary = true) { openQuarkApp() },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply { topMargin = dp(12) })
        }
        val webBtn = actionButton("改用网页登录（手机号验证码等）", primary = false) { showWeb() }
        box.addView(webBtn, LinearLayout.LayoutParams(
            if (isPhone) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply { topMargin = dp(10) })
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Ui.BG)
            isFillViewport = true
            addView(box)
        })
        if (!isPhone) webBtn.requestFocus()
        startPolling()
    }

    private fun actionButton(label: String, primary: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 15f
        gravity = Gravity.CENTER
        setPadding(dp(20), 0, dp(20), 0)
        setTextColor(if (primary) Ui.ON_ACCENT else Ui.TEXT)
        isClickable = true
        isFocusable = true
        // 手机点一下就生效；电视遥控器需要能拿焦点
        isFocusableInTouchMode = false
        val normal = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(if (primary) Ui.ACCENT else Ui.SURFACE_HI)
        }
        background = normal
        setOnFocusChangeListener { _, has ->
            (background as? GradientDrawable)?.setStroke(if (has) dp(3) else 0, Ui.FOCUS)
            scaleX = if (has) 1.04f else 1f
            scaleY = scaleX
        }
        setOnClickListener { onClick() }
    }

    /** 在夸克 App 里打开确认页（和扫码打开的是同一个页面） */
    private fun openQuarkApp() {
        if (qrText.isEmpty()) {
            Toast.makeText(this, "二维码还没准备好，稍等一下", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(qrText)).setPackage(QUARK_APP)
        try {
            startActivity(intent)
            status.text = "在夸克 App 里点「确认登录」后回到这里…"
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "没找到夸克 App，可以改用网页登录", Toast.LENGTH_LONG).show()
        }
    }

    private fun startPolling() {
        pollThread?.interrupt()
        pollThread = thread(isDaemon = true) {
            while (!done && !Thread.currentThread().isInterrupted) {
                try {
                    if (token.isEmpty()) {
                        val t = QuarkQr.token()
                        token = t
                        val content = QuarkQr.qrContent(t)
                        val bmp = qrBitmap(content, 480)
                        runOnUiThread {
                            qrText = content
                            if (bmp != null) qrView.setImageBitmap(bmp)
                            status.text = if (isPhone) "等待在夸克 App 里确认…" else "等待扫码确认…"
                        }
                    }
                    val ticket = QuarkQr.poll(token)
                    if (ticket != null) {
                        runOnUiThread { status.text = "已确认，正在登录…" }
                        val cookie = QuarkQr.exchange(ticket)
                        finishWithCookie(cookie)
                        return@thread
                    }
                } catch (e: QuarkQr.Expired) {
                    token = ""
                    runOnUiThread { status.text = "二维码过期了，正在刷新…" }
                    continue
                } catch (e: InterruptedException) {
                    return@thread
                } catch (e: Exception) {
                    runOnUiThread { status.text = "${e.message ?: "网络出错"}，几秒后重试…" }
                    try {
                        Thread.sleep(4_000)
                    } catch (_: InterruptedException) {
                        return@thread
                    }
                }
                try {
                    Thread.sleep(2_000)
                } catch (_: InterruptedException) {
                    return@thread
                }
            }
        }
    }

    private fun qrBitmap(text: String, size: Int): Bitmap? = runCatching {
        val m = com.google.zxing.qrcode.QRCodeWriter().encode(text, com.google.zxing.BarcodeFormat.QR_CODE, size, size)
        val px = IntArray(size * size)
        for (y in 0 until size) for (x in 0 until size) px[y * size + x] = if (m[x, y]) Color.BLACK else Color.WHITE
        Bitmap.createBitmap(px, size, size, Bitmap.Config.RGB_565)
    }.getOrNull()

    /** 拿到 Cookie → 确认账号有效 → 带回去 */
    private fun finishWithCookie(cookie: String) {
        val name = runCatching { QuarkApi({ cookie }, {}).nickname() }.getOrNull()
        runOnUiThread {
            if (done) return@runOnUiThread
            if (name == null) {
                status.text = "登录态无效，请重试"
                token = ""
                startPolling()
                return@runOnUiThread
            }
            done = true
            setResult(RESULT_OK, Intent().putExtra(EXTRA_COOKIE, cookie).putExtra(EXTRA_NAME, name))
            finish()
        }
    }

    /* ------------------------------------------------------------ 网页登录（备用） */

    @Volatile
    private var webChecking = false

    private val webPoll = object : Runnable {
        override fun run() {
            if (done || web == null) return
            tryWebCookie()
            handler.postDelayed(this, 2_000L)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showWeb() {
        pollThread?.interrupt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BG)
        }
        root.addView(TextView(this).apply {
            text = "在夸克网页版里登录（可用手机号验证码）· 返回键回到扫码"
            setTextColor(Ui.TEXT)
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(12), dp(16), dp(12))
        })
        // 清掉旧登录态，页面才会显示登录框
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().setAcceptCookie(true)
        val w = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString = DESKTOP_UA
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    tryWebCookie()
                }
            }
            webChromeClient = WebChromeClient()
            setInitialScale(if (isPhone) 40 else 60)
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
        root.addView(w, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        web = w
        w.loadUrl(PAGE)
        handler.postDelayed(webPoll, 2_000L)
    }

    private fun tryWebCookie() {
        if (done || webChecking) return
        val cookie = CookieManager.getInstance().getCookie(PAGE).orEmpty()
        if (!cookie.contains("__pus=") && !cookie.contains("__puus=")) return
        webChecking = true
        thread(isDaemon = true) {
            val name = runCatching { QuarkApi({ cookie }, {}).nickname() }.getOrNull()
            runOnUiThread {
                webChecking = false
                if (name != null && !done) {
                    done = true
                    CookieManager.getInstance().flush()
                    setResult(RESULT_OK, Intent().putExtra(EXTRA_COOKIE, cookie).putExtra(EXTRA_NAME, name))
                    finish()
                }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val w = web
        when {
            w != null && w.canGoBack() -> w.goBack()
            w != null -> {
                handler.removeCallbacks(webPoll)
                w.destroy()
                web = null
                showQr()
            }
            else -> super.onBackPressed()
        }
    }

    override fun onDestroy() {
        done = true
        pollThread?.interrupt()
        handler.removeCallbacks(webPoll)
        web?.destroy()
        super.onDestroy()
    }
}

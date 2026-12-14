package com.dpadtv.client

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.concurrent.thread

/**
 * 夸克网盘登录：内嵌夸克网页版（电脑版页面），页面上就是官方的登录二维码，
 * 用手机夸克 App 扫一下即可；也可以在页面里改用手机号登录。
 *
 * 不碰任何登录接口：等网页登录完成后，从 WebView 的 Cookie 里取出登录态，
 * 用「账号信息」接口确认有效后带回去。登录态之后存在 Prefs（手机 ⇄ 电视会同步）。
 */
class QuarkLoginActivity : Activity() {

    companion object {
        const val EXTRA_COOKIE = "cookie"
        const val EXTRA_NAME = "nickname"
        private const val PAGE = "https://pan.quark.cn/"
        /** 电脑版页面才有扫码登录；手机 UA 会被引去下载 App */
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    }

    private lateinit var web: WebView
    private lateinit var status: TextView
    private val handler = Handler(Looper.getMainLooper())
    @Volatile
    private var checking = false
    private var done = false

    private val poll = object : Runnable {
        override fun run() {
            if (done) return
            tryFinishWithCookie()
            handler.postDelayed(this, 2_000L)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BG)
        }
        status = TextView(this).apply {
            text = "用手机夸克 App 扫下面页面里的二维码登录（页面加载需要几秒）· 返回键取消"
            setTextColor(Ui.TEXT)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(24, 18, 24, 18)
        }
        root.addView(status)
        // 换账号 / 登录失效重新登录：先清掉旧的登录态，页面才会显示二维码
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().setAcceptCookie(true)
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString = DESKTOP_UA
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    tryFinishWithCookie()
                }
            }
            webChromeClient = WebChromeClient()
            setInitialScale(60)
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        root.addView(web, LinearLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        web.loadUrl(PAGE)
        handler.postDelayed(poll, 2_000L)
    }

    /** 页面上已经登录（Cookie 里有登录态）→ 后台确认一下账号有效，就带着 Cookie 返回 */
    private fun tryFinishWithCookie() {
        if (done || checking) return
        val cookie = CookieManager.getInstance().getCookie(PAGE).orEmpty()
        if (!cookie.contains("__pus=") && !cookie.contains("__puus=")) return
        checking = true
        thread(isDaemon = true) {
            val name = runCatching { QuarkApi({ cookie }, {}).nickname() }.getOrNull()
            runOnUiThread {
                checking = false
                if (name != null && !done) {
                    done = true
                    CookieManager.getInstance().flush()
                    status.text = "已登录：$name"
                    setResult(RESULT_OK, Intent().putExtra(EXTRA_COOKIE, cookie).putExtra(EXTRA_NAME, name))
                    finish()
                }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        done = true
        handler.removeCallbacks(poll)
        web.destroy()
        super.onDestroy()
    }
}

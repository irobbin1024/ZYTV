package com.zytv.client

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 应用内更新：从 GitHub Release 下载 APK → 交给系统安装器覆盖安装。
 *
 *   · 能覆盖安装的前提是签名一致：发布用的包和平时 install-tv.sh 装的是同一台 Mac、同一把调试签名打的
 *   · 安卓 8+ 要用户先允许 ZYTV「安装未知应用」（只需一次）
 *   · GitHub 在国内下载慢 / 断：直连失败再走一个公共加速前缀。包被篡改也装不上（签名对不上会被系统拒绝）
 */
object Updater {

    private val http = OkHttpClient.Builder().addInterceptor(RunLog.http("update"))
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /** 直连失败后依次尝试的加速前缀 */
    private val MIRRORS = listOf("", "https://ghfast.top/")

    private fun dir(ctx: Context) = File(ctx.cacheDir, "update").apply { mkdirs() }

    /** 启动时清掉上次留下的安装包 */
    fun cleanup(ctx: Context) {
        runCatching { dir(ctx).listFiles()?.forEach { it.delete() } }
    }

    fun canInstall(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || ctx.packageManager.canRequestPackageInstalls()

    /** 打开「允许安装未知应用」设置页（安卓 8+） */
    fun openInstallPermission(act: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            act.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + act.packageName)))
        } catch (e: Exception) {
            // 个别电视 ROM 没有这个页面：退到通用的安全设置
            runCatching { act.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
        }
    }

    /**
     * 阻塞下载（放后台线程）。[progress] 回调 (已下载, 总大小)；[cancelled] 返回 true 时中止。
     */
    fun download(
        ctx: Context,
        url: String,
        tag: String,
        expectedSize: Long,
        progress: (Long, Long) -> Unit,
        cancelled: () -> Boolean,
    ): File {
        val out = File(dir(ctx), "ZYTV-${tag.removePrefix("v")}.apk")
        var lastError: Exception? = null
        for (prefix in MIRRORS) {
            if (cancelled()) throw IOException("已取消")
            try {
                RunLog.i("update", "下载 $tag：" + RunLog.url(prefix + url))
                val req = Request.Builder().url(prefix + url).header("User-Agent", "ZYTV-Android").build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                    val body = resp.body ?: throw IOException("空响应")
                    val total = body.contentLength().takeIf { it > 0 } ?: expectedSize
                    out.outputStream().use { os ->
                        body.byteStream().use { input ->
                            val buf = ByteArray(64 * 1024)
                            var done = 0L
                            var lastTick = 0L
                            while (true) {
                                if (cancelled()) throw IOException("已取消")
                                val n = input.read(buf)
                                if (n < 0) break
                                os.write(buf, 0, n)
                                done += n
                                val now = System.currentTimeMillis()
                                if (now - lastTick > 200) {
                                    lastTick = now
                                    progress(done, total)
                                }
                            }
                            progress(done, total)
                            if (expectedSize > 0 && done != expectedSize) throw IOException("下载不完整（$done / $expectedSize）")
                        }
                    }
                }
                RunLog.i("update", "下载完成：${RunLog.size(out.length())}")
                return out
            } catch (e: Exception) {
                RunLog.w("update", "下载失败（${if (prefix.isEmpty()) "直连" else prefix}）：" + RunLog.brief(e))
                lastError = e
                out.delete()
                if (e.message == "已取消") throw e
            }
        }
        throw IOException("下载失败：" + (lastError?.message ?: "未知错误"), lastError)
    }

    /** 交给系统安装器（会弹出系统的「是否更新此应用」确认） */
    fun install(act: Activity, apk: File) {
        RunLog.i("update", "交给系统安装器：${apk.name} · ${RunLog.size(apk.length())}")
        RunLog.flushAsync()
        val installer = act.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(act.packageName)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("zytv.apk", 0, apk.length()).use { os ->
                apk.inputStream().use { it.copyTo(os, 256 * 1024) }
                session.fsync(os)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
            val pi = PendingIntent.getBroadcast(act, id, Intent(act, InstallReceiver::class.java), flags)
            session.commit(pi.intentSender)
        }
    }

    /** 安装结果：需要用户确认时拉起系统确认页；失败给个提示 */
    class InstallReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            RunLog.log(if (status == PackageInstaller.STATUS_FAILURE || status > PackageInstaller.STATUS_SUCCESS) RunLog.W else RunLog.I, "update",
                "安装结果：状态 $status " + intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty(), null)
            when (status) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(confirm) }
                }
                PackageInstaller.STATUS_SUCCESS -> Unit
                else -> {
                    val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                    val hint = if (msg.contains("signature", true) || msg.contains("INCOMPATIBLE", true)) {
                        "签名和已安装的不一致，需要先卸载旧版再装"
                    } else msg.ifEmpty { "安装失败" }
                    Toast.makeText(context, "更新失败：$hint", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}

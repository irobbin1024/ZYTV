package com.zytv.client

import android.app.Activity
import android.app.AlertDialog
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 应用内更新的交互（从 MainActivity 拆出来）：启动时的「发现新版本」提示、下载进度、交给系统安装器。
 * 没有 APK 附件或下载失败时，[onFallback] 退回扫码下载页。
 */
class UpdateFlow(
    private val act: Activity,
    private val prefs: Prefs,
    private val onFallback: () -> Unit,
) {
    private val scope = MainScope()

    private fun dp(v: Int) = Ui.dp(act, v)
    private fun toast(s: String) = Toast.makeText(act, s, Toast.LENGTH_SHORT).show()

    /** 回到前台时调用：刚去系统设置里允许了「安装未知应用」就接着装 */
    fun onResume() {
        if (!updateAfterPermission) return
        updateAfterPermission = false
        if (Updater.canInstall(act)) act.window.decorView.post { start() } else toast("还没允许安装未知应用，更新已取消")
    }

    /** 这次启动已经弹过更新提示（每次启动最多弹一次） */
    private var updatePrompted = false
    /** 去系统设置里允许「安装未知应用」了：回来后接着装 */
    var updateAfterPermission = false
    @Volatile
    private var updateCancelled = false

    fun prompt(tag: String) {
        if (updatePrompted || act.isFinishing) return
        if (!UpdateChecker.isNewer(tag, BuildConfig.VERSION_NAME)) return
        if (prefs.skippedUpdateTag == tag) return
        updatePrompted = true
        val notes = prefs.latestNotes.trim().ifEmpty { "（这个版本没有写更新说明）" }.let { if (it.length > 1200) it.take(1200) + "…" else it }
        val size = prefs.latestApkSize.takeIf { it > 0 }?.let { " · 安装包 %.1f MB".format(it / 1048576.0) }.orEmpty()
        AlertDialog.Builder(act)
            .setTitle("发现新版本 $tag")
            .setMessage("当前 ${BuildConfig.VERSION_NAME}$size\n\n$notes")
            .setPositiveButton("立即更新") { _, _ -> start() }
            .setNeutralButton("跳过这个版本") { _, _ ->
                prefs.skippedUpdateTag = tag
                toast("不再提醒 $tag（首页右上角仍可更新）")
            }
            .setNegativeButton("稍后", null)
            .show()
    }

    /** 下载最新 APK 并安装；没有 APK 附件时退回扫码下载 */
    fun start() {
        val url = prefs.latestApkUrl
        val tag = prefs.latestTag
        if (url.isEmpty() || tag.isEmpty()) {
            onFallback()
            return
        }
        if (!Updater.canInstall(act)) {
            AlertDialog.Builder(act)
                .setTitle("需要允许安装更新")
                .setMessage("第一次应用内更新，需要在接下来的系统页面里允许 ZYTV「安装未知应用」，然后按返回键回到 ZYTV，会自动继续。")
                .setPositiveButton("去允许") { _, _ ->
                    updateAfterPermission = true
                    Updater.openInstallPermission(act)
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        val bar = android.widget.ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            isIndeterminate = true
        }
        val label = TextView(act).apply {
            setTextColor(Ui.TEXT_DIM)
            setTextSize(14f)
            text = "正在连接 GitHub…"
            setPadding(0, dp(10), 0, 0)
        }
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), dp(4))
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(16)))
            addView(label)
        }
        updateCancelled = false
        val dlg = AlertDialog.Builder(act)
            .setTitle("下载 ZYTV $tag")
            .setView(box)
            .setCancelable(false)
            .setNegativeButton("取消") { _, _ -> updateCancelled = true }
            .show()
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    Updater.download(act, url, tag, prefs.latestApkSize, { done, total ->
                        act.runOnUiThread {
                            if (total > 0) {
                                bar.isIndeterminate = false
                                bar.progress = (done * 1000 / total).toInt()
                                label.text = "%.1f / %.1f MB".format(done / 1048576.0, total / 1048576.0)
                            } else {
                                label.text = "%.1f MB".format(done / 1048576.0)
                            }
                        }
                    }, { updateCancelled })
                }
            }
            runCatching { dlg.dismiss() }
            val apk = r.getOrNull()
            if (apk == null) {
                if (!updateCancelled) {
                    AlertDialog.Builder(act)
                        .setTitle("下载失败")
                        .setMessage((r.exceptionOrNull()?.message ?: "未知错误") + "\n\n可以稍后再试，或用手机扫码下载后用 U 盘安装。")
                        .setPositiveButton("重试") { _, _ -> start() }
                        .setNeutralButton("扫码下载") { _, _ -> onFallback() }
                        .setNegativeButton("取消", null)
                        .show()
                }
                return@launch
            }
            try {
                toast("下载完成，正在安装…")
                Updater.install(act, apk)
            } catch (e: Exception) {
                toast("安装失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }
}

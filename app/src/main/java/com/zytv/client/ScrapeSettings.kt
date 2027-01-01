package com.zytv.client

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast

/**
 * 资料刮削与在线字幕设置（从 MainActivity 拆出来）：媒体库和夸克网盘共用（本地 nfo → TMDB → 豆瓣）。
 * [onChanged] 在每次改完后调用，用来刷新设置页上的摘要。
 */
object ScrapeSettings {

    fun summary(act: Activity): String {
        MediaLibrary.initSettings(act)
        return if (MediaLibrary.tmdbKey.isEmpty()) "TMDB 未配置 · 本地 nfo + 豆瓣" else "TMDB 优先 · 豆瓣兜底"
    }

    fun show(act: Activity, hasServer: Boolean, onChanged: () -> Unit) {
        MediaLibrary.initSettings(act)
        val key = MediaLibrary.tmdbKey
        val rows = listOf(
            "TMDB API Key：" + if (key.isEmpty()) "未填写" else key.take(6) + "…" + key.takeLast(4),
            "TMDB 接口地址：" + MediaLibrary.tmdbApi,
            "TMDB 图片地址：" + MediaLibrary.tmdbImage,
            "▶ 测试 TMDB 连接（接口、密钥、图片）",
            "有 nfo 时联网补齐缺的海报 / 简介：" + if (MediaLibrary.fillMissing) "开" else "关",
            "在线字幕 OpenSubtitles API Key：" + MediaLibrary.osKey.let { if (it.isEmpty()) "未填写" else it.take(4) + "…" + it.takeLast(3) },
            "在线字幕语言：" + MediaLibrary.osLangs,
            "豆瓣兜底：" + if (hasServer) "走 LibreTV 服务器代理" else "没配置服务器，不可用",
            "清空海报 / 背景图缓存",
        )
        fun back() {
            onChanged()
            show(act, hasServer, onChanged)
        }
        fun edit(title: String, value: String, hint: String, onSet: (String) -> Unit) {
            // 电视：用自带键盘（不弹系统输入法），长 Key 可以用手机扫码粘贴
            if (TvPrompt.isTv(act)) {
                TvPrompt.show(act, title, value, hint, url = true, onCancel = { back() }) { v -> onSet(v.trim()); back() }
                return
            }
            val et = EditText(act).apply {
                setText(value)
                setSelection(value.length)
                setHint(hint)
                setSingleLine(true)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            }
            val pad = Ui.dp(act, 20)
            AlertDialog.Builder(act)
                .setTitle(title)
                .setView(FrameLayout(act).apply { setPadding(pad, Ui.dp(act, 8), pad, 0); addView(et) })
                .setPositiveButton("确定") { _, _ -> onSet(et.text.toString()); back() }
                .setNegativeButton("取消") { _, _ -> back() }
                .show()
        }
        AlertDialog.Builder(act)
            .setTitle("资料刮削与在线字幕（媒体库 / 夸克网盘）")
            .setItems(rows.toTypedArray()) { _, which ->
                when (which) {
                    0 -> edit("TMDB API Key（v3 Key 或 v4 读取令牌）", MediaLibrary.tmdbKey, "themoviedb.org → 设置 → API") { MediaLibrary.tmdbKey = it }
                    1 -> edit("TMDB 接口地址（国内可填反代）", MediaLibrary.tmdbApi, "https://api.themoviedb.org/3") { MediaLibrary.tmdbApi = it }
                    2 -> edit("TMDB 图片地址（国内可填反代）", MediaLibrary.tmdbImage, "https://image.tmdb.org/t/p") {
                        MediaLibrary.tmdbImage = it
                        LibImages.clearDisk()
                    }
                    3 -> testTmdb(act) { show(act, hasServer, onChanged) }
                    4 -> { MediaLibrary.fillMissing = !MediaLibrary.fillMissing; back() }
                    5 -> edit("OpenSubtitles API Key（opensubtitles.com → API consumers 免费申请）", MediaLibrary.osKey, "") { MediaLibrary.osKey = it }
                    6 -> edit("在线字幕语言（逗号分隔，按优先级）", MediaLibrary.osLangs, "zh-cn,zh-tw,en") { MediaLibrary.osLangs = it }
                    7 -> back()
                    else -> {
                        LibImages.clearDisk()
                        Toast.makeText(act, "已清空", Toast.LENGTH_SHORT).show()
                        back()
                    }
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 测试 TMDB 连接：先显示「正在测试」，测完换成结果；[onDone] 回到设置弹窗 */
    private fun testTmdb(act: Activity, onDone: () -> Unit) {
        val waiting = AlertDialog.Builder(act)
            .setTitle("测试 TMDB 连接")
            .setMessage("正在测试接口和图片地址…（最多约 30 秒）")
            .setCancelable(false)
            .show()
        kotlin.concurrent.thread(name = "tmdb-test") {
            val checks = MediaLibrary.testTmdb()
            act.runOnUiThread {
                runCatching { waiting.dismiss() }
                if (act.isFinishing) return@runOnUiThread
                val allOk = checks.all { it.ok }
                val text = checks.joinToString("\n\n") { (if (it.ok) "✓ " else "✗ ") + it.text } +
                    "\n\n接口：" + MediaLibrary.tmdbApi + "\n图片：" + MediaLibrary.tmdbImage
                AlertDialog.Builder(act)
                    .setTitle(if (allOk) "TMDB 连接正常" else "TMDB 连接有问题")
                    .setMessage(text)
                    .setPositiveButton("好的") { _, _ -> onDone() }
                    .setNeutralButton("再测一次") { _, _ -> testTmdb(act, onDone) }
                    .setOnCancelListener { onDone() }
                    .show()
            }
        }
    }
}

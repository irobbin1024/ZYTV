package com.zytv.client

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Process
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 闪退记录：方便事后分析原因、对症修复。
 *
 *   · 程序异常（Java / Kotlin）：未捕获异常当场写一份报告（现场 + 最近操作 + 完整调用栈）
 *   · 原生崩溃（解码器 / 系统库）、卡死（ANR）、前台被系统杀掉（内存不够）：进程当场就没了，写不了；
 *     下次启动时向系统查「上次为什么退出」（Android 11+ 的 ApplicationExitInfo），配上上次进程留下的现场补一份
 *   · 每份报告末尾附系统 logcat 的 crash 缓冲区和最近的日志（只有本应用自己的）
 *
 * 报告存在 /sdcard/Android/data/com.zytv.client/files/crash/（拿不到外部目录时退回应用私有目录），
 * 最多留 [MAX_REPORTS] 份。Mac 上运行 `bash tools/tv-crash.sh` 拉到工程的 crash-logs/ 里。
 *
 * 「现场」和「最近操作」每次变化都异步存进 SharedPreferences：原生崩溃时 Java 层来不及写，
 * 下次启动靠它知道当时在播什么。
 */
object CrashLog {
    private const val MAX_REPORTS = 10
    private const val MAX_CRUMBS = 40
    private const val LOGCAT_LIMIT = 400_000

    @Volatile
    private var installed = false
    private var appCtx: Context? = null
    private var sp: SharedPreferences? = null

    private val context = LinkedHashMap<String, String>()
    private val crumbs = ArrayDeque<String>()

    /** 上一次进程留下的现场 / 最近操作（启动时读出来，补写原生崩溃报告用） */
    private var prevContext = ""
    private var prevCrumbs = ""
    private var prevVersion = ""

    private val stampFmt get() = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
    private val timeFmt get() = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    private val clockFmt get() = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    /** 幂等：主界面和播放页（进程被回收后直接恢复到播放页）都调一次 */
    fun install(ctx: Context) {
        if (installed) return
        synchronized(this) {
            if (installed) return
            installed = true
            val app = ctx.applicationContext
            appCtx = app
            RunLog.init(app)
            val prefs = app.getSharedPreferences("crashlog", Context.MODE_PRIVATE)
            sp = prefs
            prevContext = prefs.getString("ctx", "").orEmpty()
            prevCrumbs = prefs.getString("crumbs", "").orEmpty()
            prevVersion = prefs.getString("ver", "").orEmpty()
            prefs.edit().putString("ctx", "").putString("crumbs", "").putString("ver", versionLine()).apply()
            if (prefs.getLong("exit_checked", 0L) == 0L) {
                // 第一次装上记录功能：以前的退出记录不算
                prefs.edit().putLong("exit_checked", System.currentTimeMillis()).apply()
            }
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                runCatching { RunLog.e("crash", "未捕获异常（线程 ${thread.name}），程序即将退出", error) }
                runCatching { writeJavaCrash(thread, error) }
                runCatching { RunLog.flushSync() }
                if (previous != null) {
                    previous.uncaughtException(thread, error)
                } else {
                    Process.killProcess(Process.myPid())
                    kotlin.system.exitProcess(10)
                }
            }
        }
    }

    /* ------------------------------------------------------------ 现场 / 最近操作 */

    /** 记一条「最近操作」：打开了什么、播放器状态、出过什么错 */
    fun breadcrumb(msg: String) {
        RunLog.i("op", msg)
        synchronized(this) {
            crumbs.addLast(clockFmt.format(Date()) + "  " + msg.take(300))
            while (crumbs.size > MAX_CRUMBS) crumbs.removeFirst()
        }
        persist()
    }

    /** 更新现场（正在播的片名、地址、解码器、分辨率、进度……）；value 为空则删掉这一项 */
    fun setContext(key: String, value: String?) {
        // 「进度」每 10 秒刷一次，太吵，不进运行日志（播放器自己会记关键节点）
        if (key != "进度") RunLog.d("ctx", if (value.isNullOrEmpty()) "$key：（清除）" else "$key：${value.take(300)}")
        synchronized(this) {
            if (value.isNullOrEmpty()) context.remove(key) else context[key] = value.take(500)
        }
        persist()
    }

    fun clearContext(prefix: String) {
        synchronized(this) { context.keys.removeAll { it.startsWith(prefix) } }
        persist()
    }

    private fun contextText(): String = synchronized(this) {
        context.entries.joinToString("\n") { "${it.key}：${it.value}" }
    }

    private fun crumbsText(): String = synchronized(this) { crumbs.joinToString("\n") }

    private fun persist() {
        sp?.edit()?.putString("ctx", contextText())?.putString("crumbs", crumbsText())?.apply()
    }

    /* ------------------------------------------------------------ 报告 */

    fun dir(ctx: Context): File {
        val d = ctx.getExternalFilesDir("crash") ?: File(ctx.filesDir, "crash")
        d.mkdirs()
        return d
    }

    /** 全部报告，新的在前 */
    fun reports(ctx: Context): List<File> =
        dir(ctx).listFiles { f -> f.isFile && f.name.startsWith("crash-") && f.name.endsWith(".txt") }
            ?.sortedByDescending { it.name }.orEmpty()

    fun clear(ctx: Context) {
        reports(ctx).forEach { it.delete() }
    }

    /** 报告的一行摘要：时间 · 类型 · 当时在播什么 */
    fun summary(file: File): String {
        val head = runCatching { file.bufferedReader().use { r -> List(40) { r.readLine() ?: "" } } }.getOrDefault(emptyList())
        fun field(name: String) = head.firstOrNull { it.startsWith("$name：") }?.substringAfter("：").orEmpty()
        val time = field("时间").substringAfter(' ').ifEmpty { file.name }
        val kind = field("类型").substringBefore('（').ifEmpty { "闪退" }
        val what = field("片名").ifEmpty { field("页面") }
        val day = field("时间").substringBefore(' ').drop(5)
        return listOf("$day $time", kind, what).filter { it.isNotBlank() }.joinToString("  ·  ")
    }

    private fun versionLine(): String =
        "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})" + if (BuildConfig.DEBUG) " debug" else ""

    private fun header(kind: String, whenMs: Long, ctxText: String, crumbText: String, version: String): String {
        val rt = Runtime.getRuntime()
        val mb = { b: Long -> b / 1024 / 1024 }
        return buildString {
            append("ZYTV 闪退记录\n")
            append("类型：").append(kind).append('\n')
            append("时间：").append(timeFmt.format(Date(whenMs))).append('\n')
            append("版本：").append(version.ifEmpty { versionLine() }).append('\n')
            append("设备：").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" · Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")")
                .append(" · ").append(Build.SUPPORTED_ABIS.joinToString("/")).append('\n')
            append("内存：Java 堆上限 ").append(mb(rt.maxMemory())).append(" MB\n")
            append("\n—— 现场 ——\n").append(ctxText.ifEmpty { "（无）" }).append('\n')
            append("\n—— 最近操作 ——\n").append(crumbText.ifEmpty { "（无）" }).append('\n')
        }
    }

    private fun writeJavaCrash(thread: Thread, error: Throwable) {
        val ctx = appCtx ?: return
        val now = System.currentTimeMillis()
        val rt = Runtime.getRuntime()
        val sw = StringWriter()
        error.printStackTrace(PrintWriter(sw))
        val text = header("程序异常（Java / Kotlin）", now, contextText(), crumbsText(), versionLine()) +
            "\n—— 异常 ——\n" +
            "线程：${thread.name}\n" +
            "已用内存：${(rt.totalMemory() - rt.freeMemory()) / 1024 / 1024} MB / ${rt.maxMemory() / 1024 / 1024} MB\n\n" +
            sw.toString() +
            "\n—— 运行日志（闪退前最后 300 行，完整的在 files/logs/）——\n" + RunLog.recent(300) + "\n"
        val file = File(dir(ctx), "crash-${stampFmt.format(Date(now))}.txt")
        file.writeText(text)
        // 同步写：进程马上就没了。下次启动给这份报告补上系统退出原因和 logcat
        sp?.edit()?.putString("pending", file.name)?.putLong("pending_at", now)?.commit()
    }

    /**
     * 启动时调用（后台线程）：补写上次进程的原生崩溃 / ANR / 被杀报告，给刚写的 Java 报告附上 logcat。
     * 返回这次新发现的报告（新的在前），主界面据此弹「上次闪退了」。
     */
    fun collect(ctx: Context): List<File> {
        install(ctx)
        val prefs = sp ?: return emptyList()
        val found = ArrayList<File>()
        val pendingName = prefs.getString("pending", "").orEmpty()
        val pendingAt = prefs.getLong("pending_at", 0L)
        val pendingFile = if (pendingName.isNotEmpty()) File(dir(ctx), pendingName).takeIf { it.exists() } else null
        val lastChecked = prefs.getLong("exit_checked", System.currentTimeMillis())
        var javaExitInfo = ""

        if (Build.VERSION.SDK_INT >= 30) {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val exits = runCatching { am?.getHistoricalProcessExitReasons(ctx.packageName, 0, 10) }.getOrNull().orEmpty()
            for (info in exits.filter { it.timestamp > lastChecked }.sortedBy { it.timestamp }) {
                val foreground = info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
                val kind = when (info.reason) {
                    ApplicationExitInfo.REASON_CRASH -> "程序异常（Java / Kotlin）"
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生崩溃（解码器 / 系统库 / 原生代码）"
                    ApplicationExitInfo.REASON_ANR -> "卡死无响应（ANR）"
                    ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "启动失败"
                    ApplicationExitInfo.REASON_LOW_MEMORY -> if (foreground) "前台被系统杀掉（内存不足）" else null
                    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> if (foreground) "前台被系统杀掉（资源占用过高）" else null
                    ApplicationExitInfo.REASON_SIGNALED -> if (foreground) "前台被系统信号终止（signal ${info.status}）" else null
                    else -> null
                } ?: continue
                val exitText = buildString {
                    append("\n—— 系统记录的退出原因 ——\n")
                    append(kind).append('\n')
                    append("时间：").append(timeFmt.format(Date(info.timestamp))).append('\n')
                    append("描述：").append(info.description ?: "（无）").append('\n')
                    append("状态码：").append(info.status).append("  ·  前台：").append(if (foreground) "是" else "否").append('\n')
                    append("进程内存 PSS：").append(info.pss / 1024).append(" MB  ·  RSS：").append(info.rss / 1024).append(" MB\n")
                    if (info.reason == ApplicationExitInfo.REASON_ANR) {
                        // ANR 的线程堆栈是文本，最有用；原生崩溃的 tombstone 是二进制，靠下面的 logcat crash 缓冲区
                        val trace = runCatching {
                            info.traceInputStream?.use { s -> String(s.readBytes().take(256_000).toByteArray()) }
                        }.getOrNull()
                        if (!trace.isNullOrEmpty()) append("\n—— ANR 线程堆栈 ——\n").append(trace).append('\n')
                    }
                }
                if (info.reason == ApplicationExitInfo.REASON_CRASH && pendingFile != null &&
                    kotlin.math.abs(info.timestamp - pendingAt) < 60_000L
                ) {
                    javaExitInfo = exitText
                    continue
                }
                val file = File(dir(ctx), "crash-${stampFmt.format(Date(info.timestamp))}-${info.reason}.txt")
                if (file.exists()) continue
                val tail = RunLog.previousTailBlocking()
                file.writeText(header(kind, info.timestamp, prevContext, prevCrumbs, prevVersion) + exitText +
                    if (tail.isNotEmpty()) "\n—— 运行日志（上次进程最后 400 行）——\n$tail\n" else "")
                found += file
            }
        }
        if (pendingFile != null) {
            if (javaExitInfo.isNotEmpty()) runCatching { pendingFile.appendText(javaExitInfo) }
            found += pendingFile
        }
        // 新报告都附上 logcat（只含本应用自己的日志；系统 crash 缓冲区里有原生崩溃的回溯）
        if (found.isNotEmpty()) {
            val logs = logcat()
            found.forEach { f -> runCatching { f.appendText(logs) } }
        }
        prefs.edit()
            .putLong("exit_checked", System.currentTimeMillis())
            .remove("pending").remove("pending_at")
            .apply()
        // 只留最近 MAX_REPORTS 份
        reports(ctx).drop(MAX_REPORTS).forEach { it.delete() }
        return found.distinct().sortedByDescending { it.name }
    }

    private fun logcat(): String {
        fun run(vararg args: String): String = runCatching {
            val p = ProcessBuilder(*args).redirectErrorStream(true).start()
            val out = StringBuilder()
            val reader = Thread {
                runCatching {
                    p.inputStream.bufferedReader().use { r ->
                        while (out.length < LOGCAT_LIMIT) {
                            val line = r.readLine() ?: break
                            out.append(line).append('\n')
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
            if (!p.waitFor(4, TimeUnit.SECONDS)) p.destroy()
            reader.join(1_000L)
            out.toString()
        }.getOrDefault("")
        val crash = run("logcat", "-d", "-b", "crash", "-v", "threadtime")
        val main = run("logcat", "-d", "-t", "600", "-v", "threadtime")
        return "\n—— logcat crash 缓冲区 ——\n" + crash.ifBlank { "（空）\n" } +
            "\n—— logcat 最近 600 行 ——\n" + main.ifBlank { "（空）\n" }
    }
}

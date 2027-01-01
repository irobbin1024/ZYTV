package com.zytv.client

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.io.StringWriter
import java.io.Writer
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 运行日志：平时就一直在记，方便事后分析「卡、播不了、加载失败、闪退」这类问题。
 *
 *   · 同时写 logcat（tag = ZYTV，`adb logcat -s ZYTV` 就能实时看）和文件
 *   · 文件在 /sdcard/Android/data/com.zytv.client/files/logs/（拿不到外部目录时退回应用私有目录），
 *     每次启动一个新文件 run-<时间>.log，单个超过 [FILE_MAX] 就切一个新的，最多留 [KEEP_FILES] 个
 *   · Mac 上 `bash tools/tv-logs.sh` 拉回来；开了 MCP 的话，AI 助手用 get_logs 工具直接读
 *   · 闪退报告末尾会附上闪退前最后几百行
 *
 * 自动记录的：启动环境（版本 / 设备 / 内存 / 网络）、页面切换、内存紧张、网络变化、
 * 主线程卡顿（超过 [STALL_MS] 记下主线程当时的调用栈）、定时的内存快照、
 * 所有 OkHttp 请求（地址里的口令 / Key 会打码）。播放器、MCP、语音、媒体库扫描等在各自的代码里打点。
 *
 * 分类（第二列）：app 启动 / 环境 · page 页面 · op 用户操作（原来的「最近操作」）· ctx 现场变化 ·
 * net 网络请求 · player 播放器 · lib 媒体库 · hongguo / bili / quark 各片源 · mcp · voice · remote 手机遥控 ·
 * update 更新 · perf 卡顿 / 内存 · crash 闪退
 */
object RunLog {
    private const val TAG = "ZYTV"
    private const val FILE_MAX = 2_000_000L
    private const val KEEP_FILES = 8
    private const val RECENT_MAX = 3000
    private const val STALL_MS = 2500L
    private const val HEARTBEAT_MIN = 5L

    const val D = 'D'
    const val I = 'I'
    const val W = 'W'
    const val E = 'E'

    @Volatile
    private var inited = false
    private var appCtx: Context? = null
    private var dir: File? = null

    /** 写文件、定时任务都在这一个低优先级线程上，调用方不阻塞 */
    private val exec: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "zytv-runlog").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }

    /* 下面几个只在 exec 线程上读写 */
    private var writer: Writer? = null
    private var file: File? = null
    private var fileBytes = 0L
    private var flushScheduled = false

    /** 本进程最近的日志（MCP 读、闪退报告附上） */
    private val recent = ArrayDeque<String>()

    /** 上一次进程最后的日志（原生崩溃 / 被杀时 Java 层来不及写报告，下次启动附进报告） */
    @Volatile
    var previousTail: String = ""
        private set

    private val lineFmt get() = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private val fileFmt get() = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)

    /* ------------------------------------------------------------ 打日志 */

    fun d(cat: String, msg: String) = log(D, cat, msg, null)
    fun i(cat: String, msg: String) = log(I, cat, msg, null)
    fun w(cat: String, msg: String, err: Throwable? = null) = log(W, cat, msg, err)
    fun e(cat: String, msg: String, err: Throwable? = null) = log(E, cat, msg, err)

    fun log(level: Char, cat: String, msg: String, err: Throwable?) {
        val text = redact(msg) + if (err != null) "\n" + stack(err) else ""
        val thread = Thread.currentThread().name.let { if (it == "main") "main" else it.take(18) }
        val line = lineFmt.format(Date()) + " " + level + " " + cat.padEnd(7) + " [" + thread + "] " + text
        runCatching {
            Log.println(when (level) { D -> Log.DEBUG; W -> Log.WARN; E -> Log.ERROR; else -> Log.INFO }, TAG, "[$cat] $text")
        }
        synchronized(recent) {
            recent.addLast(line)
            while (recent.size > RECENT_MAX) recent.removeFirst()
        }
        runCatching { exec.execute { append(line, level == E) } }
    }

    /** 异常的完整调用栈（含 cause 链），最多 60 行 */
    fun stack(err: Throwable): String {
        val sw = StringWriter()
        err.printStackTrace(PrintWriter(sw))
        return sw.toString().lineSequence().take(60).joinToString("\n").trimEnd()
    }

    /** 一行说明异常：类名 + 消息，沿着 cause 链 */
    fun brief(err: Throwable): String =
        generateSequence(err) { it.cause }.take(4)
            .joinToString(" ← ") { it.javaClass.simpleName + (it.message?.let { m -> ": " + m.take(160) } ?: "") }

    /* ------------------------------------------------------------ 打码 */

    private val SECRET_PARAM = Regex(
        "(?i)([?&;](?:t|token|key|api_key|apikey|access_token|refresh_token|auth|authorization|sign|signature|" +
            "password|passwd|pwd|pass|session|sessionid|sid|cookie|ticket|kps|sign_?t|__pus|__puus)=)[^&#\\s\"']+",
    )
    private val BEARER = Regex("(?i)(bearer\\s+)[A-Za-z0-9._\\-+/=]{6,}")
    private val USERINFO = Regex("(?i)((?:smb|ftp|ftps|sftp|webdav|davs?|https?)://[^/@\\s:]+:)[^@/\\s]+@")
    private val JSON_SECRET = Regex("(?i)(\"(?:token|password|pwd|apiKey|api_key|cookie|authorization|tmdbKey|osKey)\"\\s*:\\s*\")[^\"]*\"")

    /** 把口令、Key、Cookie、地址里的密码换成 *** */
    fun redact(s: String): String {
        if (s.isEmpty()) return s
        var r = SECRET_PARAM.replace(s, "$1***")
        r = BEARER.replace(r, "$1***")
        r = USERINFO.replace(r, "$1***@")
        r = JSON_SECRET.replace(r, "$1***\"")
        return r
    }

    /** 日志里的地址：打码 + 截短（片源地址、直链常常很长） */
    fun url(u: String?): String {
        if (u.isNullOrEmpty()) return "（空）"
        val r = redact(u)
        return if (r.length <= 200) r else r.take(150) + "…" + r.takeLast(40)
    }

    fun size(bytes: Long): String = when {
        bytes < 0 -> "?"
        bytes < 1024 -> "${bytes}B"
        bytes < 1024 * 1024 -> "${bytes / 1024}KB"
        else -> String.format(Locale.US, "%.1fMB", bytes / 1048576.0)
    }

    /* ------------------------------------------------------------ 初始化 */

    /** 幂等；由 [CrashLog.install] 调用，所以任何页面先启动都会装上 */
    fun init(ctx: Context) {
        if (inited) return
        synchronized(this) {
            if (inited) return
            inited = true
        }
        val app = ctx.applicationContext
        appCtx = app
        val d = (runCatching { app.getExternalFilesDir("logs") }.getOrNull() ?: File(app.filesDir, "logs")).apply { mkdirs() }
        dir = d
        exec.execute {
            previousTail = runCatching { tailOfNewest(d, 400) }.getOrDefault("")
            openNewFile()
        }
        i("app", sessionHeader(app))
        (app as? Application)?.let { hookLifecycle(it) }
        runCatching { hookNetwork(app) }.onFailure { w("app", "监听网络变化失败：" + brief(it)) }
        startStallWatch()
        exec.scheduleWithFixedDelay({ runCatching { heartbeat() } }, HEARTBEAT_MIN, HEARTBEAT_MIN, TimeUnit.MINUTES)
    }

    private fun sessionHeader(ctx: Context): String {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo().also { runCatching { am?.getMemoryInfo(it) } }
        val dm = ctx.resources.displayMetrics
        val prefs = runCatching { Prefs(ctx) }.getOrNull()
        return buildString {
            append("========== ZYTV 启动 ==========\n")
            append("版本：").append(BuildConfig.VERSION_NAME).append(" (").append(BuildConfig.VERSION_CODE).append(")")
                .append(if (BuildConfig.DEBUG) " debug" else "").append(if (BuildConfig.TEST_BUILD) " 测试版" else "").append('\n')
            append("设备：").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append(" · ").append(Build.DEVICE)
                .append(" · Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")")
                .append(" · ").append(Build.SUPPORTED_ABIS.joinToString("/")).append(" · 芯片 ").append(Build.HARDWARE).append('\n')
            append("内存：总 ").append(mi.totalMem / 1048576).append("MB · 可用 ").append(mi.availMem / 1048576)
                .append("MB · 低内存线 ").append(mi.threshold / 1048576).append("MB · Java 堆上限 ")
                .append(Runtime.getRuntime().maxMemory() / 1048576).append("MB · 大堆 ").append(am?.largeMemoryClass ?: 0).append("MB\n")
            append("屏幕：").append(dm.widthPixels).append('×').append(dm.heightPixels).append(" · density ").append(dm.density)
                .append(" · 模式 ").append(if (runCatching { Ui.isPhoneMode(ctx) }.getOrDefault(false)) "手机" else "电视").append('\n')
            append("网络：").append(networkLine(ctx)).append(" · 本机 IP ").append(localIp()).append('\n')
            append("地区：").append(Locale.getDefault()).append(" · 时区 ").append(java.util.TimeZone.getDefault().id).append('\n')
            if (prefs != null) {
                append("配置：服务器 ").append(if (prefs.serverUrl.isEmpty()) "未配置" else url(prefs.serverUrl))
                    .append(" · 解码 ").append(when (prefs.decodeMode) { 1 -> "软解"; 2 -> "硬解"; else -> "自动" })
                    .append(" · MCP ").append(if (prefs.mcpEnabled) "开" else "关").append('\n')
            }
            append("进程：pid ").append(Process.myPid())
        }
    }

    private fun networkLine(ctx: Context): String = runCatching {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "无网络"
        transport(caps) + if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) "（已联网）" else "（未验证）"
    }.getOrDefault("未知")

    private fun transport(caps: NetworkCapabilities): String = when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "有线"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动网络"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
        else -> "其他"
    }

    private fun localIp(): String = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress }?.hostAddress
    }.getOrNull() ?: "?"

    /* ------------------------------------------------------------ 页面 / 内存 / 网络 */

    @Volatile
    private var resumed = 0
    @Volatile
    private var topActivity = ""

    private fun hookLifecycle(app: Application) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, saved: Bundle?) {
                i("page", "创建 ${a.javaClass.simpleName}" + (if (saved != null) "（系统回收后恢复）" else "") + extras(a))
            }
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {
                resumed++
                topActivity = a.javaClass.simpleName
                d("page", "前台 $topActivity")
            }
            override fun onActivityPaused(a: Activity) {
                resumed = (resumed - 1).coerceAtLeast(0)
                d("page", "离开 ${a.javaClass.simpleName}")
            }
            override fun onActivityStopped(a: Activity) {
                if (resumed == 0) {
                    i("page", "ZYTV 进入后台（" + a.javaClass.simpleName + "）" + memLine())
                    flushAsync()
                }
            }
            override fun onActivitySaveInstanceState(a: Activity, out: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {
                i("page", "销毁 ${a.javaClass.simpleName}" +
                    if (a.isChangingConfigurations) "（配置变化，会重建）" else if (a.isFinishing) "" else "（系统回收）")
            }
        })
        app.registerComponentCallbacks(object : ComponentCallbacks2 {
            override fun onTrimMemory(level: Int) {
                val name = when (level) {
                    ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> "运行中 · 内存偏紧"
                    ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> "运行中 · 内存很紧"
                    ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> "运行中 · 内存告急（随时可能被杀）"
                    ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> "界面已隐藏"
                    ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> "后台 · 进入可回收列表"
                    ComponentCallbacks2.TRIM_MEMORY_MODERATE -> "后台 · 排在回收列表中间"
                    ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> "后台 · 下一个就被回收"
                    else -> "level $level"
                }
                log(if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW && level < ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) W else I,
                    "perf", "系统要求释放内存：$name" + memLine(), null)
            }
            override fun onLowMemory() = w("perf", "系统内存不足（onLowMemory）" + memLine())
            override fun onConfigurationChanged(c: Configuration) = d("app", "系统配置变化：" + c.toString().take(200))
        })
    }

    /** 启动页面时带了哪些参数（只记键和短值；地址会打码截短） */
    private fun extras(a: Activity): String {
        val b = a.intent?.extras ?: return ""
        val parts = runCatching {
            b.keySet().sorted().take(16).map { k ->
                @Suppress("DEPRECATION")
                val v = b.get(k)
                val s = when (v) {
                    null -> "null"
                    is Collection<*> -> "[${v.size} 项] " + v.firstOrNull()?.toString()?.let { url(it).take(80) }.orEmpty()
                    is Array<*> -> "[${v.size} 项]"
                    else -> url(v.toString()).take(100)
                }
                "$k=$s"
            }
        }.getOrDefault(emptyList())
        return if (parts.isEmpty()) "" else "\n  参数：" + parts.joinToString("，")
    }

    private fun hookNetwork(ctx: Context) {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        var last = ""
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val now = transport(caps) + if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) "（已联网）" else "（未验证）"
                if (now != last) {
                    last = now
                    i("app", "网络：$now · 本机 IP ${localIp()}")
                }
            }
            override fun onLost(network: Network) {
                last = ""
                w("app", "网络断开")
            }
        })
    }

    /** 一段内存快照：Java 堆 / 原生堆 / 线程数 */
    fun memLine(): String {
        val rt = Runtime.getRuntime()
        val used = (rt.totalMemory() - rt.freeMemory()) / 1048576
        return " · 内存 Java ${used}/${rt.maxMemory() / 1048576}MB · 原生 ${Debug.getNativeHeapAllocatedSize() / 1048576}MB" +
            " · 线程 ${Thread.activeCount()}"
    }

    private fun heartbeat() {
        if (resumed == 0) return
        d("perf", "快照：前台 $topActivity" + memLine())
    }

    /* ------------------------------------------------------------ 主线程卡顿 */

    /**
     * 每 500ms 往主线程丢一个空任务，超过 [STALL_MS] 还没跑到就记下主线程此刻在干什么（调用栈），
     * 恢复后再记一共卡了多久。只在 ZYTV 在前台时看。
     */
    private fun startStallWatch() {
        val main = Handler(Looper.getMainLooper())
        val t = Thread({
            var postedAt = 0L
            val done = java.util.concurrent.atomic.AtomicBoolean(true)
            var reported = false
            val ping = Runnable { done.set(true) }
            while (true) {
                try {
                    Thread.sleep(500)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                val now = SystemClock.uptimeMillis()
                if (done.get()) {
                    if (reported) {
                        w("perf", "主线程恢复：一共卡了 ${now - postedAt} ms（页面 $topActivity）")
                        reported = false
                    }
                    if (resumed == 0) continue
                    done.set(false)
                    postedAt = now
                    main.post(ping)
                } else if (!reported && now - postedAt >= STALL_MS) {
                    reported = true
                    val st = Looper.getMainLooper().thread.stackTrace.take(40).joinToString("\n") { "    at $it" }
                    w("perf", "主线程卡住 ${now - postedAt} ms 还没响应（页面 $topActivity）" + memLine() + "\n  主线程此刻：\n$st")
                }
            }
        }, "zytv-stallwatch")
        t.isDaemon = true
        t.priority = Thread.MIN_PRIORITY
        t.start()
    }

    /* ------------------------------------------------------------ OkHttp */

    /**
     * 给 OkHttp 加上请求日志：方法、地址（打码）、状态码、耗时、大小；失败记原因。
     * [quiet] = 只记失败和慢请求（海报这类高频请求）。
     */
    fun http(cat: String, quiet: Boolean = false): okhttp3.Interceptor = okhttp3.Interceptor { chain ->
        val req = chain.request()
        val t0 = SystemClock.elapsedRealtime()
        try {
            val resp = chain.proceed(req)
            val ms = SystemClock.elapsedRealtime() - t0
            val ok = resp.isSuccessful || resp.code in 300..399
            if (!quiet || !ok || ms > 4000) {
                val len = resp.body?.contentLength() ?: -1L
                val level = when {
                    !ok -> W
                    ms > 4000 -> W
                    else -> D
                }
                log(level, cat, "${req.method} ${url(req.url.toString())} → ${resp.code} · ${ms}ms · ${size(len)}" +
                    if (ms > 4000 && ok) "（慢）" else "", null)
            }
            resp
        } catch (e: IOException) {
            val ms = SystemClock.elapsedRealtime() - t0
            val canceled = chain.call().isCanceled()
            log(if (canceled) D else W, cat, "${req.method} ${url(req.url.toString())} ✗ ${ms}ms · " +
                (if (canceled) "已取消" else brief(e)), null)
            throw e
        }
    }

    /** HttpURLConnection 的请求结果（LibreTV 服务器接口、更新检查等） */
    fun httpResult(cat: String, method: String, u: String, code: Int, t0: Long, bytes: Long = -1, err: Throwable? = null) {
        val ms = SystemClock.elapsedRealtime() - t0
        if (err != null) {
            w(cat, "$method ${url(u)} ✗ ${ms}ms · ${brief(err)}")
        } else {
            log(if (code in 200..399) (if (ms > 4000) W else D) else W, cat,
                "$method ${url(u)} → $code · ${ms}ms · ${size(bytes)}", null)
        }
    }

    /* ------------------------------------------------------------ 文件 */

    private fun openNewFile() {
        runCatching { writer?.close() }
        writer = null
        val d = dir ?: return
        val f = File(d, "run-" + fileFmt.format(Date()) + ".log")
        file = f
        fileBytes = 0L
        writer = runCatching { OutputStreamWriter(FileOutputStream(f, true), Charsets.UTF_8).buffered(16 * 1024) }.getOrNull()
        // 只留最近 KEEP_FILES 个
        d.listFiles { x -> x.isFile && x.name.startsWith("run-") && x.name.endsWith(".log") }
            ?.sortedByDescending { it.name }?.drop(KEEP_FILES)?.forEach { it.delete() }
    }

    private fun append(line: String, flushNow: Boolean) {
        if (dir == null) return
        val w = writer ?: return
        runCatching {
            w.write(line)
            w.write("\n")
            fileBytes += line.length + 1
        }
        if (fileBytes > FILE_MAX) {
            runCatching { w.write("—— 文件写满，接着写下一个文件 ——\n"); w.flush() }
            openNewFile()
            return
        }
        if (flushNow) {
            runCatching { w.flush() }
        } else if (!flushScheduled) {
            flushScheduled = true
            exec.schedule({ flushScheduled = false; runCatching { writer?.flush() } }, 2, TimeUnit.SECONDS)
        }
    }

    fun flushAsync() {
        runCatching { exec.execute { runCatching { writer?.flush() } } }
    }

    /** 上次进程最后的日志：等启动时的读取完成再取（最多等 2 秒） */
    fun previousTailBlocking(): String {
        runCatching { exec.submit { }.get(2000, TimeUnit.MILLISECONDS) }
        return previousTail
    }

    /** 闪退时用：等日志线程把排队的内容写完（最多等 1.5 秒） */
    fun flushSync() {
        runCatching { exec.submit { runCatching { writer?.flush() } }.get(1500, TimeUnit.MILLISECONDS) }
    }

    fun dir(ctx: Context): File =
        (runCatching { ctx.getExternalFilesDir("logs") }.getOrNull() ?: File(ctx.filesDir, "logs")).apply { mkdirs() }

    fun files(ctx: Context): List<File> =
        dir(ctx).listFiles { x -> x.isFile && x.name.startsWith("run-") && x.name.endsWith(".log") }
            ?.sortedByDescending { it.name }.orEmpty()

    private fun tailOfNewest(d: File, lines: Int): String {
        val f = d.listFiles { x -> x.isFile && x.name.startsWith("run-") && x.name.endsWith(".log") }
            ?.maxByOrNull { it.name } ?: return ""
        return tailOf(f, lines)
    }

    private fun tailOf(f: File, lines: Int): String {
        val len = f.length()
        val from = (len - 256_000).coerceAtLeast(0)
        val text = f.inputStream().use { s ->
            s.skip(from)
            String(s.readBytes(), Charsets.UTF_8)
        }
        return text.lines().takeLast(lines).joinToString("\n")
    }

    /* ------------------------------------------------------------ 读 */

    /** 本进程最近 [n] 行 */
    fun recent(n: Int): String = synchronized(recent) { recent.toList().takeLast(n).joinToString("\n") }

    /**
     * 按条件读本进程的日志（MCP 的 get_logs 用）。
     * [minLevel] D/I/W/E；[cat] 分类（逗号分隔，空 = 全部）；[contains] 关键字（不分大小写）。
     * 一条日志可能有多行（调用栈），按条过滤。
     */
    fun query(n: Int, minLevel: Char = D, cat: String = "", contains: String = ""): List<String> {
        val order = "DIWE"
        val min = order.indexOf(minLevel.uppercaseChar()).coerceAtLeast(0)
        val cats = cat.split(',', ' ', '，').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val all = synchronized(recent) { recent.toList() }
        return all.asSequence().filter { line ->
            val lv = line.getOrNull(19) ?: 'I'
            if (order.indexOf(lv) < min) return@filter false
            if (cats.isNotEmpty()) {
                val c = line.substring(21.coerceAtMost(line.length)).substringBefore(' ')
                if (c !in cats) return@filter false
            }
            contains.isEmpty() || line.contains(contains, ignoreCase = true)
        }.toList().takeLast(n)
    }
}

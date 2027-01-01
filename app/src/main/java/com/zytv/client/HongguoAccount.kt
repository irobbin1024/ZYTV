package com.zytv.client

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import com.hongguo.account.protocol.AccountCredentials
import com.hongguo.account.protocol.CloudAccountClient
import com.hongguo.account.protocol.CloudProgress
import com.hongguo.account.protocol.CloudStats
import com.hongguo.account.protocol.Series
import com.hongguo.account.protocol.WebLogin
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 红果账号（只做扫码登录）：走红果官网的扫码授权，手机上扫码确认后拿到官网登录态，
 * 再按上游流程补上设备身份、核对红果账号资料。凭证只存在本机（SharedPreferences「hongguo_account」）。
 *
 * 登录后：账号资料、追剧（收藏）列表与追剧 / 取消追剧、观看进度上传与云端观看记录、点赞、预约，
 * 「猜你喜欢」按账号个性化。全部调用都是阻塞的，放后台线程。
 */
object HongguoAccount {
    @Volatile
    private var sp: SharedPreferences? = null

    fun init(ctx: Context) {
        if (sp == null) sp = ctx.applicationContext.getSharedPreferences("hongguo_account", Context.MODE_PRIVATE)
    }

    /** 官网登录要自己处理跳转（只允许同站），所以不能让 OkHttp 自动跟随 */
    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder().addInterceptor(RunLog.http("hongguo"))
            .callTimeout(25, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val cloud: CloudAccountClient by lazy { CloudAccountClient(http) }

    /** 观看进度上报走单线程，避免和追剧写入互相插队 */
    private val reporter by lazy { Executors.newSingleThreadExecutor() }
    private val lastReport = ConcurrentHashMap<String, Long>()

    /* ---- 登录态 ---- */

    @Volatile
    private var cached: AccountCredentials? = null

    fun credentials(): AccountCredentials? {
        cached?.let { return it }
        val raw = sp?.getString("creds", "").orEmpty()
        if (raw.isEmpty()) return null
        return runCatching { AccountCredentials.fromJson(raw) }.getOrNull().also { cached = it }
    }

    val loggedIn: Boolean get() = credentials() != null

    val nickname: String get() = sp?.getString("name", "").orEmpty()

    val avatar: String get() = sp?.getString("avatar", "").orEmpty()

    val userId: String get() = sp?.getString("uid", "").orEmpty()

    fun logout() {
        sp?.edit()?.clear()?.apply()
        cached = null
        favoriteIds = null
    }

    /* ---- 扫码登录 ---- */

    @Volatile
    private var session: WebLogin? = null

    /** 拿一张新的登录二维码（图片）和有效秒数 */
    fun startQr(): Pair<Bitmap, Int> {
        session?.cancel()
        val s = WebLogin(http)
        session = s
        val qr = s.qr()
        val bmp = BitmapFactory.decodeByteArray(qr.image, 0, qr.image.size)
            ?: throw java.io.IOException("登录二维码图片无法解析")
        return bmp to qr.expiresIn
    }

    /**
     * 问一次扫码状态。返回 true = 已确认并完成登录（凭证和资料都存好了）；false = 还在等。
     * 过期、被风控等会抛异常（消息可以直接给用户看）。
     */
    fun pollQr(): Boolean {
        val s = session ?: return false
        if (!s.poll()) return false
        val web = s.credentials()
        val creds = cloud.prepareCredentials(web)
        val profile = cloud.profile(creds)
        sp?.edit()
            ?.putString("creds", creds.toJson())
            ?.putString("name", profile.nickname)
            ?.putString("avatar", profile.avatarUrl)
            ?.putString("uid", profile.id)
            ?.apply()
        cached = creds
        favoriteIds = null
        session = null
        return true
    }

    fun cancelQr() {
        session?.cancel()
        session = null
    }

    /* ---- 账号数据 ---- */

    private fun need(): AccountCredentials = credentials() ?: throw java.io.IOException("先登录红果账号")

    fun stats(): CloudStats = cloud.stats(need())

    private fun episodes(badge: String): Int =
        Regex("(\\d+)\\s*集").find(badge)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    private fun card(series: Series, note: String = ""): Hongguo.Card = Hongguo.Card(
        id = series.id,
        title = series.title,
        cover = series.cover,
        episodeCount = episodes(series.badge),
        summary = series.description,
        heat = note,
    )

    /** 追剧（红果 App 的「收藏 / 追剧」书架） */
    fun favorites(): List<Hongguo.Card> {
        val list = cloud.favorites(need())
        favoriteIds = list.map { it.series.id }.toHashSet()
        return list.filter { it.series.id.matches(Regex("[0-9]{1,30}")) }.map { card(it.series) }
    }

    /** 已追的剧 ID（详情页的「追剧」按钮用）；null = 还没拉过 */
    @Volatile
    var favoriteIds: Set<String>? = null
        private set

    fun isFavorite(seriesId: String): Boolean? = favoriteIds?.contains(seriesId)

    /** 追剧 / 取消追剧，写完读回书架确认 */
    fun setFavorite(seriesId: String, add: Boolean) {
        cloud.setFavorite(need(), seriesId, add)
        val ids = cloud.favoriteShelf(need()).map { it.series.id }.toHashSet()
        favoriteIds = ids
        if (ids.contains(seriesId) != add) {
            throw java.io.IOException(if (add) "红果没有确认追剧，请稍后再试" else "红果没有确认取消追剧，请稍后再试")
        }
    }

    /**
     * 播放器每次存进度时调用：把电视上的观看进度同步到红果账号（手机 / 电视的「观看记录」都能看到）。
     * 同一集 15 秒最多报一次，[force] 用于退出播放页或这一集看完时立刻上报。
     */
    fun reportProgress(
        url: String,
        positionMs: Long,
        durationMs: Long,
        episodeIndex: Int,
        episodeCount: Int,
        force: Boolean = false,
    ) {
        if (!loggedIn) return
        val (seriesId, episodeId) = Hongguo.parseEpisodeUrl(url) ?: return
        if (!seriesId.matches(Regex("[0-9]{1,30}")) || !episodeId.matches(Regex("[0-9]{1,30}"))) return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - (lastReport[url] ?: 0L) < 15_000L) return
        lastReport[url] = now
        val creds = credentials() ?: return
        val total = episodeCount.coerceAtLeast(0)
        val progress = CloudProgress(
            series = Series(seriesId, ""),
            episodeId = episodeId,
            episodeIndex = episodeIndex.coerceAtLeast(0),
            position = positionMs.coerceAtLeast(0L),
            duration = durationMs.coerceAtLeast(0L),
            updatedAt = System.currentTimeMillis(),
            episodeCount = total,
        )
        reporter.execute {
            if (!loggedIn) return@execute
            runCatching { cloud.upload(creds, progress, total) }
        }
    }

    /** 云端观看记录（手机和电视上看过的） */
    fun history(): List<Hongguo.Card> = cloud.history(need())
        .filter { it.series.id.matches(Regex("[0-9]{1,30}")) }
        .map { p ->
            val total = if (p.episodeCount > 0) p.episodeCount else episodes(p.series.badge)
            card(p.series, note = if (p.episodeIndex > 0) "看到第 ${p.episodeIndex} 集" else "").copy(episodeCount = total)
        }

    fun likes(): List<Hongguo.Card> = cloud.likes(need())
        .filter { it.series.id.matches(Regex("[0-9]{1,30}")) }
        .map { card(it.series) }

    /** 预约：已上线的可以播；还没上线的标上预计上线时间（不能播） */
    fun reservations(): List<Hongguo.Card> {
        val creds = need()
        val online = runCatching { cloud.reservations(creds, online = true) }.getOrDefault(emptyList())
        val upcoming = runCatching { cloud.reservations(creds, online = false) }.getOrDefault(emptyList())
        return online.filter { it.series.id.matches(Regex("[0-9]{1,30}")) }.map { card(it.series, "已上线") } +
            upcoming.map { r ->
                card(r.series).copy(
                    id = r.series.id.removePrefix("reservation:"),
                    upcoming = r.publishText.ifBlank { "即将上线" },
                )
            }
    }

    /** 失败原因：上游的账号异常消息本身就是给用户看的中文 */
    fun readableFailure(error: Throwable, action: String): String {
        RunLog.w("hongguo", "${action}失败", error)
        val chain = generateSequence(error) { it.cause }.take(6).toList()
        return when {
            chain.any { it is java.net.UnknownHostException } -> "网络连接不可用"
            chain.any { it is java.net.SocketTimeoutException || it is java.io.InterruptedIOException } -> "连接红果超时，请稍后重试"
            else -> "${action}失败：" + (chain.firstOrNull { !it.message.isNullOrBlank() }?.message ?: error.javaClass.simpleName)
        }
    }
}

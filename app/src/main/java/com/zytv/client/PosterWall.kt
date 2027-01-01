package com.zytv.client

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * 媒体库 / 夸克页的底色：把所有海报拼成一面倾斜的海报墙，模糊后铺满（demo 方案 A）。
 *
 *  · 直接拼一张 480×270 的小图（屏幕的 1/4），在小图上模糊，显示时放大铺满：
 *    又快又省内存，放大本身也让它更柔和；滚动时没有任何额外开销
 *  · 拼好的图存到缓存目录，海报没增减就直接用（key = 海报列表的 MD5）
 *  · 压暗、底部渐暗由界面上的两层遮罩负责，不烤进图里
 */
object PosterWall {

    const val W = 480
    const val H = 270
    private const val VERSION = "v1"

    // 和 demo 一致（demo 画在 1280×720 上，这里按 480/1280 = 0.375 缩放）
    private const val COLS = 12
    private const val TILES = 96
    private const val SCALE = 0.375f
    private const val TILE_W = 150f * SCALE
    private const val TILE_H = 225f * SCALE
    private const val GAP = 10f * SCALE
    private const val TILT = -12f
    private const val ZOOM = 1.08f
    /** demo 里 CSS blur(18px) 在 1280 宽上；小图上对应 ≈ 6.75px 的高斯，用 3 次 7px 的盒式模糊近似 */
    private const val BLUR_RADIUS = 7

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "poster-wall").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }

    @Volatile
    private var building = ""

    fun keyOf(scope: String, posters: List<String>): String {
        val md = MessageDigest.getInstance("MD5")
        md.update(VERSION.toByteArray())
        md.update(scope.toByteArray())
        posters.forEach { md.update(it.toByteArray()); md.update(10) }
        return md.digest().joinToString("") { "%02x".format(it) }.take(16)
    }

    private fun file(ctx: Context, scope: String, key: String) = File(ctx.cacheDir, "posterwall-$scope-$key.jpg")

    /**
     * 拿海报墙：有缓存直接读，没有就在后台拼一张。返回这次的 key；[cb] 在主线程回调（key, 图）。
     * 调用方拿回调里的 key 和最新一次返回的 key 比，对不上就丢掉（海报已经又变了）。
     */
    fun load(ctx: Context, scope: String, posters: List<String>, cb: (String, Bitmap?) -> Unit): String {
        val app = ctx.applicationContext
        val key = keyOf(scope, posters)
        if (building == key) return key
        building = key
        worker.execute {
            val f = file(app, scope, key)
            var bmp = if (f.exists()) runCatching { BitmapFactory.decodeFile(f.path) }.getOrNull() else null
            if (bmp == null) {
                bmp = runCatching { build(posters) }.getOrNull()
                if (bmp != null) {
                    runCatching {
                        // 同一个范围的旧图删掉，只留最新一张
                        app.cacheDir.listFiles { x -> x.name.startsWith("posterwall-$scope-") }?.forEach { it.delete() }
                        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) }
                    }
                }
            }
            if (building == key) building = ""
            main.post { cb(key, bmp) }
        }
        return key
    }

    /** 阻塞：取缩略图、拼墙、模糊 */
    private fun build(posters: List<String>): Bitmap? {
        if (posters.isEmpty()) return null
        val thumbs = ArrayList<Bitmap>()
        val deadline = System.currentTimeMillis() + 20_000
        for (p in posters) {
            if (thumbs.size >= TILES || System.currentTimeMillis() > deadline) break
            val b = runCatching { decodeThumb(LibImages.bytes(p)) }.getOrNull() ?: continue
            thumbs += b
        }
        if (thumbs.isEmpty()) return null
        val out = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Ui.BG)
        val rows = (TILES + COLS - 1) / COLS
        val wallW = COLS * (TILE_W + GAP)
        val wallH = rows * (TILE_H + GAP)
        c.save()
        c.translate(W / 2f, H / 2f)
        c.rotate(TILT)
        c.scale(ZOOM, ZOOM)
        c.translate(-wallW / 2f, -wallH / 2f)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        val src = Rect()
        val dst = RectF()
        val n = thumbs.size
        for (i in 0 until TILES) {
            val col = i % COLS
            val row = i / COLS
            // 海报不够时循环用，每行错开，避免同一张排成一列
            val b = thumbs[(i * 7 + row * 3) % n]
            val x = col * (TILE_W + GAP)
            val y = row * (TILE_H + GAP)
            dst.set(x, y, x + TILE_W, y + TILE_H)
            centerCrop(b, TILE_W / TILE_H, src)
            c.drawBitmap(b, src, dst, paint)
        }
        c.restore()
        thumbs.forEach { it.recycle() }
        val px = IntArray(W * H)
        out.getPixels(px, 0, W, 0, 0, W, H)
        blurPixels(px, W, H, BLUR_RADIUS)
        out.setPixels(px, 0, W, 0, 0, W, H)
        return out
    }

    private fun decodeThumb(b: ByteArray?): Bitmap? {
        if (b == null || b.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(b, 0, b.size, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= TILE_W * 1.5f && bounds.outHeight / (sample * 2) >= TILE_H * 1.5f) sample *= 2
        return BitmapFactory.decodeByteArray(b, 0, b.size, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        })
    }

    private fun centerCrop(b: Bitmap, aspect: Float, out: Rect) {
        val bw = b.width
        val bh = b.height
        if (bw.toFloat() / bh > aspect) {
            val w = (bh * aspect).toInt()
            val x = (bw - w) / 2
            out.set(x, 0, x + w, bh)
        } else {
            val h = (bw / aspect).toInt()
            val y = (bh - h) / 2
            out.set(0, y, bw, y + h)
        }
    }

    /**
     * 近似高斯模糊：横竖各 3 次盒式模糊（边缘取最近的像素）。纯计算，不依赖 Android，单元测试直接测。
     */
    fun blurPixels(px: IntArray, w: Int, h: Int, r: Int) {
        if (r < 1 || w < 2 || h < 2) return
        val tmp = IntArray(px.size)
        repeat(3) {
            boxPass(px, tmp, w, h, r, horizontal = true)
            boxPass(tmp, px, w, h, r, horizontal = false)
        }
    }

    private fun boxPass(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
        val lines = if (horizontal) h else w
        val len = if (horizontal) w else h
        val div = 2 * r + 1
        for (line in 0 until lines) {
            fun at(i: Int): Int {
                val k = i.coerceIn(0, len - 1)
                return if (horizontal) src[line * w + k] else src[k * w + line]
            }
            var sa = 0
            var sr = 0
            var sg = 0
            var sb = 0
            for (i in -r..r) {
                val p = at(i)
                sa += p ushr 24; sr += (p shr 16) and 0xFF; sg += (p shr 8) and 0xFF; sb += p and 0xFF
            }
            for (i in 0 until len) {
                val o = if (horizontal) line * w + i else i * w + line
                // 四舍五入：直接整除每次都往下取整，6 次下来整张图会明显偏暗
                val half = div / 2
                dst[o] = (((sa + half) / div) shl 24) or (((sr + half) / div) shl 16) or (((sg + half) / div) shl 8) or ((sb + half) / div)
                val add = at(i + r + 1)
                val sub = at(i - r)
                sa += (add ushr 24) - (sub ushr 24)
                sr += ((add shr 16) and 0xFF) - ((sub shr 16) and 0xFF)
                sg += ((add shr 8) and 0xFF) - ((sub shr 8) and 0xFF)
                sb += (add and 0xFF) - (sub and 0xFF)
            }
        }
    }

    /**
     * 首页顶部大图在海报墙上面时：把大图左边、下边烤成透明渐隐（原来是盖一层不透明的黑色渐变，会把海报墙盖黑一块）。
     * 输出是显示区域一半大小的图，配合 FIT_XY 显示。
     */
    fun fadeEdges(src: Bitmap, viewW: Int, viewH: Int, leftFrac: Float = 0.72f): Bitmap {
        val w = (viewW / 2).coerceAtLeast(2)
        val h = (viewH / 2).coerceAtLeast(2)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val r = Rect()
        centerCrop(src, w.toFloat() / h, r)
        c.drawBitmap(src, r, RectF(0f, 0f, w.toFloat(), h.toFloat()), Paint(Paint.FILTER_BITMAP_FLAG))
        val mask = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }
        // 左右：0 → 20% → 100%，和原来「左侧压暗」的渐变位置一致
        mask.shader = LinearGradient(0f, 0f, w * leftFrac, 0f,
            intArrayOf(0x00000000, 0x33000000, 0xFF000000.toInt()), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), mask)
        // 上下：上半不动，下半渐隐到透明
        mask.shader = LinearGradient(0f, 0f, 0f, h.toFloat(),
            intArrayOf(0xFF000000.toInt(), 0xFF000000.toInt(), 0x00000000), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), mask)
        return out
    }
}

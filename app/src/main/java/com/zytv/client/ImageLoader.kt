package com.zytv.client

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.util.concurrent.Executors

/**
 * 极简海报图加载器（不引 Coil/Glide）。
 *
 * 三件事必须做对，否则电视盒子上会立刻出问题：
 *   1. 走站点的 /api/proxy —— 豆瓣封面有防盗链，直连 403
 *   2. inSampleSize 降采样到目标尺寸附近 —— 不降采样的话几十张原图能把老设备的内存打爆
 *   3. 在 IO 线程下载、主线程交付；ImageView 复用时要校验 URL，避免GridView 滚动串图
 */
class ImageLoader(private val api: Api) {

    /**
     * 按字节数限制的缓存：首页现在是多条横向片单，一屏同时挂着上百张海报，
     * 按「张数」限制（原来 160 张）在 1 GB 内存的盒子上会直接 OOM。取可用堆的 1/6。
     */
    private val cache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 6).toInt().coerceAtLeast(8 * 1024 * 1024),
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val pool = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())

    fun load(url: String, reqWidth: Int, reqHeight: Int, onReady: (Bitmap?) -> Unit) {
        if (url.isEmpty()) {
            onReady(null)
            return
        }
        val key = "$url@${reqWidth}x$reqHeight"
        cache.get(key)?.let {
            onReady(it)
            return
        }
        pool.execute {
            val bmp = download(url, reqWidth, reqHeight)
            if (bmp != null) cache.put(key, bmp)
            main.post { onReady(bmp) }
        }
    }

    private fun download(url: String, reqWidth: Int, reqHeight: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        // 媒体库的海报（nas:// 网络共享里的 poster.jpg、douban: 豆瓣图）走媒体库自己的取图
        var bytes = if (NetFs.isNas(url) || url.startsWith("douban:")) LibImages.bytes(url) else api.imageBytes(url)
        if (bytes != null) BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        // 代理拿不到或解不出来（红果封面走的是字节的图床，不需要也不一定适合走代理）：直连再试一次
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            bytes = directBytes(url) ?: return null
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        }
        val data = bytes ?: return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= reqWidth && bounds.outHeight / (sample * 2) >= reqHeight) {
            sample *= 2
        }
        // 海报不需要透明通道：RGB_565 比 ARGB_8888 省一半内存，电视上看不出差别
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return try {
            BitmapFactory.decodeByteArray(data, 0, data.size, opts)
        } catch (e: OutOfMemoryError) {
            null
        }
    }

    private fun directBytes(url: String): ByteArray? {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return null
        val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        return try {
            conn.connectTimeout = 8000
            conn.readTimeout = 15000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) ZYTV")
            if (conn.responseCode !in 200..299) null else conn.inputStream.use { it.readBytes() }
        } catch (e: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }
    /** 清空内存中的海报缓存，返回清掉的张数 */
    fun clearCache(): Int {
        val n = cache.snapshot().size
        cache.evictAll()
        return n
    }

    fun cacheSize(): Int = cache.snapshot().size
}

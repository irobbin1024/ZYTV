package com.zytv.client

import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 播放页对外的一个小口子：MCP / 手机遥控要读「正在播什么、播到哪」，要暂停、跳转、换音轨字幕，
 * 都通过这里找到当前那个 PlayerActivity。播放页 onCreate 登记，onDestroy 注销；只存弱引用。
 */
object PlayerBridge {

    interface Control {
        /** 当前播放状态（在主线程上取） */
        fun status(): JSONObject
        /** 执行一个播放控制动作，返回 {ok, message | error}（在主线程上执行） */
        fun command(action: String, args: JSONObject): JSONObject
    }

    @Volatile
    private var ref: WeakReference<Control>? = null

    fun attach(c: Control) { ref = WeakReference(c) }

    fun detach(c: Control) { if (ref?.get() === c) ref = null }

    val current: Control? get() = ref?.get()

    private val main = Handler(Looper.getMainLooper())

    /** 在主线程上执行并等结果；超时返回 null（服务线程里调用，界面只能在主线程动） */
    fun <T> onMain(timeoutMs: Long = 8_000L, block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val latch = CountDownLatch(1)
        var out: T? = null
        var err: Throwable? = null
        main.post {
            try {
                out = block()
            } catch (t: Throwable) {
                err = t
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) return null
        err?.let { throw it }
        return out
    }
}

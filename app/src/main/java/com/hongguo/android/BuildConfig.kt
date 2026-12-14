package com.hongguo.android

/**
 * ZYTV 兼容垫片：上游 com.hongguo.api.service.AppSource 里引用了
 * `com.hongguo.android.BuildConfig.DEBUG`（上游 App 的包名）。ZYTV 的 namespace 是
 * com.dpadtv.client，生成的 BuildConfig 不在这个包下。这里补一个同名对象，
 * 让上游代码原样编译，不去改它。
 */
object BuildConfig {
    @JvmField
    val DEBUG: Boolean = com.dpadtv.client.BuildConfig.DEBUG
}

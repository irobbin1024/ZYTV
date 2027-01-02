package com.zytv.client

import android.content.Context
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable

/**
 * 全站视觉规范：颜色、间距、圆角只在这里定义一次。
 *
 * 为什么单独抽出来：原先同一个「面板色」以 #1F2937 / #111827 / #1a2233 三个近似值
 * 散落在各处，改一次配色要全文搜索，还容易改漏。现在只动这一个文件。
 *
 * 控件组装仍留在 MainActivity —— 那里有 applyFocusStyle 负责焦点态与 padding 还原，
 * 两者职责分开：这里管「长什么样」，那里管「聚焦时怎么变」。
 */
object Ui {

    /*
     * ZYTV 视觉：参考 Apple TV 上的 Infuse —— 近黑底、海报为主角、
     * 焦点 = 白色描边 + 放大浮起，强调色只用在「主操作」和品牌上（琥珀橙）。
     */

    /* 背景分三层：页面底 / 卡片 / 浮起的控件 */
    val BG = 0xFF0A0A0D.toInt()
    val SURFACE = 0xFF17171C.toInt()
    val SURFACE_HI = 0xFF24242B.toInt()
    val STROKE = 0xFF2E2E37.toInt()

    /* 文字按重要程度分三级（再加一级极弱用于页脚） */
    val TEXT = 0xFFF5F5F7.toInt()
    val TEXT_DIM = 0xFFA1A1AA.toInt()
    val TEXT_FAINT = 0xFF6E6E78.toInt()

    /* 强调色与语义色 */
    val ACCENT = 0xFFFF8A3D.toInt()
    val ACCENT_2 = 0xFFEF3F6E.toInt()
    val ON_ACCENT = 0xFF1C0D02.toInt()
    /** 焦点环：Infuse 式的纯白描边，在任何海报上都看得见 */
    val BRIGHT = 0xFFFFFFFF.toInt()
    val FOCUS = 0xFFFFFFFF.toInt()
    /** 淡强调色填充（选中行底色） */
    val ACCENT_SOFT = 0x26FF8A3D
    val DANGER = 0xFFFF5A5F.toInt()
    val OK = 0xFF4ADE80.toInt()
    val STAR = 0xFFFBBF24.toInt()

    /* 间距（dp） */
    const val PAD_H = 40
    const val PAD_V = 24
    const val GAP_S = 10
    const val GAP_M = 16

    /* 圆角（dp） */
    const val R_CARD = 14
    const val R_BTN = 10
    /** 胶囊（两头全圆）：GradientDrawable 会把半径夹到「短边的一半」，给个大数就是胶囊 */
    const val R_PILL = 999

    /** 品牌渐变（图标、进度条、主按钮聚焦态共用） */
    fun accentGradient(ctx: Context, radiusDp: Int = R_BTN): GradientDrawable =
        GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(ACCENT, ACCENT_2)).apply {
            cornerRadius = dp(ctx, radiusDp).toFloat()
        }

    /** 系统层面看起来像不像手机：不是电视（UI 模式 / Leanback 特性），且最短边 < 600dp（排除平板） */
    fun detectPhone(ctx: Context): Boolean {
        val ui = (ctx.getSystemService(Context.UI_MODE_SERVICE) as? android.app.UiModeManager)?.currentModeType
        val tv = ui == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
            ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
        return !tv && ctx.resources.configuration.smallestScreenWidthDp < 600
    }

    /** 当前按手机还是电视来显示 / 操作：设置里手动指定的优先，其次自动识别。所有页面都用这一个口径 */
    fun isPhoneMode(ctx: Context): Boolean = when (Prefs(ctx).deviceMode) {
        "phone" -> true
        "tv" -> false
        else -> detectPhone(ctx)
    }

    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    /** 圆角纯色背景；insetDp > 0 时四周留白，相邻控件之间自然有缝 */
    fun bg(
        ctx: Context,
        color: Int,
        radiusDp: Int = R_BTN,
        insetDp: Int = 0,
        strokeDp: Int = 0,
        strokeColor: Int = 0,
    ): Drawable {
        val shape = GradientDrawable().apply {
            setColor(color)
            // 描边是画在边界往里半个线宽的位置上的：半径不扣掉半个线宽，描边外缘的圆角就比
            // 同尺寸的图片 / 卡片更「胖」，转角处会露出一点底下的内容（圆角看着不对的主要原因）
            val strokePx = if (strokeDp > 0) dp(ctx, strokeDp) else 0
            cornerRadius = (dp(ctx, radiusDp) - strokePx / 2f).coerceAtLeast(0f)
            if (strokeDp > 0) setStroke(strokePx, strokeColor)
        }
        return if (insetDp > 0) InsetDrawable(shape, dp(ctx, insetDp)) else shape
    }

    /**
     * 手机上「点一下就生效」：控件设了 isFocusableInTouchMode 时，触屏第一下只拿焦点、第二下才算点击
     * （电视遥控器需要这个属性，手机不需要）。在页面树每次布局后把它关掉，输入框除外。
     */
    fun clickOnFirstTap(root: android.view.ViewGroup) {
        root.viewTreeObserver.addOnGlobalLayoutListener { stripTouchFocus(root) }
    }

    private fun stripTouchFocus(v: android.view.View) {
        if (v !is android.widget.EditText && v.isFocusableInTouchMode) v.isFocusableInTouchMode = false
        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) stripTouchFocus(v.getChildAt(i))
    }

    /**
     * 详情页 / 弹窗的模糊背景：把封面缩到 40px 宽再做两遍盒式模糊，
     * 交给 ImageView 放大铺满 —— 放大时的双线性插值本身就是一层模糊，
     * 成本几乎为零，老盒子也跑得动（不依赖 API 31 的 RenderEffect）。
     */
    fun blurBitmap(src: android.graphics.Bitmap, width: Int = 40): android.graphics.Bitmap {
        val w = width.coerceIn(1, 96)
        val h = (src.height * w / src.width.toFloat()).toInt().coerceIn(1, 120)
        val small = android.graphics.Bitmap.createScaledBitmap(src, w, h, true)
            .copy(android.graphics.Bitmap.Config.ARGB_8888, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        repeat(2) { boxBlur(px, w, h, 2) }
        small.setPixels(px, 0, w, 0, 0, w, h)
        return small
    }

    /** 半径 r 的盒式模糊（横、竖各一遍），像素量只有几千，直接在主线程做 */
    private fun boxBlur(px: IntArray, w: Int, h: Int, r: Int) {
        val tmp = IntArray(px.size)
        for (pass in 0..1) {
            val src = if (pass == 0) px else tmp
            val dst = if (pass == 0) tmp else px
            for (y in 0 until h) for (x in 0 until w) {
                var a = 0; var rr = 0; var g = 0; var b = 0; var n = 0
                for (k in -r..r) {
                    val xx = if (pass == 0) (x + k).coerceIn(0, w - 1) else x
                    val yy = if (pass == 0) y else (y + k).coerceIn(0, h - 1)
                    val c = src[yy * w + xx]
                    a += c ushr 24; rr += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF
                    n++
                }
                dst[y * w + x] = ((a / n) shl 24) or ((rr / n) shl 16) or ((g / n) shl 8) or (b / n)
            }
        }
    }
}

package com.dpadtv.client

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Rect
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.HorizontalScrollView
import android.widget.ScrollView

/**
 * 首页 / 详情页用的「电视式」平滑滚动容器。
 *
 * 系统 ScrollView / HorizontalScrollView 在遥控器上有两个问题，叠在一起就是「生硬」：
 *   1. 焦点移到屏幕外的卡片时，requestChildFocus 会用 scrollBy **瞬间**跳过去；
 *   2. 自带的方向键处理（arrowScroll）先起一段平滑滚动，紧接着又被第 1 条的瞬移打断，画面会抖一下。
 *
 * 这里把两者都关掉（不自动滚、不自己处理方向键，焦点移动交给系统焦点搜索），
 * 改由卡片聚焦时调用 [reveal] / [animateTo]，用减速曲线滚到目标位置 —— 和 tvOS / Infuse 的手感一致。
 */
private const val SCROLL_MS = 320L

class SmoothVScroll(ctx: Context) : ScrollView(ctx) {
    private var anim: ValueAnimator? = null

    init {
        isVerticalScrollBarEnabled = false
        isFocusable = false
        descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        overScrollMode = View.OVER_SCROLL_NEVER
    }

    override fun computeScrollDeltaToGetChildRectOnScreen(rect: Rect?): Int = 0
    override fun executeKeyEvent(event: KeyEvent): Boolean = false

    fun animateTo(y: Int) {
        val content = getChildAt(0) ?: return
        val max = (content.height + paddingTop + paddingBottom - height).coerceAtLeast(0)
        val target = y.coerceIn(0, max)
        if (target == scrollY && anim?.isRunning != true) return
        anim?.cancel()
        anim = ValueAnimator.ofInt(scrollY, target).apply {
            duration = SCROLL_MS
            interpolator = DecelerateInterpolator(2f)
            addUpdateListener { scrollTo(0, it.animatedValue as Int) }
            start()
        }
    }
}

class SmoothHScroll(ctx: Context) : HorizontalScrollView(ctx) {
    private var anim: ValueAnimator? = null
    private var targetX = 0

    init {
        isHorizontalScrollBarEnabled = false
        isFocusable = false
        descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        overScrollMode = View.OVER_SCROLL_NEVER
    }

    override fun computeScrollDeltaToGetChildRectOnScreen(rect: Rect?): Int = 0
    override fun executeKeyEvent(event: KeyEvent): Boolean = false

    /**
     * 让 child 完整可见，并且在它前进方向上多露出 [peek] 像素（下一张卡露个头，
     * 用户知道后面还有）。已经在舒适区内就不动 —— 焦点在屏内移动时行不跟着晃。
     */
    fun reveal(child: View, peek: Int) {
        val base = if (anim?.isRunning == true) targetX else scrollX
        val left = child.left - peek
        val right = child.right + peek
        val target = when {
            left < base -> left
            right > base + width -> right - width
            else -> return
        }
        animateTo(target)
    }

    fun animateTo(x: Int) {
        val content = getChildAt(0) ?: return
        val max = (content.width - width).coerceAtLeast(0)
        val target = x.coerceIn(0, max)
        targetX = target
        if (target == scrollX) return
        anim?.cancel()
        anim = ValueAnimator.ofInt(scrollX, target).apply {
            duration = SCROLL_MS
            interpolator = DecelerateInterpolator(2f)
            addUpdateListener { scrollTo(it.animatedValue as Int, 0) }
            start()
        }
    }
}

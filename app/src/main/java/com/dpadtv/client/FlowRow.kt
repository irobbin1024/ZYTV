package com.dpadtv.client

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup

/**
 * 自动换行的横排容器：一行放不下就折到下一行（多层布局），不需要左右滑动。
 * 播放页的操作栏用它 —— 原来是横向滚动条，手机竖屏时一半按钮藏在屏幕外，很难找。
 *
 * 子控件用 MarginLayoutParams（LinearLayout.LayoutParams 也是它的子类，可以直接沿用）。
 * 遥控器焦点照常工作：上下键在行之间走，左右键在行内走。
 */
class FlowRow @JvmOverloads constructor(
    ctx: Context,
    attrs: AttributeSet? = null,
) : ViewGroup(ctx, attrs) {

    /** 行与行之间的间距（像素） */
    var rowSpacing = 0
        set(v) {
            field = v
            requestLayout()
        }

    /** 每一行是否居中（手机竖屏时居中更好看；电视靠左） */
    var centerRows = false
        set(v) {
            field = v
            requestLayout()
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val mode = MeasureSpec.getMode(widthMeasureSpec)
        val maxW = if (mode == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE
        else MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        var x = 0
        var y = 0
        var rowH = 0
        var widest = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == View.GONE) continue
            measureChildWithMargins(c, widthMeasureSpec, 0, heightMeasureSpec, 0)
            val lp = c.layoutParams as MarginLayoutParams
            val cw = c.measuredWidth + lp.leftMargin + lp.rightMargin
            val ch = c.measuredHeight + lp.topMargin + lp.bottomMargin
            if (x > 0 && x + cw > maxW) {
                y += rowH + rowSpacing
                x = 0
                rowH = 0
            }
            x += cw
            rowH = maxOf(rowH, ch)
            widest = maxOf(widest, x)
        }
        val w = widest + paddingLeft + paddingRight
        val h = y + rowH + paddingTop + paddingBottom
        setMeasuredDimension(resolveSize(w, widthMeasureSpec), resolveSize(h, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val maxW = r - l - paddingLeft - paddingRight
        // 先把子控件按行分好，再逐行摆放（居中时要知道整行宽度）
        val rows = ArrayList<MutableList<View>>()
        var cur = ArrayList<View>()
        var x = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == View.GONE) continue
            val lp = c.layoutParams as MarginLayoutParams
            val cw = c.measuredWidth + lp.leftMargin + lp.rightMargin
            if (x > 0 && x + cw > maxW) {
                rows += cur
                cur = ArrayList()
                x = 0
            }
            cur += c
            x += cw
        }
        if (cur.isNotEmpty()) rows += cur
        var y = paddingTop
        for (row in rows) {
            val rowW = row.sumOf { v ->
                val lp = v.layoutParams as MarginLayoutParams
                v.measuredWidth + lp.leftMargin + lp.rightMargin
            }
            var cx = paddingLeft + if (centerRows) ((maxW - rowW) / 2).coerceAtLeast(0) else 0
            var rowH = 0
            for (v in row) {
                val lp = v.layoutParams as MarginLayoutParams
                val left = cx + lp.leftMargin
                val top = y + lp.topMargin
                v.layout(left, top, left + v.measuredWidth, top + v.measuredHeight)
                cx += v.measuredWidth + lp.leftMargin + lp.rightMargin
                rowH = maxOf(rowH, v.measuredHeight + lp.topMargin + lp.bottomMargin)
            }
            y += rowH + rowSpacing
        }
    }

    override fun generateDefaultLayoutParams(): LayoutParams =
        MarginLayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)

    override fun generateLayoutParams(attrs: AttributeSet?): LayoutParams = MarginLayoutParams(context, attrs)

    override fun generateLayoutParams(p: LayoutParams?): LayoutParams =
        if (p is MarginLayoutParams) MarginLayoutParams(p) else MarginLayoutParams(p)

    override fun checkLayoutParams(p: LayoutParams?): Boolean = p is MarginLayoutParams
}

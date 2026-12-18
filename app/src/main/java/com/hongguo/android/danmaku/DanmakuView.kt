// SPDX-License-Identifier: GPL-3.0-only
// Ported from hongguoTV (HGPlayer) app/src/main/kotlin/com/hongguotv/nativeapp/DanmakuView.kt.
package com.hongguo.android.danmaku

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.util.TypedValue
import android.view.View
import androidx.core.graphics.PathParser
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.round

/**
 * Lightweight rolling-comment overlay with a smooth VSync-driven render clock and per-item
 * bitmap caching. The render clock advances monotonically from [System.nanoTime] at the player's
 * playback speed and softly locks onto ExoPlayer's position, eliminating AudioTrack polling
 * jitter and skipped frames on 60/90/120Hz displays.
 */
internal class DanmakuView(
    context: Context,
    textSizeSp: Float = 18f,
    crossMs: Long = 9_000L,
    private val emojiPack: DanmakuEmojiPackStore = DanmakuEmojiPack.store,
) : View(context) {
    private data class OutlineSpan(val start: Int, val end: Int, val offsetX: Float)

    private sealed class Run {
        abstract val width: Float
        data class Text(
            val text: String,
            override val width: Float,
            val outlineSpans: List<OutlineSpan>,
        ) : Run()
        data class Icon(val imageName: String, val fallback: String, override val width: Float) : Run()
    }

    /** 一枚徽章的排版尺寸：测量（碰撞宽度）与绘制共用，避免两处各算一遍。 */
    private class BadgeMetrics(val width: Float, val height: Float, val iconSize: Float)

    /**
     * [anchorMs] is when this comment crossed the right edge (Double for sub-millisecond
     * continuity across speed/size changes). [bitmap] holds the pre-rasterized text, outline/shadow,
     * inline emoji icons and optional like badge so [onDraw] blits a single texture per comment.
     */
    private class Active(
        val danmaku: Danmaku,
        val text: String,
        val runs: List<Run>,
        val textWidth: Float,
        val width: Float,
        val badge: String?,
        val badgeLayout: BadgeMetrics?,
        var track: Int,
        var anchorMs: Double,
        var bitmap: Bitmap? = null,
        var padLeft: Float = 0f,
        var padTop: Float = 0f,
        var bitmapAttempted: Boolean = false,
        /** 字号缩放（B 站的大 / 小弹幕），位图按基准字号画、贴图时缩放 */
        val scale: Float = 1f,
        /** 文字颜色（不含透明度） */
        val color: Int = 0xFFFFFF,
        /** 0 滚动 / 1 顶部固定 / 2 底部固定 */
        val fixed: Int = 0,
    ) {
        /** 屏幕上实际占的宽度（碰撞、出屏判断用） */
        val w: Float get() = width * scale
        // 位图的回收交给视图的复用池（releaseBitmap），不在这里直接 recycle
    }

    private val active = ArrayList<Active>()
    var loader: DanmakuSource? = null
        private set
    private var positionProvider: () -> Long = { 0L }
    private var playingProvider: () -> Boolean = { true }
    private var speedProvider: () -> Float = { 1f }
    private var needMore: (Long) -> Unit = {}
    private var lastPumpAt = 0L
    private var nextTrack = 0
    private var lastEmit = -1L
    private var renderPosMs = 0.0
    private var renderPosInitialized = false
    private var lastFrameNanos = 0L
    private var bitmapsBuiltThisFrame = 0
    private var running = false
    private var dirty = false
    private var pxPerMs = 0f
    private var tracks = 1
    /** Height of one comment line in px; also the vertical pitch between tracks. */
    private var lineHeight = 0f
    private var laidOutWidth = -1
    private var laidOutHeight = -1
    /**
     * 用户设定的那一块高度（px）。视图本身会多给半行左右的高度用来越界绘制，
     * 但算行数时只认这块带子，所以行距固定、最后一行可以稍微顶出去。
     */
    private var bandHeightPx = 0f
    // Danmaku stay independent of the system font size: 18 here means 18dp, not 18sp, so a phone
    // with a huge reading font does not get two giant comments per screen.
    private val baseTextSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, textSizeSp, resources.displayMetrics)
    private val baseCrossMs = crossMs
    private var currentCrossMs = crossMs
    /** Comments hitting a blocked word are dropped before track allocation. */
    private var blocked: (String) -> Boolean = { false }
    /** 同轨前后间距，随「密度」档位变化。 */
    private var gapPx = 24 * resources.displayMetrics.density
    /** 行距系数，随「密度」档位变化。 */
    private var linePitch = 1.12f
    private var userAlpha = 255
    private var effect = DanmakuPrefs.EFFECT_DEFAULT

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = baseTextSize
    }
    /** Outline pass for 黑边; kept separate so the glyphs stay solid white. */
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textSize = baseTextSize
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    /** 高赞弹幕点赞数：小一号的白字，与描边图标并排。 */
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = baseTextSize * BADGE_TEXT_SCALE
    }
    /** 点赞数外框：白色描边圆角矩形，内部完全透明（不填充）。 */
    private val badgeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density
    }
    /** 黑边/阴影模式下垫在外框和图标后面的深色轮廓：与正文一致的一圈，而不是向下的浮雕。 */
    private val badgeShadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density
    }
    /** 黑边模式下数字的描边 pass。 */
    private val badgeOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        textSize = baseTextSize * BADGE_TEXT_SCALE
    }
    /**
     * 徽章的所有尺寸都以正文字号为基准等比缩放：正文 18dp 时 1 个基准单位 = 1dp。
     * 边框 1、圆角 3、横向内边距 4、纵向 1.5、图标间距 2、与文字间隔 6、深色轮廓 0.5。
     */
    private fun badgeDim(units: Float) = paint.textSize * units / BASE_FONT_DP

    private fun badgeMetrics(badge: String): BadgeMetrics {
        val height = paint.textSize * BADGE_HEIGHT
        val iconSize = height * BADGE_ICON_RATIO
        return BadgeMetrics(
            width = badgeDim(BADGE_H_PAD) * 2 + iconSize + badgeDim(BADGE_ICON_GAP) +
                badgeTextPaint.measureText(badge),
            height = height,
            iconSize = iconSize,
        )
    }

    /** Material Icons thumb_up 空心描边版（Apache-2.0）：白线勾出拇指，内部透明。 */
    private val likePath = PathParser.createPathFromPathData(
        "M9,21h9c0.83,0 1.54,-0.5 1.84,-1.22l3.02,-7.05c0.09,-0.23 0.14,-0.47 0.14,-0.73v-2c0,-1.1 " +
            "-0.9,-2 -2,-2h-6.31l0.95,-4.57 0.03,-0.32c0,-0.41 -0.17,-0.79 -0.44,-1.06L14.17,1 7.58,7.59" +
            "C7.22,7.95 7,8.45 7,9v10c0,1.1 0.9,2 2,2zM9,9l4.34,-4.34L12,10h9v2l-3,7H9V9zM1,9h4v12H1z",
    )
    private val likeMatrix = Matrix()
    private val likeScaledPath = Path()
    private var likeScaledSize = -1f
    private val likeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    /** 图标的深色轮廓：与正文黑边同款（描边一半在外，看起来才均匀）。 */
    private val likeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    /** 绘制时复用，避免每帧每个徽章都新建矩形。 */
    private val badgeRect = RectF()
    /** 官方 CDN 表情图画笔：线性过滤，不描边。 */
    private val emojiBitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    /** 绘制官方表情图时复用的目标矩形，避免每帧分配。 */
    private val emojiDstRect = RectF()
    /** 预渲染弹幕位图绘制画笔：双线性滤波保证高刷亚像素横移丝滑，不透明度直控无需重绘位图。 */
    private val bitmapDrawPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private val emojiPackListener: () -> Unit = {
        post {
            if (running && active.isNotEmpty()) {
                reseat(currentRenderPos(), remeasure = true)
                invalidate()
            }
        }
    }

    private fun emojiIconSize(): Float = paint.textSize * EMOJI_ICON_SCALE
    private fun emojiIconPad(): Float = (paint.textSize * EMOJI_ICON_PAD).coerceAtLeast(1f)

    private fun ensureLikePathScale(size: Float) {
        if (likeScaledSize == size) return
        val path = likePath ?: return
        likeMatrix.setScale(size / 24f, size / 24f)
        likeScaledPath.set(path)
        likeScaledPath.transform(likeMatrix)
        likeScaledSize = size
    }

    private fun precomputeOutlineSpans(text: String): List<OutlineSpan> {
        val ranges = DanmakuEmoji.emojiRanges(text)
        if (ranges.isEmpty()) return listOf(OutlineSpan(0, text.length, 0f))
        val spans = ArrayList<OutlineSpan>(ranges.size + 1)
        var from = 0
        for (range in ranges) {
            if (from < range.first) {
                spans.add(OutlineSpan(from, range.first, paint.measureText(text, 0, from)))
            }
            from = range.last + 1
        }
        if (from < text.length) {
            spans.add(OutlineSpan(from, text.length, paint.measureText(text, 0, from)))
        }
        return spans
    }

    /** 将弹幕拆成文本段与官方 CDN 表情图段，并按当前字号一次性量好每段宽度与描边分段。 */
    private fun buildRuns(rawText: String): Pair<List<Run>, Float> {
        val segments = DanmakuEmoji.tokenize(rawText) { emojiPack.imageName(it) }
        if (segments.isEmpty()) return emptyList<Run>() to 0f
        val iconSlot = emojiIconSize() + emojiIconPad() * 2f
        val runs = ArrayList<Run>(segments.size)
        var total = 0f
        for (segment in segments) {
            when (segment) {
                is DanmakuEmoji.Segment.Text -> {
                    val w = paint.measureText(segment.text)
                    runs.add(Run.Text(segment.text, w, precomputeOutlineSpans(segment.text)))
                    total += w
                }
                is DanmakuEmoji.Segment.Icon -> {
                    if (emojiPack.bitmap(segment.imageName) != null) {
                        runs.add(Run.Icon(segment.imageName, DanmakuEmoji.display("[${segment.code}]"), iconSlot))
                        total += iconSlot
                    } else {
                        val fallback = DanmakuEmoji.display("[${segment.code}]")
                        val w = paint.measureText(fallback)
                        runs.add(Run.Text(fallback, w, precomputeOutlineSpans(fallback)))
                        total += w
                    }
                }
            }
        }
        return runs to total
    }

    init {
        isFocusable = false
        visibility = GONE
    }

    /** 文字中线相对基线的偏移（负数），缩放大 / 小弹幕时用 */
    private val centerOffsetPx: Float
        get() = (paint.ascent() + paint.descent()) / 2f

    /** 换成这条弹幕的颜色；深色字配白边，浅色字配黑边，彩色弹幕在任何画面上都看得清 */
    private fun applyItemColor(item: Active, alpha: Int) {
        val c = item.color
        if (c == 0xFFFFFF) return
        paint.color = Color.argb(alpha, Color.red(c), Color.green(c), Color.blue(c))
        val lum = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
        if (lum < 80) outlinePaint.color = Color.argb(alpha, 255, 255, 255)
    }

    private fun restoreItemColor(alpha: Int) {
        paint.color = Color.argb(alpha, 255, 255, 255)
        outlinePaint.color = Color.argb(alpha, 0, 0, 0)
    }

    private fun configureStylePaints(alpha: Int) {
        paint.alpha = alpha
        if (effect == DanmakuPrefs.EFFECT_SHADOW) {
            paint.setShadowLayer(paint.textSize / 6f, 0f, 0f, Color.argb(alpha, 0, 0, 0))
        } else {
            paint.clearShadowLayer()
        }
        outlinePaint.alpha = alpha
        badgeTextPaint.alpha = alpha
        badgeBorderPaint.alpha = alpha
        badgeOutlinePaint.alpha = alpha
        badgeShadePaint.alpha = if (effect == DanmakuPrefs.EFFECT_STROKE) {
            alpha
        } else {
            (alpha * 0.45f).toInt().coerceIn(0, 255)
        }
        likeStrokePaint.alpha = when (effect) {
            DanmakuPrefs.EFFECT_STROKE -> alpha
            DanmakuPrefs.EFFECT_SHADOW -> (alpha * 0.45f).toInt().coerceIn(0, 255)
            else -> 0
        }
        likeFillPaint.alpha = alpha
        emojiBitmapPaint.alpha = alpha
        if (effect == DanmakuPrefs.EFFECT_SHADOW) {
            badgeTextPaint.setShadowLayer(
                badgeTextPaint.textSize / 6f, 0f, 0f,
                Color.argb(alpha, 0, 0, 0),
            )
        } else {
            badgeTextPaint.clearShadowLayer()
        }
    }

    /* ---- 位图复用池：弹幕多的时候每条都新建 / 回收位图，GC 会把播放卡住 ---- */

    private val bitmapPool = ArrayList<Bitmap>()

    /** 取一张至少 [w]×[h] 的透明位图：优先复用池里高度相同、宽度合适的 */
    private fun obtainBitmap(w: Int, h: Int): Bitmap? {
        for (i in bitmapPool.size - 1 downTo 0) {
            val b = bitmapPool[i]
            if (b.isRecycled) {
                bitmapPool.removeAt(i)
                continue
            }
            if (b.height == h && b.width >= w && b.width <= w + w / 2 + 64) {
                bitmapPool.removeAt(i)
                b.eraseColor(Color.TRANSPARENT)
                return b
            }
        }
        // 宽度按 64px 取整，复用命中率更高
        val bw = ((w + 63) / 64) * 64
        return try {
            Bitmap.createBitmap(bw, h, Bitmap.Config.ARGB_8888)
        } catch (_: Throwable) {
            null
        }
    }

    private fun releaseBitmap(item: Active) {
        val bmp = item.bitmap
        item.bitmap = null
        item.bitmapAttempted = false
        if (bmp == null || bmp.isRecycled) return
        if (bitmapPool.size < POOL_MAX) bitmapPool.add(bmp) else bmp.recycle()
    }

    private fun drainPool() {
        for (b in bitmapPool) if (!b.isRecycled) b.recycle()
        bitmapPool.clear()
    }

    private fun buildItemBitmap(item: Active) {
        releaseBitmap(item)
        if (active.size > MAX_CACHED_BITMAPS) return
        val metrics = paint.fontMetrics
        val centerOffset = (metrics.ascent + metrics.descent) / 2f
        val iconSize = emojiIconSize()
        val badgeHalfH = (item.badgeLayout?.height ?: 0f) / 2f
        val strokePad = maxOf(outlinePaint.strokeWidth, badgeShadePaint.strokeWidth) + 2f
        val shadowPad = if (effect == DanmakuPrefs.EFFECT_SHADOW) paint.textSize / 3f + 4f else 0f
        val pad = ceil(maxOf(strokePad, shadowPad))
        val minY = minOf(metrics.top, centerOffset - iconSize / 2f, centerOffset - badgeHalfH)
        val maxY = maxOf(metrics.bottom, centerOffset + iconSize / 2f, centerOffset + badgeHalfH)
        val bmpWidth = ceil(item.width + pad * 2f).toInt()
        val bmpHeight = ceil(maxY - minY + pad * 2f).toInt()
        if (bmpWidth <= 0 || bmpHeight <= 0 || bmpWidth > MAX_BITMAP_WIDTH || bmpHeight > MAX_BITMAP_HEIGHT) return
        val bmp = obtainBitmap(bmpWidth, bmpHeight) ?: return
        val padLeft = pad
        val padTop = ceil(-minY + pad)
        configureStylePaints(255)
        applyItemColor(item, 255)
        val offscreen = Canvas(bmp)
        drawItemDirect(offscreen, item, padLeft, padTop)
        restoreItemColor(255)
        item.bitmap = bmp
        item.padLeft = padLeft
        item.padTop = padTop
    }

    private fun buildItemBitmapWithinBudget(item: Active) {
        if (item.bitmap != null || item.bitmapAttempted) return
        if (bitmapsBuiltThisFrame >= MAX_BITMAPS_PER_FRAME) return
        if (active.size > MAX_CACHED_BITMAPS) return
        buildItemBitmap(item)
        item.bitmapAttempted = true
        bitmapsBuiltThisFrame++
    }

    private fun rebuildAllBitmaps() {
        bitmapsBuiltThisFrame = 0
        for (i in 0 until active.size) {
            val item = active[i]
            releaseBitmap(item)
            buildItemBitmapWithinBudget(item)
        }
    }

    private fun clearActive() {
        for (i in 0 until active.size) releaseBitmap(active[i])
        active.clear()
    }

    /**
     * Applies the user's rendering preferences. Font, speed, opacity, effect and density updates
     * all keep flying comments smoothly anchored at their exact on-screen position.
     */
    fun applyPrefs(
        opacityPct: Int,
        font: Int,
        speed: Int,
        effect: Int,
        density: Int = DanmakuPrefs.DENSITY_DEFAULT,
    ) {
        val oldTextSize = paint.textSize
        val oldEffect = this.effect
        val oldCrossMs = currentCrossMs

        userAlpha = DanmakuPrefs.opacity(opacityPct) * 255 / 100
        bitmapDrawPaint.alpha = userAlpha
        paint.textSize = baseTextSize * DanmakuPrefs.fontScale(font)
        this.effect = DanmakuPrefs.effect(effect)

        outlinePaint.textSize = paint.textSize
        outlinePaint.strokeWidth = (paint.textSize / 14f).coerceAtLeast(1f)
        badgeTextPaint.textSize = paint.textSize * BADGE_TEXT_SCALE
        badgeOutlinePaint.textSize = badgeTextPaint.textSize
        badgeOutlinePaint.strokeWidth = (badgeTextPaint.textSize / 14f).coerceAtLeast(1f)
        badgeBorderPaint.strokeWidth = badgeDim(BADGE_STROKE)
        badgeShadePaint.strokeWidth = badgeDim(BADGE_STROKE + BADGE_RIM * 2)
        likeStrokePaint.strokeWidth = badgeDim(BADGE_RIM * 2)
        ensureLikePathScale(paint.textSize * BADGE_HEIGHT * BADGE_ICON_RATIO)
        configureStylePaints(255)

        val newCrossMs = (baseCrossMs * DanmakuPrefs.speedScale(speed)).toLong().coerceAtLeast(1)
        val newLinePitch = DanmakuPrefs.densityLinePitch(density)
        val newGapPx = DanmakuPrefs.densityGapDp(density) * resources.displayMetrics.density
        val sizeChanged = paint.textSize != oldTextSize
        val effectChanged = this.effect != oldEffect
        val speedChanged = newCrossMs != oldCrossMs
        val densityChanged = newLinePitch != linePitch || newGapPx != gapPx

        if (speedChanged && active.isNotEmpty() && width > 0 && oldCrossMs > 0) {
            val pos = currentRenderPos()
            val ratio = newCrossMs.toDouble() / oldCrossMs.toDouble()
            for (i in 0 until active.size) {
                val item = active[i]
                item.anchorMs = pos - (pos - item.anchorMs) * ratio
            }
        }
        currentCrossMs = newCrossMs
        linePitch = newLinePitch
        gapPx = newGapPx
        relayout()

        if (sizeChanged || effectChanged) drainPool()
        when {
            sizeChanged -> reseat(currentRenderPos(), remeasure = true)
            effectChanged -> rebuildAllBitmaps()
            densityChanged && active.isNotEmpty() -> reseat(currentRenderPos(), remeasure = false)
        }
        invalidate()
    }

    /** 重排屏上弹幕：可选按当前字号重新量宽度，然后按从右到左的顺序重新找轨道。 */
    private fun reseat(position: Double, remeasure: Boolean) {
        val carried = ArrayList(active)
        active.clear()
        val kept = ArrayList<Active>(carried.size)
        for (i in 0 until carried.size) {
            val item = carried[i]
            val progress = (position - item.anchorMs) / currentCrossMs.toDouble()
            if (item.fixed != 0) {
                if (expired(item, position)) releaseBitmap(item) else kept.add(item)
                continue
            }
            if (progress < 0.0 || progress >= 1.0) {
                releaseBitmap(item)
                continue
            }
            val next = if (remeasure) {
                releaseBitmap(item)
                val (runs, textWidth) = buildRuns(item.danmaku.text)
                val badgeLayout = item.badge?.let(::badgeMetrics)
                Active(
                    danmaku = item.danmaku,
                    text = item.text,
                    runs = runs,
                    textWidth = textWidth,
                    width = textWidth + badgeTotalWidth(badgeLayout),
                    badge = item.badge,
                    badgeLayout = badgeLayout,
                    track = item.track,
                    anchorMs = position - progress * currentCrossMs.toDouble(),
                    scale = item.scale,
                    color = item.color,
                    fixed = item.fixed,
                )
            } else {
                item.anchorMs = position - progress * currentCrossMs.toDouble()
                item
            }
            kept.add(next)
        }
        kept.sortByDescending { x(it, position) }
        bitmapsBuiltThisFrame = 0
        for (i in 0 until kept.size) {
            val item = kept[i]
            if (item.fixed != 0) {
                if (item.track < tracks) active.add(item) else releaseBitmap(item)
                continue
            }
            val track = (0 until tracks).firstOrNull { candidate ->
                active.none { it.fixed == 0 && it.track == candidate && overlaps(it, item, position) }
            }
            if (track != null) {
                item.track = track
                active.add(item)
                if (item.bitmap == null) buildItemBitmapWithinBudget(item)
            } else {
                releaseBitmap(item)
            }
        }
        lastEmit = position.toLong()
        dirty = true
    }

    private fun relayout() {
        laidOutWidth = width
        laidOutHeight = height
        if (width <= 0 || height <= 0 || currentCrossMs <= 0) return
        pxPerMs = width.toFloat() / currentCrossMs
        val metrics = paint.fontMetrics
        val ink = (metrics.descent - metrics.ascent).coerceAtLeast(1f)
        lineHeight = ink * linePitch
        val band = if (bandHeightPx > 0f) minOf(bandHeightPx, height.toFloat()) else height.toFloat()
        tracks = round(band / lineHeight + TRACK_ROUND_BIAS).toInt().coerceAtLeast(1)
    }

    /** 告知视图“用户选的那块带子有多高”，视图自身高度可以比它多一点用于越界绘制。 */
    fun setBandHeight(px: Float) {
        if (bandHeightPx == px) return
        bandHeightPx = px
        relayout()
        invalidate()
    }

    /**
     * [position] reports playback milliseconds; [isPlaying] freezes the smooth clock while paused
     * or buffering; [playbackSpeed] matches variable playback rates; [needMore] is raised on the
     * UI thread about once a second while playback advances.
     */
    fun bind(
        loader: DanmakuSource,
        position: () -> Long,
        needMore: (Long) -> Unit = {},
        isPlaying: () -> Boolean = { true },
        playbackSpeed: () -> Float = { 1f },
    ) {
        unbind()
        this.loader = loader
        positionProvider = position
        playingProvider = isPlaying
        speedProvider = playbackSpeed
        this.needMore = needMore
        val start = position().coerceAtLeast(0L)
        lastEmit = start
        renderPosMs = start.toDouble()
        renderPosInitialized = true
        lastFrameNanos = 0L
        lastPumpAt = 0L
        running = true
        visibility = VISIBLE
        emojiPack.addListener(emojiPackListener)
        if (emojiPack === DanmakuEmojiPack.store) {
            DanmakuEmojiPack.prepareIfNeeded(context)
        } else {
            emojiPack.prepareAsync()
        }
        postOnAnimation(frame)
    }

    fun setBlockedFilter(filter: (String) -> Boolean) {
        blocked = filter
        var removed = false
        for (i in active.size - 1 downTo 0) {
            if (blocked(active[i].text)) {
                releaseBitmap(active[i])
                active.removeAt(i)
                removed = true
            }
        }
        if (removed) {
            dirty = true
            invalidate()
        }
    }

    fun unbind() {
        running = false
        removeCallbacks(frame)
        emojiPack.removeListener(emojiPackListener)
        loader = null
        needMore = {}
        playingProvider = { true }
        speedProvider = { 1f }
        clearActive()
        drainPool()
        lastEmit = -1L
        renderPosMs = 0.0
        renderPosInitialized = false
        lastFrameNanos = 0L
        visibility = GONE
    }

    override fun onDetachedFromWindow() {
        running = false
        removeCallbacks(frame)
        emojiPack.removeListener(emojiPackListener)
        clearActive()
        drainPool()
        super.onDetachedFromWindow()
    }

    /** Playback jumped; comments on screen belong to the old position. */
    fun seekTo(positionMs: Long) {
        clearActive()
        val pos = positionMs.coerceAtLeast(0L)
        lastEmit = pos
        renderPosMs = pos.toDouble()
        renderPosInitialized = true
        lastFrameNanos = 0L
        dirty = true
        invalidate()
    }

    /**
     * Orientation change (or any resize) keeps the comments already on screen: each one resumes
     * at the same share of its crossing time in the new width, and is re-seated into a free track
     * for the new height. Only comments that would overlap every track are dropped.
     */
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val hasCarried = oldw > 0 && oldh > 0 && active.isNotEmpty()
        val position = if (hasCarried) currentRenderPos() else 0.0
        relayout()
        if (hasCarried) {
            reseat(position, remeasure = false)
        } else {
            clearActive()
        }
        invalidate()
    }

    /** Two comments collide on a track when their text boxes (plus a gap) intersect. */
    private fun overlaps(first: Active, second: Active, position: Double): Boolean {
        val firstLeft = x(first, position)
        val secondLeft = x(second, position)
        return firstLeft < secondLeft + second.w + gapPx && secondLeft < firstLeft + first.w + gapPx
    }

    private val frame = object : Runnable {
        override fun run() {
            if (!running) return
            step()
            postOnAnimation(this)
        }
    }

    private fun currentRenderPos(): Double =
        if (renderPosInitialized) renderPosMs else positionProvider().coerceAtLeast(0L).toDouble()

    /**
     * 滚动弹幕的位置。每条弹幕「从右边进到完全离开左边」用的时间相同（[currentCrossMs]），
     * 所以长的跑得快、短的跑得慢 —— B 站 / DanmakuFlameMaster 的做法，整屏错落有致，不再全是一个速度。
     * 固定弹幕（顶部 / 底部）水平居中不动。
     */
    private fun x(item: Active, position: Double): Float {
        if (item.fixed != 0) return (width - item.w) / 2f
        return (width.toDouble() - (position - item.anchorMs) * speedOf(item)).toFloat()
    }

    /** px / ms */
    private fun speedOf(item: Active): Double =
        if (currentCrossMs <= 0) 0.0 else (width.toDouble() + item.w) / currentCrossMs.toDouble()

    /** 固定弹幕停留多久（跟着速度档位走） */
    private fun fixedLifeMs(): Double = currentCrossMs.toDouble() * 0.5

    private fun expired(item: Active, position: Double): Boolean =
        if (item.fixed != 0) position - item.anchorMs > fixedLifeMs() || position < item.anchorMs - 500.0
        else x(item, position) + item.w < 0f

    private fun step() {
        val loader = loader ?: return
        if (width == 0) return
        if (width != laidOutWidth || height != laidOutHeight) relayout()
        bitmapsBuiltThisFrame = 0

        val playerPos = positionProvider().coerceAtLeast(0L)
        val playing = playingProvider()
        val nowNanos = System.nanoTime()

        if (!renderPosInitialized) {
            renderPosMs = playerPos.toDouble()
            renderPosInitialized = true
            lastEmit = playerPos
            lastFrameNanos = if (playing) nowNanos else 0L
        }

        // Detect seeks (backward or large forward jumps) against the smooth render clock.
        if (playerPos < lastEmit - SEEK_TOLERANCE_MS ||
            playerPos - lastEmit > SEEK_FORWARD_MS ||
            abs(playerPos.toDouble() - renderPosMs) > HARD_SYNC_DRIFT_MS
        ) {
            val isSeek = playerPos < lastEmit - SEEK_TOLERANCE_MS || playerPos - lastEmit > SEEK_FORWARD_MS
            if (isSeek) {
                clearActive()
                lastEmit = playerPos
            }
            renderPosMs = playerPos.toDouble()
            lastFrameNanos = if (playing) nowNanos else 0L
            dirty = true
        } else if (playing) {
            if (lastFrameNanos > 0L) {
                val dtMs = ((nowNanos - lastFrameNanos).coerceIn(0L, MAX_FRAME_DT_NANOS)) / 1_000_000.0
                val rate = speedProvider().coerceIn(0.25f, 4.0f).toDouble()
                renderPosMs += dtMs * rate
                val drift = playerPos.toDouble() - renderPosMs
                if (abs(drift) > SOFT_SYNC_DEADBAND_MS) {
                    renderPosMs += drift * SOFT_SYNC_GAIN
                }
            }
            lastFrameNanos = nowNanos
        } else {
            lastFrameNanos = 0L
            if (abs(playerPos.toDouble() - renderPosMs) > PAUSE_SYNC_THRESHOLD_MS) {
                renderPosMs = playerPos.toDouble()
                dirty = true
            }
        }

        val emitPos = renderPosMs.toLong().coerceAtLeast(0L)
        if (lastEmit < 0L) lastEmit = emitPos
        if (emitPos > lastEmit) {
            val incoming = loader.between(lastEmit, emitPos)
            if (incoming.isNotEmpty()) {
                // 弹幕密集时的关键：每帧先算一次各轨道「最右一条的右边缘」（O(屏上条数)），
                // 新弹幕只看轨道有没有空位（O(轨道数)），没空位就直接丢，不再量字宽、不建对象；
                // 每帧最多放 MAX_EMITS_PER_FRAME 条、同屏最多 MAX_ACTIVE 条，超出的就是「刷屏」，丢掉
                computeTrackTails(renderPosMs)
                var emitted = 0
                for (i in 0 until incoming.size) {
                    if (emitted >= MAX_EMITS_PER_FRAME || active.size >= maxActive) break
                    if (emit(incoming[i], renderPosMs)) emitted++
                    else if (!anyTrackFree()) break
                }
                dirty = true
            }
            lastEmit = emitPos
        }

        val nowElapsed = SystemClock.elapsedRealtime()
        if (playerPos > 0L && nowElapsed - lastPumpAt > 1_000L) {
            lastPumpAt = nowElapsed
            needMore(playerPos)
        }

        for (i in active.size - 1 downTo 0) {
            val item = active[i]
            if (expired(item, renderPosMs)) {
                releaseBitmap(item)
                active.removeAt(i)
                dirty = true
            }
        }

        // Spread bitmap rasterization across frames so a burst of entering comments never blows a 120Hz frame budget.
        if (bitmapsBuiltThisFrame < MAX_BITMAPS_PER_FRAME) {
            for (i in 0 until active.size) {
                if (bitmapsBuiltThisFrame >= MAX_BITMAPS_PER_FRAME) break
                val item = active[i]
                if (item.bitmap == null && !item.bitmapAttempted) {
                    buildItemBitmapWithinBudget(item)
                }
            }
        }

        // Drive every VSync frame smoothly whenever comments are flying during playback.
        if (playing && active.isNotEmpty()) dirty = true

        if (dirty) {
            dirty = false
            invalidate()
        }
    }

    /** 每条轨道上最右一条弹幕的右边缘（px）；没有弹幕的轨道是负无穷 */
    private var trackTails = FloatArray(0)
    /** 每条轨道最右那条弹幕的速度（px/ms），判断新弹幕会不会追尾 */
    private var trackTailSpeeds = DoubleArray(0)
    /** 顶部 / 底部固定弹幕：每行被占到什么时候（播放毫秒） */
    private var topBusy = DoubleArray(0)
    private var bottomBusy = DoubleArray(0)

    /** 同屏最多几条（设置里可调） */
    var maxActive = 100

    /** true = 弹幕带子贴在屏幕底部、从下往上排 */
    var fromBottom = false
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }

    private fun computeTrackTails(position: Double) {
        if (trackTails.size != tracks || trackTailSpeeds.size != tracks) {
            trackTails = FloatArray(tracks)
            trackTailSpeeds = DoubleArray(tracks)
        }
        java.util.Arrays.fill(trackTails, Float.NEGATIVE_INFINITY)
        java.util.Arrays.fill(trackTailSpeeds, 0.0)
        for (i in 0 until active.size) {
            val item = active[i]
            if (item.fixed != 0 || item.track !in 0 until tracks) continue
            val right = x(item, position) + item.w
            if (right > trackTails[item.track]) {
                trackTails[item.track] = right
                trackTailSpeeds[item.track] = speedOf(item)
            }
        }
    }

    /**
     * 新弹幕（速度 [vn]）能不能放进 [track]：前一条的尾巴已经完全进屏（留出间距），
     * 并且新的比它快时，在前一条离开屏幕之前追不上它（不追尾）。
     */
    private fun trackFits(track: Int, vn: Double): Boolean {
        val tail = trackTails[track]
        val w = width.toFloat()
        if (tail == Float.NEGATIVE_INFINITY) return true
        if (tail >= w - gapPx) return false
        val vt = trackTailSpeeds[track]
        if (vn <= vt || vt <= 0.0 || tail <= 0f) return true
        // 追上要的时间 ≥ 前一条离开要的时间
        return (w - tail - gapPx) * vt >= tail * (vn - vt)
    }

    private fun trackFree(track: Int): Boolean = trackTails[track] < width.toFloat() - gapPx

    private fun anyTrackFree(): Boolean {
        for (t in 0 until tracks) if (trackFree(t)) return true
        return false
    }

    /** B 站字号档位 → 缩放：18 小 0.82、25 标准 1、36 大 1.3 */
    private fun sizeScale(size: Int): Float = when {
        size <= 0 -> 1f
        size < 22 -> 0.82f
        size > 30 -> 1.3f
        else -> 1f
    }

    /** 放一条新弹幕；返回 false 表示没放上（被屏蔽 / 没有空轨道） */
    private fun emit(comment: Danmaku, position: Double): Boolean {
        if (pxPerMs <= 0f) return false
        if (trackTails.size != tracks) computeTrackTails(position)
        if (topBusy.size != tracks) {
            topBusy = DoubleArray(tracks)
            bottomBusy = DoubleArray(tracks)
        }
        val fixed = when (comment.mode) {
            5 -> 1
            4 -> 2
            else -> 0
        }
        // 滚动弹幕：先看有没有轨道的入口空着（不用量字），全满就直接丢
        if (fixed == 0 && !anyTrackFree()) return false
        // 固定弹幕：找一行空着的（顶部从上往下找，底部从下往上找）
        var fixedTrack = -1
        if (fixed != 0) {
            val busy = if (fixed == 1) topBusy else bottomBusy
            for (t in 0 until tracks) {
                if (busy[t] <= position) {
                    fixedTrack = t
                    break
                }
            }
            if (fixedTrack < 0) return false
        }
        if (blocked(comment.text)) return false
        val text = DanmakuEmoji.display(comment.text)
        val (runs, textWidth) = buildRuns(comment.text)
        val badge = DanmakuBadge.label(comment.diggCount)
        val badgeLayout = badge?.let(::badgeMetrics)
        val totalWidth = textWidth + badgeTotalWidth(badgeLayout)
        // Anchor entering comments smoothly at the current render clock (clamped close to offset)
        // so a slight polling delay never makes a comment pop in mid-screen.
        val anchor = if (abs(position - comment.offsetMs.toDouble()) <= 120.0) {
            comment.offsetMs.toDouble()
        } else {
            position
        }
        val scale = sizeScale(comment.size)
        var chosen = fixedTrack
        if (fixed == 0) {
            val vn = (width.toDouble() + totalWidth * scale) / currentCrossMs.toDouble()
            for (offset in 0 until tracks) {
                val track = (nextTrack + offset) % tracks
                if (trackFits(track, vn)) {
                    chosen = track
                    break
                }
            }
            if (chosen < 0) return false
        }
        val item = Active(
            danmaku = comment,
            text = text,
            runs = runs,
            textWidth = textWidth,
            width = totalWidth,
            badge = badge,
            badgeLayout = badgeLayout,
            track = chosen,
            anchorMs = anchor,
            scale = scale,
            color = comment.color and 0xFFFFFF,
            fixed = fixed,
        )
        active.add(item)
        if (fixed == 0) {
            trackTails[chosen] = x(item, position) + item.w
            trackTailSpeeds[chosen] = speedOf(item)
            nextTrack = (chosen + 1) % tracks
        } else {
            val busy = if (fixed == 1) topBusy else bottomBusy
            busy[chosen] = anchor + fixedLifeMs()
        }
        buildItemBitmapWithinBudget(item)
        return true
    }

    /** 这条弹幕所在行的顶边（px）：底部固定弹幕从带子底部往上数；「从底部开始」时整块带子贴在屏幕底部 */
    private fun trackTop(item: Active): Float {
        val fromTopIndex = if (item.fixed == 2) tracks - 1 - item.track else item.track
        val bandH = tracks * lineHeight
        return if (fromBottom) height - bandH + fromTopIndex * lineHeight else fromTopIndex * lineHeight
    }

    private val dstRect = android.graphics.RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (active.isEmpty()) return
        val position = currentRenderPos()
        val widthF = width.toFloat()
        val baseline = -paint.ascent()
        var fallbackAlphaApplied = false
        for (i in 0 until active.size) {
            val item = active[i]
            val x = x(item, position)
            if (x > widthF || x + item.w < 0f) continue
            if (item.fixed != 0 && expired(item, position)) continue
            val y = trackTop(item) + baseline
            val bmp = item.bitmap
            if (bmp != null && !bmp.isRecycled) {
                if (item.scale == 1f) {
                    canvas.drawBitmap(bmp, x - item.padLeft, y - item.padTop, bitmapDrawPaint)
                } else {
                    // 大 / 小弹幕：以文字中线为轴缩放，仍然居中在这一行上
                    val cy = y + centerOffsetPx
                    val left = x - item.padLeft * item.scale
                    val top = cy - (item.padTop + centerOffsetPx) * item.scale
                    dstRect.set(left, top, left + bmp.width * item.scale, top + bmp.height * item.scale)
                    canvas.drawBitmap(bmp, null, dstRect, bitmapDrawPaint)
                }
            } else if (!item.bitmapAttempted) {
                // 位图下一两帧就排好（刚从右边缘进来，晚一帧看不出来）；
                // 不再现场逐字描边画 —— 那正是弹幕一多就卡的原因
                continue
            } else {
                if (!fallbackAlphaApplied) {
                    configureStylePaints(userAlpha)
                    fallbackAlphaApplied = true
                }
                canvas.save()
                if (item.scale != 1f) canvas.scale(item.scale, item.scale, x, y + centerOffsetPx)
                applyItemColor(item, userAlpha)
                drawItemDirect(canvas, item, x, y)
                canvas.restore()
                restoreItemColor(userAlpha)
            }
        }
        if (fallbackAlphaApplied) {
            configureStylePaints(255)
        }
    }

    private fun drawItemDirect(canvas: Canvas, item: Active, x: Float, y: Float) {
        val metrics = paint.fontMetrics
        val centerOffset = (metrics.ascent + metrics.descent) / 2f
        val iconSize = emojiIconSize()
        val iconPad = emojiIconPad()
        val stroked = effect == DanmakuPrefs.EFFECT_STROKE
        if (item.runs.size == 1 && item.runs[0] is Run.Text) {
            val run = item.runs[0] as Run.Text
            if (stroked) drawOutline(canvas, run, x, y)
            canvas.drawText(run.text, x, y, paint)
        } else {
            var cursorX = x
            val iconTop = y + centerOffset - iconSize / 2f
            for (j in 0 until item.runs.size) {
                val run = item.runs[j]
                when (run) {
                    is Run.Text -> {
                        if (stroked) drawOutline(canvas, run, cursorX, y)
                        canvas.drawText(run.text, cursorX, y, paint)
                    }
                    is Run.Icon -> {
                        val bmp = emojiPack.bitmap(run.imageName)
                        if (bmp != null) {
                            emojiDstRect.set(
                                cursorX + iconPad,
                                iconTop,
                                cursorX + iconPad + iconSize,
                                iconTop + iconSize,
                            )
                            canvas.drawBitmap(bmp, null, emojiDstRect, emojiBitmapPaint)
                        } else {
                            canvas.drawText(run.fallback, cursorX, y, paint)
                        }
                    }
                }
                cursorX += run.width
            }
        }
        val badge = item.badge
        val badgeLayout = item.badgeLayout
        if (badge != null && badgeLayout != null) {
            drawBadge(canvas, badge, badgeLayout, x + item.textWidth + badgeDim(BADGE_GAP), y)
        }
    }

    /** 高赞弹幕的点赞数：白色描边圆角框内放大拇指与小一号数字，框内透明。 */
    private fun drawBadge(canvas: Canvas, badge: String, layout: BadgeMetrics, x: Float, baseline: Float) {
        val lineMetrics = paint.fontMetrics
        val centerY = baseline + (lineMetrics.ascent + lineMetrics.descent) / 2f
        val rect = badgeRect
        rect.set(x, centerY - layout.height / 2f, x + layout.width, centerY + layout.height / 2f)
        val corner = minOf(badgeDim(BADGE_CORNER), layout.height / 2f)
        val stroked = effect == DanmakuPrefs.EFFECT_STROKE
        val shadowed = effect == DanmakuPrefs.EFFECT_SHADOW

        if (stroked || shadowed) canvas.drawRoundRect(rect, corner, corner, badgeShadePaint)
        canvas.drawRoundRect(rect, corner, corner, badgeBorderPaint)

        val iconLeft = x + badgeDim(BADGE_H_PAD)
        val iconTop = centerY - layout.iconSize / 2f
        ensureLikePathScale(layout.iconSize)
        if (stroked || shadowed) drawLikePath(canvas, iconLeft, iconTop, likeStrokePaint)
        drawLikePath(canvas, iconLeft, iconTop, likeFillPaint)

        val textMetrics = badgeTextPaint.fontMetrics
        val textBaseline = centerY - (textMetrics.ascent + textMetrics.descent) / 2f
        val textLeft = iconLeft + layout.iconSize + badgeDim(BADGE_ICON_GAP)
        if (stroked) canvas.drawText(badge, textLeft, textBaseline, badgeOutlinePaint)
        canvas.drawText(badge, textLeft, textBaseline, badgeTextPaint)
    }

    private fun drawLikePath(canvas: Canvas, left: Float, top: Float, paint: Paint) {
        if (likePath == null) return
        canvas.save()
        canvas.translate(left, top)
        canvas.drawPath(likeScaledPath, paint)
        canvas.restore()
    }

    private fun badgeTotalWidth(layout: BadgeMetrics?): Float =
        if (layout == null) 0f else badgeDim(BADGE_GAP) + layout.width

    private fun drawOutline(canvas: Canvas, run: Run.Text, x: Float, y: Float) {
        val spans = run.outlineSpans
        for (i in 0 until spans.size) {
            val span = spans[i]
            canvas.drawText(run.text, span.start, span.end, x + span.offsetX, y, outlinePaint)
        }
    }

    companion object {
        private const val EMOJI_ICON_SCALE = 1.15f
        private const val EMOJI_ICON_PAD = 0.06f
        private const val BASE_FONT_DP = 18f
        private const val BADGE_TEXT_SCALE = 0.82f
        private const val BADGE_HEIGHT = 0.9f
        private const val BADGE_ICON_RATIO = 0.82f
        private const val BADGE_STROKE = 1f
        private const val BADGE_RIM = 0.5f
        private const val BADGE_CORNER = 3f
        private const val BADGE_H_PAD = 4f
        private const val BADGE_ICON_GAP = 2f
        private const val BADGE_GAP = 6f
        private const val SEEK_TOLERANCE_MS = 250L
        private const val SEEK_FORWARD_MS = 1_000L
        private const val TRACK_ROUND_BIAS = 0.05f
        private const val MAX_FRAME_DT_NANOS = 50_000_000L
        private const val SOFT_SYNC_DEADBAND_MS = 45.0
        private const val SOFT_SYNC_GAIN = 0.12
        private const val HARD_SYNC_DRIFT_MS = 280.0
        private const val PAUSE_SYNC_THRESHOLD_MS = 60.0
        /** 同屏位图上限（以前 48：超过就整屏逐字描边现画，弹幕一多就卡） */
        private const val MAX_CACHED_BITMAPS = 200
        private const val MAX_BITMAPS_PER_FRAME = 4
        /** 同屏弹幕上限、每帧最多新放几条：超出的是刷屏，直接丢 */
        private const val MAX_ACTIVE = 160
        private const val MAX_EMITS_PER_FRAME = 6
        /** 位图复用池大小 */
        private const val POOL_MAX = 48
        private const val MAX_BITMAP_WIDTH = 2048
        private const val MAX_BITMAP_HEIGHT = 256
    }
}

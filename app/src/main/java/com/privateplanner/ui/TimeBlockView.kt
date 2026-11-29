package com.privateplanner.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.os.SystemClock
import android.text.TextPaint
import android.util.LongSparseArray
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import com.privateplanner.domain.BlockLayout
import com.privateplanner.domain.MovePlacement
import com.privateplanner.domain.PlannerBlock
import com.privateplanner.domain.TimeFormatter
import com.privateplanner.domain.TimeSnapper
import com.privateplanner.domain.getPastelTrio
import com.privateplanner.domain.cleanTitle
import com.privateplanner.domain.locationTag
import com.privateplanner.domain.bagTag
import com.privateplanner.domain.isTimelineLocked
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

private const val DurationVisibleMinWidthDp = 112f
private const val DurationMaxReserveFraction = 0.34f

internal fun compositedTileBackground(background: Int, palette: PlannerPalette, active: Boolean): Int =
    compositeOver(withAlpha(background, if (palette.LightBackground) {
        if (active) 0.70f else 0.86f
    } else {
        if (active) 0.55f else 0.65f
    }), palette.Paper)

internal fun tileInkFor(palette: PlannerPalette): Int =
    if (palette.LightBackground) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()

internal fun durationReserveDp(
    tileWidthDp: Float,
    fontScale: Float
): Float {
    if (tileWidthDp < DurationVisibleMinWidthDp) return 0f
    return min(tileWidthDp * DurationMaxReserveFraction, 7 * 14f * fontScale * 0.58f + 12f)
}

internal fun titleFollowOffsetPx(
    density: Float,
    scrollPx: Int,
    blockTop: Float,
    visualHeight: Float,
    headerBottomPx: Int
): Int {
    if (headerBottomPx <= 0) return 0
    val desiredTitleTop = scrollPx + headerBottomPx + 6f * density - TimelineTopClearance * density - blockTop * density
    val maxOffset = max(visualHeight - 56f, 0f) * density
    return Math.round((desiredTitleTop - 8f * density).coerceAtLeast(0f).coerceAtMost(maxOffset))
}

internal val TilePaint = Paint(Paint.ANTI_ALIAS_FLAG)
private val TextPaints = LongSparseArray<TextPaint>()

internal fun Context.tilePaint(size: Float, weight: Int): TextPaint {
    val key = (sp(size) * 64f).toLong() * 1000 + weight
    return TextPaints[key] ?: textPaint(size, weight).also { TextPaints.put(key, it) }
}

internal const val RenameAction = 0x7f000001
internal const val DeleteAction = 0x7f000002
internal const val EarlierAction = 0x7f000003
internal const val LaterAction = 0x7f000004
internal const val ShortenAction = 0x7f000005
internal const val LengthenAction = 0x7f000006
internal const val PreviousDayAction = 0x7f000007
internal const val NextDayAction = 0x7f000008
internal const val WeekAction = 0x7f000009

private const val Idle = 0
private const val Pending = 1
private const val Moving = 2
private const val Resizing = 3
private const val Done = 4

internal class TimeBlockView(
    context: Context,
    private val host: TimelineHost,
    private val day: DayView,
    block: PlannerBlock,
    columns: BlockLayout
) : View(context), EdgeDragged, Runnable {
    private val density = resources.displayMetrics.density
    private val hourPx = HourHeight * density

    var block = block
        private set
    var columns = columns
        private set

    var retained = false

    private val displayedStartMinutes: Int
        get() = when {
            phase == Moving -> lastSnapped
            day.carried != 0 && day.isLifted(block.id) -> block.startMinutes + day.carried
            else -> block.startMinutes
        }

    val heldStill: Boolean get() = phase == Moving && !hasDraggedAfterHold

    val displayedDurationMinutes: Int
        get() = if (phase == Resizing) lastSnapped else block.durationMinutes

    private var tileWidth = 0f
    private var visualHeight = 0f
    private var visualOffsetPx = 0
    private var visualHeightPx = 0

    private var contentStale = true
    private var title: TextBlock? = null
    private var locBlock: TextBlock? = null
    private var bagBlock: TextBlock? = null
    private var meta: TextBlock? = null
    private var metaStart = NoPreviewMinutes
    private var metaScale = 1f
    private var duration: TextBlock? = null

    private var titleX = 0
    private var titleY = 0
    private var locY = 0
    private var bagY = 0
    private var metaY = 0
    private var durationX = 0
    private var durationY = 0

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        describe()
    }

    fun bind(block: PlannerBlock, columns: BlockLayout) {
        val changed = this.block != block
        if (!changed && this.columns == columns) return
        val renamed = this.block.title != block.title
        val moved = this.block.startMinutes != block.startMinutes ||
            this.block.durationMinutes != block.durationMinutes || this.columns != columns
        this.block = block
        this.columns = columns
        if (moved) day.place(this)
        contentChanged(layout = renamed)
        if (changed) describe()
    }

    fun setVisual(tileWidth: Float, visualHeight: Float, visualOffsetPx: Int, visualHeightPx: Int) {
        val textChanged = this.tileWidth != tileWidth || this.visualHeight != visualHeight || this.visualHeightPx != visualHeightPx
        if (!textChanged && this.visualOffsetPx == visualOffsetPx) return
        this.tileWidth = tileWidth
        this.visualHeight = visualHeight
        this.visualOffsetPx = visualOffsetPx
        this.visualHeightPx = visualHeightPx
        contentChanged(layout = textChanged)
    }

    fun paletteChanged() = invalidate()

    fun carried() {
        if (meta != null) invalidate()
    }

    private var followOffset = 0

    fun scrolled() {
        if (visualHeight < LongTitlePinMinHeight) return
        val offset = titleOffset()
        if (offset != followOffset) {
            followOffset = offset
            invalidate()
        }
    }

    private fun titleOffset(): Int {
        val time = meta ?: return 0
        if (visualHeight < LongTitlePinMinHeight) return 0
        return min(
            titleFollowOffsetPx(density, host.scrollPx, heightForMinutes(displayedStartMinutes), visualHeight, host.headerFadeBottomPx),
            max(visualHeightPx - metaY - time.height - px(8f), 0)
        )
    }

    private fun contentChanged(layout: Boolean) {
        contentStale = contentStale || layout
        invalidate()
    }

    private fun describe() {
        contentDescription = "${block.cleanTitle()}, " +
            "${TimeFormatter.range(block.startMinutes, displayedDurationMinutes, " to ")}, " +
            "${TimeFormatter.duration(displayedDurationMinutes)}. Actions: Rename, Delete."
    }

    private fun px(dp: Float): Int = Math.round(dp * density)

    private fun layOutContent() {
        contentStale = false
        val height = visualHeight
        val reservePx = px(durationReserveDp(tileWidth, resources.configuration.fontScale))
        val endPadding = if (reservePx > 0) reservePx else px(8f)
        val start = px(10f)
        val columnWidth = max(width - start - endPadding, px(20f))

        val clean = block.cleanTitle().ifEmpty { block.title }
        val loc = block.locationTag()
        val bag = block.bagTag()

        // کوچک کردن خودکار فونت و فاصله‌ها تا تمام متن‌ها داخل ارتفاع باکس جا بشوند و بریده نشوند
        var scale = 1.0f
        var builtTitle: TextBlock? = null
        var builtLoc: TextBlock? = null
        var builtBag: TextBlock? = null
        var builtMeta: TextBlock? = null
        var tY = 0
        var lY = 0
        var bY = 0
        var mY = 0

        val bottomHandleSpace = px(if (height < 36f) 4f else 8f)
        val maxContentBottom = max(visualHeightPx - bottomHandleSpace, px(12f))

        while (true) {
            val topPad = max(px(2f), px(7f * scale))
            val gap = max(px(1f), px(2.5f * scale))

            val tSize = max(6.5f, 13.5f * scale)
            val subSize = max(6.0f, 11.5f * scale)
            val mSize = max(6.0f, 10.5f * scale)

            val tBlock = textBlock(
                clean,
                context.persianBlockPaint(tSize, 600),
                context.sp(tSize * 1.15f),
                columnWidth,
                maxLines = 100,
                ellipsis = false,
                maxHeight = Unbounded
            )

            var curY = topPad + tBlock.height
            var lBlock: TextBlock? = null
            var bBlock: TextBlock? = null

            // اگر باکس خیلی کوچک باشد (مثل 10 دقیقه‌ای)، لوکیشن و کیف در یک خط فشرده کنار هم می‌نشینند
            if (scale <= 0.62f && loc != null && bag != null) {
                curY += gap
                val combined = textBlock(
                    "📍 $loc  🎒 $bag",
                    context.persianBlockPaint(subSize, 500),
                    context.sp(subSize * 1.15f),
                    columnWidth,
                    maxLines = 4,
                    ellipsis = false,
                    maxHeight = Unbounded
                )
                lBlock = combined
                lY = curY
                curY += combined.height
            } else {
                if (loc != null) {
                    curY += gap
                    lBlock = textBlock(
                        "📍 $loc",
                        context.persianBlockPaint(subSize, 500),
                        context.sp(subSize * 1.15f),
                        columnWidth,
                        maxLines = 10,
                        ellipsis = false,
                        maxHeight = Unbounded
                    )
                    lY = curY
                    curY += lBlock.height
                }
                if (bag != null) {
                    curY += gap
                    bBlock = textBlock(
                        "🎒 $bag",
                        context.persianBlockPaint(subSize, 500),
                        context.sp(subSize * 1.15f),
                        columnWidth,
                        maxLines = 10,
                        ellipsis = false,
                        maxHeight = Unbounded
                    )
                    bY = curY
                    curY += bBlock.height
                }
            }

            // در باکس‌های خیلی باریک (10 دقیقه) اگر جا نبود زمان بازه نمایش داده نشود تا عنوان و تگ‌ها خوانا بمانند
            val showMeta = !(height < 26f && (loc != null || bag != null))
            var mBlock: TextBlock? = null
            if (showMeta) {
                curY += gap
                mBlock = timeText(columnWidth, Unbounded, scale)
                mY = curY
                curY += mBlock.height
            }

            tY = topPad
            builtTitle = tBlock
            builtLoc = lBlock
            builtBag = bBlock
            builtMeta = mBlock

            if (curY <= maxContentBottom || scale <= 0.46f) {
                // اگر کل محتوا از ارتفاع باکس کوچکتر بود و باکس خیلی کوتاه بود، عمودی وسط‌چین شود
                val spare = maxContentBottom - curY
                if (height < 36f && spare > px(2f)) {
                    val shift = spare / 2
                    tY += shift
                    lY += shift
                    bY += shift
                    mY += shift
                }
                break
            }
            scale -= 0.08f
        }

        title = builtTitle
        locBlock = builtLoc
        bagBlock = builtBag
        meta = builtMeta
        metaScale = scale
        titleX = start
        titleY = tY
        locY = lY
        bagY = bY
        metaY = mY

        duration = if (reservePx > 0) {
            val size = when {
                height < 32f -> 10.5f
                height < 64f -> 12f
                height < 128f -> 13f
                else -> 14f
            }
            val durationText = TimeFormatter.duration(displayedDurationMinutes)
            val paint = context.tilePaint(size, if (height >= 64f) 700 else 600)
            val textWidth = ceil(paint.measureText(durationText)).toInt()
            if (textWidth <= reservePx - px(12f)) textBlock(
                durationText,
                paint,
                context.sp(size + 2f),
                textWidth,
                maxLines = 1,
                maxHeight = visualHeightPx,
                fill = true
            ).also {
                durationX = width - px(8f) - it.width
                durationY = Math.round((visualHeightPx - it.height) / 2f)
            } else null
        } else null
    }

    private fun timeText(width: Int, height: Int, scale: Float = metaScale): TextBlock {
        metaStart = displayedStartMinutes
        val mSize = max(6.0f, 10.5f * scale)
        return textBlock(
            TimeFormatter.range(metaStart, displayedDurationMinutes),
            context.tilePaint(mSize, 400),
            context.sp(mSize * 1.2f),
            width,
            maxLines = 1,
            ellipsis = true,
            maxHeight = height,
            fill = true
        )
    }

    private val clipPath = android.graphics.Path()
    private val clipRect = android.graphics.RectF()

    override fun onDraw(canvas: Canvas) {
        if (contentStale) layOutContent()
        if (metaStart != displayedStartMinutes) meta = meta?.let { timeText(it.width, Unbounded, metaScale) }
        val active = phase == Moving || day.isLifted(block.id)

        val ink = 0xFF141414.toInt()
        val mutedInk = 0xFF333333.toInt()

        val w = width.toFloat()
        val h = visualHeightPx.toFloat()
        canvas.save()
        canvas.translate(0f, visualOffsetPx.toFloat())
        val radius = min((if (displayedDurationMinutes <= QuickResizeMaxDurationMinutes) 13f else 16f) * density, min(w, h) / 2f)

        val trio = getPastelTrio(block.startMinutes, block.id)

        // پیدا کردن ارتفاع دقیق هر سه بخش متن (عنوان، لوکیشن، لوازم)
        val safeH = max(h, 1f)
        val y1 = titleY + (title?.height ?: 0) / 2f
        val y2 = locBlock?.let { locY + it.height / 2f } ?: (h * 0.50f)
        val y3 = bagBlock?.let { bagY + it.height / 2f } ?: (h * 0.85f)

        val stop1 = (y1 / safeH).coerceIn(0.08f, 0.34f)
        val stop2 = (y2 / safeH).coerceIn(stop1 + 0.16f, 0.68f)
        val stop3 = (y3 / safeH).coerceIn(stop2 + 0.16f, 0.94f)

        // چرخه بسیار نرم و آرام برای حرکت مواج رنگ‌ها
        val nowMs = SystemClock.uptimeMillis()
        val t = (((nowMs + block.id * 1700L) % 9000L) / 9000.0) * 2.0 * Math.PI

        clipPath.reset()
        clipRect.set(0f, 0f, w, h)
        clipPath.addRoundRect(clipRect, radius, radius, android.graphics.Path.Direction.CW)

        canvas.save()
        canvas.clipPath(clipPath)

        // لایه پایه: گرادیان عمودی کاملاً محو و منطبق بر سه بخش متن
        TilePaint.reset()
        TilePaint.isAntiAlias = true
        TilePaint.style = Paint.Style.FILL
        TilePaint.alpha = 255
        TilePaint.shader = android.graphics.LinearGradient(
            0f, 0f, 0f, safeH,
            trio,
            floatArrayOf(stop1, stop2, stop3),
            android.graphics.Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, TilePaint)

        // لایه مواج (Mesh Flow): سه هاله بسیار نرم که مرز رنگ‌ها را مواج و بدون خط می‌کنند
        val blobR = max(max(w * 0.68f, h * 0.72f), 1f)

        val bx1 = w * (0.30f + 0.28f * sin(t).toFloat())
        val by1 = y1 + h * 0.08f * cos(t * 1.2).toFloat()
        TilePaint.shader = android.graphics.RadialGradient(
            bx1, by1, blobR,
            intArrayOf(withAlpha(trio[0], 0.85f), withAlpha(trio[0], 0.35f), withAlpha(trio[0], 0f)),
            floatArrayOf(0f, 0.55f, 1f),
            android.graphics.Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, TilePaint)

        val bx2 = w * (0.70f - 0.30f * sin(t + 1.9).toFloat())
        val by2 = y2 + h * 0.10f * sin(t * 1.1).toFloat()
        TilePaint.shader = android.graphics.RadialGradient(
            bx2, by2, blobR,
            intArrayOf(withAlpha(trio[1], 0.85f), withAlpha(trio[1], 0.35f), withAlpha(trio[1], 0f)),
            floatArrayOf(0f, 0.55f, 1f),
            android.graphics.Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, TilePaint)

        val bx3 = w * (0.45f + 0.30f * cos(t + 3.4).toFloat())
        val by3 = y3 + h * 0.08f * cos(t * 0.9).toFloat()
        TilePaint.shader = android.graphics.RadialGradient(
            bx3, by3, blobR,
            intArrayOf(withAlpha(trio[2], 0.85f), withAlpha(trio[2], 0.35f), withAlpha(trio[2], 0f)),
            floatArrayOf(0f, 0.55f, 1f),
            android.graphics.Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, TilePaint)

        canvas.restore()
        TilePaint.shader = null

        val follow = titleOffset()
        followOffset = follow
        title?.draw(canvas, titleX.toFloat(), (titleY + follow).toFloat(), ink)
        locBlock?.draw(canvas, titleX.toFloat(), (locY + follow).toFloat(), ink)
        bagBlock?.draw(canvas, titleX.toFloat(), (bagY + follow).toFloat(), ink)
        meta?.draw(canvas, titleX.toFloat(), (metaY + follow).toFloat(), mutedInk)
        duration?.draw(canvas, durationX.toFloat(), durationY.toFloat(), ink)

        if (isTimelineLocked) {
            val lockPaint = context.tilePaint(9f, 600).apply { color = mutedInk }
            canvas.drawText("🔒", w - px(22f).toFloat(), px(14f).toFloat(), lockPaint)
        }

        val handleWidth = ResizeHandleWidth * density
        val handleHeight = ResizeHandleHeight * density
        val handleLeft = (w - handleWidth) / 2f
        val handleTop = h - ResizeHandleBottomPadding * density - handleHeight
        TilePaint.color = withAlpha(ink, if (phase == Resizing) ResizeHandleHeldAlpha else ResizeHandleAlpha)
        canvas.drawRoundRect(
            handleLeft, handleTop, handleLeft + handleWidth, handleTop + handleHeight, handleHeight / 2f, handleHeight / 2f, TilePaint
        )

        val stroke = min(ceil((if (active) 1.5f else 1f) * density), ceil(min(w, h) / 2))
        val half = stroke / 2
        TilePaint.style = Paint.Style.STROKE
        TilePaint.strokeWidth = stroke
        TilePaint.color = withAlpha(ink, 0.22f)
        canvas.drawRoundRect(half, half, w - half, h - half, max(radius - half, 0f), max(radius - half, 0f), TilePaint)
        canvas.restore()

        // ادامه نرم انیمیشن Flow با مصرف بسیار پایین (~30 فریم)
        if (isAttachedToWindow) postInvalidateDelayed(33L)
    }

    private var phase = Idle
    private var initial = block
    private var downYInVisual = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var preHoldX = 0f
    private var preHoldY = 0f
    private var startsInResizeZone = false
    private var startsLifted = false
    private var startsOnResizeHandle = false
    private var holdStillThresholdSquared = 0f
    private var quickResizeDragThreshold = 0f
    private var touchSlop = 0f
    private var initialScroll = 0
    private var initialPointerViewportY = 0f
    private var totalDy = 0f
    private var lastSnapped = 0
    private var lastSavable = 0
    private var hasDraggedAfterHold = false
    private var autoScroll: EdgeAutoScroll? = null

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isTimelineLocked) {
            if (event.actionMasked == MotionEvent.ACTION_UP) host.onBlockTap(block.id)
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> begin(event)
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> finish(cancelled = true)
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - lastRawX
                val dy = event.rawY - lastRawY
                lastRawX = event.rawX
                lastRawY = event.rawY
                when (phase) {
                    Pending -> waited(dx, dy)
                    Moving -> {
                        totalDy += dy
                        if (!hasDraggedAfterHold && abs(totalDy) > touchSlop) hasDraggedAfterHold = true
                        moveTo()
                    }
                    Resizing -> {
                        totalDy += dy
                        if (!hasDraggedAfterHold && abs(totalDy) > touchSlop) hasDraggedAfterHold = true
                        resizeTo()
                    }
                }
                autoScroll?.update()
            }
            MotionEvent.ACTION_UP -> if (phase == Pending) {
                finish(cancelled = true)
                if (day.manyFingers) Unit else if (day.hasLifted) day.toggle(block.id) else host.onBlockTap(block.id)
            } else {
                finish(cancelled = false)
            }
        }
        return true
    }

    private fun begin(event: MotionEvent) {
        initial = block
        downYInVisual = event.y - visualOffsetPx
        lastRawX = event.rawX
        lastRawY = event.rawY
        preHoldX = 0f
        preHoldY = 0f
        val heightPx = initial.durationMinutes / 60f * hourPx
        startsLifted = day.isLifted(block.id)
        startsInResizeZone = !startsLifted &&
            SystemClock.uptimeMillis() - host.lastScrollMillis >= ScrollOwnsTouchMillis && TimelineGeometry.isInResizeZone(
            x = event.x,
            yInVisual = downYInVisual,
            blockWidthPx = width.toFloat(),
            visualHeightPx = heightPx,
            durationMinutes = initial.durationMinutes,
            laneFraction = ResizeLaneFraction,
            minimumTouchTargetPx = MinimumTouchTarget * density,
            quickResizeMaxDurationMinutes = QuickResizeMaxDurationMinutes
        )
        startsOnResizeHandle = TimelineGeometry.isInResizeHandle(
            x = event.x,
            yInVisual = downYInVisual,
            blockWidthPx = width.toFloat(),
            visualHeightPx = heightPx,
            handleHitWidthPx = ResizeHandleLongPressHitWidth * density,
            handleHitHeightPx = ResizeHandleLongPressHitHeight * density,
            handleBottomPaddingPx = ResizeHandleBottomPadding * density
        )
        touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
        val holdStill = max(touchSlop * 1.25f, HoldStillTolerance * density)
        holdStillThresholdSquared = holdStill * holdStill
        quickResizeDragThreshold = max(touchSlop, QuickResizeDragThreshold * density)
        phase = Pending
        if (startsInResizeZone || startsLifted) parent.requestDisallowInterceptTouchEvent(true)
        postDelayed(this, BlockMoveHoldMillis)
    }

    private fun waited(dx: Float, dy: Float) {
        preHoldX += dx
        preHoldY += dy
        if (startsLifted && abs(preHoldY) > abs(preHoldX) && abs(preHoldY) >= touchSlop && day.activeBlockId == 0L) return startMove()
        val usefulResizeDrag = preHoldY > 0f || initial.durationMinutes > TimeSnapper.MinimumDurationMinutes
        val potentialQuickResize = startsInResizeZone && abs(preHoldY) > abs(preHoldX) && usefulResizeDrag
        if (potentialQuickResize) {
            if (abs(preHoldY) >= quickResizeDragThreshold || abs(preHoldX) >= quickResizeDragThreshold) startResize()
        } else if (preHoldX * preHoldX + preHoldY * preHoldY > holdStillThresholdSquared) {
            finish(cancelled = true)
        }
    }

    override fun run() {
        if (phase != Pending) return
        if (preHoldX * preHoldX + preHoldY * preHoldY > holdStillThresholdSquared) return finish(cancelled = true)
        if (day.activeBlockId != 0L) {
            finish(cancelled = true)
            if (day.liftWith(block.id)) host.haptic(HapticFeedbackConstants.LONG_PRESS)
            return
        }
        parent.requestDisallowInterceptTouchEvent(true)
        if (startsOnResizeHandle) return startResize()
        host.haptic(HapticFeedbackConstants.LONG_PRESS)
        if (day.hasLifted) day.lift(block.id)
        startMove()
    }

    private fun startGesture() {
        removeCallbacks(this)
        initialScroll = host.scrollPx
        initialPointerViewportY =
            TimelineTopClearance * density + initial.startMinutes / 60f * hourPx - initialScroll + downYInVisual
        totalDy = preHoldY
        day.activeBlockId = block.id
        translationZ = 2f
    }

    private fun startMove() {
        startGesture()
        phase = Moving
        lastSnapped = initial.startMinutes
        lastSavable = initial.startMinutes
        hasDraggedAfterHold = false
        invalidate()
        moveTo()
        autoScroll = EdgeAutoScroll(host, density, this)
    }

    private fun startResize() {
        startGesture()
        phase = Resizing
        lastSnapped = initial.durationMinutes
        lastSavable = initial.durationMinutes
        hasDraggedAfterHold = false
        invalidate()
        resizeTo()
        autoScroll = EdgeAutoScroll(host, density, this, ResizeScrollSpeed)
    }

    override val pointerViewportY: Float get() = initialPointerViewportY + totalDy

    override val scrollsAtEdges: Boolean get() = hasDraggedAfterHold

    override fun edgeScrolled() = if (phase == Moving) moveTo() else resizeTo()

    private fun ticks(placement: MovePlacement): Boolean {
        if (placement != MovePlacement.Invalid) host.haptic(HapticFeedbackConstants.TEXT_HANDLE_MOVE)
        return placement == MovePlacement.Savable
    }

    private fun moveTo() {
        val delta = TimeSnapper.deltaMinutesFromY(totalDy + (host.scrollPx - initialScroll), hourPx)
        val together = day.isLifted(block.id)
        val snapped = if (together) {
            initial.startMinutes + day.clampCarry(delta)
        } else {
            TimeSnapper.clampStart(initial.startMinutes + delta, initial.durationMinutes)
        }
        translationY = (snapped - initial.startMinutes) / 60f * hourPx
        if (snapped == lastSnapped) return
        lastSnapped = snapped
        invalidate()
        if (together) {
            day.carry(snapped - initial.startMinutes)
            if (host.canShift(day.lifted, snapped - initial.startMinutes)) {
                host.haptic(HapticFeedbackConstants.TEXT_HANDLE_MOVE)
                lastSavable = snapped
            }
        } else if (ticks(host.overlapPolicy(block.id).placement(snapped, initial.durationMinutes))) {
            lastSavable = snapped
        }
    }

    private fun resizeTo() {
        val effectiveDy = totalDy + (host.scrollPx - initialScroll)
        val snapped = TimeSnapper.clampDuration(
            initial.startMinutes,
            initial.durationMinutes + TimeSnapper.deltaMinutesFromY(effectiveDy, hourPx)
        )
        if (snapped == lastSnapped) return
        lastSnapped = snapped
        day.place(this)
        describe()
        if (ticks(host.overlapPolicy(block.id).placement(initial.startMinutes, snapped))) lastSavable = snapped
    }

    private fun finish(cancelled: Boolean) {
        removeCallbacks(this)
        val was = phase
        phase = if (was == Idle) Idle else Done
        if (was != Idle) parent?.requestDisallowInterceptTouchEvent(false)
        if (was != Moving && was != Resizing) return
        autoScroll?.stop()
        autoScroll = null
        if (was == Moving && day.isLifted(block.id)) {
            day.carry(0)
            if (!cancelled && lastSavable != initial.startMinutes) {
                host.onBlocksShift(day.lifted, lastSavable - initial.startMinutes)
                day.putDownAll()
            }
        } else if (!cancelled) {
            if (was == Moving && lastSavable != initial.startMinutes) host.onBlockMove(block.id, lastSavable)
            if (was == Resizing && lastSavable != initial.durationMinutes) host.onBlockResize(block.id, lastSavable)
        }
        translationY = 0f
        translationZ = 0f
        day.activeBlockId = 0
        day.place(this)
        contentChanged(layout = false)
        if (was == Resizing) describe()
    }

    fun cancelGesture() = finish(cancelled = true)

    override fun onDetachedFromWindow() {
        cancelGesture()
        super.onDetachedFromWindow()
    }

    private fun moveBy(deltaMinutes: Int): Boolean {
        val target = TimeSnapper.clampStart(block.startMinutes + deltaMinutes, block.durationMinutes)
        if (target == block.startMinutes) return false
        return host.overlapPolicy(block.id).canPlace(target, block.durationMinutes) && host.onBlockMove(block.id, target)
    }

    private fun resizeBy(deltaMinutes: Int): Boolean {
        val target = TimeSnapper.clampDuration(block.startMinutes, block.durationMinutes + deltaMinutes)
        if (target == block.durationMinutes) return false
        return host.overlapPolicy(block.id).canPlace(block.startMinutes, target) && host.onBlockResize(block.id, target)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isClickable = true
        info.addAction(AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, "Open actions"))
        info.addAction(AccessibilityAction(RenameAction, "Rename"))
        info.addAction(AccessibilityAction(DeleteAction, "Delete"))
        info.addAction(AccessibilityAction(EarlierAction, "Move earlier 5 minutes"))
        info.addAction(AccessibilityAction(LaterAction, "Move later 5 minutes"))
        info.addAction(AccessibilityAction(ShortenAction, "Shorten 5 minutes"))
        info.addAction(AccessibilityAction(LengthenAction, "Lengthen 5 minutes"))
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean = when (action) {
        AccessibilityNodeInfo.ACTION_CLICK -> {
            host.onBlockTap(block.id)
            true
        }
        RenameAction -> {
            host.onBlockRename(block.id)
            true
        }
        DeleteAction -> {
            host.onBlockDelete(block.id)
            true
        }
        EarlierAction -> moveBy(-TimeSnapper.SnapMinutes)
        LaterAction -> moveBy(TimeSnapper.SnapMinutes)
        ShortenAction -> resizeBy(-TimeSnapper.SnapMinutes)
        LengthenAction -> resizeBy(TimeSnapper.SnapMinutes)
        else -> super.performAccessibilityAction(action, arguments)
    }
}

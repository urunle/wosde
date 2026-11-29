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
import kotlin.math.max
import kotlin.math.min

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
        val start = px(12f)
        val top = px(8f)
        val columnWidth = max(width - start - endPadding, px(20f))

        val clean = block.cleanTitle().ifEmpty { block.title }
        val loc = block.locationTag()
        val bag = block.bagTag()

        val titleLine = context.sp(14f)
        val titleText = textBlock(
            clean,
            context.persianBlockPaint(13.5f, 600),
            titleLine,
            columnWidth,
            maxLines = 100,
            ellipsis = false,
            maxHeight = Int.MAX_VALUE
        )
        title = titleText
        titleX = start
        titleY = top

        var currentY = top + titleText.height + px(3f)

        if (loc != null) {
            val lBlock = textBlock(
                "📍 $loc",
                context.persianBlockPaint(11.5f, 500),
                context.sp(13f),
                columnWidth,
                maxLines = 10,
                ellipsis = false,
                maxHeight = Int.MAX_VALUE
            )
            locBlock = lBlock
            locY = currentY
            currentY += lBlock.height + px(2f)
        } else {
            locBlock = null
        }

        if (bag != null) {
            val bBlock = textBlock(
                "🎒 $bag",
                context.persianBlockPaint(11.5f, 500),
                context.sp(13f),
                columnWidth,
                maxLines = 10,
                ellipsis = false,
                maxHeight = Int.MAX_VALUE
            )
            bagBlock = bBlock
            bagY = currentY
            currentY += bBlock.height + px(2f)
        } else {
            bagBlock = null
        }

        meta = timeText(columnWidth, Int.MAX_VALUE)
        metaY = currentY

        val totalNeeded = currentY + (meta?.height ?: 0) + px(10f)
        if (visualHeightPx < totalNeeded) visualHeightPx = totalNeeded

        duration = if (reservePx > 0) {
            val size = when {
                height < 32f -> 11f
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

    private fun timeText(width: Int, height: Int): TextBlock {
        metaStart = displayedStartMinutes
        return textBlock(
            TimeFormatter.range(metaStart, displayedDurationMinutes),
            context.tilePaint(10.5f, 400),
            context.sp(13f),
            width,
            maxLines = 1,
            ellipsis = true,
            maxHeight = height,
            fill = true
        )
    }

    override fun onDraw(canvas: Canvas) {
        if (contentStale) layOutContent()
        if (metaStart != displayedStartMinutes) meta = meta?.let { timeText(it.width, it.height) }
        val active = phase == Moving || day.isLifted(block.id)

        val ink = 0xFF141414.toInt()
        val mutedInk = 0xFF3D3D3D.toInt()

        val w = width.toFloat()
        val h = visualHeightPx.toFloat()
        canvas.save()
        canvas.translate(0f, visualOffsetPx.toFloat())
        val radius = min((if (displayedDurationMinutes <= QuickResizeMaxDurationMinutes) 13f else 16f) * density, min(w, h) / 2f)

        val trio = getPastelTrio(block.startMinutes, block.id)
        TilePaint.style = Paint.Style.FILL
        TilePaint.shader = android.graphics.LinearGradient(
            0f, 0f, 0f, h,
            trio,
            floatArrayOf(0.0f, 0.50f, 1.0f),
            android.graphics.Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(0f, 0f, w, h, radius, radius, TilePaint)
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
        TilePaint.color = withAlpha(ink, 0.20f)
        canvas.drawRoundRect(half, half, w - half, h - half, max(radius - half, 0f), max(radius - half, 0f), TilePaint)
        canvas.restore()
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

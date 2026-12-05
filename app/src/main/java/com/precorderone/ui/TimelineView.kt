package com.precorderone.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.content.ContextCompat
import com.precorderone.R
import com.precorderone.camera.ClipCut
import com.precorderone.camera.SlowRegion
import com.precorderone.camera.SpeedLabel
import com.precorderone.camera.SpeedRegions
import java.text.DecimalFormatSymbols
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The clip as a strip of pictures with its regions on top (slow motion amber, time lapse blue) and a line where the
 * player is.
 *
 * A finger on the strip moves the player. With [editable] set, a touch on a region selects it, and the two handles
 * of the selected region can be dragged; the player then shows the picture under the handle.
 *
 * With [editable] set there is a lane above the strip with the two ends of the finished clip: what lies outside of
 * them is cut away, and darkened on the strip. They have a lane of their own because a region may reach to the very
 * end of the clip, where its handle would lie on top of the cut.
 *
 * Two fingers pull the strip open: it then shows a part of the clip, its [window], as wide as it showed the whole
 * clip before, so a handle can be put to a single picture. The two fingers also move the strip along; so does a
 * finger that drags something to one of its ends, and the player when it runs out of it. A line below the strip
 * tells which part of the clip is in sight.
 *
 * With [vertical] set the clip runs from top to bottom and the lane lies left of the strip: for a phone held in
 * landscape, where the strip stands beside the picture. Everything below is written for the strip that runs from
 * left to right; standing up, the two axes are swapped while it is drawn and where it is touched.
 */
class TimelineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    interface Listener {
        /** A finger went down on the strip; [onSeek] calls follow until [onTouchEnd]. */
        fun onTouchStart()
        fun onSeek(clipUs: Long)
        fun onTouchEnd()
        fun onRegionsChanged(regions: List<SlowRegion>)
        fun onRegionSelected(index: Int)

        /** The ends of the finished clip were moved; [endUs] is the length of the clip while its end is not cut. */
        fun onCutChanged(startUs: Long, endUs: Long)
    }

    var listener: Listener? = null

    /** The clip from top to bottom instead of from left to right. */
    var vertical = false
        set(value) {
            if (field == value) return
            field = value
            layoutTrack()
            requestLayout()
            invalidate()
        }

    var editable = false
        set(value) {
            field = value
            layoutTrack()
            invalidate()
        }

    /** Where the finished clip starts and ends in the recording; an end of 0 is the end of the recording. */
    var cutStartUs = 0L
        set(value) {
            field = value
            invalidate()
        }

    var cutEndUs = 0L
        set(value) {
            field = value
            invalidate()
        }

    private val cutEnd: Long get() = if (cutEndUs <= cutStartUs || cutEndUs > durationUs) durationUs else cutEndUs

    /** The length of the clip. A strip that gets another length shows all of it. */
    var durationUs = 0L
        set(value) {
            if (field == value) return
            field = value
            window = TimelineWindow.whole(value)
            invalidate()
        }

    /** What the strip shows of the clip: all of it until two fingers pull it open. */
    var window = TimelineWindow(0L, 0L)
        set(value) {
            val tidy = TimelineWindow.of(durationUs, value.startUs, value.spanUs)
            if (tidy == field) return
            field = tidy
            invalidate()
        }

    private val pulledOpen: Boolean get() = window.spanUs < durationUs

    var regions: List<SlowRegion> = emptyList()
        set(value) {
            field = value
            invalidate()
        }

    /** Index of the region with the handles, -1 for none. */
    var selected = -1
        set(value) {
            field = value
            invalidate()
        }

    var playheadUs = 0L
        set(value) {
            if (field == value) return
            // A strip that is pulled open goes along with the player: where the line runs out of it, it turns the
            // page. A line that was out of sight before is left there; nobody was watching it.
            val follow = !held && window.holds(field) && !window.holds(value)
            field = value
            if (follow) showPlayhead()
            invalidate()
        }

    /** Where the pictures of the strip come from. Whoever gives them says when a new one is read: [invalidate] then. */
    var pictures: TimelinePictures? = null
        set(value) {
            field = value
            invalidate()
        }

    /** Moves a strip that is pulled open to where the player is. */
    fun showPlayhead() {
        window = window.showing(durationUs, playheadUs)
    }

    /** The whole clip again. */
    fun showAll() {
        window = TimelineWindow.whole(durationUs)
    }

    private val density = resources.displayMetrics.density
    private val inset = 20 * density
    private val laneHeight = 32 * density
    private val trackTop = 8 * density
    private val trackBottomGap = 8 * density
    private val corner = 8 * density
    private val handleWidth = 6 * density
    private val grabSlop = 22 * density
    private val cutHandleWidth = 14 * density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    /** Two fingers closer together than this count as this far apart: they could pull the strip open without end. */
    private val leastApart = 24 * density

    /** How far from an end of the strip a finger that drags something starts to move the strip along. */
    private val edgeZone = 24 * density
    private val decimalSeparator = DecimalFormatSymbols.getInstance().decimalSeparator

    /** Swaps the axes; done twice, everything is as it was. */
    private val transpose = Matrix().apply { setValues(floatArrayOf(0f, 1f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)) }

    /** The room along the clip and across it, whichever way the strip runs. */
    private val length: Int get() = if (vertical) height else width
    private val breadth: Int get() = if (vertical) width else height

    private val track = RectF()
    private val clip = Path()
    private val source = Rect()
    private val target = RectF()
    private val picturePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val emptyPaint = Paint().apply { color = ContextCompat.getColor(context, R.color.surface_container) }
    private val dimPaint = Paint().apply { color = 0x40000000 }
    private val cutAwayPaint = Paint().apply { color = 0xB0000000.toInt() }
    private val lanePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55FFFFFF
        strokeWidth = 2 * density
    }
    private val keptPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = 4 * density
    }
    private val windowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xD9FFFFFF.toInt()
        strokeWidth = 3 * density
        strokeCap = Paint.Cap.ROUND
    }
    private val gripPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF30343A.toInt()
        strokeWidth = 2 * density
        strokeCap = Paint.Cap.ROUND
    }
    private val slowColor = ContextCompat.getColor(context, R.color.buffer_amber)
    private val lapseColor = ContextCompat.getColor(context, R.color.lapse_blue)
    private val regionPaint = Paint()
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val playheadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = 2 * density
        setShadowLayer(3 * density, 0f, 0f, Color.BLACK)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 13 * density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        setShadowLayer(3 * density, 0f, 0f, Color.BLACK)
    }

    private enum class Drag { NONE, SEEK, START, END, CUT_START, CUT_END, PINCH }

    private var drag = Drag.NONE

    /** A finger is on the strip, from the first one down to the last one up. */
    private var held = false

    /** Where the first finger came down and where it is now, along the clip, and whether it has left its place. */
    private var downAlong = 0f
    private var lastAlong = 0f
    private var moved = false

    /** What the first finger moved when it came down: taken back when a second one makes two of them. */
    private var playheadBefore = 0L
    private var regionsBefore: List<SlowRegion> = emptyList()
    private var cutStartBefore = 0L
    private var cutEndBefore = 0L

    /** Two fingers: how far apart they came down, what the strip showed then and which moment lay between them. */
    private var pinchApart = 1f
    private var pinchSpanUs = 0L
    private var pinchFocusUs = 0L

    /** While a finger holds something at an end of the strip, the strip moves along under it. */
    private var edgeScrolling = false
    private var edgeScrolledAt = 0L
    private val edgeScroll = object : Runnable {
        override fun run() {
            val speedUs = edgeSpeedUs()
            if (speedUs == 0L) {
                edgeScrolling = false
                return
            }
            val now = SystemClock.uptimeMillis()
            window = window.moved(durationUs, speedUs * (now - edgeScrolledAt).coerceIn(0L, 100L) / 1000L)
            edgeScrolledAt = now
            // What the finger holds stays under it.
            moveTo(lastAlong)
            postOnAnimation(this)
        }
    }

    private fun xOf(clipUs: Long): Float =
        if (window.spanUs <= 0L) {
            track.left
        } else {
            track.left + (track.width() * ((clipUs.coerceIn(0L, durationUs) - window.startUs).toDouble() / window.spanUs)).toFloat()
        }

    private fun timeAt(x: Float): Long =
        if (track.width() <= 0f) {
            window.startUs
        } else {
            (window.startUs + (window.spanUs * ((x - track.left) / track.width()).coerceIn(0f, 1f).toDouble()).toLong()).coerceIn(0L, durationUs)
        }

    /** Whether something at [x] lies on what the strip shows; pulled open, much of the clip does not. */
    private fun inSight(x: Float): Boolean = x >= track.left - 1f && x <= track.right + 1f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = layoutTrack()

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        // Standing up, the strip is at the edge of the screen, where a swipe would otherwise mean "back".
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            systemGestureExclusionRects = if (vertical) listOf(Rect(0, 0, width, height)) else emptyList()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(edgeScroll)
        edgeScrolling = false
    }

    private fun layoutTrack() {
        if (width == 0 || height == 0) return
        val lane = if (editable) laneHeight else 0f
        track.set(inset, lane + trackTop, length - inset, breadth - trackBottomGap)
        clip.reset()
        clip.addRoundRect(track, corner, corner, Path.Direction.CW)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.save()
        if (vertical) canvas.concat(transpose)
        drawStrip(canvas)
        canvas.restore()
    }

    /**
     * Runs [draw] with the canvas as the screen has it and [target] turned along with it: pictures and writing stay
     * upright in a strip that stands up.
     */
    private inline fun upright(canvas: Canvas, draw: () -> Unit) {
        if (!vertical) {
            draw()
            return
        }
        canvas.save()
        canvas.concat(transpose)
        target.set(target.top, target.left, target.bottom, target.right)
        draw()
        canvas.restore()
    }

    private fun drawStrip(canvas: Canvas) {
        canvas.save()
        canvas.clipPath(clip)
        drawPictures(canvas)
        canvas.drawRect(track, dimPaint)
        regions.forEachIndexed { index, region ->
            val left = xOf(region.startUs)
            val right = xOf(region.endUs)
            regionPaint.color = if (region.isTimeLapse) lapseColor else slowColor
            regionPaint.alpha = if (index == selected) 170 else 110
            canvas.drawRect(left, track.top, right, track.bottom, regionPaint)
            // "4×" is four times slower, "»2×" two times faster.
            val label = if (region.isTimeLapse) {
                "»" + SpeedLabel.factor(1.0 / region.factor, decimalSeparator) + "×"
            } else {
                SpeedLabel.factor(region.factor, decimalSeparator) + "×"
            }
            // Along the clip the writing takes its width, standing up its height. It stands in what is in sight of
            // the region.
            val room = if (vertical) textPaint.descent() - textPaint.ascent() else textPaint.measureText(label)
            val from = max(left, track.left)
            val to = min(right, track.right)
            if (to - from > room + 2 * handleWidth) {
                target.set(from, track.top, to, track.bottom)
                upright(canvas) {
                    canvas.drawText(label, target.centerX(), target.centerY() - (textPaint.ascent() + textPaint.descent()) / 2f, textPaint)
                }
            }
        }
        if (editable && durationUs > 0L) {
            val start = xOf(cutStartUs)
            val end = xOf(cutEnd)
            if (start > track.left) canvas.drawRect(track.left, track.top, start, track.bottom, cutAwayPaint)
            if (end < track.right) canvas.drawRect(end, track.top, track.right, track.bottom, cutAwayPaint)
        }
        canvas.restore()
        if (editable && durationUs > 0L) drawCutLane(canvas)

        regions.forEachIndexed { index, region ->
            val left = xOf(region.startUs)
            val right = xOf(region.endUs)
            if (index == selected && editable) {
                if (inSight(left)) drawHandle(canvas, left)
                if (inSight(right)) drawHandle(canvas, right)
            } else {
                edgePaint.color = if (region.isTimeLapse) lapseColor else slowColor
                if (inSight(left)) canvas.drawRect(left - density, track.top, left + density, track.bottom, edgePaint)
                if (inSight(right)) canvas.drawRect(right - density, track.top, right + density, track.bottom, edgePaint)
            }
        }

        if (pulledOpen) drawWindowLine(canvas)
        val x = xOf(playheadUs)
        if (inSight(x)) {
            // The line below a strip that is pulled open is not the player's.
            canvas.drawLine(x, track.top - trackTop / 2f, x, if (pulledOpen) track.bottom else breadth.toFloat(), playheadPaint)
        }
    }

    /** The lane above the strip (left of it when it stands up): a line as long as the strip, the kept part bright, a grip at each of its ends. */
    private fun drawCutLane(canvas: Canvas) {
        val y = laneHeight / 2f
        val start = xOf(cutStartUs)
        val end = xOf(cutEnd)
        canvas.drawLine(track.left, y, track.right, y, lanePaint)
        val from = max(start, track.left)
        val to = min(end, track.right)
        if (to > from) canvas.drawLine(from, y, to, y, keptPaint)
        // The grips stand outside of what is kept, like brackets around it, and point down at the strip.
        if (inSight(start)) drawCutHandle(canvas, start, start - cutHandleWidth)
        if (inSight(end)) drawCutHandle(canvas, end, end)
    }

    private fun drawCutHandle(canvas: Canvas, edge: Float, left: Float) {
        canvas.drawRect(edge - density, laneHeight / 2f, edge + density, track.bottom, handlePaint)
        target.set(left, 3 * density, left + cutHandleWidth, laneHeight - density)
        canvas.drawRoundRect(target, 4 * density, 4 * density, handlePaint)
        canvas.drawLine(target.centerX(), target.top + 8 * density, target.centerX(), target.bottom - 8 * density, gripPaint)
    }

    /** Below a strip that is pulled open (right of it when it stands up): a line for the whole clip, bright where the strip shows it. */
    private fun drawWindowLine(canvas: Canvas) {
        val y = track.bottom + trackBottomGap / 2f
        canvas.drawLine(track.left, y, track.right, y, lanePaint)
        val from = track.left + (track.width() * (window.startUs.toDouble() / durationUs)).toFloat()
        val to = track.left + (track.width() * (window.endUs.toDouble() / durationUs)).toFloat()
        canvas.drawLine(from, y, max(to, from + 2 * density), y, windowPaint)
    }

    /**
     * The clip is cut into pictures of equal length, more of them the further the strip is pulled open; those in
     * sight are drawn, each the middle of its picture, cut to the shape of its cell.
     */
    private fun drawPictures(canvas: Canvas) {
        canvas.drawRect(track, emptyPaint)
        val reader = pictures ?: return
        if (durationUs <= 0L || window.spanUs <= 0L) return
        val cells = window.cells(durationUs)
        // The strip as it shows the whole clip gets by with the pictures that are quick to read. Pulled open, its
        // pictures lie closer together than those are, and it would show the same one several times.
        val exact = cells > TimelineWindow.BASE_CELLS && durationUs / cells < EXACT_BELOW_US
        val first = (window.startUs * cells / durationUs).toInt()
        val last = ((window.endUs * cells - 1) / durationUs).toInt().coerceAtMost(cells - 1)
        for (index in first..last) {
            val bitmap = reader.near(durationUs * (2 * index + 1) / (2 * cells), exact) ?: continue
            target.set(xOf(durationUs * index / cells), track.top, xOf(durationUs * (index + 1) / cells), track.bottom)
            upright(canvas) {
                val cellAspect = target.width() / target.height()
                if (bitmap.width > bitmap.height * cellAspect) {
                    val width = (bitmap.height * cellAspect).toInt()
                    source.set((bitmap.width - width) / 2, 0, (bitmap.width + width) / 2, bitmap.height)
                } else {
                    val height = (bitmap.width / cellAspect).toInt()
                    source.set(0, (bitmap.height - height) / 2, bitmap.width, (bitmap.height + height) / 2)
                }
                canvas.drawBitmap(bitmap, source, target, picturePaint)
            }
        }
    }

    private fun drawHandle(canvas: Canvas, x: Float) {
        target.set(x - handleWidth / 2f, track.top - 4 * density, x + handleWidth / 2f, track.bottom + 4 * density)
        canvas.drawRoundRect(target, handleWidth / 2f, handleWidth / 2f, handlePaint)
    }

    /** Where finger [index] is along the clip, as for a strip from left to right. */
    private fun along(event: MotionEvent, index: Int): Float = if (vertical) event.getY(index) else event.getX(index)

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (durationUs <= 0L || !isEnabled) {
            // Switched off under the finger: the touch ends here.
            if (held) endTouch()
            return false
        }
        val along = along(event, 0)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                held = true
                moved = false
                downAlong = along
                lastAlong = along
                playheadBefore = playheadUs
                regionsBefore = regions
                cutStartBefore = cutStartUs
                cutEndBefore = cutEndUs
                drag = dragFor(along, if (vertical) event.x else event.y)
                listener?.onTouchStart()
                moveTo(along)
            }
            // A second finger beside one that has not dragged anything yet: the two pull the strip open. Beside a
            // finger that is dragging it is a slip, and left alone.
            MotionEvent.ACTION_POINTER_DOWN -> if (!moved && event.pointerCount == 2) startPinch(event)
            MotionEvent.ACTION_MOVE -> {
                if (drag == Drag.PINCH) {
                    pinch(event)
                } else {
                    if (drag != Drag.NONE && abs(along - downAlong) > touchSlop) moved = true
                    lastAlong = along
                    moveTo(along)
                    if (!edgeScrolling && edgeSpeedUs() != 0L) {
                        edgeScrolling = true
                        edgeScrolledAt = SystemClock.uptimeMillis()
                        postOnAnimation(edgeScroll)
                    }
                }
            }
            // One of two fingers left: the strip is pulled open as far as it is now. And when the finger that drags
            // something leaves and a slip of another one stays, nothing jumps to that one.
            MotionEvent.ACTION_POINTER_UP -> if (drag == Drag.PINCH || event.actionIndex == 0) drag = Drag.NONE
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                // Where the finger leaves counts, even if no move was reported there.
                if (event.actionMasked == MotionEvent.ACTION_UP) moveTo(along)
                endTouch()
            }
        }
        return true
    }

    private fun endTouch() {
        drag = Drag.NONE
        held = false
        listener?.onTouchEnd()
    }

    /** The first of two fingers already moved the player or a handle when it came down: that is taken back. */
    private fun startPinch(event: MotionEvent) {
        when (drag) {
            Drag.START, Drag.END -> {
                regions = regionsBefore
                listener?.onRegionsChanged(regionsBefore)
            }
            Drag.CUT_START, Drag.CUT_END -> {
                cutStartUs = cutStartBefore
                cutEndUs = cutEndBefore
                listener?.onCutChanged(cutStartUs, cutEnd)
            }
            else -> Unit
        }
        if (drag != Drag.NONE && drag != Drag.PINCH) {
            playheadUs = playheadBefore
            listener?.onSeek(playheadBefore)
        }
        drag = Drag.PINCH
        val first = along(event, 0)
        val second = along(event, 1)
        pinchApart = max(abs(first - second), leastApart)
        pinchSpanUs = window.spanUs
        pinchFocusUs = timeAt((first + second) / 2f)
    }

    private fun pinch(event: MotionEvent) {
        if (event.pointerCount < 2 || track.width() <= 0f) return
        val first = along(event, 0)
        val second = along(event, 1)
        val spread = max(abs(first - second), leastApart) / pinchApart
        val share = (((first + second) / 2f - track.left) / track.width()).coerceIn(0f, 1f)
        window = TimelineWindow.pinched(durationUs, pinchSpanUs, spread, pinchFocusUs, share)
    }

    /**
     * How fast the strip moves along under the finger, in time of the clip per second: not at all unless the strip
     * is pulled open and the finger drags something in the last bit before one of its ends; the further in, the
     * faster, up to one and a half times of what the strip shows.
     */
    private fun edgeSpeedUs(): Long {
        if (!held || !moved || drag == Drag.NONE || drag == Drag.PINCH || !pulledOpen) return 0L
        val depth = when {
            lastAlong < track.left + edgeZone -> -((track.left + edgeZone - lastAlong) / edgeZone)
            lastAlong > track.right - edgeZone -> (lastAlong - (track.right - edgeZone)) / edgeZone
            else -> return 0L
        }
        return (window.spanUs * 1.5 * depth.coerceIn(-1f, 1f)).toLong()
    }

    /** A handle of the selected region if the finger is on one, otherwise the player; a touched region gets selected. */
    private fun dragFor(x: Float, y: Float): Drag {
        if (!editable) return Drag.SEEK
        if (y < laneHeight + trackTop / 2f) {
            // In the lane only the ends of the clip can be grabbed, each by its grip, which stands outside of it.
            val start = xOf(cutStartUs)
            val end = xOf(cutEnd)
            val toStart = if (inSight(start)) abs(x - (start - cutHandleWidth / 2f)) else Float.MAX_VALUE
            val toEnd = if (inSight(end)) abs(x - (end + cutHandleWidth / 2f)) else Float.MAX_VALUE
            return when {
                toStart <= grabSlop && toStart <= toEnd -> Drag.CUT_START
                toEnd <= grabSlop -> Drag.CUT_END
                else -> Drag.SEEK
            }
        }
        regions.getOrNull(selected)?.let { region ->
            val start = xOf(region.startUs)
            val end = xOf(region.endUs)
            val toStart = if (inSight(start)) abs(x - start) else Float.MAX_VALUE
            val toEnd = if (inSight(end)) abs(x - end) else Float.MAX_VALUE
            if (toStart <= grabSlop || toEnd <= grabSlop) {
                // Between the handles of a short region the nearer one wins; outside of it the one on that side.
                return if (toStart < toEnd) Drag.START else Drag.END
            }
        }
        val touched = regions.indexOfFirst { x >= xOf(it.startUs) && x < xOf(it.endUs) }
        if (touched >= 0 && touched != selected) {
            selected = touched
            listener?.onRegionSelected(touched)
        }
        return Drag.SEEK
    }

    private fun moveTo(x: Float) {
        // A grip of the cut lane stands beside the edge it moves; the edge keeps that distance to the finger.
        val time = timeAt(
            when (drag) {
                Drag.CUT_START -> x + cutHandleWidth / 2f
                Drag.CUT_END -> x - cutHandleWidth / 2f
                else -> x
            }
        )
        when (drag) {
            Drag.SEEK -> {
                playheadUs = time
                listener?.onSeek(time)
            }
            Drag.START, Drag.END -> {
                val changed = if (drag == Drag.START) {
                    SpeedRegions.moveStart(regions, selected, time)
                } else {
                    SpeedRegions.moveEnd(regions, durationUs, selected, time)
                }
                regions = changed
                listener?.onRegionsChanged(changed)
                // The picture under the handle: that is where the slow motion will start or end.
                val edge = changed[selected].let { if (drag == Drag.START) it.startUs else it.endUs }
                playheadUs = edge
                listener?.onSeek(edge)
            }
            Drag.CUT_START, Drag.CUT_END -> {
                if (drag == Drag.CUT_START) {
                    cutStartUs = ClipCut.start(time, cutEnd)
                } else {
                    cutEndUs = ClipCut.end(time, cutStartUs, durationUs)
                }
                listener?.onCutChanged(cutStartUs, cutEnd)
                // The picture under the grip: the first or the last one of the finished clip.
                val edge = if (drag == Drag.CUT_START) cutStartUs else cutEnd
                playheadUs = edge
                listener?.onSeek(edge)
            }
            Drag.NONE, Drag.PINCH -> Unit
        }
    }

    private companion object {
        /** Pictures of a strip pulled open that lie closer together than this are read exactly, see [drawPictures]. */
        const val EXACT_BELOW_US = 1_500_000L
    }
}

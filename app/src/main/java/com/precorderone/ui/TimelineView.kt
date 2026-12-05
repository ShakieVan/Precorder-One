package com.precorderone.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import com.precorderone.R
import com.precorderone.camera.ClipCut
import com.precorderone.camera.SlowRegion
import com.precorderone.camera.SpeedLabel
import com.precorderone.camera.SpeedRegions
import java.text.DecimalFormatSymbols
import kotlin.math.abs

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

    var durationUs = 0L
        set(value) {
            field = value
            invalidate()
        }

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
            field = value
            invalidate()
        }

    /** Pictures of the clip from start to end, shown side by side. */
    var thumbnails: List<Bitmap> = emptyList()
        set(value) {
            field = value
            invalidate()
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

    private enum class Drag { NONE, SEEK, START, END, CUT_START, CUT_END }

    private var drag = Drag.NONE

    private fun xOf(clipUs: Long): Float =
        if (durationUs <= 0L) track.left else track.left + track.width() * clipUs.coerceIn(0L, durationUs) / durationUs

    private fun timeAt(x: Float): Long =
        if (track.width() <= 0f) 0L else (durationUs * ((x - track.left) / track.width()).coerceIn(0f, 1f)).toLong()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = layoutTrack()

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        // Standing up, the strip is at the edge of the screen, where a swipe would otherwise mean "back".
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            systemGestureExclusionRects = if (vertical) listOf(Rect(0, 0, width, height)) else emptyList()
        }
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
            // Along the clip the writing takes its width, standing up its height.
            val room = if (vertical) textPaint.descent() - textPaint.ascent() else textPaint.measureText(label)
            if (right - left > room + 2 * handleWidth) {
                target.set(left, track.top, right, track.bottom)
                upright(canvas) {
                    canvas.drawText(label, target.centerX(), target.centerY() - (textPaint.ascent() + textPaint.descent()) / 2f, textPaint)
                }
            }
        }
        if (editable && durationUs > 0L) {
            canvas.drawRect(track.left, track.top, xOf(cutStartUs), track.bottom, cutAwayPaint)
            canvas.drawRect(xOf(cutEnd), track.top, track.right, track.bottom, cutAwayPaint)
        }
        canvas.restore()
        if (editable && durationUs > 0L) drawCutLane(canvas)

        regions.forEachIndexed { index, region ->
            val left = xOf(region.startUs)
            val right = xOf(region.endUs)
            if (index == selected && editable) {
                drawHandle(canvas, left)
                drawHandle(canvas, right)
            } else {
                edgePaint.color = if (region.isTimeLapse) lapseColor else slowColor
                canvas.drawRect(left - density, track.top, left + density, track.bottom, edgePaint)
                canvas.drawRect(right - density, track.top, right + density, track.bottom, edgePaint)
            }
        }

        val x = xOf(playheadUs)
        canvas.drawLine(x, track.top - trackTop / 2f, x, breadth.toFloat(), playheadPaint)
    }

    /** The lane above the strip (left of it when it stands up): a line as long as the recording, the kept part bright, a grip at each of its ends. */
    private fun drawCutLane(canvas: Canvas) {
        val y = laneHeight / 2f
        val start = xOf(cutStartUs)
        val end = xOf(cutEnd)
        canvas.drawLine(track.left, y, track.right, y, lanePaint)
        canvas.drawLine(start, y, end, y, keptPaint)
        // The grips stand outside of what is kept, like brackets around it, and point down at the strip.
        drawCutHandle(canvas, start, start - cutHandleWidth)
        drawCutHandle(canvas, end, end)
    }

    private fun drawCutHandle(canvas: Canvas, edge: Float, left: Float) {
        canvas.drawRect(edge - density, laneHeight / 2f, edge + density, track.bottom, handlePaint)
        target.set(left, 3 * density, left + cutHandleWidth, laneHeight - density)
        canvas.drawRoundRect(target, 4 * density, 4 * density, handlePaint)
        canvas.drawLine(target.centerX(), target.top + 8 * density, target.centerX(), target.bottom - 8 * density, gripPaint)
    }

    private fun drawPictures(canvas: Canvas) {
        if (thumbnails.isEmpty()) {
            canvas.drawRect(track, emptyPaint)
            return
        }
        val cellWidth = track.width() / thumbnails.size
        thumbnails.forEachIndexed { index, bitmap ->
            target.set(track.left + index * cellWidth, track.top, track.left + (index + 1) * cellWidth, track.bottom)
            upright(canvas) {
                // The middle of the picture, cut to the shape of its cell.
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

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (durationUs <= 0L || !isEnabled) return false
        // Along the clip and across it, as for a strip from left to right.
        val along = if (vertical) event.y else event.x
        val across = if (vertical) event.x else event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                drag = dragFor(along, across)
                listener?.onTouchStart()
                moveTo(along)
            }
            MotionEvent.ACTION_MOVE -> moveTo(along)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                // Where the finger leaves counts, even if no move was reported there.
                if (event.actionMasked == MotionEvent.ACTION_UP) moveTo(along)
                drag = Drag.NONE
                listener?.onTouchEnd()
            }
        }
        return true
    }

    /** A handle of the selected region if the finger is on one, otherwise the player; a touched region gets selected. */
    private fun dragFor(x: Float, y: Float): Drag {
        if (!editable) return Drag.SEEK
        if (y < laneHeight + trackTop / 2f) {
            // In the lane only the ends of the clip can be grabbed, each by its grip, which stands outside of it.
            val toStart = abs(x - (xOf(cutStartUs) - cutHandleWidth / 2f))
            val toEnd = abs(x - (xOf(cutEnd) + cutHandleWidth / 2f))
            return when {
                toStart <= grabSlop && toStart <= toEnd -> Drag.CUT_START
                toEnd <= grabSlop -> Drag.CUT_END
                else -> Drag.SEEK
            }
        }
        regions.getOrNull(selected)?.let { region ->
            val toStart = abs(x - xOf(region.startUs))
            val toEnd = abs(x - xOf(region.endUs))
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
            Drag.NONE -> Unit
        }
    }
}

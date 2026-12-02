package com.precorderone.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import com.precorderone.R
import com.precorderone.camera.SlowRegion
import com.precorderone.camera.SpeedLabel
import com.precorderone.camera.SpeedRegions
import java.text.DecimalFormatSymbols
import kotlin.math.abs

/**
 * The clip as a strip of pictures with its slow-motion regions on top and a line where the player is.
 *
 * A finger on the strip moves the player. With [editable] set, a touch on a region selects it, and the two handles
 * of the selected region can be dragged; the player then shows the picture under the handle.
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
    }

    var listener: Listener? = null
    var editable = false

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
    private val trackTop = 8 * density
    private val trackBottomGap = 8 * density
    private val corner = 8 * density
    private val handleWidth = 6 * density
    private val grabSlop = 22 * density
    private val decimalSeparator = DecimalFormatSymbols.getInstance().decimalSeparator

    private val track = RectF()
    private val clip = Path()
    private val source = Rect()
    private val target = RectF()
    private val picturePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val emptyPaint = Paint().apply { color = ContextCompat.getColor(context, R.color.surface_container) }
    private val dimPaint = Paint().apply { color = 0x40000000 }
    private val regionPaint = Paint().apply { color = ContextCompat.getColor(context, R.color.buffer_amber) }
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ContextCompat.getColor(context, R.color.buffer_amber) }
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

    private enum class Drag { NONE, SEEK, START, END }

    private var drag = Drag.NONE

    private fun xOf(clipUs: Long): Float =
        if (durationUs <= 0L) track.left else track.left + track.width() * clipUs.coerceIn(0L, durationUs) / durationUs

    private fun timeAt(x: Float): Long =
        if (track.width() <= 0f) 0L else (durationUs * ((x - track.left) / track.width()).coerceIn(0f, 1f)).toLong()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        track.set(inset, trackTop, w - inset, h - trackBottomGap)
        clip.reset()
        clip.addRoundRect(track, corner, corner, Path.Direction.CW)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.save()
        canvas.clipPath(clip)
        drawPictures(canvas)
        canvas.drawRect(track, dimPaint)
        regions.forEachIndexed { index, region ->
            val left = xOf(region.startUs)
            val right = xOf(region.endUs)
            regionPaint.alpha = if (index == selected) 170 else 110
            canvas.drawRect(left, track.top, right, track.bottom, regionPaint)
            val label = SpeedLabel.factor(region.factor, decimalSeparator) + "×"
            if (right - left > textPaint.measureText(label) + 2 * handleWidth) {
                canvas.drawText(label, (left + right) / 2f, track.centerY() - (textPaint.ascent() + textPaint.descent()) / 2f, textPaint)
            }
        }
        canvas.restore()

        regions.forEachIndexed { index, region ->
            val left = xOf(region.startUs)
            val right = xOf(region.endUs)
            if (index == selected && editable) {
                drawHandle(canvas, left)
                drawHandle(canvas, right)
            } else {
                canvas.drawRect(left - density, track.top, left + density, track.bottom, edgePaint)
                canvas.drawRect(right - density, track.top, right + density, track.bottom, edgePaint)
            }
        }

        val x = xOf(playheadUs)
        canvas.drawLine(x, 0f, x, height.toFloat(), playheadPaint)
    }

    private fun drawPictures(canvas: Canvas) {
        if (thumbnails.isEmpty()) {
            canvas.drawRect(track, emptyPaint)
            return
        }
        val cellWidth = track.width() / thumbnails.size
        thumbnails.forEachIndexed { index, bitmap ->
            target.set(track.left + index * cellWidth, track.top, track.left + (index + 1) * cellWidth, track.bottom)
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

    private fun drawHandle(canvas: Canvas, x: Float) {
        target.set(x - handleWidth / 2f, track.top - 4 * density, x + handleWidth / 2f, track.bottom + 4 * density)
        canvas.drawRoundRect(target, handleWidth / 2f, handleWidth / 2f, handlePaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (durationUs <= 0L || !isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                drag = dragFor(event.x)
                listener?.onTouchStart()
                moveTo(event.x)
            }
            MotionEvent.ACTION_MOVE -> moveTo(event.x)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                // Where the finger leaves counts, even if no move was reported there.
                if (event.actionMasked == MotionEvent.ACTION_UP) moveTo(event.x)
                drag = Drag.NONE
                listener?.onTouchEnd()
            }
        }
        return true
    }

    /** A handle of the selected region if the finger is on one, otherwise the player; a touched region gets selected. */
    private fun dragFor(x: Float): Drag {
        if (!editable) return Drag.SEEK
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
        val time = timeAt(x)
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
            Drag.NONE -> Unit
        }
    }
}

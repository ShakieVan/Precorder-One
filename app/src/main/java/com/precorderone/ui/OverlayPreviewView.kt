package com.precorderone.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import com.precorderone.camera.Corner
import com.precorderone.camera.FramePlacement
import com.precorderone.camera.SpeedLabel
import com.precorderone.camera.Timecode
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Shows on the picture in the editor what will be burnt into the finished clip: the timecode in its corner and the
 * note of a slow motion, in the sizes and places [com.precorderone.camera.TimecodeBurner] gives them. The view lies
 * on the picture and is exactly as large as it.
 */
class OverlayPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    /** The corner of the timecode, null for none. */
    var timecode: Corner? = null
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /** What the timecode shows: recording time since the first picture of the finished clip. */
    var timecodeUs = 0L
        set(value) {
            // The text only changes with the millisecond.
            val changed = (field + 500L) / 1000L != (value + 500L) / 1000L
            field = value
            if (changed && timecode != null) invalidate()
        }

    /** The note of the slow motion at this place, e.g. "Zeitlupe 4×"; null where there is none. */
    var label: String? = null
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    var dotVisible = true
        set(value) {
            if (field == value) return
            field = value
            if (label != null) invalidate()
        }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        color = Color.WHITE
    }
    private val boxPaint = Paint().apply { color = 0x80000000.toInt() }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 59, 48) }
    private val glyphs = IntArray(Timecode.LENGTH)

    /** Asks for no room of its own: the view takes the size of the picture it lies on. */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(resolveSize(0, widthMeasureSpec), resolveSize(0, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        if (width == 0 || height == 0) return
        textPaint.textSize = Timecode.textSize(width, height)
        val metrics = textPaint.fontMetricsInt
        val glyphHeight = metrics.descent - metrics.ascent
        val padX = FramePlacement.padX(glyphHeight)
        val padY = FramePlacement.padY(glyphHeight)
        val margin = (min(width, height) * 0.025f).roundToInt()
        val boxHeight = glyphHeight + 2 * padY

        val corner = timecode
        if (corner != null) {
            val digitWidth = ceil((0..9).maxOf { textPaint.measureText(it.toString()) }).toInt()
            val colonWidth = (digitWidth * 0.6f).roundToInt()
            Timecode.glyphs(timecodeUs, glyphs)
            val boxWidth = glyphs.sumOf { if (it == Timecode.COLON) colonWidth else digitWidth } + 2 * padX
            val left = if (corner.left) margin else width - margin - boxWidth
            val top = if (corner.top) margin else height - margin - boxHeight
            canvas.drawRect(left.toFloat(), top.toFloat(), (left + boxWidth).toFloat(), (top + boxHeight).toFloat(), boxPaint)
            textPaint.textAlign = Paint.Align.CENTER
            var x = left + padX
            glyphs.forEach { glyph ->
                val cellWidth = if (glyph == Timecode.COLON) colonWidth else digitWidth
                val text = if (glyph == Timecode.COLON) ":" else glyph.toString()
                canvas.drawText(text, x + cellWidth / 2f, (top + padY - metrics.ascent).toFloat(), textPaint)
                x += cellWidth
            }
        }

        val text = label ?: return
        // In an upper corner: top right, or top left when the timecode is top right.
        val onLeft = corner == Corner.TOP_RIGHT
        val dotSize = SpeedLabel.dotSize(glyphHeight)
        val textWidth = ceil(textPaint.measureText(text)).toInt()
        val boxWidth = padX + dotSize + padX + textWidth + padX
        val left = if (onLeft) margin else width - margin - boxWidth
        val top = margin
        canvas.drawRect(left.toFloat(), top.toFloat(), (left + boxWidth).toFloat(), (top + boxHeight).toFloat(), boxPaint)
        if (dotVisible) {
            canvas.drawCircle(left + padX + dotSize / 2f, top + padY + glyphHeight / 2f, dotSize / 2f, dotPaint)
        }
        textPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(text, (left + padX + dotSize + padX).toFloat(), (top + padY - metrics.ascent).toFloat(), textPaint)
    }
}

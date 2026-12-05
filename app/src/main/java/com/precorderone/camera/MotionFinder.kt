package com.precorderone.camera

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer

/**
 * Looks through a clip for movement: decodes its pictures and measures how much one differs from the one a thirtieth
 * of a second before it ([MotionGrid]). [MotionRegions] makes regions from the curve this gives.
 *
 * Every picture has to be decoded, since each is stored as its difference from the one before, but only what is
 * looked at is read: at 240 pictures per second that is one in eight. The pictures are taken as they are stored, not
 * turned: movement is the same either way.
 */
internal object MotionFinder {
    private const val TAG = "MotionFinder"

    /** Time between two looks. Closer together, slow things move too little from one look to the next to be told from noise. */
    private const val LOOK_GAP_US = 33_333L

    /**
     * A picture this much early is on time: camera timestamps jitter. Small on purpose: seven pictures at 240 per
     * second are 29.2 ms, and with more slack the looks would come seven and eight pictures apart in turn.
     */
    private const val LOOK_SLACK_US = 2_000L

    /** Cells along the longer and the shorter side: coarse enough to be quick, fine enough for a thing the size of a hand. */
    private const val LONG_SIDE_CELLS = 48
    private const val SHORT_SIDE_CELLS = 27

    /**
     * Points read per cell along each side: 64 in all, so the noise of single pixels averages out to an eighth. The
     * noise is the level everything else has to rise above, and at 240 pictures per second there is a lot of it.
     */
    private const val POINTS = 8

    private const val DEQUEUE_TIMEOUT_US = 10_000L
    private const val STALL_TIMEOUT_MS = 15_000L

    /** Looks at about 30 pictures per second of recording time. Null if the clip cannot be read or [cancelled] says stop. */
    fun curve(source: ClipSource, onProgress: (Float) -> Unit = {}, cancelled: () -> Boolean = { false }): MotionCurve? {
        var extractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        try {
            val input = source.extractor().also { extractor = it }
            val track = TimecodeBurner.trackIndex(input, "video/")
            if (track < 0) {
                Log.w(TAG, "No video track in $source")
                return null
            }
            val format = input.getTrackFormat(track)
            input.selectTrack(track)
            val firstUs = input.sampleTime.coerceAtLeast(0L)
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
            // Pictures as bytes the app can read, in a layout every decoder offers.
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!).also { decoder = it }
            codec.configure(format, null, null, 0)
            codec.start()

            val times = ArrayList<Long>()
            val motion = ArrayList<Float>()
            val looks = Looks()
            val info = MediaCodec.BufferInfo()
            var lastLookUs = Long.MIN_VALUE
            var inputDone = false
            var outputDone = false
            var lastPercent = -1
            var lastActivityMs = SystemClock.elapsedRealtime()

            while (!outputDone) {
                if (cancelled()) return null
                var active = false

                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (inIndex >= 0) {
                        val size = input.readSampleData(codec.getInputBuffer(inIndex)!!, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, size, input.sampleTime, 0)
                            input.advance()
                        }
                        active = true
                    }
                }

                val outIndex = codec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
                if (outIndex >= 0) {
                    val clipUs = info.presentationTimeUs - firstUs
                    val due = lastLookUs == Long.MIN_VALUE || clipUs - lastLookUs >= LOOK_GAP_US - LOOK_SLACK_US
                    if (info.size > 0 && due && looks.take(codec, outIndex, info)) {
                        looks.change()?.let {
                            // What moved, moved between the two looks.
                            times += (lastLookUs + clipUs) / 2
                            motion += it
                        }
                        lastLookUs = clipUs
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if (durationUs > 0L) {
                        val percent = (clipUs * 100 / durationUs).toInt().coerceIn(0, 100)
                        if (percent > lastPercent) {
                            lastPercent = percent
                            onProgress(percent / 100f)
                        }
                    }
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                    active = true
                }

                val nowMs = SystemClock.elapsedRealtime()
                if (active) lastActivityMs = nowMs else check(nowMs - lastActivityMs < STALL_TIMEOUT_MS) { "Decoder stalled" }
            }
            if (!looks.any) {
                Log.w(TAG, "No picture of $source could be read")
                return null
            }
            if (lastPercent < 100) onProgress(1f)
            return MotionCurve(times.toLongArray(), motion.toFloatArray())
        } catch (e: Exception) {
            // No suggestion is no harm: the regions can still be set by hand.
            Log.w(TAG, "Movement in $source not measured", e)
            return null
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor?.release() }
        }
    }

    /** The last two looks, each the brightness of the picture in a grid of cells. */
    private class Looks {
        private var columns = 0
        private var rows = 0
        private var width = 0
        private var height = 0
        private var before = FloatArray(0)
        private var now = FloatArray(0)
        private var ratios = FloatArray(0)

        /** How many looks of this size there are: a change needs two. */
        private var taken = 0

        /** Whether any picture could be read at all. */
        val any: Boolean get() = taken > 0

        /** Reads output buffer [index] of [codec] as the newest look. False if the picture cannot be read. */
        fun take(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo): Boolean {
            val luma = lumaOf(codec, index, info) ?: return false
            if (luma.width != width || luma.height != height) {
                // The first picture, or a clip that changes its size on the way: start anew.
                width = luma.width
                height = luma.height
                val landscape = width >= height
                columns = (if (landscape) LONG_SIDE_CELLS else SHORT_SIDE_CELLS).coerceAtMost(width)
                rows = (if (landscape) SHORT_SIDE_CELLS else LONG_SIDE_CELLS).coerceAtMost(height)
                before = FloatArray(columns * rows)
                now = FloatArray(columns * rows)
                ratios = FloatArray(columns)
                taken = 0
            }
            val older = before
            before = now
            now = older
            fill(now, luma)
            taken++
            return true
        }

        /** How far the newest look is from the one before it; null while there is only one. */
        fun change(): Float? = if (taken >= 2) MotionGrid.change(before, now, columns, rows, ratios) else null

        private fun fill(grid: FloatArray, luma: Luma) {
            val acrossPoints = columns * POINTS
            val downPoints = rows * POINTS
            for (row in 0 until rows) {
                for (column in 0 until columns) {
                    var sum = 0
                    for (down in 0 until POINTS) {
                        // Points in the middle of equal parts of the cell.
                        val y = luma.top + ((row * POINTS + down) * 2 + 1) * luma.height / (2 * downPoints)
                        val line = luma.offset + y * luma.rowStride
                        for (across in 0 until POINTS) {
                            val x = luma.left + ((column * POINTS + across) * 2 + 1) * luma.width / (2 * acrossPoints)
                            sum += luma.buffer.get(line + x * luma.pixelStride).toInt() and 0xFF
                        }
                    }
                    grid[row * columns + column] = sum.toFloat() / (POINTS * POINTS)
                }
            }
        }
    }

    /** Where the brightness of a decoded picture lies: the visible part of its first plane. */
    private class Luma(
        val buffer: ByteBuffer,
        val offset: Int,
        val rowStride: Int,
        val pixelStride: Int,
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int
    ) {
        /** Whether every point of the visible part lies inside the buffer. */
        fun fits(): Boolean = width > 0 && height > 0 && rowStride > 0 && pixelStride > 0 && left >= 0 && top >= 0 &&
            offset + (top + height - 1).toLong() * rowStride + (left + width - 1).toLong() * pixelStride < buffer.limit()
    }

    private fun lumaOf(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo): Luma? {
        val image = runCatching { codec.getOutputImage(index) }.getOrNull()
        if (image != null) {
            val plane = image.planes[0]
            val crop = image.cropRect
            return Luma(plane.buffer, 0, plane.rowStride, plane.pixelStride, crop.left, crop.top, crop.width(), crop.height())
                .takeIf { it.fits() }
        }
        // A decoder that hands out no image still puts the brightness first in its buffer, row by row.
        val buffer = runCatching { codec.getOutputBuffer(index) }.getOrNull() ?: return null
        val format = runCatching { codec.getOutputFormat(index) }.getOrNull() ?: return null
        val width = format.intOr(MediaFormat.KEY_WIDTH, 0)
        val height = format.intOr(MediaFormat.KEY_HEIGHT, 0)
        val left = format.intOr("crop-left", 0)
        val top = format.intOr("crop-top", 0)
        // The crop names the last visible pixel, not the one behind it.
        val right = format.intOr("crop-right", width - 1)
        val bottom = format.intOr("crop-bottom", height - 1)
        val stride = format.intOr(MediaFormat.KEY_STRIDE, width)
        return Luma(buffer, info.offset, stride, 1, left, top, right - left + 1, bottom - top + 1).takeIf { it.fits() }
    }

    private fun MediaFormat.intOr(key: String, fallback: Int): Int = if (containsKey(key)) getInteger(key) else fallback
}

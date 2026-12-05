package com.precorderone.ui

import kotlin.math.max
import kotlin.math.min

/**
 * What a timeline shows of its clip: [spanUs] of it from [startUs] on. That is the whole clip until the strip is
 * pulled open with two fingers; pulled open, a handle can be put to a single picture of a long clip.
 */
data class TimelineWindow(val startUs: Long, val spanUs: Long) {
    val endUs: Long get() = startUs + spanUs

    fun holds(clipUs: Long): Boolean = clipUs in startUs..endUs

    /** Moved along the clip by [byUs], as far as the clip goes. */
    fun moved(durationUs: Long, byUs: Long): TimelineWindow = of(durationUs, startUs + byUs, spanUs)

    /**
     * This window if [clipUs] lies in it; otherwise one as long that starts shortly before [clipUs], as a page is
     * turned: what plays on from there is in sight.
     */
    fun showing(durationUs: Long, clipUs: Long): TimelineWindow =
        if (holds(clipUs)) this else of(durationUs, clipUs - spanUs / 8, spanUs)

    /**
     * Into how many pictures of equal length the whole clip is cut for a strip that shows this window: [BASE_CELLS]
     * for all of the clip, and twice as many each time the pictures in sight would otherwise get clearly wider than
     * they are there.
     */
    fun cells(durationUs: Long): Int {
        var cells = BASE_CELLS
        while (cells < MAX_CELLS && spanUs * cells * 141 < durationUs * BASE_CELLS * 100) cells *= 2
        return cells
    }

    companion object {
        /** The least a strip shows: half a second, in which every picture of a recording at 240 fps has its place. */
        const val MIN_SPAN_US = 500_000L
        const val BASE_CELLS = 8
        private const val MAX_CELLS = 4096

        fun whole(durationUs: Long): TimelineWindow = TimelineWindow(0L, max(0L, durationUs))

        /** A window of about [spanUs] from about [startUs] on that lies in a clip of [durationUs] and is not too short. */
        fun of(durationUs: Long, startUs: Long, spanUs: Long): TimelineWindow {
            val duration = max(0L, durationUs)
            val span = spanUs.coerceIn(min(MIN_SPAN_US, duration), duration)
            return TimelineWindow(startUs.coerceIn(0L, duration - span), span)
        }

        /**
         * The window two fingers make of one that showed [spanUs] when they came down: they are now [spread] times
         * as far apart as then, and what lay between them then, [focusUs], lies between them still, at [focusShare]
         * of the strip's length. So fingers that part pull the strip open, and fingers that wander take it along.
         */
        fun pinched(durationUs: Long, spanUs: Long, spread: Float, focusUs: Long, focusShare: Float): TimelineWindow {
            val span = of(durationUs, 0L, (spanUs / max(spread, 0.001f).toDouble()).toLong()).spanUs
            return of(durationUs, focusUs - (span * focusShare.toDouble()).toLong(), span)
        }
    }
}

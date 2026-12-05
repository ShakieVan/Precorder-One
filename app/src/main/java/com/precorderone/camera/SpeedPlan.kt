package com.precorderone.camera

import kotlin.math.max
import kotlin.math.min

/**
 * A stretch of a clip that plays [factor] times slower than it was recorded; with a factor below 1 it plays faster
 * (0.5: a time lapse of 2×). [startUs] and [endUs] are recording time since the first frame; the end is not part of
 * the stretch.
 */
data class SlowRegion(val startUs: Long, val endUs: Long, val factor: Double) {
    val lengthUs: Long get() = endUs - startUs

    /** Faster than recorded. */
    val isTimeLapse: Boolean get() = factor < 1.0
}

/**
 * How a clip plays: at the speed it was recorded at, except in its [regions], which run in slow motion or as a time
 * lapse. Free of Android classes, tested on the PC.
 *
 * Regions are kept in order, inside 0..[durationUs] and apart from each other; what does not fit is cut or dropped.
 *
 * The finished clip may be cut at both ends: it shows the recording from [startUs] until [endUs] only. The regions
 * stay where they are in the recording, so moving a cut never moves a slow motion.
 */
class SpeedPlan(regions: List<SlowRegion>, val durationUs: Long, trimStartUs: Long = 0L, trimEndUs: Long = Long.MAX_VALUE) {
    val regions: List<SlowRegion> = tidy(regions, durationUs)

    /** Where the finished clip starts in the recording. */
    val startUs: Long = trimStartUs.coerceIn(0L, max(0L, durationUs))

    /** Not cut at its end: an end that is not behind the start, or not before the last picture, means "to the end". */
    private val openEnd = trimEndUs <= startUs || trimEndUs >= durationUs

    /** Where the finished clip ends in the recording. */
    val endUs: Long = if (openEnd) max(startUs, durationUs) else trimEndUs

    /** The region that holds [clipUs] of recording time, or null where the clip plays at its own speed. */
    fun regionAt(clipUs: Long): SlowRegion? = regions.firstOrNull { clipUs >= it.startUs && clipUs < it.endUs }

    fun indexAt(clipUs: Long): Int = regions.indexOfFirst { clipUs >= it.startUs && clipUs < it.endUs }

    /** When the picture recorded at [clipUs] is shown in the finished clip, which starts with the one at [startUs]. */
    fun playbackUs(clipUs: Long): Long {
        // A clip that is not cut at its end may run a little past the length its file states.
        val time = if (openEnd) max(clipUs, startUs) else clipUs.coerceIn(startUs, endUs)
        var extra = 0.0
        for (region in regions) {
            if (time <= region.startUs) break
            val from = max(region.startUs, startUs)
            val until = min(time, region.endUs)
            if (until > from) extra += (until - from) * (region.factor - 1.0)
        }
        return time - startUs + extra.toLong()
    }

    /** How long the finished clip plays. */
    val playbackDurationUs: Long get() = playbackUs(endUs)

    /** Pictures from this recording time on are no longer part of the finished clip. */
    val untilUs: Long get() = if (openEnd) Long.MAX_VALUE else endUs

    /**
     * The finished clip as stretches of one speed each, in order and without gaps from [startUs] to [endUs]:
     * recording time from, recording time until, factor (1.0 where it plays as recorded).
     */
    fun stretches(): List<SlowRegion> {
        val result = ArrayList<SlowRegion>()
        var at = startUs
        for (region in regions) {
            val from = max(region.startUs, startUs)
            val until = min(region.endUs, endUs)
            if (until <= from) continue
            if (from > at) result += SlowRegion(at, from, 1.0)
            result += SlowRegion(from, until, region.factor)
            at = until
        }
        if (endUs > at) result += SlowRegion(at, endUs, 1.0)
        return result
    }

    companion object {
        /** Shorter regions are hard to grab on the timeline and hardly visible in the clip. */
        const val MIN_REGION_US = 100_000L

        /** A clip cut shorter than this is no clip any more. */
        const val MIN_CLIP_US = 300_000L

        /** Slow-motion steps on offer. */
        private val FACTORS = listOf(2, 4, 8, 16, 32)

        /** Time-lapse steps on offer, as how many times faster the clip plays. */
        val TIME_LAPSE_STEPS = listOf(2, 4)

        /** The fastest time lapse a region can have: beyond it nothing can be made out, in the picture or the sound. */
        const val MIN_FACTOR = 0.25

        /** Fewer pictures per second than this no longer look like a moving picture. */
        private const val MIN_PICTURES_PER_SECOND = 15

        /**
         * The steps that still leave enough real pictures when the clip was recorded at [recordFps]: up to 16× from
         * 240 fps, up to 4× from 60 fps. At least 2×, which every clip can take.
         */
        fun factorsFor(recordFps: Int): List<Int> =
            FACTORS.filter { it == FACTORS.first() || recordFps / it >= MIN_PICTURES_PER_SECOND }

        /**
         * Everything a region can be set to, as factors: the slow-motion steps for [recordFps] first, then the time
         * lapses (0.5 for 2× faster, 0.25 for 4×).
         */
        fun speedsFor(recordFps: Int): List<Double> =
            factorsFor(recordFps).map { it.toDouble() } + TIME_LAPSE_STEPS.map { 1.0 / it }

        private fun tidy(regions: List<SlowRegion>, durationUs: Long): List<SlowRegion> {
            val result = ArrayList<SlowRegion>()
            var freeFrom = 0L
            regions.sortedBy { it.startUs }.forEach { region ->
                val start = max(region.startUs, freeFrom)
                val end = min(region.endUs, durationUs)
                if (end - start >= MIN_REGION_US && region.factor >= MIN_FACTOR && region.factor != 1.0) {
                    result += SlowRegion(start, end, region.factor)
                    freeFrom = end
                }
            }
            return result
        }
    }
}

/** Changes to the regions of a clip as the editor makes them. Each returns the new list, or null if it cannot be done. */
object SpeedRegions {
    /**
     * A new region of [lengthUs] around [atUs]. Where a neighbour or the end of the clip is in the way it is moved
     * and, if need be, shortened; null if [atUs] already lies in a region or there is no room for one.
     */
    fun add(regions: List<SlowRegion>, durationUs: Long, atUs: Long, lengthUs: Long, factor: Double): List<SlowRegion>? {
        val sorted = regions.sortedBy { it.startUs }
        if (sorted.any { atUs >= it.startUs && atUs < it.endUs }) return null
        val freeFrom = sorted.lastOrNull { it.endUs <= atUs }?.endUs ?: 0L
        val freeTo = sorted.firstOrNull { it.startUs > atUs }?.startUs ?: durationUs
        if (freeTo - freeFrom < SpeedPlan.MIN_REGION_US) return null
        val length = lengthUs.coerceIn(SpeedPlan.MIN_REGION_US, freeTo - freeFrom)
        val start = (atUs - length / 2).coerceIn(freeFrom, freeTo - length)
        return (sorted + SlowRegion(start, start + length, factor)).sortedBy { it.startUs }
    }

    /** Region [index] with its start moved to [startUs]: not past its neighbour, not closer to its end than allowed. */
    fun moveStart(regions: List<SlowRegion>, index: Int, startUs: Long): List<SlowRegion> {
        val region = regions[index]
        val lowest = if (index > 0) regions[index - 1].endUs else 0L
        val highest = region.endUs - SpeedPlan.MIN_REGION_US
        return regions.replaced(index, region.copy(startUs = startUs.coerceIn(lowest, max(lowest, highest))))
    }

    /** Region [index] with its end moved to [endUs], within the same limits as [moveStart]. */
    fun moveEnd(regions: List<SlowRegion>, durationUs: Long, index: Int, endUs: Long): List<SlowRegion> {
        val region = regions[index]
        val lowest = region.startUs + SpeedPlan.MIN_REGION_US
        val highest = if (index < regions.lastIndex) regions[index + 1].startUs else durationUs
        return regions.replaced(index, region.copy(endUs = endUs.coerceIn(min(lowest, highest), highest)))
    }

    fun setFactor(regions: List<SlowRegion>, index: Int, factor: Double): List<SlowRegion> =
        regions.replaced(index, regions[index].copy(factor = factor))

    fun remove(regions: List<SlowRegion>, index: Int): List<SlowRegion> = regions.filterIndexed { i, _ -> i != index }

    private fun List<SlowRegion>.replaced(index: Int, region: SlowRegion): List<SlowRegion> =
        mapIndexed { i, old -> if (i == index) region else old }
}

/** The two ends of the finished clip in its recording, as the editor moves them. */
object ClipCut {
    /** The start moved to [wantedUs]: inside the recording and not closer to the end at [endUs] than allowed. */
    fun start(wantedUs: Long, endUs: Long): Long = wantedUs.coerceIn(0L, max(0L, endUs - SpeedPlan.MIN_CLIP_US))

    /** The end moved to [wantedUs], within the same limits. */
    fun end(wantedUs: Long, startUs: Long, durationUs: Long): Long =
        wantedUs.coerceIn(min(startUs + SpeedPlan.MIN_CLIP_US, durationUs), durationUs)
}

/**
 * Thins out pictures for a clip that is meant to show at most one per [minGapUs]: a recording at 240 fps played at
 * its own speed has four times as many as a player shows, and many players stumble over that. In a slow-motion
 * region the pictures lie further apart and all of them pass.
 */
class FramePacer(private val minGapUs: Long) {
    private var lastUs = Long.MIN_VALUE

    /** Whether the picture shown at [playbackUs] goes into the clip. Call once per picture, in order. */
    fun keep(playbackUs: Long): Boolean {
        // A little early is on time: camera timestamps jitter around the frame rate.
        if (lastUs != Long.MIN_VALUE && playbackUs - lastUs < minGapUs - minGapUs / 8) return false
        lastUs = playbackUs
        return true
    }
}

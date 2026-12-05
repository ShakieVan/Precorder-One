package com.precorderone.camera

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** How much moves in a clip: [motion] (0 = nothing, larger = more) at [timesUs] of recording time since the first picture, in order. */
class MotionCurve(val timesUs: LongArray, val motion: FloatArray)

/**
 * Finds the stretches of a clip that are worth slowing down: those in which clearly more moves than in the rest of
 * it. Free of Android classes, tested on the PC.
 *
 * "More than in the rest" is meant literally. What a clip shows most of the time is its usual level (the median of
 * its curve), and how much that wavers is its scatter (the median distance from it). A conveyor that runs all the
 * time, a machine that goes round and round, noise in a dark hall and a camera that slowly drifts all have a peak
 * that is no more than a few scatters above their usual level: nothing stands out, and nothing is suggested. So it
 * is too when the event fills more than half of the clip: then it is the clip's usual level.
 *
 * A lone jump of the curve, one value high between two ordinary ones, is not taken for an event. That is what a
 * dropped picture looks like, or the first picture of a new group in the video, which is drawn afresh. Something
 * that really moves shows in at least two looks in a row.
 */
object MotionRegions {
    /** Fewer looks than this (about half a second) have no "rest of the clip" to stand out from. */
    private const val MIN_SAMPLES = 15

    /** The curve is evened out over about a tenth of a second, so a region does not fray at its edges. */
    private const val SMOOTH_HALF_US = 50_000L

    /**
     * A peak stands out when it lies this many scatters above the usual level. For plain noise six scatters are about
     * four standard deviations, which a clip of ten seconds reaches about once in a hundred times; a curve that
     * drifts evenly up or down ends two scatters above its median, a machine that swings evenly one and a half.
     */
    private const val SCATTERS = 6f

    /** ... and is at least half as much again as the usual level: a little more on a conveyor that always runs is no event. */
    private const val RISE_RATIO = 1.5f

    /**
     * ... and rises by at least this much, in steps of brightness (0..255) averaged over the picture. A quarter of a
     * step is one cell in a hundred changing by 25: less than that is not seen. Without this floor a clip that
     * stands perfectly still, whose scatter is next to nothing, would find an event in its own noise.
     */
    private const val MIN_RISE = 0.25f

    /**
     * A region reaches as far as the curve stays above this share of the way from the usual level to the highest
     * peak. Low enough to take the run-up and the settling of an event along and to find a second event a quarter as
     * strong, high enough to stay out of what the clip does all the time. Not a third: that is what evening out
     * leaves of an event in the value beside it, and the edge of a region would then hang on the noise.
     */
    private const val THRESHOLD_SHARE = 0.25f

    /** A region starts a quarter of a second early: for an analysis the moment before an impact matters. */
    private const val PAD_BEFORE_US = 250_000L

    /** ... and ends a quarter of a second late, when what was hit has come to rest or left the picture. */
    private const val PAD_AFTER_US = 250_000L

    /** Two regions closer than this become one: a clip that changes its speed for a blink is hard to watch. */
    private const val MERGE_GAP_US = 300_000L

    /** More regions than this are more than anyone sets by hand; the strongest are kept. */
    private const val MAX_REGIONS = 3

    /** Regions that fill more of the clip than this say that it moves everywhere: then nothing stands out. */
    private const val MAX_COVER = 0.8

    /** Regions of [factor] where clearly more moves than in the rest of the clip of [durationUs]; empty if nothing stands out. */
    fun suggest(curve: MotionCurve, durationUs: Long, factor: Double): List<SlowRegion> {
        val count = min(curve.timesUs.size, curve.motion.size)
        // A factor of 1 or less is no slow motion; a plan would drop such regions.
        if (count < MIN_SAMPLES || durationUs < SpeedPlan.MIN_REGION_US || factor <= 1.0) return emptyList()
        val times = curve.timesUs
        val level = smoothed(times, withoutLoneJumps(curve.motion, count), count)
        val usual = median(level)
        val scatter = median(FloatArray(count) { abs(level[it] - usual) })
        val peak = level.max()
        if (!standsOut(peak, usual, scatter)) return emptyList()
        val threshold = usual + THRESHOLD_SHARE * (peak - usual)

        // What lies above the threshold, each stretch with the room around it and its own peak.
        val found = ArrayList<Stretch>()
        var index = 0
        while (index < count) {
            if (level[index] <= threshold) {
                index++
                continue
            }
            val first = index
            var highest = level[index]
            while (index < count && level[index] > threshold) {
                highest = max(highest, level[index])
                index++
            }
            // Next to a strong event the threshold lies high above the noise; next to a weak one a stretch has to
            // stand out by itself.
            if (!standsOut(highest, usual, scatter)) continue
            val start = (edgeBefore(times, first, count) - PAD_BEFORE_US).coerceIn(0L, durationUs)
            val end = (edgeAfter(times, index - 1, count) + PAD_AFTER_US).coerceIn(0L, durationUs)
            val last = found.lastOrNull()
            if (last != null && start - last.endUs < MERGE_GAP_US) {
                last.endUs = max(last.endUs, end)
                last.peak = max(last.peak, highest)
            } else {
                found += Stretch(start, end, highest)
            }
        }
        val regions = found.filter { it.endUs - it.startUs >= SpeedPlan.MIN_REGION_US }
        if (regions.sumOf { it.endUs - it.startUs } > durationUs * MAX_COVER) return emptyList()
        return regions.sortedByDescending { it.peak }.take(MAX_REGIONS).sortedBy { it.startUs }
            .map { SlowRegion(it.startUs, it.endUs, factor) }
    }

    private class Stretch(val startUs: Long, var endUs: Long, var peak: Float)

    private fun standsOut(peak: Float, usual: Float, scatter: Float): Boolean {
        val rise = peak - usual
        return rise >= MIN_RISE && peak >= usual * RISE_RATIO && rise >= SCATTERS * scatter
    }

    /** Every value replaced by the middle one of itself and its two neighbours: one high value alone is gone. */
    private fun withoutLoneJumps(motion: FloatArray, count: Int): FloatArray = FloatArray(count) { index ->
        when (index) {
            // At the ends there is only one neighbour, and a value that is higher than it stands alone.
            0 -> min(motion[0], motion[1])
            count - 1 -> min(motion[count - 1], motion[count - 2])
            else -> middle(motion[index - 1], motion[index], motion[index + 1])
        }
    }

    private fun middle(a: Float, b: Float, c: Float): Float = max(min(a, b), min(max(a, b), c))

    /** The mean of what lies within [SMOOTH_HALF_US] of each value. By time, not by count: looks need not be evenly apart. */
    private fun smoothed(times: LongArray, motion: FloatArray, count: Int): FloatArray {
        val result = FloatArray(count)
        var from = 0
        var until = 0
        var sum = 0.0
        for (index in 0 until count) {
            while (until < count && times[until] - times[index] <= SMOOTH_HALF_US) sum += motion[until++]
            while (times[index] - times[from] > SMOOTH_HALF_US) sum -= motion[from++]
            result[index] = (sum / (until - from)).toFloat()
        }
        return result
    }

    private fun median(values: FloatArray): Float {
        val sorted = values.sortedArray()
        val half = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[half] else (sorted[half - 1] + sorted[half]) / 2f
    }

    /** A value of the curve stands for the time between two looks: where the time of value [index] begins ... */
    private fun edgeBefore(times: LongArray, index: Int, count: Int): Long =
        if (index > 0) (times[index - 1] + times[index]) / 2 else times[0] - (times[min(1, count - 1)] - times[0]) / 2

    /** ... and where it ends. */
    private fun edgeAfter(times: LongArray, index: Int, count: Int): Long =
        if (index < count - 1) (times[index] + times[index + 1]) / 2 else times[index] + (times[index] - times[max(0, index - 1)]) / 2
}

/**
 * How much two looks at a clip differ. A look is the brightness (0..255) of the picture in a coarse grid of cells,
 * row by row, with the rows of the grid along the rows of the picture as it is stored.
 *
 * A change of brightness is not movement. Lamps flicker at twice the mains frequency, which a recording at 240
 * pictures per second sees as a picture that pumps, and because a sensor is read row by row, as bands that wander
 * through it; the exposure control pumps too. So each row is first freed of its own change of brightness: the factor
 * by which most of its cells got brighter or darker (the median, which a thing that moves through a few cells of the
 * row does not shift). What is left is the mean distance of the cells.
 */
internal object MotionGrid {
    /** The brightness of darker cells is mostly noise, and so is the factor between two of them. */
    private const val DARK = 24f

    /** Above this a cell is burnt out, a lamp or a window: it stays white however the light changes. */
    private const val BURNT_OUT = 245f

    /**
     * How far [after] is from [before], both [columns] x [rows] cells, in steps of brightness averaged over all
     * cells. [ratios] is room to work in for one row; pass one to spare making it for every pair of looks.
     */
    fun change(before: FloatArray, after: FloatArray, columns: Int, rows: Int, ratios: FloatArray = FloatArray(columns)): Float {
        var sum = 0.0
        for (row in 0 until rows) {
            val offset = row * columns
            var lit = 0
            for (column in 0 until columns) {
                val was = before[offset + column]
                val now = after[offset + column]
                if (was >= DARK && was < BURNT_OUT && now < BURNT_OUT) ratios[lit++] = now / was
            }
            // A row with hardly a lit cell tells nothing about the light.
            val gain = if (lit >= columns / 4) middleOf(ratios, lit) else 1f
            for (column in 0 until columns) {
                val was = before[offset + column]
                val now = after[offset + column]
                if (was >= BURNT_OUT && now >= BURNT_OUT) continue
                sum += abs(now - was * gain)
            }
        }
        return (sum / (columns * rows)).toFloat()
    }

    private fun middleOf(values: FloatArray, count: Int): Float {
        values.sort(0, count)
        val half = count / 2
        return if (count % 2 == 1) values[half] else (values[half - 1] + values[half]) / 2f
    }
}

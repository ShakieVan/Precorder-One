package com.precorderone.audio

import kotlin.math.PI
import kotlin.math.cos

/** What the stretcher does besides stretching; the tests switch parts off to measure what each one is good for. */
internal class StretchOptions(
    /** Bangs pass at the recording's speed, see [WarpMap]. */
    val keepBangs: Boolean = true,
    /** Noise is made anew instead of being stretched like a tone, see [NoiseMap]. */
    val renewNoise: Boolean = true,
    /** How many ranges of pitches get a window of their own: 3, 2 (no window for the deepest), or 1 window for all. */
    val bands: Int = 3
)

/**
 * The sound of one run of segments with the pitch kept: slow motion and time lapse with, at most, short stretches at
 * the recording's speed in between. Before and behind the run the sound runs on as recorded, so it can be joined to
 * what comes there.
 *
 * Three [BandVocoder]s share the work. The deepest pitches get a very long window, which tells the lines of a mains
 * hum apart (they lie 50 Hz from each other); the middle gets a long one; high pitches get a short one, which keeps
 * what follows a bang within a few thousandths of a second of it.
 *
 * [outStarts]: where each segment starts in the stretched sound, counted from the start of the run, and where the
 * run ends. [firstOut]: the first position [read] hands out; it may lie before the run.
 */
internal class PitchKeptRun(
    samples: FloatArray,
    sampleRate: Int,
    segments: List<SoundSegment>,
    outStarts: LongArray,
    firstOut: Int,
    largestRead: Int,
    options: StretchOptions = StretchOptions()
) {
    private val bands: List<BandVocoder>

    init {
        val from = segments.first().start
        val to = segments.last().end
        val onsets = if (options.keepBangs) OnsetFinder.find(samples, from, to, sampleRate) else emptyList()
        val noise = if (options.renewNoise) NoiseMap(samples, from, to, sampleRate) else null
        val longWindow = longWindow(sampleRate)
        val shortWindow = longWindow / 4
        val guard = sampleRate * GUARD_MS / 1000
        val maxShift = sampleRate * MAX_SHIFT_MS / 1000
        fun band(window: Int, gain: FloatArray, seed: Int) = BandVocoder(
            samples, window, gain,
            WarpMap.build(segments, outStarts, onsets, window / 2 + guard, maxShift),
            noise, sampleRate, firstOut, largestRead, seed
        )
        val deepWindow = longWindow * 4
        val split = options.bands >= 2 && sampleRate >= 2 * 4 * HIGH_FROM_HZ
        val deep = if (split && options.bands >= 3) DEEP_TO_HZ else 0.0
        bands = if (split) {
            listOfNotNull(
                if (deep > 0.0) band(deepWindow, range(deepWindow, sampleRate, 0.0, deep), 0x1B873593) else null,
                band(longWindow, range(longWindow, sampleRate, deep, HIGH_FROM_HZ), 0x2545F491),
                band(shortWindow, range(shortWindow, sampleRate, HIGH_FROM_HZ, 0.0), 0x6C8E9CF5)
            )
        } else {
            listOf(band(longWindow, FloatArray(longWindow + 1) { 1f }, 0x2545F491))
        }
    }

    /** The next [count] samples, at most as many as announced when the run was made. */
    fun read(target: FloatArray, count: Int) {
        java.util.Arrays.fill(target, 0, count, 0f)
        for (band in bands) band.read(target, count)
    }

    companion object {
        private const val LONG_WINDOW_SECONDS = 0.043

        /** Where the ranges of the three windows meet, and how wide the hand-over is, as a share of that pitch. */
        private const val DEEP_TO_HZ = 400.0
        private const val HIGH_FROM_HZ = 2000.0
        private const val HAND_OVER = 0.3

        /** A bang is found to within about a thousandth of a second; this much is left alone to either side of its zone. */
        private const val GUARD_MS = 2

        /**
         * A bang right at the border of a slow-motion or time-lapse region may be heard this much off its place, see
         * [WarpMap.build].
         */
        private const val MAX_SHIFT_MS = 12

        fun longWindow(sampleRate: Int): Int = Fft.powerOfTwoNear(sampleRate * LONG_WINDOW_SECONDS, 64)

        /** Beyond this many samples before and behind a run its sound is the recording itself: half the longest window. */
        fun reach(sampleRate: Int): Int = longWindow(sampleRate) * 2

        /**
         * Share of each pitch that goes to the window for [fromHz] to [toHz] (0: no limit on that side); the shares
         * of windows that meet at a pitch add up to the whole sound.
         */
        private fun range(window: Int, sampleRate: Int, fromHz: Double, toHz: Double): FloatArray {
            val binHz = sampleRate / (2.0 * window)
            fun above(hz: Double, edge: Double): Double {
                val x = ((hz - edge * (1.0 - HAND_OVER / 2)) / (edge * HAND_OVER)).coerceIn(0.0, 1.0)
                return 0.5 - 0.5 * cos(PI * x)
            }
            return FloatArray(window + 1) { bin ->
                val hz = bin * binHz
                val low = if (fromHz > 0.0) above(hz, fromHz) else 1.0
                val high = if (toHz > 0.0) 1.0 - above(hz, toHz) else 1.0
                (low * high).toFloat()
            }
        }
    }
}

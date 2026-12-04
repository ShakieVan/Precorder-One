package com.precorderone.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10

/** The moment something hits: [position] is the sample where the sound jumps up, [strength] how much louder it gets. */
internal class Onset(val position: Int, val strength: Float)

/**
 * Finds the bangs in a recording: moments where the sound gets much louder at once over a wide range of pitches.
 * A stretcher smears such a moment unless it is told to leave it alone.
 *
 * Only clear cases count. Noise gets louder and softer all the time, but never in most bands at once and never by
 * this much; a tone that sets in softly is no bang either.
 */
internal object OnsetFinder {
    private const val WINDOW_SECONDS = 0.0107
    private const val BASELINE_FROM = 10
    private const val BASELINE_TO = 4

    /** A band counts as hit when it gets this much louder than it was just before. */
    private const val BAND_RISE_DB = 8f
    private const val MAX_RISE_DB = 40f

    /** Share of the bands that have to be hit. */
    private const val BANDS_HIT = 0.5f

    /** What is this far below the loudest moment is silence, and nothing in it is a bang. */
    private const val SILENCE = 1e-6

    /** A bang starts where this share of its first millisecond's loudness is reached. */
    private const val START_SHARE = 0.1

    /** Edges of the bands the loudness is watched in, in Hz. */
    private val BAND_EDGES = doubleArrayOf(150.0, 400.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0)

    fun find(samples: FloatArray, from: Int, to: Int, sampleRate: Int): List<Onset> {
        val window = Fft.powerOfTwoNear(sampleRate * WINDOW_SECONDS, 32)
        val hop = window / 4
        val first = from - BASELINE_FROM * hop
        val frames = (to - first) / hop + 1
        if (frames < BASELINE_FROM + 2) return emptyList()

        val bandEdges = BAND_EDGES.filter { it < sampleRate / 2.0 }.map { (it * window / sampleRate).toInt().coerceAtLeast(1) }
        val bands = bandEdges.size - 1
        if (bands < 2) return emptyList()
        val fft = Fft(window)
        val re = DoubleArray(window)
        val im = DoubleArray(window)
        val hann = DoubleArray(window) { 0.5 - 0.5 * cos(2.0 * PI * it / window) }
        val energy = Array(frames) { DoubleArray(bands) }
        var loudest = 0.0
        for (frame in 0 until frames) {
            val start = first + frame * hop - window / 2
            for (i in 0 until window) {
                val index = start + i
                re[i] = if (index >= 0 && index < samples.size) samples[index] * hann[i] else 0.0
                im[i] = 0.0
            }
            fft.forward(re, im)
            for (band in 0 until bands) {
                var sum = 0.0
                for (bin in bandEdges[band] until bandEdges[band + 1]) sum += re[bin] * re[bin] + im[bin] * im[bin]
                energy[frame][band] = sum
                if (sum > loudest) loudest = sum
            }
        }
        if (loudest <= 0.0) return emptyList()
        val floor = loudest * SILENCE

        // How much louder each frame is than the stretch just before it, summed over the bands that are hit.
        val rise = FloatArray(frames)
        // Before the recording starts there is nothing to compare with: its first sound is no bang. Nor is its end,
        // where the sound is cut off, which looks like a click to the bands.
        var firstInside = 0
        while (first + firstInside * hop - window / 2 < 0) firstInside++
        var inside = frames
        while (inside > 0 && first + (inside - 1) * hop + window / 2 > samples.size) inside--
        for (frame in firstInside + BASELINE_FROM until inside) {
            var hit = 0
            var total = 0f
            for (band in 0 until bands) {
                var before = 0.0
                for (k in frame - BASELINE_FROM..frame - BASELINE_TO) before += energy[k][band]
                before /= (BASELINE_FROM - BASELINE_TO + 1)
                val db = (10.0 * log10((energy[frame][band] + floor) / (before + floor))).toFloat()
                if (db >= BAND_RISE_DB) {
                    hit++
                    total += db.coerceAtMost(MAX_RISE_DB)
                }
            }
            if (hit >= bands * BANDS_HIT) rise[frame] = total
        }

        val onsets = ArrayList<Onset>()
        var frame = BASELINE_FROM
        while (frame < frames) {
            if (rise[frame] <= 0f) {
                frame++
                continue
            }
            // One bang lifts several frames in a row; the loudest rise of the group stands for it.
            var best = frame
            var end = frame
            while (end + 1 < frames && rise[end + 1] > 0f) {
                end++
                if (rise[end] > rise[best]) best = end
            }
            val position = jumpNear(samples, first + frame * hop - window / 2, first + best * hop + window / 2, sampleRate)
            if (position in from until to) onsets += Onset(position, rise[best])
            frame = end + 1
        }
        return onsets
    }

    /** The sample between [from] and [to] where the loudness, taken over a millisecond, jumps up the most. */
    private fun jumpNear(samples: FloatArray, from: Int, to: Int, sampleRate: Int): Int {
        val span = (sampleRate / 1000).coerceAtLeast(8)
        val step = (span / 6).coerceAtLeast(1)
        var bestAt = (from + to) / 2
        var bestJump = 0.0
        var at = from.coerceAtLeast(span)
        while (at < to && at + span <= samples.size) {
            var before = 0.0
            var after = 0.0
            for (i in 0 until span) {
                val a = samples[at - span + i]
                val b = samples[at + i]
                before += a * a
                after += b * b
            }
            if (after - before > bestJump) {
                bestJump = after - before
                bestAt = at
            }
            at += step
        }
        // A click of one sample gives the same jump from a millisecond before it on: go on to where the loud part
        // really starts, or the click would be pinned too early.
        var loud = 0.0
        for (i in bestAt until (bestAt + span).coerceAtMost(samples.size)) loud += samples[i] * samples[i]
        var reached = 0.0
        var start = bestAt
        while (start < samples.size - 1 && start < bestAt + span) {
            reached += samples[start] * samples[start]
            if (reached >= loud * START_SHARE) break
            start++
        }
        return start
    }
}

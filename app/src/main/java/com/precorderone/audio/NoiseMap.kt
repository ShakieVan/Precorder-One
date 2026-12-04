package com.precorderone.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln

/**
 * Tells for every moment and pitch of a stretch of a recording how much of the sound there is noise: 0 for a steady
 * or ringing tone, 1 for hiss, rumble or rattle.
 *
 * A tone that is stretched has to keep its pitch from one moment to the next; noise that is treated the same way
 * turns into a choir of whistling tones. So the stretcher makes noise anew from its loudness alone, and this map
 * tells it where.
 *
 * The telltale is how the loudness of one pitch moves from frame to frame: for a tone it runs smoothly, also while
 * it fades; for noise it jumps at random. A single bang in between does not count: the middle one of nine
 * neighbouring frames decides.
 */
internal class NoiseMap(samples: FloatArray, from: Int, to: Int, sampleRate: Int) {
    private val window = Fft.powerOfTwoNear(sampleRate * WINDOW_SECONDS, 64)
    private val hop = window / 2
    val bins = window / 2 + 1
    val binHz = sampleRate.toDouble() / window
    private val firstCenter = from - MARGIN_FRAMES * hop
    private val frames = (to - from) / hop + 1 + 2 * MARGIN_FRAMES
    private val shares = ByteArray(frames * bins)

    init {
        val fft = Fft(window)
        val re = DoubleArray(window)
        val im = DoubleArray(window)
        val power = DoubleArray(bins)
        val hann = DoubleArray(window) { 0.5 - 0.5 * cos(2.0 * PI * it / window) }
        // Loudness of each pitch, frame by frame. A tone that wanders a little stays inside its band of five bins.
        val levels = Array(frames) { FloatArray(bins) }
        for (frame in 0 until frames) {
            val start = firstCenter + frame * hop - window / 2
            for (i in 0 until window) {
                val index = start + i
                re[i] = if (index >= 0 && index < samples.size) samples[index] * hann[i] else 0.0
                im[i] = 0.0
            }
            fft.forward(re, im)
            for (bin in 0 until bins) power[bin] = re[bin] * re[bin] + im[bin] * im[bin]
            val level = levels[frame]
            for (bin in 0 until bins) {
                var sum = SILENCE
                for (k in (bin - BAND).coerceAtLeast(0)..(bin + BAND).coerceAtMost(bins - 1)) sum += power[k]
                level[bin] = ln(sum).toFloat()
            }
        }
        // How far each frame lies off the line between its neighbours.
        val jumps = Array(frames) { FloatArray(bins) }
        for (frame in 1 until frames - 1) {
            val before = levels[frame - 1]
            val here = levels[frame]
            val after = levels[frame + 1]
            val jump = jumps[frame]
            for (bin in 0 until bins) jump[bin] = abs(here[bin] - 0.5f * (before[bin] + after[bin]))
        }
        val around = FloatArray(2 * MEDIAN_REACH + 1)
        for (frame in 0 until frames) {
            val first = (frame - MEDIAN_REACH).coerceAtLeast(1)
            val last = (frame + MEDIAN_REACH).coerceAtMost(frames - 2)
            val count = last - first + 1
            for (bin in 0 until bins) {
                if (count <= 0) continue
                for (k in 0 until count) around[k] = jumps[first + k][bin]
                java.util.Arrays.sort(around, 0, count)
                val share = ((around[count / 2] - TONE_JUMP) / (NOISE_JUMP - TONE_JUMP)).coerceIn(0f, 1f)
                shares[frame * bins + bin] = (share * 255f + 0.5f).toInt().toByte()
            }
        }
    }

    /** The frame that tells about the recording around [position]. */
    fun frameAt(position: Int): Int = ((position - firstCenter + hop / 2) / hop).coerceIn(0, frames - 1)

    /** Share of noise, 0..1, in [frame] at [bin] (of this map's [bins], [binHz] apart). */
    fun share(frame: Int, bin: Int): Float = (shares[frame * bins + bin].toInt() and 0xFF) / 255f

    private companion object {
        /** Long enough to tell the lines of a hum apart, short enough to follow a clip. */
        const val WINDOW_SECONDS = 0.043
        const val MARGIN_FRAMES = 5
        const val BAND = 2
        const val MEDIAN_REACH = 4

        /** Jumps in loudness (natural logarithm of the power) below which a pitch counts as a tone, above as noise. */
        const val TONE_JUMP = 0.2f
        const val NOISE_JUMP = 0.45f

        /** Keeps the logarithm finite where nothing was recorded. */
        const val SILENCE = 1e-12
    }
}

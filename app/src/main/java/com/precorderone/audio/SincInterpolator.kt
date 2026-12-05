package com.precorderone.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Reads a recording between its samples, as a tape played slower or faster would: the value at any position is the
 * sum of the samples around it, each weighted by a windowed sinc. That adds nothing the recording does not hold: no
 * mirror pitches above its highest one, as a straight line between two samples would.
 */
internal object SincInterpolator {
    /** Samples taken into account on each side. */
    private const val REACH = 16
    private const val STEPS = 256
    private const val KAISER_BETA = 9.0

    /**
     * Where the widened sinc of a faster tape starts to cut, as a share of the highest pitch the faster tape can
     * hold. A little below it: the cut takes a sixth of that pitch to either side to get from all to nothing, and
     * what it lets through above the highest pitch is mirrored down to just below it, where nobody hears it.
     */
    private const val PASS = 0.92

    /** The weight of a sample that lies x samples away, for x from 0 in steps of 1/[STEPS]. */
    private val weights = FloatArray(REACH * STEPS + 2).also { table ->
        val norm = bessel0(KAISER_BETA)
        for (i in 0 until REACH * STEPS) {
            val x = i.toDouble() / STEPS
            val sinc = if (i == 0) 1.0 else sin(PI * x) / (PI * x)
            val edge = x / REACH
            table[i] = (sinc * bessel0(KAISER_BETA * sqrt(1.0 - edge * edge)) / norm).toFloat()
        }
    }

    /** The recording at [position]; outside of [samples] there is silence. */
    fun at(samples: FloatArray, position: Double): Float {
        val base = floor(position).toInt()
        if (position == base.toDouble()) return if (base in samples.indices) samples[base] else 0f
        var sum = 0.0
        val from = (base - REACH + 1).coerceAtLeast(0)
        val to = (base + REACH).coerceAtMost(samples.size - 1)
        for (k in from..to) {
            val x = abs(position - k) * STEPS
            val i = x.toInt()
            val weight = weights[i] + (weights[i + 1] - weights[i]) * (x - i).toFloat()
            sum += samples[k] * weight
        }
        return sum.toFloat()
    }

    /**
     * The recording at [position] for a tape that runs [step] times faster than it was recorded. Read that far apart,
     * the samples can only hold pitches up to 1/[step] of what the recording holds; anything above would come back
     * as a pitch that was never there. So the sinc is widened by the step, which leaves those pitches out. At a step
     * of 1 or less this is [at] without a step.
     */
    fun at(samples: FloatArray, position: Double, step: Double): Float {
        if (step <= 1.0) return at(samples, position)
        // Recording samples from one zero of the widened sinc to the next.
        val widen = step / PASS
        val reach = REACH * widen
        val scale = STEPS / widen
        var sum = 0.0
        var total = 0.0
        for (k in ceil(position - reach).toInt()..floor(position + reach).toInt()) {
            val x = abs(position - k) * scale
            val i = x.toInt()
            if (i >= REACH * STEPS) continue
            val weight = weights[i] + (weights[i + 1] - weights[i]) * (x - i).toFloat()
            // Samples beyond the ends of the recording count as silence, but they count.
            total += weight
            if (k >= 0 && k < samples.size) sum += samples[k] * weight
        }
        // The weights of a widened sinc add up to its width, give or take a little that depends on where it lies.
        return if (total > 0.0) (sum / total).toFloat() else 0f
    }

    /** The modified Bessel function of the first kind and order 0, which shapes the Kaiser window. */
    private fun bessel0(x: Double): Double {
        var sum = 1.0
        var term = 1.0
        var k = 1
        while (term > 1e-12 * sum) {
            term *= (x / (2.0 * k)) * (x / (2.0 * k))
            sum += term
            k++
        }
        return sum
    }
}

package com.precorderone.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Reads a recording between its samples, as a tape played slower would: the value at any position is the sum of the
 * samples around it, each weighted by a windowed sinc. That adds nothing the recording does not hold: no mirror
 * pitches above its highest one, as a straight line between two samples would.
 */
internal object SincInterpolator {
    /** Samples taken into account on each side. */
    private const val REACH = 16
    private const val STEPS = 256
    private const val KAISER_BETA = 9.0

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

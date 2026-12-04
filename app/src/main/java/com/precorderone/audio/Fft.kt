package com.precorderone.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Fourier transform of [size] complex values (a power of two), in place on a real and an imaginary array. */
internal class Fft(val size: Int) {
    private val cosines = DoubleArray(size / 2) { cos(2.0 * PI * it / size) }
    private val sines = DoubleArray(size / 2) { sin(2.0 * PI * it / size) }
    private val swapWith = IntArray(size)

    init {
        require(size >= 2 && size and (size - 1) == 0) { "FFT size must be a power of two" }
        val bits = Integer.numberOfTrailingZeros(size)
        for (i in 0 until size) swapWith[i] = Integer.reverse(i) ushr (32 - bits)
    }

    fun forward(re: DoubleArray, im: DoubleArray) = transform(re, im, -1.0)

    /** Undoes [forward]: both in a row give back what went in. */
    fun inverse(re: DoubleArray, im: DoubleArray) {
        transform(re, im, 1.0)
        val scale = 1.0 / size
        for (i in 0 until size) {
            re[i] *= scale
            im[i] *= scale
        }
    }

    private fun transform(re: DoubleArray, im: DoubleArray, sign: Double) {
        for (i in 0 until size) {
            val j = swapWith[i]
            if (j > i) {
                val r = re[i]
                re[i] = re[j]
                re[j] = r
                val m = im[i]
                im[i] = im[j]
                im[j] = m
            }
        }
        var half = 1
        while (half < size) {
            val step = size / (half * 2)
            var start = 0
            while (start < size) {
                var k = 0
                for (i in start until start + half) {
                    val wr = cosines[k]
                    val wi = sign * sines[k]
                    val j = i + half
                    val tr = re[j] * wr - im[j] * wi
                    val ti = re[j] * wi + im[j] * wr
                    re[j] = re[i] - tr
                    im[j] = im[i] - ti
                    re[i] += tr
                    im[i] += ti
                    k += step
                }
                start += half * 2
            }
            half *= 2
        }
    }

    companion object {
        /** The power of two closest to [value], at least [least]. */
        fun powerOfTwoNear(value: Double, least: Int = 2): Int {
            var size = least
            while (size * 1.5 < value) size *= 2
            return size
        }
    }
}

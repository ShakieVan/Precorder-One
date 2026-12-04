package com.precorderone.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** The parts the stretcher is built from, each for itself. */
class SoundPartsTest {
    @Test
    fun transformMatchesTheSumItStandsFor() {
        val size = 16
        val random = Random(1)
        val re = DoubleArray(size) { random.nextGaussian() }
        val im = DoubleArray(size) { random.nextGaussian() }
        val wantedRe = DoubleArray(size)
        val wantedIm = DoubleArray(size)
        for (k in 0 until size) {
            for (n in 0 until size) {
                val angle = -2.0 * PI * k * n / size
                wantedRe[k] += re[n] * cos(angle) - im[n] * sin(angle)
                wantedIm[k] += re[n] * sin(angle) + im[n] * cos(angle)
            }
        }
        val before = re.copyOf()
        val fft = Fft(size)
        fft.forward(re, im)
        for (k in 0 until size) {
            assertEquals(wantedRe[k], re[k], 1e-9)
            assertEquals(wantedIm[k], im[k], 1e-9)
        }
        fft.inverse(re, im)
        for (n in 0 until size) assertEquals(before[n], re[n], 1e-9)
    }

    @Test
    fun windowsArePowersOfTwoNearTheWantedLength() {
        assertEquals(2048, Fft.powerOfTwoNear(48_000 * 0.043))
        assertEquals(2048, Fft.powerOfTwoNear(44_100 * 0.043))
        assertEquals(256, Fft.powerOfTwoNear(8_000 * 0.043))
        assertEquals(64, Fft.powerOfTwoNear(3.0, 64))
    }

    @Test
    fun betweenTheSamplesLiesWhatTheMicrophoneHeard() {
        val rate = 48_000.0
        val x = FloatArray(4_800) { sin(2.0 * PI * 3000.0 * it / rate).toFloat() }
        assertEquals(x[100], SincInterpolator.at(x, 100.0), 0f)
        assertEquals(0f, SincInterpolator.at(x, -40.0), 0f)
        assertEquals(0f, SincInterpolator.at(x, 4_900.0), 0f)
        var off = 0.0
        var position = 1000.0
        while (position < 3000.0) {
            off = maxOf(off, abs(SincInterpolator.at(x, position) - sin(2.0 * PI * 3000.0 * position / rate)))
            position += 0.37
        }
        assertTrue("off by $off", off < 1e-3)
    }

    @Test
    fun steadySoundHasNoBangs() {
        val rate = TestSounds.RATE
        assertEquals(emptyList<Int>(), OnsetFinder.find(TestSounds.noise(2.0), 0, 96_000, rate).map { it.position })
        assertEquals(emptyList<Int>(), OnsetFinder.find(TestSounds.hum(2.0), 0, 96_000, rate).map { it.position })
        assertEquals(emptyList<Int>(), OnsetFinder.find(TestSounds.rumble(2.0), 0, 96_000, rate).map { it.position })
        val clicks = listOf(12_000, 30_000, 31_440, 60_000)
        val found = OnsetFinder.find(TestSounds.clicks(clicks, 2.0), 0, 96_000, rate).map { it.position }
        assertEquals(clicks, found)
    }

    @Test
    fun bangIsHeardExactlyWhereTheSlowMotionPutsIt() {
        val one = listOf(SoundSegment(0, 96_000, 4.0))
        val map = WarpMap.build(one, longArrayOf(0, 384_000), listOf(Onset(48_000, 100f)), 1_120, 576)
        assertEquals(192_000.0, map.bangAt(48_000), 0.0)
        assertEquals(WarpMap.BANG, map.kind(map.pieceAt(192_000.0)))
        // The map never runs backwards and ends where the segment ends.
        var last = -1.0
        for (out in 0 until 384_000 step 500) {
            val input = map.inputAt(map.pieceAt(out.toDouble()), out.toDouble())
            assertTrue(input >= last)
            last = input
        }
        assertEquals(96_000.0, map.inputAt(map.pieceAt(383_999.0), 384_000.0), 1e-6)

        // Two bangs too close for a zone each: the stronger one gets it.
        val two = WarpMap.build(one, longArrayOf(0, 384_000), listOf(Onset(48_000, 100f), Onset(49_000, 200f)), 1_120, 576)
        assertEquals(196_000.0, two.bangAt(49_000), 0.0)
        assertTrue(two.bangAt(48_000) != 192_000.0)

        // A bang right behind the border to a part at recording speed simply belongs to that part.
        val parts = listOf(SoundSegment(0, 48_000, 1.0), SoundSegment(48_000, 96_000, 8.0))
        val border = WarpMap.build(parts, longArrayOf(0, 48_000, 432_000), listOf(Onset(48_010, 100f)), 1_120, 576)
        assertEquals(48_010.0, border.bangAt(48_010), 0.0)
    }
}

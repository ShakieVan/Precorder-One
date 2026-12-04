package com.precorderone.audio

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Measurements on rendered sound, for the tests and for [main] in SoundLab.kt: what an ear would judge, as numbers. */
internal object SoundChecks {
    fun render(
        samples: FloatArray,
        rate: Int,
        segments: List<SoundSegment>,
        mode: SlowSound,
        options: StretchOptions = StretchOptions()
    ): FloatArray {
        val out = FloatArray(SlowSoundRenderer.outputLength(segments).toInt())
        var at = 0
        SlowSoundRenderer.render(samples, rate, segments, mode, options) { block, count ->
            System.arraycopy(block, 0, out, at, count)
            at += count
        }
        check(at == out.size) { "render wrote $at samples, outputLength says ${out.size}" }
        return out
    }

    fun stretch(samples: FloatArray, rate: Int, factor: Double, mode: SlowSound, options: StretchOptions = StretchOptions()): FloatArray =
        render(samples, rate, listOf(SoundSegment(0, samples.size, factor)), mode, options)

    fun rmsDb(x: FloatArray, from: Int = 0, to: Int = x.size): Double {
        var sum = 0.0
        for (i in from until to) sum += x[i] * x[i]
        return 10.0 * log10(sum / (to - from) + 1e-20)
    }

    /** Magnitudes of [x] from [from] on, [size] samples under a Hann window. */
    fun spectrum(x: FloatArray, from: Int, size: Int): DoubleArray {
        val fft = Fft(size)
        val re = DoubleArray(size) { i ->
            val index = from + i
            (if (index in x.indices) x[index].toDouble() else 0.0) * (0.5 - 0.5 * cos(2.0 * PI * i / size))
        }
        val im = DoubleArray(size)
        fft.forward(re, im)
        return DoubleArray(size / 2 + 1) { sqrt(re[it] * re[it] + im[it] * im[it]) }
    }

    /** A tone as measured: its pitch, the loudest thing beside it relative to it, and how much its loudness wavers. */
    class Tone(val hz: Double, val besideDb: Double, val waverDb: Double)

    fun tone(x: FloatArray, rate: Int, from: Int, to: Int, expectedHz: Double): Tone {
        var size = 1024
        while (size * 2 <= to - from && size < 1 shl 16) size *= 2
        val magnitudes = spectrum(x, from, size)
        val binHz = rate.toDouble() / size
        val expected = (expectedHz / binHz).toInt()
        var peak = max(1, expected - size / 64)
        for (bin in peak..min(magnitudes.size - 2, expected + size / 64)) if (magnitudes[bin] > magnitudes[peak]) peak = bin
        val a = ln(magnitudes[peak - 1] + 1e-30)
        val b = ln(magnitudes[peak] + 1e-30)
        val c = ln(magnitudes[peak + 1] + 1e-30)
        val hz = (peak + 0.5 * (a - c) / (a - 2 * b + c)) * binHz
        var beside = 0.0
        // The window itself spreads a pure tone to about -80 dB sixteen bins away; what is louder there is not the tone.
        for (bin in 1 until magnitudes.size) if (abs(bin - peak) > 16 && magnitudes[bin] > beside) beside = magnitudes[bin]
        val besideDb = 20.0 * log10(beside / magnitudes[peak] + 1e-12)
        // Loudness in pieces of a hundredth of a second.
        val piece = rate / 100
        var loud = -1e9
        var soft = 1e9
        var at = from + piece
        while (at + piece <= to - piece) {
            val level = rmsDb(x, at, at + piece)
            loud = max(loud, level)
            soft = min(soft, level)
            at += piece
        }
        return Tone(hz, besideDb, loud - soft)
    }

    /** Positions of the peaks of |x| that reach [share] of the highest one and lie at least [apart] samples apart. */
    fun peaks(x: FloatArray, share: Float, apart: Int): List<Int> {
        var top = 0f
        for (v in x) top = max(top, abs(v))
        val found = ArrayList<Int>()
        var i = 0
        while (i < x.size) {
            if (abs(x[i]) >= top * share) {
                var best = i
                var end = i
                var j = i
                while (j < x.size && j - end <= apart) {
                    if (abs(x[j]) >= top * share) {
                        end = j
                        if (abs(x[j]) > abs(x[best])) best = j
                    }
                    j++
                }
                found += best
                i = end + apart
            } else {
                i++
            }
        }
        return found
    }

    /** How many samples around [center] hold [share] of the energy found within [reach] samples of it. */
    fun width(x: FloatArray, center: Int, reach: Int, share: Double = 0.9): Int {
        val from = max(0, center - reach)
        val to = min(x.size, center + reach)
        var total = 0.0
        for (i in from until to) total += x[i] * x[i]
        if (total <= 0.0) return 0
        var inside = (x.getOrElse(center) { 0f }).let { it * it }.toDouble()
        var lo = center
        var hi = center
        while (inside < total * share && (lo > from || hi < to - 1)) {
            if (lo > from) {
                lo--
                inside += x[lo] * x[lo]
            }
            if (hi < to - 1) {
                hi++
                inside += x[hi] * x[hi]
            }
        }
        return hi - lo + 1
    }

    /**
     * The "rolling" of simple stretchers as a number: the highest likeness (0..1) of the sound with itself shifted by
     * 2 to 150 thousandths of a second. Noise is never like itself; a stretcher that repeats snippets makes it so.
     */
    fun repetition(x: FloatArray, rate: Int, from: Int, to: Int): Double {
        val size = 16384
        val fft = Fft(size * 2)
        var worst = 0.0
        var start = from
        var count = 0
        while (start + size <= to && count < 6) {
            val re = DoubleArray(size * 2) { if (it < size) x[start + it].toDouble() else 0.0 }
            val im = DoubleArray(size * 2)
            fft.forward(re, im)
            for (i in re.indices) {
                re[i] = re[i] * re[i] + im[i] * im[i]
                im[i] = 0.0
            }
            fft.inverse(re, im)
            val zero = re[0]
            if (zero > 0.0) {
                for (lag in rate * 2 / 1000..min(rate * 150 / 1000, size / 2)) {
                    // Fewer samples overlap at a longer shift; make up for that.
                    val likeness = abs(re[lag]) / zero * size / (size - lag)
                    if (likeness > worst) worst = likeness
                }
            }
            start += size
            count++
        }
        return worst
    }

    /**
     * How much the fine pattern of the spectrum stays the same from one tenth of a second to the next (-1..1).
     * In noise it changes all the time (about 0); stretched like a tone it freezes, which is heard as whistling.
     */
    fun frozen(x: FloatArray, from: Int, to: Int): Double {
        val size = 4096
        var before: DoubleArray? = null
        var sum = 0.0
        var count = 0
        var start = from
        while (start + size <= to) {
            val magnitudes = spectrum(x, start, size)
            val fine = DoubleArray(magnitudes.size)
            val reach = 16
            for (bin in magnitudes.indices) {
                var mean = 0.0
                var n = 0
                for (k in max(0, bin - reach)..min(magnitudes.size - 1, bin + reach)) {
                    mean += magnitudes[k]
                    n++
                }
                fine[bin] = magnitudes[bin] / (mean / n + 1e-30) - 1.0
            }
            val last = before
            if (last != null) {
                var ab = 0.0
                var aa = 0.0
                var bb = 0.0
                for (bin in 8 until fine.size - 8) {
                    ab += fine[bin] * last[bin]
                    aa += fine[bin] * fine[bin]
                    bb += last[bin] * last[bin]
                }
                sum += ab / sqrt(aa * bb + 1e-30)
                count++
            }
            before = fine
            start += size
        }
        return if (count > 0) sum / count else 0.0
    }

    /** 3 for noise as nature makes it; much more when the sound has turned into single crackles. */
    fun kurtosis(x: FloatArray, from: Int, to: Int): Double {
        var mean = 0.0
        for (i in from until to) mean += x[i]
        mean /= (to - from)
        var m2 = 0.0
        var m4 = 0.0
        for (i in from until to) {
            val d = x[i] - mean
            m2 += d * d
            m4 += d * d * d * d
        }
        m2 /= (to - from)
        m4 /= (to - from)
        return m4 / (m2 * m2 + 1e-30)
    }

    /** Loudness in dB of the octaves around 63 Hz, 125 Hz ... 16 kHz. */
    fun octaves(x: FloatArray, rate: Int, from: Int, to: Int): DoubleArray {
        val size = 8192
        val power = DoubleArray(size / 2 + 1)
        var start = from
        var count = 0
        while (start + size <= to) {
            val magnitudes = spectrum(x, start, size)
            for (bin in power.indices) power[bin] += magnitudes[bin] * magnitudes[bin]
            start += size / 2
            count++
        }
        val binHz = rate.toDouble() / size
        return DoubleArray(9) { octave ->
            val center = 62.5 * (1 shl octave)
            var sum = 0.0
            for (bin in max(1, (center / sqrt(2.0) / binHz).toInt())..min(power.size - 1, (center * sqrt(2.0) / binHz).toInt())) sum += power[bin]
            10.0 * log10(sum / max(1, count) + 1e-30)
        }
    }

    fun readWav(file: File): Pair<FloatArray, Int> {
        val bytes = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        var at = 12
        var rate = 48000
        var channels = 1
        while (at + 8 <= bytes.limit()) {
            val id = String(ByteArray(4) { bytes.get(at + it) })
            val length = bytes.getInt(at + 4)
            if (id == "fmt ") {
                channels = bytes.getShort(at + 10).toInt()
                rate = bytes.getInt(at + 12)
            }
            if (id == "data") {
                val count = min(length, bytes.limit() - at - 8) / 2 / channels
                val samples = FloatArray(count) { i ->
                    var sum = 0f
                    for (c in 0 until channels) sum += bytes.getShort(at + 8 + (i * channels + c) * 2) / 32768f
                    sum / channels
                }
                return Pair(samples, rate)
            }
            at += 8 + length + (length and 1)
        }
        error("No sound in $file")
    }

    fun writeWav(file: File, samples: FloatArray, rate: Int) {
        val bytes = ByteBuffer.allocate(44 + samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(36 + samples.size * 2).put("WAVE".toByteArray())
        bytes.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        bytes.put("data".toByteArray()).putInt(samples.size * 2)
        for (value in samples) bytes.putShort((value.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        file.writeBytes(bytes.array())
    }
}

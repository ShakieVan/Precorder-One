package com.precorderone.audio

import java.io.File
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Test sounds whose stretched form can be judged by measuring: one kind of sound each. */
internal object TestSounds {
    const val RATE = 48_000

    fun sine(hz: Double, seconds: Double, level: Float = 0.5f): FloatArray =
        FloatArray((seconds * RATE).toInt()) { (level * sin(2.0 * PI * hz * it / RATE)).toFloat() }

    /** Single clicks of one sample at [positions], on a floor of very soft noise. */
    fun clicks(positions: List<Int>, seconds: Double): FloatArray {
        val random = Random(7)
        val x = FloatArray((seconds * RATE).toInt()) { (random.nextGaussian() * 1e-5).toFloat() }
        for (position in positions) x[position] = 0.8f
        return x
    }

    fun noise(seconds: Double, level: Float = 0.1f, seed: Long = 3): FloatArray {
        val random = Random(seed)
        return FloatArray((seconds * RATE).toInt()) { (random.nextGaussian() * level).toFloat() }
    }

    /** Noise that falls off towards high pitches, as rollers and fans make it. */
    fun rumble(seconds: Double, level: Float = 0.1f, seed: Long = 5): FloatArray {
        val white = noise(seconds, 1f, seed)
        var a = 0.0
        var b = 0.0
        val x = FloatArray(white.size) {
            a = 0.98 * a + 0.02 * white[it]
            b = 0.8 * b + 0.2 * white[it]
            (a * 3.0 + b * 0.6).toFloat()
        }
        var top = 0.0
        for (v in x) top += v * v
        val scale = level / kotlin.math.sqrt(top / x.size)
        for (i in x.indices) x[i] = (x[i] * scale).toFloat()
        return x
    }

    /** A mains hum: 50 Hz and its overtones. */
    fun hum(seconds: Double, level: Float = 0.15f): FloatArray {
        val random = Random(11)
        val phases = DoubleArray(12) { random.nextDouble() * 2 * PI }
        return FloatArray((seconds * RATE).toInt()) { i ->
            var sum = 0.0
            for (k in 1..12) sum += sin(2.0 * PI * 50.0 * k * i / RATE + phases[k - 1]) / k
            (sum * level).toFloat()
        }
    }

    /** Something hard hitting something that rings: a crack of noise and three tones that die away, at [at]. */
    fun impact(x: FloatArray, at: Int, level: Float, seed: Long) {
        val random = Random(seed)
        val tones = doubleArrayOf(760.0 + random.nextInt(120), 1850.0 + random.nextInt(300), 4100.0 + random.nextInt(600))
        val lasts = doubleArrayOf(0.060, 0.040, 0.022)
        val levels = doubleArrayOf(0.45, 0.3, 0.22)
        val phases = DoubleArray(3) { random.nextDouble() * 2 * PI }
        for (i in 0 until min(x.size - at, RATE / 2)) {
            val t = i.toDouble() / RATE
            var value = random.nextGaussian() * 0.9 * exp(-t / 0.0025) + random.nextGaussian() * 0.12 * exp(-t / 0.03)
            for (k in 0..2) value += levels[k] * exp(-t / lasts[k]) * sin(2.0 * PI * tones[k] * t + phases[k])
            // The very first samples rise instead of jumping: no real thing starts in no time.
            val rise = min(1.0, i / 12.0)
            x[at + i] += (value * level * rise).toFloat()
        }
    }

    /**
     * What the app is used for, made up: a conveyor runs (hum of the drive, rollers), a short beep, a container
     * hits a stop and rattles twice.
     */
    fun scene(): FloatArray {
        val seconds = 3.6
        val x = FloatArray((seconds * RATE).toInt())
        val drive = hum(seconds, 0.035f)
        val rollers = rumble(seconds, 0.02f)
        val hiss = noise(seconds, 0.004f, 21)
        for (i in x.indices) {
            // The drive whines a little, as gears do.
            val whine = 0.012 * sin(2.0 * PI * 1180.0 * i / RATE + 3.0 * sin(2.0 * PI * 23.0 * i / RATE))
            x[i] = (drive[i] * 2.0 + rollers[i] + hiss[i] + whine).toFloat()
        }
        // A beeper, as a reference for the pitch.
        for (i in 0 until RATE / 4) {
            val at = (0.45 * RATE).toInt() + i
            val edge = min(1.0, min(i, RATE / 4 - i) / 240.0)
            x[at] += (0.12 * edge * sin(2.0 * PI * 2000.0 * i / RATE)).toFloat()
        }
        impact(x, (1.60 * RATE).toInt(), 0.75f, 1)
        impact(x, (1.69 * RATE).toInt(), 0.32f, 2)
        impact(x, (1.745 * RATE).toInt(), 0.2f, 3)
        impact(x, (2.55 * RATE).toInt(), 0.4f, 4)
        var top = 0f
        for (v in x) top = max(top, abs(v))
        if (top > 0.95f) for (i in x.indices) x[i] = x[i] * 0.95f / top
        return x
    }
}

/** Measures one kind of stretched sound and prints the result in one line. */
internal object SoundReports {
    private val rate = TestSounds.RATE

    fun sine(name: String, out: FloatArray, hz: Double) {
        val tone = SoundChecks.tone(out, rate, out.size / 5, out.size * 4 / 5, hz)
        println("%-28s pitch %.2f Hz (wanted %.0f), loudest beside it %.1f dB, loudness wavers %.2f dB".format(name, tone.hz, hz, tone.besideDb, tone.waverDb))
    }

    /** The lines of a hum against the recording's, what lies between them, and whether the loudness beats. */
    fun hum(name: String, input: FloatArray, out: FloatArray) {
        val size = 32768
        val a = SoundChecks.spectrum(input, input.size / 2 - size / 2, size)
        val b = SoundChecks.spectrum(out, out.size / 2 - size / 2, size)
        val binHz = rate.toDouble() / size
        fun power(x: DoubleArray, center: Int): Double {
            var sum = 0.0
            for (bin in center - 3..center + 3) sum += x[bin] * x[bin]
            return sum
        }
        var off = 0.0
        var offDeep = 0.0
        var strongest = 0.0
        for (k in 1..12) {
            val bin = Math.round(50.0 * k / binHz).toInt()
            val change = abs(10 * log10(power(b, bin) / power(a, bin)))
            off = max(off, change)
            // Up to here the lines get the very long window.
            if (k <= 6) offDeep = max(offDeep, change)
            strongest = max(strongest, power(b, bin))
            if (System.getProperty("details") != null) {
                println("%-28s line at %d Hz: %+.1f dB".format(name, 50 * k, 10 * log10(power(b, bin) / power(a, bin))))
            }
        }
        var between = 0.0
        for (bin in 8 until (700 / binHz).toInt()) {
            val hz = bin * binHz
            val toLine = abs(hz - 50.0 * Math.round(hz / 50.0))
            if (toLine > 12.0) between = max(between, power(b, bin))
        }
        // One period of the hum is a fiftieth of a second: pieces of that length are all as loud, unless it beats.
        val piece = rate / 50
        var loud = -1e9
        var soft = 1e9
        var at = out.size / 5
        while (at + piece <= out.size * 4 / 5) {
            val level = SoundChecks.rmsDb(out, at, at + piece)
            loud = max(loud, level)
            soft = min(soft, level)
            at += piece
        }
        println(
            "%-28s lines off by up to %.2f dB (the six up to 300 Hz: %.2f dB), loudest between the lines %.1f dB under the strongest, loudness wavers %.2f dB".format(
                name, off, offDeep, -10 * log10(between / strongest + 1e-30), loud - soft
            )
        )
    }

    /** One line per click: where it is, how much of it is still a click, and how much lies smeared around it. */
    fun clickDetails(name: String, out: FloatArray, expected: List<Int>, clickEnergy: Double) {
        for (position in expected) {
            var best = position
            for (i in max(0, position - rate / 20) until min(out.size, position + rate / 20)) if (abs(out[i]) > abs(out[best])) best = i
            var near = 0.0
            var around = 0.0
            for (i in max(0, position - rate / 10) until min(out.size, position + rate / 10)) {
                val e = out[i] * out[i]
                if (abs(i - position) <= rate / 500) near += e else around += e
            }
            println(
                "%-28s click at %.1f ms: peak %.2f, %.2f ms off, %.1f%% of it within 2 ms, %.1f%% smeared within 100 ms".format(
                    name, position * 1000.0 / rate, abs(out[best]), (best - position) * 1000.0 / rate, 100 * near / clickEnergy, 100 * around / clickEnergy
                )
            )
        }
    }

    fun clicks(name: String, out: FloatArray, expected: List<Int>) {
        val found = SoundChecks.peaks(out, 0.25f, rate / 200)
        var worstMs = 0.0
        var widest = 0
        var inside = 0.0
        var total = 0.0
        for (v in out) total += v * v
        for (position in expected) {
            var best = position
            for (i in max(0, position - rate / 20) until min(out.size, position + rate / 20)) if (abs(out[i]) > abs(out[best])) best = i
            worstMs = max(worstMs, abs(best - position) * 1000.0 / rate)
            widest = max(widest, SoundChecks.width(out, best, rate / 10))
            for (i in max(0, position - rate / 500) until min(out.size, position + rate / 500)) inside += out[i] * out[i]
        }
        println(
            "%-28s %d peaks for %d clicks, worst %.2f ms off, 90%% of a click within %.2f ms, %.1f%% of the energy within 2 ms of the clicks".format(
                name, found.size, expected.size, worstMs, widest * 1000.0 / rate, 100.0 * inside / total
            )
        )
    }

    fun noise(name: String, input: FloatArray, out: FloatArray) {
        val from = out.size / 6
        val to = out.size * 5 / 6
        val level = SoundChecks.rmsDb(out, from, to) - SoundChecks.rmsDb(input, input.size / 6, input.size * 5 / 6)
        val a = SoundChecks.octaves(input, rate, input.size / 6, input.size * 5 / 6)
        val b = SoundChecks.octaves(out, rate, from, to)
        var off = 0.0
        for (i in 1 until a.size) off = max(off, abs((b[i] - a[i]) - level))
        println(
            "%-28s level %+.1f dB, octaves off by up to %.1f dB, repeats itself %.2f, frozen %.2f, kurtosis %.1f".format(
                name, level, off, SoundChecks.repetition(out, rate, from, to), SoundChecks.frozen(out, from, to), SoundChecks.kurtosis(out, from, to)
            )
        )
    }

    /** [at]: where the bang lies in [out]. */
    fun bang(name: String, out: FloatArray, at: Int) {
        val ms = rate / 1000
        fun energy(from: Int, to: Int): Double {
            var sum = 0.0
            for (i in max(0, from) until min(out.size, to)) sum += out[i] * out[i]
            return sum
        }
        var top = 0.0
        var topAt = at
        for (i in at - 50 * ms until at + 50 * ms) {
            val e = energy(i, i + ms)
            if (e > top) {
                top = e
                topAt = i
            }
        }
        var tenth = topAt
        while (tenth > at - 200 * ms && energy(tenth, tenth + ms) > top * 0.01) tenth -= ms / 4
        val before = energy(at - 150 * ms, at - 3 * ms) / (147.0 * ms)
        val farBefore = energy(at - 400 * ms, at - 250 * ms) / (150.0 * ms)
        val after = energy(at, at + 150 * ms) / (150.0 * ms)
        val justBefore = energy(at - 23 * ms, at - 3 * ms) / (20.0 * ms)
        println("%-28s the 20 ms before the bang %.1f dB against the background".format(name, 10 * log10(justBefore / (farBefore + 1e-30))))
        // How long the ringing takes to fall by 20 dB.
        var fallen = topAt
        while (fallen < out.size - 20 * ms && energy(fallen, fallen + 20 * ms) / 20 > top * 0.01) fallen += ms
        println(
            "%-28s loudest %.1f ms from the bang, rises within %.1f ms, 150 ms before the bang %.1f dB above the background, falls by 20 dB in %.0f ms, bang %.1f dB over before".format(
                name, (topAt - at) * 1000.0 / rate, (topAt - tenth) * 1000.0 / rate, 10 * log10(before / (farBefore + 1e-30)),
                (fallen - topAt) * 1000.0 / rate, 10 * log10(after / (before + 1e-30))
            )
        )
    }
}

/**
 * The stretcher's test bench. Without arguments it measures our own stretcher on the test sounds; see the `when`
 * for the rest (writing the test sounds, measuring a file another program made, rendering a file, timing).
 */
fun main(args: Array<String>) {
    val rate = TestSounds.RATE
    val clickAt = listOf(12_000, 24_000, 30_000, 31_440, 48_000, 60_000, 72_000)
    fun options(text: String) = StretchOptions(keepBangs = 'b' in text, renewNoise = 'n' in text, bands = if ('3' in text) 3 else if ('2' in text) 2 else 1)
    when (args.getOrNull(0)) {
        "signals" -> {
            val dir = File(args[1]).apply { mkdirs() }
            SoundChecks.writeWav(File(dir, "sine1000.wav"), TestSounds.sine(1000.0, 2.0), rate)
            SoundChecks.writeWav(File(dir, "sine220.wav"), TestSounds.sine(220.0, 2.0), rate)
            SoundChecks.writeWav(File(dir, "clicks.wav"), TestSounds.clicks(clickAt, 2.0), rate)
            SoundChecks.writeWav(File(dir, "noise.wav"), TestSounds.noise(3.0), rate)
            SoundChecks.writeWav(File(dir, "rumble.wav"), TestSounds.rumble(3.0), rate)
            SoundChecks.writeWav(File(dir, "hum.wav"), TestSounds.hum(2.0), rate)
            val bang = TestSounds.noise(2.0, 0.003f)
            TestSounds.impact(bang, rate, 0.8f, 1)
            SoundChecks.writeWav(File(dir, "bang.wav"), bang, rate)
            SoundChecks.writeWav(File(dir, "scene.wav"), TestSounds.scene(), rate)
        }
        "measure" -> {
            val (x, _) = SoundChecks.readWav(File(args[2]))
            val factor = args[3].toDouble()
            val name = File(args[2]).name
            when (args[1]) {
                "sine1000" -> SoundReports.sine(name, x, 1000.0)
                "sine220" -> SoundReports.sine(name, x, 220.0)
                "hum" -> SoundReports.hum(name, TestSounds.hum(2.0), x)
                "clicks" -> {
                    SoundReports.clicks(name, x, clickAt.map { (it * factor).toInt() })
                    SoundReports.clickDetails(name, x, clickAt.map { (it * factor).toInt() }, 0.64)
                }
                "noise" -> SoundReports.noise(name, TestSounds.noise(3.0), x)
                "rumble" -> SoundReports.noise(name, TestSounds.rumble(3.0), x)
                "bang" -> SoundReports.bang(name, x, (rate * factor).toInt())
            }
        }
        "render" -> {
            val (x, fileRate) = SoundChecks.readWav(File(args[1]))
            val out = SoundChecks.stretch(x, fileRate, args[4].toDouble(), SlowSound.of(args[3]), options(args.getOrElse(5) { "bn3" }))
            SoundChecks.writeWav(File(args[2]), out, fileRate)
        }
        "segments" -> {
            // A trimmed clip: recording speed, slow motion, recording speed.
            val factor = args.getOrElse(1) { "8" }.toDouble()
            val parts = listOf(SoundSegment(4_800, 48_000, 1.0), SoundSegment(48_000, 72_000, factor), SoundSegment(72_000, 120_000, 1.0))
            val starts = SlowSoundRenderer.outputStarts(parts)
            val edge = PitchKeptRun.reach(rate) + 64
            // 443 Hz: after this slow motion at 8x the stretched tone arrives exactly out of step with the recording.
            for ((name, x) in listOf("scene" to TestSounds.scene(), "sine 440" to TestSounds.sine(440.0, 3.0), "sine 443" to TestSounds.sine(443.0, 3.0))) {
                for (mode in SlowSound.values()) {
                    val out = SoundChecks.render(x, rate, parts, mode)
                    var far = 0f
                    var near = 0f
                    for (i in 0 until 43_200) {
                        val off = abs(out[i] - x[4_800 + i])
                        if (i < 43_200 - edge) far = max(far, off) else near = max(near, off)
                    }
                    for (i in 0 until 48_000) {
                        val off = abs(out[starts[2].toInt() + i] - x[72_000 + i])
                        if (i >= edge) far = max(far, off) else near = max(near, off)
                    }
                    // Loudness in pieces of 5 ms around both borders, against the loudness far from them.
                    fun wobble(center: Int): String {
                        val piece = rate / 200
                        var low = 1e9
                        var high = -1e9
                        for (k in -30 until 30) {
                            val level = SoundChecks.rmsDb(out, center + k * piece, center + (k + 1) * piece)
                            low = min(low, level)
                            high = max(high, level)
                        }
                        val usual = SoundChecks.rmsDb(out, 4_800, 24_000)
                        return "%+.1f..%+.1f dB".format(low - usual, high - usual)
                    }
                    println(
                        "%-9s %-10s %d samples (wanted %d), recording-speed parts off by %.2g away from the slow motion, %.2g within %d ms of it; loudness around its start %s, around its end %s".format(
                            name, mode, out.size, starts[3], far, near, edge * 1000 / rate, wobble(starts[1].toInt()), wobble(starts[2].toInt())
                        )
                    )
                }
            }
        }
        "checksum" -> {
            // One number per slow-motion clip: run before and after a change to the stretcher, they tell whether the
            // sound of a slow motion is still the same to the last bit.
            val plans = listOf(
                listOf(SoundSegment(4_800, 48_000, 1.0), SoundSegment(48_000, 72_000, 8.0), SoundSegment(72_000, 120_000, 1.0)),
                listOf(SoundSegment(0, 100_000, 4.0)),
                listOf(SoundSegment(1_000, 9_000, 1.0), SoundSegment(9_000, 15_001, 2.5), SoundSegment(15_001, 30_000, 1.0)),
                listOf(SoundSegment(0, 5_000, 8.0), SoundSegment(5_000, 12_000, 1.0), SoundSegment(12_000, 20_000, 16.0)),
                listOf(SoundSegment(2_000, 6_000, 2.0), SoundSegment(6_000, 9_000, 32.0), SoundSegment(9_000, 9_500, 1.0), SoundSegment(9_500, 14_000, 1.37)),
                listOf(SoundSegment(60_000, 100_000, 2.0), SoundSegment(100_000, 172_000, 1.0), SoundSegment(172_000, 172_800, 4.0))
            )
            val sounds = listOf("scene" to TestSounds.scene(), "clicks" to TestSounds.clicks(clickAt, 3.6), "hum" to TestSounds.hum(3.6))
            for ((name, x) in sounds) {
                for (sampleRate in listOf(48_000, 44_100, 8_000)) {
                    for (mode in SlowSound.values()) {
                        plans.forEachIndexed { number, plan ->
                            val crc = java.util.zip.CRC32()
                            var length = 0L
                            SlowSoundRenderer.render(x, sampleRate, plan, mode) { block, count ->
                                for (i in 0 until count) {
                                    val bits = java.lang.Float.floatToRawIntBits(block[i])
                                    crc.update(bits)
                                    crc.update(bits ushr 8)
                                    crc.update(bits ushr 16)
                                    crc.update(bits ushr 24)
                                }
                                length += count
                            }
                            println("%-6s %5d Hz %-10s plan %d: %d samples, %08x".format(name, sampleRate, mode, number, length, crc.value))
                        }
                    }
                }
            }
        }
        "lapse" -> {
            // The test sounds in a time lapse: "lapse bn3 bn2" compares variants of the stretcher.
            val variants = if (args.size > 1) args.drop(1) else listOf("bn3")
            for (factor in listOf(0.8, 0.5, 0.25)) {
                val lapseClicks = listOf(24_000, 48_000, 60_000, 62_880, 96_000, 120_000, 144_000)
                fun tape(x: FloatArray) = SoundChecks.stretch(x, rate, factor, SlowSound.NATURAL)
                SoundReports.sine("[tape] ${factor}x sine 1000", tape(TestSounds.sine(1000.0, 4.0)), 1000.0 / factor)
                // A pitch the faster tape cannot hold: what is left of it, wherever it ends up.
                val high = TestSounds.sine(15_000.0, 2.0)
                val left = tape(high)
                println(
                    "%-28s %.1f dB against the recording".format(
                        "[tape] ${factor}x sine 15000", SoundChecks.rmsDb(left, left.size / 5, left.size * 4 / 5) - SoundChecks.rmsDb(high)
                    )
                )
                SoundReports.clicks("[tape] ${factor}x clicks", tape(TestSounds.clicks(lapseClicks, 4.0)), lapseClicks.map { (it * factor).toInt() })
                SoundReports.noise("[tape] ${factor}x rumble", TestSounds.rumble(8.0), tape(TestSounds.rumble(8.0)))
                SoundReports.noise("[tape] ${factor}x noise", TestSounds.noise(8.0), tape(TestSounds.noise(8.0)))
                for (variant in variants) {
                    val options = options(variant)
                    val tag = "[$variant] ${factor}x "
                    fun pitch(x: FloatArray) = SoundChecks.stretch(x, rate, factor, SlowSound.PITCH_KEPT, options)
                    SoundReports.sine(tag + "sine 1000", pitch(TestSounds.sine(1000.0, 4.0)), 1000.0)
                    SoundReports.sine(tag + "sine 220", pitch(TestSounds.sine(220.0, 4.0)), 220.0)
                    val hum = TestSounds.hum(6.0)
                    SoundReports.hum(tag + "hum", hum, pitch(hum))
                    val clicked = pitch(TestSounds.clicks(lapseClicks, 4.0))
                    SoundReports.clicks(tag + "clicks", clicked, lapseClicks.map { (it * factor).toInt() })
                    if (System.getProperty("details") != null) {
                        SoundReports.clickDetails(tag, clicked, lapseClicks.map { (it * factor).toInt() }, 0.64)
                    }
                    val noise = TestSounds.noise(8.0)
                    SoundReports.noise(tag + "noise", noise, pitch(noise))
                    val rumble = TestSounds.rumble(8.0)
                    SoundReports.noise(tag + "rumble", rumble, pitch(rumble))
                    // The bang late enough to leave half a second of background before it in the time lapse.
                    val bang = TestSounds.noise(5.0, 0.003f)
                    TestSounds.impact(bang, 3 * rate, 0.8f, 1)
                    SoundReports.bang(tag + "bang", pitch(bang), (3 * rate * factor).toInt())
                    // Everything at once: how loud it is as a whole, and in each octave.
                    val scene = TestSounds.scene()
                    SoundReports.noise(tag + "scene", scene, pitch(scene))
                }
            }
        }
        "speed" -> {
            val x = TestSounds.scene()
            for (factor in listOf(4.0, 8.0, 32.0, 0.5, 0.25)) {
                for (mode in SlowSound.values()) {
                    var best = Long.MAX_VALUE
                    var length = 0L
                    repeat(3) {
                        val start = System.nanoTime()
                        length = 0
                        SlowSoundRenderer.render(x, rate, listOf(SoundSegment(0, x.size, factor)), mode) { _, count -> length += count }
                        best = min(best, System.nanoTime() - start)
                    }
                    println(
                        "%s %sx: %.1f ms per second of output, %.1f ms per second of recording".format(
                            mode, factor, best / 1e6 / (length.toDouble() / rate), best / 1e6 / (x.size.toDouble() / rate)
                        )
                    )
                }
            }
        }
        else -> {
            val variants = if (args.isNotEmpty()) args.toList() else listOf("bn3")
            SoundReports.noise("recording: noise", TestSounds.noise(3.0), TestSounds.noise(3.0))
            SoundReports.noise("recording: rumble", TestSounds.rumble(3.0), TestSounds.rumble(3.0))
            for (variant in variants) {
                val options = options(variant)
                for (factor in listOf(4.0, 8.0)) {
                    val tag = "[$variant] ${factor.toInt()}x "
                    fun pitch(x: FloatArray) = SoundChecks.stretch(x, rate, factor, SlowSound.PITCH_KEPT, options)
                    SoundReports.sine(tag + "sine 1000", pitch(TestSounds.sine(1000.0, 2.0)), 1000.0)
                    SoundReports.sine(tag + "sine 220", pitch(TestSounds.sine(220.0, 2.0)), 220.0)
                    val hum = TestSounds.hum(2.0)
                    SoundReports.hum(tag + "hum", hum, pitch(hum))
                    val clicked = pitch(TestSounds.clicks(clickAt, 2.0))
                    SoundReports.clicks(tag + "clicks", clicked, clickAt.map { (it * factor).toInt() })
                    if (System.getProperty("details") != null) {
                        SoundReports.clickDetails(tag, clicked, clickAt.map { (it * factor).toInt() }, 0.64)
                    }
                    val noise = TestSounds.noise(3.0)
                    SoundReports.noise(tag + "noise", noise, pitch(noise))
                    val rumble = TestSounds.rumble(3.0)
                    SoundReports.noise(tag + "rumble", rumble, pitch(rumble))
                    val bang = TestSounds.noise(2.0, 0.003f)
                    TestSounds.impact(bang, rate, 0.8f, 1)
                    SoundReports.bang(tag + "bang", pitch(bang), (rate * factor).toInt())
                }
            }
        }
    }
}

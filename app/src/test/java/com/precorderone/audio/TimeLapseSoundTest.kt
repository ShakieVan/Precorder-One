package com.precorderone.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * What the sound of a time lapse has to keep, with the tape running faster or with the pitch kept: its place, its
 * length, its pitch (or the pitch of the faster tape), its bangs, and noise that is noise. And a clip that mixes
 * slow motion, time lapse and the recording's own speed must not click where they meet.
 */
class TimeLapseSoundTest {
    private val rate = TestSounds.RATE

    /** Twice and four times as fast, and a speed that divides nothing evenly. */
    private val factors = listOf(0.5, 0.25, 0.8)

    /** A trimmed clip with everything in it: slow motion, the recording's speed, time lapse, slow motion again. */
    private val mixed = listOf(
        SoundSegment(4_800, 28_800, 4.0),
        SoundSegment(28_800, 76_800, 1.0),
        SoundSegment(76_800, 124_800, 0.25),
        SoundSegment(124_800, 148_800, 2.0)
    )

    @Test
    fun lengthCountsATimeLapseAsShorter() {
        // Three times two and a half samples: rounding each for itself would give 9 or 6.
        val parts = List(3) { SoundSegment(it * 10, it * 10 + 10, 0.25) }
        assertEquals(listOf(0L, 3L, 5L, 8L), SlowSoundRenderer.outputStarts(parts).toList())
        assertEquals(96_000L + 48_000L + 12_000L + 48_000L, SlowSoundRenderer.outputLength(mixed))
        assertEquals(38_400L, SlowSoundRenderer.outputLength(listOf(SoundSegment(0, 48_000, 0.8))))
        // No speed at all means "as recorded".
        assertEquals(2_000L, SlowSoundRenderer.outputLength(listOf(SoundSegment(0, 1_000, 0.0), SoundSegment(1_000, 2_000, -2.0))))
    }

    @Test
    fun writesExactlyTheAnnouncedLengthInSmallBlocks() {
        val cases = listOf(
            listOf(SoundSegment(0, 20_000, 0.25)),
            listOf(SoundSegment(1_000, 9_000, 1.0), SoundSegment(9_000, 15_001, 0.4), SoundSegment(15_001, 30_000, 1.0)),
            listOf(SoundSegment(3_000, 9_000, 0.5), SoundSegment(9_000, 12_000, 8.0), SoundSegment(12_000, 26_000, 0.8)),
            listOf(SoundSegment(2_000, 8_000, 4.0), SoundSegment(8_000, 8_500, 1.0), SoundSegment(8_500, 22_000, 0.25), SoundSegment(22_000, 23_000, 0.31)),
            // Parts of a sample or two come out as no sample at all.
            listOf(SoundSegment(500, 501, 0.25), SoundSegment(501, 12_000, 0.5), SoundSegment(12_000, 12_001, 0.25), SoundSegment(12_001, 20_000, 2.0)),
            // A time lapse of a few samples between long parts.
            listOf(SoundSegment(0, 10_000, 1.0), SoundSegment(10_000, 10_010, 0.25), SoundSegment(10_010, 20_000, 1.0)),
            listOf(SoundSegment(0, 16_000, 0.1))
        )
        val x = TestSounds.noise(30_000.0 / rate)
        for (sampleRate in listOf(48_000, 44_100, 8_000)) {
            for (mode in SlowSound.values()) {
                for (parts in cases) {
                    var written = 0L
                    var largest = 0
                    var peak = 0f
                    SlowSoundRenderer.render(x, sampleRate, parts, mode) { block, count ->
                        written += count
                        largest = max(largest, count)
                        for (i in 0 until count) {
                            assertTrue(block[i].isFinite())
                            peak = max(peak, abs(block[i]))
                        }
                    }
                    val name = "$mode at $sampleRate Hz, ${parts.size} parts from ${parts[0].start}"
                    assertEquals(name, SlowSoundRenderer.outputLength(parts), written)
                    assertTrue("$name: block of $largest", largest <= 8_192)
                    assertTrue("$name: peak $peak", peak < 2f)
                }
            }
        }
    }

    @Test
    fun fasterTapeSoundsHigher() {
        val x = TestSounds.sine(1000.0, 4.0)
        for (factor in factors) {
            val out = SoundChecks.stretch(x, rate, factor, SlowSound.NATURAL)
            assertEquals(Math.round(x.size * factor).toInt(), out.size)
            val tone = SoundChecks.tone(out, rate, out.size / 5, out.size * 4 / 5, 1000.0 / factor)
            assertEquals("${factor}x", 1000.0 / factor, tone.hz, 0.5)
            assertTrue("${factor}x: beside the tone ${tone.besideDb} dB", tone.besideDb < -60.0)
            assertEquals("${factor}x", SoundChecks.rmsDb(x), SoundChecks.rmsDb(out, out.size / 5, out.size * 4 / 5), 0.1)
        }
    }

    @Test
    fun fasterTapeAddsNoPitchesThatWereNotThere() {
        // Four times faster, 15 kHz would be 60 kHz, which 48000 samples a second cannot hold: read without care,
        // it comes back as a loud tone at 12 kHz.
        val high = TestSounds.sine(15_000.0, 2.0)
        val out = SoundChecks.stretch(high, rate, 0.25, SlowSound.NATURAL)
        val left = SoundChecks.rmsDb(out, out.size / 5, out.size * 4 / 5) - SoundChecks.rmsDb(high)
        assertTrue("$left dB of the tone are left", left < -60.0)
        // What the faster tape can hold stays as loud as it was: 4 kHz becomes 16 kHz.
        val kept = TestSounds.sine(4_000.0, 2.0)
        val faster = SoundChecks.stretch(kept, rate, 0.25, SlowSound.NATURAL)
        assertEquals(16_000.0, SoundChecks.tone(faster, rate, faster.size / 5, faster.size * 4 / 5, 16_000.0).hz, 1.0)
        assertEquals(SoundChecks.rmsDb(kept), SoundChecks.rmsDb(faster, faster.size / 5, faster.size * 4 / 5), 0.2)
        // A speed that is hardly a time lapse: 15 kHz at 0.8 is 18.75 kHz and still there, nothing else is.
        val little = SoundChecks.stretch(high, rate, 0.8, SlowSound.NATURAL)
        val tone = SoundChecks.tone(little, rate, little.size / 5, little.size * 4 / 5, 18_750.0)
        assertEquals(18_750.0, tone.hz, 1.0)
        assertTrue("beside the tone ${tone.besideDb} dB", tone.besideDb < -60.0)
    }

    @Test
    fun clicksStayClicksAtTheirPlace() {
        val positions = listOf(24_000, 48_000, 72_000, 96_000)
        val x = TestSounds.clicks(positions, 2.5)
        for (mode in SlowSound.values()) {
            for (factor in factors) {
                val out = SoundChecks.stretch(x, rate, factor, mode)
                val name = "$mode ${factor}x"
                assertEquals(name, positions.size, SoundChecks.peaks(out, 0.25f, rate / 200).size)
                for (position in positions) {
                    val wanted = (position * factor).toInt()
                    var best = wanted - rate / 20
                    var near = 0.0
                    var around = 0.0
                    for (i in wanted - rate / 20 until wanted + rate / 20) {
                        if (abs(out[i]) > abs(out[best])) best = i
                        if (abs(i - wanted) <= rate / 500) near += out[i] * out[i] else around += out[i] * out[i]
                    }
                    assertTrue("$name: click of $position is ${best - wanted} samples off", abs(best - wanted) <= rate / 500)
                    // With the pitch kept the click passes as it is. The faster tape keeps what it can hold of it:
                    // a click is all pitches at once, at four times the speed three quarters of them are too high,
                    // and what is left is over in a quarter of the time.
                    val least = if (mode == SlowSound.PITCH_KEPT) 0.9 else 0.8 * factor * factor
                    assertTrue("$name: click of $position keeps ${near / 0.64} of itself", near > least * 0.64)
                    assertTrue("$name: click of $position has ${around / near} of itself smeared around it", around < 0.1 * near)
                }
            }
        }
    }

    @Test
    fun toneKeepsItsPitch() {
        val x = TestSounds.sine(1000.0, 4.0)
        for (factor in factors) {
            val out = SoundChecks.stretch(x, rate, factor, SlowSound.PITCH_KEPT)
            val tone = SoundChecks.tone(out, rate, out.size / 5, out.size * 4 / 5, 1000.0)
            assertEquals("${factor}x", 1000.0, tone.hz, 0.5)
            assertTrue("${factor}x: beside the tone ${tone.besideDb} dB", tone.besideDb < -45.0)
            assertTrue("${factor}x: loudness wavers ${tone.waverDb} dB", tone.waverDb < 0.3)
            assertEquals("${factor}x", SoundChecks.rmsDb(x), SoundChecks.rmsDb(out, out.size / 5, out.size * 4 / 5), 0.3)
        }
    }

    @Test
    fun noiseStaysNoiseAndAsLoud() {
        val x = TestSounds.noise(8.0)
        for (factor in factors) {
            val out = SoundChecks.stretch(x, rate, factor, SlowSound.PITCH_KEPT)
            val from = out.size / 6
            val to = out.size * 5 / 6
            assertEquals("${factor}x", SoundChecks.rmsDb(x), SoundChecks.rmsDb(out, from, to), 1.5)
            val repeats = SoundChecks.repetition(out, rate, from, to)
            // The recording itself has 0.04.
            assertTrue("${factor}x: repeats itself $repeats", repeats < 0.12)
            val frozen = SoundChecks.frozen(out, from, to)
            assertTrue("${factor}x: frozen $frozen", frozen < 0.1)
            assertEquals("${factor}x", 3.0, SoundChecks.kurtosis(out, from, to), 0.4)
        }
        // A faster tape moves the highest pitches out of hearing, so hiss gets softer by nature. Rumble, which has
        // little up there, stays as loud, and no more like itself than the recording is (0.17).
        val rumble = TestSounds.rumble(8.0)
        for (factor in factors) {
            val out = SoundChecks.stretch(rumble, rate, factor, SlowSound.NATURAL)
            val from = out.size / 6
            val to = out.size * 5 / 6
            assertEquals("${factor}x", SoundChecks.rmsDb(rumble), SoundChecks.rmsDb(out, from, to), 1.0)
            assertEquals("${factor}x", 3.0, SoundChecks.kurtosis(out, from, to), 0.4)
        }
    }

    @Test
    fun bangStaysOneSharpBang() {
        val x = TestSounds.noise(5.0, 0.003f)
        TestSounds.impact(x, 3 * rate, 0.8f, 1)
        val ms = rate / 1000
        for (factor in factors) {
            val out = SoundChecks.stretch(x, rate, factor, SlowSound.PITCH_KEPT)
            val at = (3 * rate * factor).toInt()
            fun energy(from: Int, to: Int): Double {
                var sum = 0.0
                for (i in from until to) sum += out[i] * out[i]
                return sum / (to - from)
            }
            var loudestAt = at - 50 * ms
            var loudest = 0.0
            for (i in at - 50 * ms until at + 50 * ms step 6) {
                val e = energy(i, i + ms)
                if (e > loudest) {
                    loudest = e
                    loudestAt = i
                }
            }
            assertTrue("${factor}x: loudest ${loudestAt - at} samples from the bang", loudestAt - at in -ms / 2..3 * ms)
            // Nothing of the bang is heard before it, and it stands as high above what comes before as it did.
            val before = energy(at - 100 * ms, at - 3 * ms) / energy(at - 400 * ms, at - 250 * ms)
            assertTrue("${factor}x: before the bang $before times the background", before < 1.3)
            assertTrue("${factor}x", loudest > 1000 * energy(at - 100 * ms, at - 3 * ms))
            // One bang, not two: a tenth of a second on, the sound is far below it again.
            assertTrue("${factor}x", energy(at + 100 * ms, at + 150 * ms) < loudest / 100)
        }
    }

    @Test
    fun partsMeetWithoutAStep() {
        val hz = 1000.0
        val x = TestSounds.sine(hz, 3.2)
        val starts = SlowSoundRenderer.outputStarts(mixed)
        // The steepest a tone of this level gets from one sample to the next, at the recording's speed.
        val slope = 0.5 * 2.0 * PI * hz / rate
        // The same clip with so little at the recording's speed that all of it goes through the stretcher in one run.
        val oneRun = listOf(mixed[0], SoundSegment(28_800, 33_600, 1.0), SoundSegment(33_600, 124_800, 0.25), mixed[3])
        for (plan in listOf(mixed, oneRun)) {
            val planStarts = SlowSoundRenderer.outputStarts(plan)
            for (mode in SlowSound.values()) {
                val out = SoundChecks.render(x, rate, plan, mode)
                assertEquals(SlowSoundRenderer.outputLength(plan).toInt(), out.size)
                for (index in 0 until plan.size - 1) {
                    val join = planStarts[index + 1].toInt()
                    val name = "$mode, ${plan[index].factor}x to ${plan[index + 1].factor}x"
                    // With the pitch kept the tone stays what it is; on the tape it is as steep as the faster of the
                    // two parts that meet makes it.
                    val fastest = 1.0 / min(plan[index].factor, plan[index + 1].factor)
                    val allowed = slope * (if (mode == SlowSound.NATURAL) max(1.0, fastest) else 1.0) * 1.25 + 0.002
                    var step = 0.0
                    for (i in join - rate / 100 until join + rate / 100) step = max(step, abs(out[i + 1] - out[i]).toDouble())
                    assertTrue("$name: step of $step, a tone has $allowed", step <= allowed)
                    // Where the stretcher sets in or goes from one speed to another, the tone runs on as loud as it
                    // was. (Where it hands back to the recording, the tone has to find the recording's step again,
                    // which can be heard as a short dip: that is as it was before there was a time lapse.)
                    if (mode == SlowSound.PITCH_KEPT && plan[index + 1].factor != 1.0) {
                        // Five whole waves of the tone to a piece.
                        val piece = rate / 200
                        var loud = -1e9
                        var soft = 1e9
                        for (k in 0 until 30) {
                            val level = SoundChecks.rmsDb(out, join + k * piece, join + (k + 1) * piece)
                            loud = max(loud, level)
                            soft = min(soft, level)
                        }
                        assertTrue("$name: loudness wavers ${loud - soft} dB", loud - soft < 1.5)
                        assertEquals(name, SoundChecks.rmsDb(x), soft, 1.5)
                    }
                }
                if (mode == SlowSound.PITCH_KEPT) {
                    // In the time lapse and in the slow motion behind it the tone is the tone it was.
                    for (index in 2..3) {
                        val from = planStarts[index].toInt()
                        val to = planStarts[index + 1].toInt()
                        val tone = SoundChecks.tone(out, rate, from + (to - from) / 5, to - (to - from) / 5, hz)
                        assertEquals("part $index", hz, tone.hz, 1.0)
                        assertTrue("part $index: beside the tone ${tone.besideDb} dB", tone.besideDb < -40.0)
                    }
                }
            }
        }
        // Where the clip plays as recorded, it is the recording; with the pitch kept from where the stretcher has
        // handed over.
        val natural = SoundChecks.render(x, rate, mixed, SlowSound.NATURAL)
        val kept = SoundChecks.render(x, rate, mixed, SlowSound.PITCH_KEPT)
        val edge = PitchKeptRun.reach(rate) + 64
        val from = starts[1].toInt()
        for (i in 0 until 48_000) {
            assertEquals(x[28_800 + i], natural[from + i], 0f)
            if (i >= edge && i < 48_000 - edge) assertEquals(x[28_800 + i], kept[from + i], 0f)
        }
    }

    @Test
    fun trimmedClipStartsWhereItIsCut() {
        // Cut to start at 0.2 s; a click half a second later is heard a quarter of a second into the time lapse.
        val x = TestSounds.clicks(listOf(33_600, 81_600), 2.5)
        val plan = listOf(SoundSegment(9_600, 57_600, 0.5), SoundSegment(57_600, 105_600, 0.25))
        for (mode in SlowSound.values()) {
            val out = SoundChecks.render(x, rate, plan, mode)
            assertEquals(36_000, out.size)
            for (wanted in listOf(12_000, 30_000)) {
                var best = wanted - rate / 20
                for (i in wanted - rate / 20 until wanted + rate / 20) if (abs(out[i]) > abs(out[best])) best = i
                assertTrue("$mode: click is ${best - wanted} samples from $wanted", abs(best - wanted) <= rate / 500)
            }
            assertEquals("$mode", 2, SoundChecks.peaks(out, 0.25f, rate / 200).size)
        }
    }

    @Test
    fun runningMachineStaysAsLoud() {
        // The made-up conveyor between its beep and the first bang: hum, rollers, hiss and a whining drive.
        val x = TestSounds.scene()
        val from = (0.8 * rate).toInt()
        val to = (1.5 * rate).toInt()
        for (factor in factors) {
            val out = SoundChecks.stretch(x, rate, factor, SlowSound.PITCH_KEPT)
            assertTrue(out.all { it.isFinite() && abs(it) < 1.5f })
            assertEquals("${factor}x", SoundChecks.rmsDb(x, from, to), SoundChecks.rmsDb(out, (from * factor).toInt(), (to * factor).toInt()), 1.5)
        }
    }

    @Test
    fun sameSoundEveryTime() {
        val x = TestSounds.scene()
        val once = SoundChecks.render(x, rate, mixed, SlowSound.PITCH_KEPT)
        val again = SoundChecks.render(x, rate, mixed, SlowSound.PITCH_KEPT)
        assertArrayEquals(once, again, 0f)
    }

    /** Clips as an editor might leave them: a few parts of any speed, one after the other, cut at the start. */
    private fun anyClip(random: java.util.Random, longest: Int): List<SoundSegment> {
        val speeds = doubleArrayOf(0.1, 0.25, 0.5, 0.8, 1.0, 1.0, 2.0, 8.0)
        val parts = ArrayList<SoundSegment>()
        var at = random.nextInt(4_000)
        repeat(1 + random.nextInt(5)) {
            val length = 40 + random.nextInt(if (random.nextInt(3) == 0) 2_000 else longest)
            parts += SoundSegment(at, at + length, speeds[random.nextInt(speeds.size)])
            at += length
        }
        return parts
    }

    @Test
    fun mapNeverRunsBackwardsWhereverTheBangsLie() {
        val random = java.util.Random(42)
        repeat(400) { round ->
            val parts = anyClip(random, 150_000)
            val starts = SlowSoundRenderer.outputStarts(parts)
            val from = parts.first().start
            val to = parts.last().end
            // Bangs anywhere, some of them right at the borders of the parts and in pairs.
            val onsets = ArrayList<Onset>()
            repeat(random.nextInt(14)) {
                val position = when (random.nextInt(4)) {
                    0 -> parts[random.nextInt(parts.size)].start + random.nextInt(600)
                    1 -> parts[random.nextInt(parts.size)].end - 1 - random.nextInt(600)
                    2 -> (onsets.lastOrNull()?.position ?: from) + random.nextInt(6_000)
                    else -> from + random.nextInt(to - from)
                }
                if (position in from until to) onsets += Onset(position, 10f + random.nextInt(200))
            }
            // The zones of the three windows the stretcher uses at 48000 samples a second.
            for (halfZone in listOf(352, 1_120, 4_192)) {
                val map = WarpMap.build(parts, starts, onsets, halfZone, 576)
                val total = starts.last().toDouble()
                assertEquals("clip $round", from.toDouble(), map.inputAt(map.pieceAt(0.0), 0.0), 1e-6)
                assertEquals("clip $round", to.toDouble(), map.inputAt(map.pieceAt(total - 0.5), total), 1e-6)
                var last = from.toDouble()
                var out = 0.0
                while (out < total) {
                    val input = map.inputAt(map.pieceAt(out), out)
                    assertTrue("clip $round, zone $halfZone: runs backwards at $out", input >= last)
                    last = input
                    out += max(1.0, total / 3_000)
                }
                assertTrue("clip $round", last <= to)
            }
        }
    }

    @Test
    fun anyClipComesOutAtItsLength() {
        // At 8000 samples a second the windows are short and many clips take little time.
        val low = 8_000
        val x = TestSounds.noise(4.0, 0.05f)
        for (position in listOf(3_000, 9_000, 9_400, 15_000, 22_000, 22_200, 30_000)) x[position] = 0.8f
        val random = java.util.Random(7)
        repeat(60) { round ->
            val parts = anyClip(random, 7_000)
            for (mode in SlowSound.values()) {
                var written = 0L
                var peak = 0f
                SlowSoundRenderer.render(x, low, parts, mode) { block, count ->
                    written += count
                    for (i in 0 until count) {
                        assertTrue("clip $round", block[i].isFinite())
                        peak = max(peak, abs(block[i]))
                    }
                }
                assertEquals("clip $round, $mode", SlowSoundRenderer.outputLength(parts), written)
                assertTrue("clip $round, $mode: peak $peak", peak < 2f)
            }
        }
    }

    @Test
    fun bangInATimeLapseIsHeardWhereTheTimeLapsePutsIt() {
        // A zone at the recording's speed takes more room than the time lapse gives it; what lies next to it runs
        // faster still, but never backwards.
        val one = listOf(SoundSegment(0, 96_000, 0.25))
        val map = WarpMap.build(one, longArrayOf(0, 24_000), listOf(Onset(48_000, 100f)), 1_120, 576)
        assertEquals(12_000.0, map.bangAt(48_000), 0.0)
        assertEquals(WarpMap.BANG, map.kind(map.pieceAt(12_000.0)))
        var last = -1.0
        for (out in 0 until 24_000 step 50) {
            val input = map.inputAt(map.pieceAt(out.toDouble()), out.toDouble())
            assertTrue("runs backwards at $out", input > last)
            last = input
        }
        assertEquals(96_000.0, map.inputAt(map.pieceAt(23_999.0), 24_000.0), 1e-6)

        // Two bangs so close that their zones would overlap in the time lapse: the stronger one gets it.
        val two = WarpMap.build(one, longArrayOf(0, 24_000), listOf(Onset(48_000, 100f), Onset(52_000, 200f)), 1_120, 576)
        assertEquals(13_000.0, two.bangAt(52_000), 0.0)
        assertEquals(-1.0, two.bangAt(48_000), 0.0)

        // Too close to the start for the map to catch up: no zone, the bang goes through the stretcher.
        val early = WarpMap.build(one, longArrayOf(0, 24_000), listOf(Onset(2_000, 100f)), 1_120, 576)
        assertEquals(-1.0, early.bangAt(2_000), 0.0)

        // Right behind the border to a part at recording speed it simply belongs to that part.
        val parts = listOf(SoundSegment(0, 48_000, 1.0), SoundSegment(48_000, 96_000, 0.25))
        val border = WarpMap.build(parts, longArrayOf(0, 48_000, 60_000), listOf(Onset(48_010, 100f)), 1_120, 576)
        assertEquals(48_010.0, border.bangAt(48_010), 0.0)
        last = -1.0
        for (out in 0 until 60_000 step 50) {
            val input = border.inputAt(border.pieceAt(out.toDouble()), out.toDouble())
            assertTrue("runs backwards at $out", input > last)
            last = input
        }
    }
}

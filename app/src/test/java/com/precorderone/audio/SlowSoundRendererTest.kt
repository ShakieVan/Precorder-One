package com.precorderone.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** What the sound of a slow motion has to keep: its place, its length, its pitch, its bangs, and noise that is noise. */
class SlowSoundRendererTest {
    private val rate = TestSounds.RATE

    /** A trimmed clip: recording speed, slow motion at 8x, recording speed. */
    private val clip = listOf(SoundSegment(4_800, 48_000, 1.0), SoundSegment(48_000, 72_000, 8.0), SoundSegment(72_000, 120_000, 1.0))

    @Test
    fun keysAreWhatTheSettingsStore() {
        assertEquals(SlowSound.PITCH_KEPT, SlowSound.of("pitch"))
        assertEquals(SlowSound.NATURAL, SlowSound.of("natural"))
        assertEquals(SlowSound.PITCH_KEPT, SlowSound.of(null))
        assertEquals(SlowSound.PITCH_KEPT, SlowSound.of("something else"))
    }

    @Test
    fun lengthIsTheRoundedRunningSum() {
        // Ten times four and a half samples: rounding each for itself would give 50 or 40.
        val parts = List(10) { SoundSegment(it * 3, it * 3 + 3, 1.5) }
        assertEquals(listOf(0L, 5L, 9L, 14L, 18L, 23L, 27L, 32L, 36L, 41L, 45L), SlowSoundRenderer.outputStarts(parts).toList())
        assertEquals(45L, SlowSoundRenderer.outputLength(parts))
        assertEquals(43_200L + 192_000L + 48_000L, SlowSoundRenderer.outputLength(clip))
        assertEquals(0L, SlowSoundRenderer.outputLength(emptyList()))
    }

    @Test
    fun writesExactlyTheAnnouncedLengthInSmallBlocks() {
        val cases = listOf(
            listOf(SoundSegment(0, 20_000, 4.0)),
            listOf(SoundSegment(1_000, 9_000, 1.0), SoundSegment(9_000, 15_001, 2.5), SoundSegment(15_001, 30_000, 1.0)),
            listOf(SoundSegment(0, 5_000, 8.0), SoundSegment(5_000, 12_000, 1.0), SoundSegment(12_000, 20_000, 16.0)),
            listOf(SoundSegment(2_000, 6_000, 2.0), SoundSegment(6_000, 9_000, 32.0), SoundSegment(9_000, 9_500, 1.0), SoundSegment(9_500, 14_000, 1.37))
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
                        for (i in 0 until count) peak = max(peak, abs(block[i]))
                    }
                    val name = "$mode at $sampleRate Hz, ${parts.size} parts"
                    assertEquals(name, SlowSoundRenderer.outputLength(parts), written)
                    assertTrue("$name: block of $largest", largest <= 8_192)
                    assertTrue("$name: peak $peak", peak < 2f)
                }
            }
        }
    }

    @Test
    fun recordingSpeedPartsAreTheRecording() {
        val x = TestSounds.scene()
        val natural = SoundChecks.render(x, rate, clip, SlowSound.NATURAL)
        val kept = SoundChecks.render(x, rate, clip, SlowSound.PITCH_KEPT)
        assertEquals(283_200, natural.size)
        assertEquals(283_200, kept.size)
        // This close to the slow motion the stretcher hands over to the recording.
        val edge = PitchKeptRun.reach(rate) + 64
        for (i in 0 until 43_200) {
            assertEquals(x[4_800 + i], natural[i], 0f)
            if (i < 43_200 - edge) assertEquals(x[4_800 + i], kept[i], 0f) else assertEquals(x[4_800 + i], kept[i], 0.05f)
        }
        for (i in 0 until 48_000) {
            assertEquals(x[72_000 + i], natural[235_200 + i], 0f)
            if (i >= edge) assertEquals(x[72_000 + i], kept[235_200 + i], 0f) else assertEquals(x[72_000 + i], kept[235_200 + i], 0.05f)
        }
    }

    @Test
    fun naturalIsTheRecordingPlayedSlower() {
        val x = TestSounds.sine(1000.0, 1.0)
        val out = SoundChecks.stretch(x, rate, 4.0, SlowSound.NATURAL)
        assertEquals(x.size * 4, out.size)
        for (i in 0 until x.size step 997) assertEquals(x[i], out[i * 4], 0f)
        val tone = SoundChecks.tone(out, rate, out.size / 5, out.size * 4 / 5, 250.0)
        assertEquals(250.0, tone.hz, 0.2)
        assertTrue("beside the tone ${tone.besideDb} dB", tone.besideDb < -60.0)
    }

    @Test
    fun toneKeepsItsPitch() {
        val x = TestSounds.sine(1000.0, 2.0)
        for (factor in listOf(4.0, 8.0)) {
            val out = SoundChecks.stretch(x, rate, factor, SlowSound.PITCH_KEPT)
            val tone = SoundChecks.tone(out, rate, out.size / 5, out.size * 4 / 5, 1000.0)
            assertEquals(1000.0, tone.hz, 0.5)
            assertTrue("${factor}x: beside the tone ${tone.besideDb} dB", tone.besideDb < -45.0)
            assertTrue("${factor}x: loudness wavers ${tone.waverDb} dB", tone.waverDb < 0.3)
            assertEquals(SoundChecks.rmsDb(x), SoundChecks.rmsDb(out, out.size / 5, out.size * 4 / 5), 0.3)
        }
    }

    @Test
    fun clicksStayClicksAtTheirPlace() {
        val positions = listOf(12_000, 30_000, 48_000, 66_000)
        val out = SoundChecks.stretch(TestSounds.clicks(positions, 1.75), rate, 8.0, SlowSound.PITCH_KEPT)
        assertEquals(positions.size, SoundChecks.peaks(out, 0.25f, rate / 200).size)
        for (position in positions) {
            val wanted = position * 8
            var best = wanted - rate / 20
            var near = 0.0
            for (i in wanted - rate / 20 until wanted + rate / 20) {
                if (abs(out[i]) > abs(out[best])) best = i
                if (abs(i - wanted) <= rate / 500) near += out[i] * out[i]
            }
            assertTrue("click of $position is ${best - wanted} samples off", abs(best - wanted) <= rate / 1000)
            assertTrue("click of $position keeps ${near / 0.64} of itself", near > 0.95 * 0.64)
        }
    }

    @Test
    fun noiseDoesNotRoll() {
        val x = TestSounds.noise(3.0)
        val out = SoundChecks.stretch(x, rate, 4.0, SlowSound.PITCH_KEPT)
        val from = out.size / 6
        val to = out.size * 5 / 6
        assertEquals(SoundChecks.rmsDb(x), SoundChecks.rmsDb(out, from, to), 1.0)
        val repeats = SoundChecks.repetition(out, rate, from, to)
        // The recording itself has 0.04; ffmpeg's atempo makes 0.34 of it.
        assertTrue("repeats itself $repeats", repeats < 0.12)
        val frozen = SoundChecks.frozen(out, from, to)
        assertTrue("frozen $frozen", frozen < 0.1)
        assertEquals(3.0, SoundChecks.kurtosis(out, from, to), 0.4)
    }

    @Test
    fun humDoesNotBeat() {
        val out = SoundChecks.stretch(TestSounds.hum(2.0), rate, 4.0, SlowSound.PITCH_KEPT)
        // One period of the hum is a fiftieth of a second: pieces of that length are all as loud.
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
        // Without the very long window for deep pitches this is 1.3 dB and more.
        assertTrue("loudness wavers ${loud - soft} dB", loud - soft < 0.5)
    }

    @Test
    fun bangStaysSharpWithNothingBeforeIt() {
        val x = TestSounds.noise(2.0, 0.003f)
        TestSounds.impact(x, rate, 0.8f, 1)
        val found = OnsetFinder.find(x, 0, x.size, rate)
        assertEquals(1, found.size)
        assertTrue("found at ${found[0].position}", abs(found[0].position - rate) <= rate / 1000)

        val out = SoundChecks.stretch(x, rate, 8.0, SlowSound.PITCH_KEPT)
        val at = rate * 8
        val ms = rate / 1000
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
        assertTrue("loudest ${loudestAt - at} samples from the bang", loudestAt - at in 0..3 * ms)
        // Nothing of the bang is heard before it: a stretcher without care for bangs has 30 dB there.
        val before = energy(at - 100 * ms, at - 3 * ms) / energy(at - 400 * ms, at - 250 * ms)
        assertTrue("before the bang $before times the background", before < 1.3)
        assertTrue(loudest > 1000 * energy(at - 100 * ms, at - 3 * ms))
    }

    @Test
    fun toneRunsOnIntoTheSlowMotion() {
        val hz = 443.0
        val out = SoundChecks.render(TestSounds.sine(hz, 3.0), rate, clip.subList(0, 2), SlowSound.PITCH_KEPT)
        val start = 43_200
        // With the pitch kept, the tone simply goes on where the slow motion starts: same phase, same loudness.
        var off = 0.0
        for (i in 0 until rate / 100) {
            off = max(off, abs(out[start + i] - 0.5 * sin(2.0 * PI * hz * (48_000 + i) / rate)))
        }
        assertTrue("off by $off", off < 0.05)
        val piece = rate / 200
        var loud = -1e9
        var soft = 1e9
        for (k in -30 until 30) {
            val level = SoundChecks.rmsDb(out, start + k * piece, start + (k + 1) * piece)
            loud = max(loud, level)
            soft = min(soft, level)
        }
        assertTrue("loudness wavers ${loud - soft} dB", loud - soft < 1.5)
    }

    @Test
    fun sameSoundEveryTime() {
        val x = TestSounds.scene()
        val once = SoundChecks.render(x, rate, clip, SlowSound.PITCH_KEPT)
        val again = SoundChecks.render(x, rate, clip, SlowSound.PITCH_KEPT)
        assertArrayEquals(once, again, 0f)
    }

    @Test
    fun oddCasesDoNotBreak() {
        val x = TestSounds.noise(0.5)
        for (mode in SlowSound.values()) {
            var calls = 0
            SlowSoundRenderer.render(x, rate, emptyList(), mode) { _, _ -> calls++ }
            assertEquals(0, calls)
            // A part without length is left out.
            assertEquals(2_000, SoundChecks.render(x, rate, listOf(SoundSegment(100, 100, 4.0), SoundSegment(100, 600, 4.0)), mode).size)
            // Faster than recorded is a time lapse (see TimeLapseSoundTest); a factor that is no speed plays as recorded.
            assertEquals(500, SoundChecks.render(x, rate, listOf(SoundSegment(0, 1_000, 0.5)), mode).size)
            assertArrayEquals(x.copyOfRange(0, 1_000), SoundChecks.render(x, rate, listOf(SoundSegment(0, 1_000, 0.0)), mode), 0f)
            assertArrayEquals(x.copyOfRange(0, 1_000), SoundChecks.render(x, rate, listOf(SoundSegment(0, 1_000, -4.0)), mode), 0f)
            // A slow motion of a few samples between long parts.
            val tiny = listOf(SoundSegment(0, 10_000, 1.0), SoundSegment(10_000, 10_010, 8.0), SoundSegment(10_010, 20_000, 1.0))
            assertEquals(20_070, SoundChecks.render(x, rate, tiny, mode).size)
            // Less sound than one window.
            val short = SoundChecks.render(x, rate, listOf(SoundSegment(0, 300, 4.0)), mode)
            assertEquals(1_200, short.size)
            assertTrue(short.all { it.isFinite() })
            val slow = SoundChecks.render(x, rate, listOf(SoundSegment(0, 4_800, 32.0)), mode)
            assertEquals(153_600, slow.size)
            assertTrue(slow.all { it.isFinite() && abs(it) < 2f })
            assertEquals(SoundChecks.rmsDb(x, 0, 4_800), SoundChecks.rmsDb(slow), 1.5)
        }
    }
}

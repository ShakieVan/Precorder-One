package com.precorderone.camera

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.precorderone.audio.SlowSound
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos

/**
 * Sound that is slowed down with the pictures has to stay with them: a bang is heard when it is seen, also eight
 * times slower. The clips here have one click in silence, and the tests look where it ends up.
 */
@RunWith(AndroidJUnit4::class)
class SlowSoundTrackTest {
    private val context get() = ExportTestSupport.context
    private val rate = ExportTestSupport.SAMPLE_RATE

    /** Three seconds of silence with a click of a few samples at [CLICK_US]. */
    private fun clickClip() = ExportTestSupport.sourceClip(fps = 30, frameCount = 90, toneSeconds = 3) { sample ->
        when (sample - (CLICK_US * rate / 1_000_000L).toInt()) {
            -2, 2 -> 0.3
            -1, 1 -> -0.7
            0 -> 0.9
            else -> 0.0
        }
    }

    /**
     * The same with a soft knock instead of the click: half a millisecond long and all to one side. A click of a
     * few samples is nothing but its highest pitches, and those a tape that runs faster cannot hold; they are left
     * out there, rightly, and nothing of the click would be heard.
     */
    private fun knockClip() = ExportTestSupport.sourceClip(fps = 30, frameCount = 90, toneSeconds = 3) { sample ->
        val offset = sample - (CLICK_US * rate / 1_000_000L).toInt()
        if (abs(offset) <= KNOCK_HALF_SAMPLES) 0.9 * (0.5 + 0.5 * cos(PI * offset / KNOCK_HALF_SAMPLES)) else 0.0
    }

    /** When the loudest sample of the sound in [source] is heard, in microseconds, and how long the sound is. */
    private fun clickOf(source: ClipSource): Pair<Long, Long> {
        val extractor = source.extractor()
        try {
            val pcm = SoundCodec.decode(extractor, TimecodeBurner.trackIndex(extractor, "audio/"))
            var peak = 0
            for (i in 0 until pcm.count) if (abs(pcm.samples[i]) > abs(pcm.samples[peak])) peak = i
            assertTrue("no click in the sound", abs(pcm.samples[peak]) > 0.05f)
            return pcm.startUs + peak * 1_000_000L / pcm.rate to pcm.count * 1_000_000L / pcm.rate
        } finally {
            extractor.release()
        }
    }

    @Test
    fun soundOfARealTimeClipIsOnTime() {
        Log.i(TAG, "sound delay of this phone: ${SoundCodec.delaySamples} samples")
        assertTrue("delay ${SoundCodec.delaySamples}", SoundCodec.delaySamples in 0..4096)
        val clip = clickClip()
        try {
            val (heardUs, _) = clickOf(ClipSource.of(clip))
            Log.i(TAG, "click of the real-time clip at $heardUs us")
            assertEquals(CLICK_US.toDouble(), heardUs.toDouble(), 2_000.0)
        } finally {
            clip.delete()
        }
    }

    @Test
    fun soundSlowedDownFromStartToEndStaysWithThePictures() {
        val clip = clickClip()
        try {
            // The sound of the test clip ends a little before its last picture does.
            val (_, recordedUs) = clickOf(ClipSource.of(clip))
            assertEquals(3_000_000.0, recordedUs.toDouble(), 100_000.0)
            for (mode in SlowSound.values()) {
                val made = SlowSoundTrack.forWholeClip(context, ClipSource.of(clip), 4.0, mode)
                assertNotNull("no sound made ($mode)", made)
                try {
                    val (heardUs, lengthUs) = clickOf(made!!.source)
                    Log.i(TAG, "$mode: click at $heardUs us of $lengthUs us")
                    // Four times slower, the click of 1 s is heard at 4 s.
                    assertEquals("click ($mode)", 4.0 * CLICK_US, heardUs.toDouble(), 30_000.0)
                    assertEquals("length ($mode)", 4.0 * recordedUs, lengthUs.toDouble(), 50_000.0)
                } finally {
                    made!!.discard()
                }
            }
        } finally {
            clip.delete()
        }
    }

    @Test
    fun soundOfATimeLapseStaysWithThePictures() {
        val clip = knockClip()
        try {
            val (_, recordedUs) = clickOf(ClipSource.of(clip))
            for (mode in SlowSound.values()) {
                for (faster in listOf(2, 4)) {
                    val made = SlowSoundTrack.forWholeClip(context, ClipSource.of(clip), 1.0 / faster, mode)
                    assertNotNull("no sound made ($mode, $faster×)", made)
                    try {
                        val (heardUs, lengthUs) = clickOf(made!!.source)
                        Log.i(TAG, "$mode, time lapse $faster×: click at $heardUs us of $lengthUs us")
                        // Twice as fast, the click of 1 s is heard at 0.5 s.
                        assertEquals("click ($mode, $faster×)", CLICK_US.toDouble() / faster, heardUs.toDouble(), 30_000.0)
                        assertEquals("length ($mode, $faster×)", recordedUs.toDouble() / faster, lengthUs.toDouble(), 50_000.0)
                    } finally {
                        made!!.discard()
                    }
                }
            }
            // Slow motion, then a time lapse, the click in the time lapse: 0.5 s four times slower take 2 s, then
            // 0.5 s of recording at twice the speed take 0.25 s.
            val plan = SpeedPlan(listOf(SlowRegion(0L, 500_000L, 4.0), SlowRegion(500_000L, 2_000_000L, 0.5)), 3_000_000L)
            for (mode in SlowSound.values()) {
                val made = SlowSoundTrack.forPlan(context, ClipSource.of(clip), plan, mode)
                assertNotNull("no sound made ($mode, mixed)", made)
                try {
                    val (heardUs, lengthUs) = clickOf(made!!.source)
                    Log.i(TAG, "$mode, slow motion and time lapse: click at $heardUs us of $lengthUs us")
                    assertEquals("click ($mode, mixed)", 2_250_000.0, heardUs.toDouble(), 30_000.0)
                    assertEquals("length ($mode, mixed)", plan.playbackDurationUs.toDouble(), lengthUs.toDouble(), 100_000.0)
                } finally {
                    made!!.discard()
                }
            }
        } finally {
            clip.delete()
        }
    }

    @Test
    fun soundFollowsCutsAndRegions() {
        val clip = clickClip()
        try {
            // Cut to start at 0.5 s; from 0.9 s to 1.3 s four times slower. The click of 1 s lies in that region:
            // 0.4 s of the finished clip pass before the region, then 0.1 s of recording take 0.4 s.
            val plan = SpeedPlan(listOf(SlowRegion(900_000L, 1_300_000L, 4.0)), 3_000_000L, trimStartUs = 500_000L, trimEndUs = 2_500_000L)
            for (mode in SlowSound.values()) {
                val made = SlowSoundTrack.forPlan(context, ClipSource.of(clip), plan, mode)
                assertNotNull("no sound made ($mode)", made)
                try {
                    val (heardUs, lengthUs) = clickOf(made!!.source)
                    Log.i(TAG, "$mode with cuts: click at $heardUs us of $lengthUs us")
                    assertEquals("click ($mode)", 800_000.0, heardUs.toDouble(), 30_000.0)
                    assertEquals("length ($mode)", plan.playbackDurationUs.toDouble(), lengthUs.toDouble(), 100_000.0)
                } finally {
                    made!!.discard()
                }
            }
        } finally {
            clip.delete()
        }
    }

    @Test
    fun clipThatPlaysAsRecordedKeepsItsSoundAsItIs() {
        val clip = clickClip()
        try {
            val source = ClipSource.of(clip)
            val made = SlowSoundTrack.forPlan(context, source, SpeedPlan(emptyList(), 3_000_000L), SlowSound.PITCH_KEPT)
            assertTrue("the sound was made anew", made != null && made.source === source)
        } finally {
            clip.delete()
        }
    }

    private companion object {
        const val TAG = "SlowSoundTrackTest"
        const val CLICK_US = 1_000_000L
        const val KNOCK_HALF_SAMPLES = 12
    }
}

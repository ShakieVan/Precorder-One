package com.precorderone

import android.Manifest
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.widget.TextView
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.preference.PreferenceManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.precorderone.camera.ClipItem
import com.precorderone.camera.ClipLibrary
import com.precorderone.camera.ClipNames
import com.precorderone.camera.ClipRenderer
import com.precorderone.camera.ClipSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The whole way on a real phone: camera -> encoder -> ring, trigger, saved clip. Works on a locked test phone too,
 * because the test (not the app) asks for the activity to be shown above the lock screen.
 *
 * Right after the first clip a second one is saved. It holds what the camera recorded while the first one was being
 * saved, so it shows whether recording really went on without a hole.
 *
 * Settings come from instrumentation arguments, e.g. -Pandroid.testInstrumentationRunnerArguments.loop=60:
 * loop (seconds), fps, playback, timelapse (1: none, 2, 4), timecode (true/false), corner (top_left, top_right,
 * bottom_left, bottom_right), label (true/false: "Zeitlupe 8×"), lens (back/front), audio (true/false), sound
 * (pitch/natural: how the sound changes its speed), original (true/false: save the original too), result
 * (true/false: make the finished clip right away; without an original it is always made), keep (true/false).
 * With keep=true the clips stay in DCIM/Precorder-One to look at them; otherwise the test removes them.
 * The app's settings are put back as they were. Timings go to logcat (tag LiveCaptureTest).
 */
@ExperimentalCamera2Interop
@RunWith(AndroidJUnit4::class)
class LiveCaptureTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    private class Clip(
        val item: ClipItem,
        val frames: Int,
        val durationUs: Long,
        val longestGapUs: Long,
        val hasSound: Boolean,
        val soundUs: Long,
        val width: Int,
        val height: Int
    ) {
        val uri: Uri get() = item.uri
        val name: String get() = item.name
    }

    @Test
    fun savesClipsFromTheRunningCamera() {
        val arguments = InstrumentationRegistry.getArguments()
        val loop = arguments.getString("loop")?.toInt() ?: 5
        val fps = arguments.getString("fps")?.toInt() ?: 30
        val playback = arguments.getString("playback")?.toInt() ?: fps
        val lapse = arguments.getString("timelapse")?.toInt() ?: 1
        val timecode = arguments.getString("timecode")?.toBoolean() ?: true
        val corner = arguments.getString("corner") ?: "top_left"
        val label = arguments.getString("label")?.toBoolean() ?: true
        val lens = arguments.getString("lens") ?: "back"
        val audio = arguments.getString("audio")?.toBoolean() ?: false
        val sound = arguments.getString("sound") ?: "pitch"
        val withOriginal = arguments.getString("original")?.toBoolean() ?: true
        val autoResult = arguments.getString("result")?.toBoolean() ?: true
        // Without an original the finished clip is all there is.
        val makesResult = autoResult || !withOriginal
        val keep = arguments.getString("keep")?.toBoolean() ?: false

        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.CAMERA)
        if (audio) instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        KeptSettings.restoringAfter {
            PreferenceManager.getDefaultSharedPreferences(context).edit()
                .putString("loop_seconds", loop.toString())
                .putString("target_fps", fps.toString())
                .putString("playback_fps", playback.toString())
                .putString("time_lapse", lapse.toString())
                .putString("post_roll", "0")
                .putString("lens_facing", lens)
                .remove("camera_id")
                .putBoolean("record_audio", audio)
                .putBoolean("burn_timecode", timecode)
                .putString("timecode_corner", corner)
                .putBoolean("speed_label", label)
                .putString("slow_sound", sound)
                .putBoolean("keep_original", withOriginal)
                .putBoolean("auto_result", autoResult)
                .commit()
            capture(loop, fps, playback, lapse, audio, withOriginal, makesResult, keep)
        }
    }

    /** With the settings in place: fills the buffer, saves two clips and looks at what was saved. */
    private fun capture(loop: Int, fps: Int, playback: Int, lapse: Int, audio: Boolean, withOriginal: Boolean, makesResult: Boolean, keep: Boolean) {
        val preferences = PreferenceManager.getDefaultSharedPreferences(context)

        val saved = mutableListOf<Clip>()
        try {
            LockedPhone.showingActivities {
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    val ready = context.getString(R.string.status_ready)
                    val fillStart = SystemClock.elapsedRealtime()
                    assertTrue(
                        "buffer not ready, status: ${status(scenario)}",
                        waitUntil((loop + 25) * 1000L) { status(scenario) == ready }
                    )
                    // A rate the camera does not offer is replaced when it starts (60 fps becomes 30 on a Galaxy S21).
                    val recordFps = preferences.getString("target_fps", null)?.toIntOrNull() ?: fps
                    Log.i(TAG, "READY after ${SystemClock.elapsedRealtime() - fillStart} ms (loop $loop s, $fps -> $playback fps, time lapse $lapse, recording at $recordFps fps, sound $audio, original $withOriginal, result $makesResult)")
                    LockedPhone.screenshot("camera")

                    val first = saveClip(scenario, "FIRST")
                    saved += first
                    assertTrue("name ${first.name}", NAME.matches(first.name))
                    assertEquals("an original is what was saved", !makesResult, first.item.isOriginal)
                    // How many times slower the finished clip plays: below 1 it is a time lapse. An original that is
                    // saved alone plays as recorded.
                    val speed = if (lapse > 1) 1.0 / lapse else recordFps.toDouble() / playback
                    val stretch = if (makesResult) speed else 1.0
                    val seconds = first.durationUs / 1_000_000.0 / stretch
                    assertTrue("clip covers $seconds s", seconds > loop * 0.8 && seconds < loop + 2)
                    // The camera may deliver fewer pictures than asked for in a dark room, and a time lapse of a fast
                    // recording leaves pictures out, so the number of frames only has a loose lower bound.
                    assertTrue("only ${first.frames} frames", first.frames >= loop * 10 / lapse.coerceAtLeast(1))
                    // Sound at every speed: slowed down or sped up with the pictures.
                    assertEquals("sound track", audio, first.hasSound)
                    if (first.hasSound) {
                        assertEquals("length of the sound", first.durationUs / 1_000_000.0, first.soundUs / 1_000_000.0, 0.3)
                    }
                    // No setting records less than 720p on a phone of today; 256x144 once slipped through at 60 fps.
                    assertTrue("picture only ${first.width}x${first.height}", minOf(first.width, first.height) >= 720)

                    // Beside the finished clip lies its original, an ordinary video in the same folder: every picture
                    // at the speed it was recorded at, and in its notes the speed the clip was saved with.
                    val clips = ClipLibrary.list(context, null)
                    val listed = clips.first { it.name == first.name }
                    val original = if (makesResult) ClipLibrary.originalOf(clips, listed) else listed
                    if (withOriginal) {
                        assertNotNull("original of ${first.name} not saved", original)
                        assertEquals(ClipNames.original(ClipNames.stemOf(first.name)), original!!.name)
                        val described = ClipRenderer.describe(ClipSource.of(context, original.uri))
                        val originalSeconds = described.durationUs / 1_000_000.0
                        assertTrue("original covers $originalSeconds s", originalSeconds > loop * 0.8 && originalSeconds < loop + 2)
                        assertEquals("sound of the original", audio, described.hasSound)
                        val notes = original.notes!!
                        assertEquals(recordFps, notes.recordFps)
                        assertEquals(if (speed != 1.0) listOf(speed) else emptyList<Double>(), notes.regions.map { it.factor })
                        assertTrue("recorded at ${notes.recordedAtMs}", System.currentTimeMillis() - notes.recordedAtMs in 0..600_000L)
                        if (makesResult) {
                            assertEquals(first.name, notes.result)
                            assertTrue("finished clip does not count as current", notes.resultIsCurrent)
                        } else {
                            assertEquals("the original names a finished clip", null, notes.result)
                            assertEquals("a finished clip was made", null, clips.firstOrNull { it.name == ClipNames.result(original.stem) })
                        }
                        Log.i(TAG, "ORIGINAL ${original.name}: $originalSeconds s, sound ${described.hasSound}, regions ${notes.regions}, ${notes.playbackFps} fps")
                    } else {
                        assertEquals("an original was saved", null, original)
                    }

                    // The buffer must not have started over while the first clip was saved ...
                    assertEquals(ready, status(scenario))
                    // ... and what was recorded meanwhile must be there without a hole.
                    val second = saveClip(scenario, "SECOND")
                    saved += second
                    assertTrue("name ${second.name}", NAME.matches(second.name) && second.name != first.name)
                    val secondSeconds = second.durationUs / 1_000_000.0 / stretch
                    assertTrue("second clip covers $secondSeconds s", secondSeconds > loop * 0.8 && secondSeconds < loop + 2)
                    val gapMs = second.longestGapUs / 1000.0 / stretch
                    assertTrue("hole of $gapMs ms in what was recorded while saving", gapMs < 500)
                }
            }
        } finally {
            if (!keep) {
                val clips = ClipLibrary.list(context, null)
                saved.forEach { clip ->
                    val item = clips.firstOrNull { it.uri == clip.uri } ?: return@forEach
                    ClipLibrary.originalOf(clips, item)?.let { ClipLibrary.delete(context, it) }
                    ClipLibrary.delete(context, item)
                }
            }
        }
    }

    /** Triggers like a volume key and waits until the clip is saved. */
    private fun saveClip(scenario: ActivityScenario<MainActivity>, label: String): Clip {
        val before = ClipLibrary.list(context, null).mapTo(HashSet()) { it.uri }
        val start = SystemClock.elapsedRealtime()
        scenario.onActivity { it.onKeyDown(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN)) }
        val saving = context.getString(R.string.status_saving).substringBefore(' ')
        // What the status chip showed on the way, e.g. the percentage while the timecode is burnt in.
        val shown = LinkedHashSet<String>()
        val done = waitUntil(900_000L) {
            val status = status(scenario)
            if (status.startsWith(saving) && shown.add(status) && shown.size == 3) LockedPhone.screenshot("saving")
            !status.startsWith(saving)
        }
        assertTrue("still saving: ${status(scenario)}", done)
        val saveMs = SystemClock.elapsedRealtime() - start
        val added = ClipLibrary.list(context, null).filter { it.uri !in before }
        // The finished clip if one was made, otherwise the original that was saved alone.
        val item = added.firstOrNull { !it.isOriginal } ?: added.firstOrNull()
        assertTrue("no new clip saved", item != null)
        val clip = read(item!!)
        Log.i(
            TAG,
            "$label saved in $saveMs ms: ${clip.name}, ${clip.width}x${clip.height}, ${clip.frames} frames, ${clip.durationUs / 1000} ms long, " +
                "longest gap ${clip.longestGapUs / 1000.0} ms, sound ${clip.hasSound}, status afterwards: ${status(scenario)}, " +
                "shown while saving: ${shown.take(4)}${if (shown.size > 4) " … ${shown.last()}" else ""}, new files: ${added.map { it.name }}"
        )
        return clip
    }

    private fun status(scenario: ActivityScenario<MainActivity>): String {
        var text = ""
        scenario.onActivity { text = it.findViewById<TextView>(R.id.statusChip).text.toString() }
        return text
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < end) {
            if (condition()) return true
            SystemClock.sleep(200)
        }
        return condition()
    }

    private fun read(item: ClipItem): Clip {
        val extractor = MediaExtractor().apply { setDataSource(context, item.uri, null) }
        val mimes = (0 until extractor.trackCount).map { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!! }
        val video = mimes.indexOfFirst { it.startsWith("video/") }
        val videoFormat = extractor.getTrackFormat(video)
        extractor.selectTrack(video)
        var frames = 0
        var lastUs = 0L
        var longestGapUs = 0L
        while (extractor.sampleTime >= 0) {
            if (frames > 0) longestGapUs = maxOf(longestGapUs, extractor.sampleTime - lastUs)
            frames++
            lastUs = extractor.sampleTime
            extractor.advance()
        }
        val audio = mimes.indexOfFirst { it.startsWith("audio/") }
        val soundUs = if (audio >= 0) extractor.getTrackFormat(audio).getLong(MediaFormat.KEY_DURATION) else 0L
        extractor.release()
        return Clip(
            item, frames, lastUs, longestGapUs, audio >= 0, soundUs,
            videoFormat.getInteger(MediaFormat.KEY_WIDTH), videoFormat.getInteger(MediaFormat.KEY_HEIGHT)
        )
    }

    private companion object {
        const val TAG = "LiveCaptureTest"

        /** "261205_1432_Precorder.mp4", the second clip of a minute with "_2", an original with "_Original". */
        val NAME = Regex("""\d{6}_\d{4}_Precorder(_\d+)?(_Original)?\.mp4""")
    }
}

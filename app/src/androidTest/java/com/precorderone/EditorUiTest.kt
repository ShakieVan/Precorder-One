package com.precorderone

import android.content.Intent
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.CoordinatesProvider
import androidx.test.espresso.action.GeneralSwipeAction
import androidx.test.espresso.action.Press
import androidx.test.espresso.action.Swipe
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isEnabled
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.precorderone.audio.SlowSound
import com.precorderone.camera.ClipItem
import com.precorderone.camera.ClipLibrary
import com.precorderone.camera.ClipNotes
import com.precorderone.camera.ClipRenderer
import com.precorderone.camera.ClipStore
import com.precorderone.camera.Corner
import com.precorderone.camera.ExportTestSupport
import com.precorderone.camera.SlowRegion
import com.precorderone.ui.ClipActivity
import com.precorderone.ui.GalleryActivity
import com.precorderone.ui.TimelineView
import org.hamcrest.Matchers.not
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The way of a clip through the app's own gallery and the slow-motion editor: an original that carries its mark and
 * its notes in the file, the finished clip made from it, the gallery that lists both, and the editor: "Speichern"
 * keeps the edit in the original, "Ergebnis speichern" makes the finished clip anew, and the ends can be cut.
 */
@RunWith(AndroidJUnit4::class)
class EditorUiTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun originalIsMarkedRenderedListedEditedAndCut() {
        // Three seconds at 60 fps with sound, as an original among the saved clips: one region, half a second four
        // times slower.
        val source = ExportTestSupport.sourceClip(fps = 60, frameCount = 180, toneSeconds = 3)
        val original = ExportTestSupport.newClip("editor", ClipLibrary.ORIGINAL_SUFFIX)
        context.contentResolver.openOutputStream(original)!!.use { out -> source.inputStream().use { it.copyTo(out) } }
        source.delete()
        val name = ClipLibrary.nameOf(context, original)!!
        val regions = listOf(SlowRegion(1_000_000L, 1_500_000L, 4.0))
        var result: Uri? = null
        try {
            // The mark goes into the file itself, and the file stays a video.
            assertTrue(ClipStore.saveNotes(context, original, name, ClipNotes(60, regions)))
            val marked = ClipStore.notes(context, original, name)
            assertEquals(regions, marked?.regions)
            assertEquals(3_000_000.0, durationUs(original).toDouble(), 50_000.0)
            assertTrue("notes beside the file instead of in it", !File(File(ClipStore.dir(context), "notes"), "$name.json").exists())

            val overlay = ClipRenderer.Overlay(Corner.TOP_LEFT) { "Zeitlupe 4×" }
            val rendered = ClipRenderer.render(context, original, name, marked!!, null, overlay, SlowSound.PITCH_KEPT)
            assertNotNull("rendering failed", rendered)
            result = rendered!!.uri
            assertEquals(ClipLibrary.resultName(name), rendered.name)
            // 3 s as recorded plus 1.5 s that the region adds; the sound is as long as the pictures.
            assertEquals(4_500_000.0, durationUs(rendered.uri).toDouble(), 100_000.0)
            assertEquals(4_500_000.0, durationUs(rendered.uri, "audio/").toDouble(), 150_000.0)
            // The original is as it was, and now names its finished clip.
            assertEquals(3_000_000.0, durationUs(original).toDouble(), 50_000.0)
            assertTrue("original does not know its clip", ClipStore.notes(context, original, name)!!.resultIsCurrent)

            val clips = ClipLibrary.list(context, null)
            val listedOriginal = clips.firstOrNull { it.name == name }
            val listedResult = clips.firstOrNull { it.name == rendered.name }
            assertTrue("original not listed as one", listedOriginal?.isOriginal == true)
            assertTrue("finished clip not listed", listedResult != null && !listedResult.isOriginal)
            assertEquals(rendered.name, ClipLibrary.resultOf(clips, listedOriginal!!)?.name)
            assertEquals(name, ClipLibrary.originalOf(clips, listedResult!!)?.name)
            assertEquals("original right behind its clip", clips.indexOf(listedResult) + 1, clips.indexOf(listedOriginal))

            LockedPhone.showingActivities {
                ActivityScenario.launch(GalleryActivity::class.java).use {
                    SystemClock.sleep(1500)
                    onView(withId(R.id.clipGrid)).check(matches(isDisplayed()))
                    LockedPhone.screenshot("gallery")
                }
                // The finished clip only plays, and leads to its original.
                ActivityScenario.launch<ClipActivity>(Intent(context, ClipActivity::class.java).setData(rendered.uri)).use {
                    SystemClock.sleep(2000)
                    onView(withId(R.id.btnEditOriginal)).check(matches(isDisplayed()))
                    onView(withId(R.id.btnSaveResult)).check(matches(not(isDisplayed())))
                    LockedPhone.screenshot("viewer")
                }
                ActivityScenario.launch<ClipActivity>(Intent(context, ClipActivity::class.java).setData(original)).use { scenario ->
                    SystemClock.sleep(2000)
                    LockedPhone.screenshot("editor_playing")
                    // Nothing changed yet: nothing to save.
                    onView(withId(R.id.btnSave)).check(matches(not(isEnabled())))
                    // The one region is in hand: its factor can be changed, which is a change to save.
                    onView(withText("2×")).perform(click())
                    onView(withId(R.id.btnSave)).check(matches(isEnabled()))
                    LockedPhone.screenshot("editor_changed")

                    // "Speichern" keeps the edit in the original and leaves the finished clip alone.
                    onView(withId(R.id.btnSave)).perform(click())
                    SystemClock.sleep(500)
                    val kept = ClipStore.notes(context, original, name)!!
                    assertEquals(2.0, kept.regions.single().factor, 0.0)
                    assertTrue("finished clip counts as current", !kept.resultIsCurrent)
                    assertEquals(4_500_000.0, durationUs(rendered.uri).toDouble(), 100_000.0)
                    onView(withId(R.id.btnSave)).check(matches(not(isEnabled())))
                    LockedPhone.screenshot("editor_saved")

                    // "Ergebnis speichern" makes the finished clip anew, in the place of the old one.
                    onView(withId(R.id.btnSaveResult)).perform(click())
                    assertTrue("the finished clip was not made anew", waitFor { ClipStore.notes(context, original, name)?.resultIsCurrent == true })
                    SystemClock.sleep(1000)
                    // Half a second twice as slow: 3.5 s.
                    assertEquals(3_500_000.0, durationUs(rendered.uri).toDouble(), 100_000.0)
                    assertEquals(1, ClipLibrary.list(context, null).count { !it.isOriginal && it.name.startsWith(name.removeSuffix("_Original.mp4")) })

                    // The start of the clip, dragged to the middle of the recording by its grip above the strip.
                    onView(withId(R.id.timeline)).perform(dragCutStart(0f, 0.5f))
                    val cutStartUs = timeline(scenario) { it.cutStartUs }
                    assertEquals(1_500_000.0, cutStartUs.toDouble(), 60_000.0)
                    onView(withId(R.id.btnSave)).check(matches(isEnabled()))
                    SystemClock.sleep(500)
                    LockedPhone.screenshot("editor_cut")
                    onView(withId(R.id.btnSaveResult)).perform(click())
                    assertTrue("the cut clip was not made", waitFor {
                        ClipStore.notes(context, original, name)?.let { it.resultIsCurrent && it.trimStartUs == cutStartUs } == true
                    })
                    SystemClock.sleep(1000)
                    // What is left lies behind the region: 1.5 s as recorded. The original still has everything.
                    assertEquals(1_500_000.0, durationUs(rendered.uri).toDouble(), 120_000.0)
                    assertEquals(3_000_000.0, durationUs(original).toDouble(), 50_000.0)

                    // Without its region the clip plays as recorded; a new one goes where the finger put the line.
                    onView(withId(R.id.btnRemoveRegion)).perform(click())
                    assertEquals(emptyList<SlowRegion>(), timelineRegions(scenario))
                    onView(withId(R.id.timeline)).perform(touchTimeline(0.25f, 0.25f))
                    onView(withId(R.id.btnAddRegion)).perform(click())
                    val added = timelineRegions(scenario).single()
                    // A fifth of the clip around the line at a quarter of it.
                    assertEquals(450_000.0, added.startUs.toDouble(), 60_000.0)
                    assertEquals(600_000L, added.lengthUs)
                    assertEquals(4.0, added.factor, 0.0)
                    // Its end handle, dragged to three quarters of the clip.
                    onView(withId(R.id.timeline)).perform(touchTimeline(added.endUs / 3_000_000f, 0.75f))
                    val dragged = timelineRegions(scenario).single()
                    assertEquals(added.startUs, dragged.startUs)
                    assertEquals(2_250_000.0, dragged.endUs.toDouble(), 60_000.0)
                    SystemClock.sleep(500)
                    LockedPhone.screenshot("editor_dragged")
                }
            }
        } finally {
            ClipLibrary.delete(context, ClipItem(name, original, 0L, null))
            result?.let { ClipLibrary.delete(context, ClipItem(ClipLibrary.resultName(name), it, 0L, null)) }
        }
    }

    private fun waitFor(timeoutMs: Long = 90_000L, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return true
            SystemClock.sleep(500)
        }
        return condition()
    }

    private fun <T> timeline(scenario: ActivityScenario<ClipActivity>, read: (TimelineView) -> T): T {
        var value: T? = null
        scenario.onActivity { value = read(it.findViewById(R.id.timeline)) }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    private fun timelineRegions(scenario: ActivityScenario<ClipActivity>): List<SlowRegion> {
        var regions = emptyList<SlowRegion>()
        scenario.onActivity { regions = it.findViewById<TimelineView>(R.id.timeline).regions }
        return regions
    }

    /** A finger down at [from] and up at [to], both as a share of the clip's length on the timeline's strip. */
    private fun touchTimeline(from: Float, to: Float): GeneralSwipeAction {
        fun at(share: Float) = CoordinatesProvider { view ->
            // The strip is inset by 20 dp on both sides, see TimelineView.
            val inset = 20 * view.resources.displayMetrics.density
            val location = IntArray(2).also { view.getLocationOnScreen(it) }
            // The strip lies below the lane for the cuts, which takes the upper 32 dp.
            floatArrayOf(location[0] + inset + (view.width - 2 * inset) * share, location[1] + view.height * 0.66f)
        }
        return GeneralSwipeAction(Swipe.SLOW, at(from), at(to), Press.FINGER)
    }

    /** The grip of the clip's start in the lane above the strip, dragged between two shares of the clip's length. */
    private fun dragCutStart(from: Float, to: Float): GeneralSwipeAction {
        fun at(share: Float) = CoordinatesProvider { view ->
            val density = view.resources.displayMetrics.density
            // The strip is inset by 20 dp on both sides; the grip is 14 dp wide and stands left of the start.
            val inset = 20 * density
            val location = IntArray(2).also { view.getLocationOnScreen(it) }
            floatArrayOf(location[0] + inset + (view.width - 2 * inset) * share - 7 * density, location[1] + 16 * density)
        }
        return GeneralSwipeAction(Swipe.SLOW, at(from), at(to), Press.FINGER)
    }

    private fun durationUs(uri: Uri, mimePrefix: String = "video/"): Long {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).first {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith(mimePrefix)
            }
            return extractor.getTrackFormat(track).getLong(MediaFormat.KEY_DURATION)
        } finally {
            extractor.release()
        }
    }
}

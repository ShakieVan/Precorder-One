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
import com.precorderone.camera.ClipLibrary
import com.precorderone.camera.ClipMeta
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

/**
 * The way of a clip through the app's own gallery and the slow-motion editor: an original with its notes, the
 * finished clip rendered from it, the gallery that lists it and the editor that changes its regions and saves.
 */
@RunWith(AndroidJUnit4::class)
class EditorUiTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun clipIsRenderedListedEditedAndSavedAgain() {
        // Three seconds at 60 fps, saved with one region: half a second four times slower.
        val uri = ExportTestSupport.newClip("editor")
        val name = ClipLibrary.nameOf(context, uri)!!
        val regions = listOf(SlowRegion(1_000_000L, 1_500_000L, 4.0))
        assertTrue(ClipStore.adopt(context, ExportTestSupport.sourceClip(fps = 60, frameCount = 180), name, ClipMeta(60, regions)))
        val original = ClipStore.original(context, name)!!
        try {
            val overlay = ClipRenderer.Overlay(Corner.TOP_LEFT) { "Zeitlupe 4×" }
            assertTrue(ClipRenderer.render(context, name, uri, original, 60, regions, overlay))
            // 3 s as recorded plus 1.5 s that the region adds.
            assertEquals(4_500_000.0, durationUs(uri).toDouble(), 100_000.0)

            val listed = ClipLibrary.list(context, null).firstOrNull { it.name == name }
            assertNotNull("clip not in the library", listed)
            assertNotNull("original not found", listed!!.original)
            assertEquals(regions, ClipStore.meta(context, name)!!.regions)

            LockedPhone.showingActivities {
                ActivityScenario.launch(GalleryActivity::class.java).use {
                    SystemClock.sleep(1500)
                    onView(withId(R.id.clipGrid)).check(matches(isDisplayed()))
                    LockedPhone.screenshot("gallery")
                }
                ActivityScenario.launch<ClipActivity>(Intent(context, ClipActivity::class.java).setData(uri)).use { scenario ->
                    SystemClock.sleep(2000)
                    LockedPhone.screenshot("editor_playing")
                    // Nothing changed yet: nothing to save.
                    onView(withId(R.id.btnSave)).check(matches(not(isEnabled())))
                    // The one region is in hand: its factor can be changed, which is a change to save.
                    onView(withText("2×")).perform(click())
                    onView(withId(R.id.btnSave)).check(matches(isEnabled()))
                    LockedPhone.screenshot("editor_changed")
                    onView(withId(R.id.btnSave)).perform(click())
                    // Rendering 180 pictures takes a moment.
                    val deadline = SystemClock.elapsedRealtime() + 60_000L
                    var saved = false
                    while (!saved && SystemClock.elapsedRealtime() < deadline) {
                        SystemClock.sleep(500)
                        saved = ClipStore.meta(context, name)?.regions?.singleOrNull()?.factor == 2.0
                    }
                    assertTrue("the edit was not saved", saved)
                    SystemClock.sleep(1000)
                    onView(withId(R.id.btnSave)).check(matches(not(isEnabled())))
                    LockedPhone.screenshot("editor_saved")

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
            // Half a second twice as slow: 3.5 s.
            assertEquals(3_500_000.0, durationUs(uri).toDouble(), 100_000.0)
        } finally {
            ClipStore.delete(context, name)
        }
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
            floatArrayOf(location[0] + inset + (view.width - 2 * inset) * share, location[1] + view.height / 2f)
        }
        return GeneralSwipeAction(Swipe.SLOW, at(from), at(to), Press.FINGER)
    }

    private fun durationUs(uri: Uri): Long {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).first {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/")
            }
            return extractor.getTrackFormat(track).getLong(MediaFormat.KEY_DURATION)
        } finally {
            extractor.release()
        }
    }
}

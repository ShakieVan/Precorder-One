package com.precorderone

import android.content.Intent
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.CoordinatesProvider
import androidx.test.espresso.action.GeneralSwipeAction
import androidx.test.espresso.action.Press
import androidx.test.espresso.action.Swipe
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.longClick
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isEnabled
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withParent
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.precorderone.audio.SlowSound
import com.precorderone.camera.ClipItem
import com.precorderone.camera.ClipLibrary
import com.precorderone.camera.ClipNames
import com.precorderone.camera.ClipNotes
import com.precorderone.camera.ClipRenderer
import com.precorderone.camera.ClipStore
import com.precorderone.camera.Corner
import com.precorderone.camera.ExportTestSupport
import com.precorderone.camera.SlowRegion
import com.precorderone.ui.ClipActivity
import com.precorderone.ui.GalleryActivity
import com.precorderone.ui.TimelineView
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.not
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The way of a clip through the app's own gallery and the slow-motion editor: an original that carries its mark and
 * its notes in the file, the finished clip made from it, the gallery that lists both (as pictures and as a list, with
 * clips to pick), and the editor: "Speichern" keeps the edit in the original, "Ergebnis speichern" asks for a name
 * and makes the finished clip, the ends can be cut, a region can be a time lapse, the finished clip gets the frame
 * rate that is chosen, and the original can be renamed.
 */
@RunWith(AndroidJUnit4::class)
class EditorUiTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun originalIsMarkedRenderedListedEditedAndCut(): Unit = KeptSettings.restoringAfter { editing() }

    private fun editing() {
        // Three seconds at 60 fps with sound, as an original among the saved clips: one region, half a second four
        // times slower.
        val source = ExportTestSupport.sourceClip(fps = 60, frameCount = 180, toneSeconds = 3)
        val original = ExportTestSupport.newClip("editor", ClipLibrary.ORIGINAL_SUFFIX)
        context.contentResolver.openOutputStream(original)!!.use { out -> source.inputStream().use { it.copyTo(out) } }
        source.delete()
        val name = ClipLibrary.nameOf(context, original)!!
        val regions = listOf(SlowRegion(1_000_000L, 1_500_000L, 4.0))
        val stem = ClipNames.stemOf(name)
        // What the test saves the finished clip as, and what it calls the original, later on.
        val otherStem = "Testlauf_${System.currentTimeMillis()}"
        // The clip of the test lies in "Download", where the gallery only knows it by the start of its name.
        val renamedStem = "${stem}_umbenannt"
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
            assertEquals(ClipLibrary.resultName(name), rendered!!.name)
            assertEquals(ClipNames.result(stem), rendered.name)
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
                    // The same clips as a list with their file names: an original says so in its name, a finished
                    // clip never does.
                    onView(withContentDescription(R.string.gallery_as_list)).perform(click())
                    SystemClock.sleep(1000)
                    onView(withText(stem + ClipNames.ORIGINAL_SUFFIX)).check(matches(isDisplayed()))
                    onView(withText(stem)).check(matches(isDisplayed()))
                    LockedPhone.screenshot("gallery_list")
                    // A long press picks a clip, a tap one more; the bar then offers what can be done with them.
                    onView(withText(stem)).perform(longClick())
                    onView(withText(context.resources.getQuantityString(R.plurals.gallery_selected, 1, 1))).check(matches(isDisplayed()))
                    onView(withContentDescription(R.string.clip_rename)).check(matches(isDisplayed()))
                    onView(withText(stem + ClipNames.ORIGINAL_SUFFIX)).perform(click())
                    onView(withText(context.resources.getQuantityString(R.plurals.gallery_selected, 2, 2))).check(matches(isDisplayed()))
                    // Only one clip at a time can be given a name.
                    onView(withContentDescription(R.string.clip_rename)).check(doesNotExist())
                    onView(withContentDescription(R.string.clip_delete)).check(matches(isDisplayed()))
                    SystemClock.sleep(300)
                    LockedPhone.screenshot("gallery_selected")
                    onView(withContentDescription(R.string.gallery_selection_end)).perform(click())
                    onView(withText(R.string.gallery_title)).check(matches(isDisplayed()))
                    onView(withContentDescription(R.string.gallery_as_grid)).perform(click())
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

                    // "Ergebnis speichern" asks for the name. The one of the clip there is stands in the field, so the
                    // button says that this clip is written over.
                    onView(withId(R.id.btnSaveResult)).perform(click())
                    eventually { onView(withId(R.id.nameInput)).inRoot(isDialog()).check(matches(withText(stem))) }
                    settle()
                    LockedPhone.screenshot("save_dialog")
                    onView(withText(R.string.clip_overwrite)).inRoot(isDialog()).perform(click())
                    assertTrue("the finished clip was not made anew", waitFor { ClipStore.notes(context, original, name)?.resultIsCurrent == true })
                    SystemClock.sleep(1000)
                    // Half a second twice as slow: 3.5 s.
                    assertEquals(3_500_000.0, durationUs(rendered.uri).toDouble(), 100_000.0)
                    assertEquals(1, ClipLibrary.list(context, null).count { !it.isOriginal && it.name.startsWith(stem) })

                    // The start of the clip, dragged to the middle of the recording by its grip above the strip.
                    onView(withId(R.id.timeline)).perform(dragCutStart(0f, 0.5f))
                    val cutStartUs = timeline(scenario) { it.cutStartUs }
                    assertEquals(1_500_000.0, cutStartUs.toDouble(), 60_000.0)
                    onView(withId(R.id.btnSave)).check(matches(isEnabled()))
                    SystemClock.sleep(500)
                    LockedPhone.screenshot("editor_cut")
                    onView(withId(R.id.btnSaveResult)).perform(click())
                    eventually { onView(withText(R.string.clip_overwrite)).inRoot(isDialog()).check(matches(isDisplayed())) }
                    settle()
                    onView(withText(R.string.clip_overwrite)).inRoot(isDialog()).perform(click())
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

                    // The region as a time lapse, twice as fast, and the finished clip with 30 pictures per second.
                    onView(withText(context.getString(R.string.clip_factor_time_lapse, 2))).perform(scrollTo(), click())
                    assertEquals(0.5, timelineRegions(scenario).single().factor, 0.0)
                    onView(withId(R.id.btnOverlay)).perform(click())
                    eventually { onView(withText(R.string.overlay_sheet_fps)).inRoot(isDialog()).check(matches(isDisplayed())) }
                    onView(allOf(withText(context.getString(R.string.profile_realtime, 30)), withParent(withId(R.id.fpsGroup))))
                        .inRoot(isDialog()).perform(click())
                    SystemClock.sleep(500)
                    LockedPhone.screenshot("editor_sheet")
                    pressBack()
                    SystemClock.sleep(500)
                    LockedPhone.screenshot("editor_timelapse")

                    // Saved under a name of its own: a second finished clip beside the first, and the one the
                    // original names from now on.
                    onView(withId(R.id.btnSaveResult)).perform(click())
                    eventually { onView(withId(R.id.nameInput)).inRoot(isDialog()).check(matches(isDisplayed())) }
                    settle()
                    onView(withId(R.id.nameInput)).inRoot(isDialog()).perform(replaceText(otherStem))
                    // A name nobody has yet: the button saves instead of writing over.
                    eventually { onView(withText(R.string.clip_save)).inRoot(isDialog()).check(matches(isDisplayed())) }
                    SystemClock.sleep(500)
                    LockedPhone.screenshot("save_dialog_new_name")
                    onView(withText(R.string.clip_save)).inRoot(isDialog()).perform(click())
                    assertTrue("the clip was not saved under its new name", waitFor {
                        ClipStore.notes(context, original, name)?.let { it.resultIsCurrent && it.result == ClipNames.result(otherStem) } == true
                    })
                    SystemClock.sleep(1000)
                    val edited = ClipStore.notes(context, original, name)!!
                    assertEquals(30, edited.playbackFps)
                    assertEquals(0.5, edited.regions.single().factor, 0.0)
                    val listed = ClipLibrary.list(context, null)
                    val other = listed.firstOrNull { it.name == ClipNames.result(otherStem) }
                    assertNotNull("no clip called $otherStem", other)
                    assertTrue("the first finished clip is gone", listed.any { it.name == rendered.name })
                    assertEquals(other!!.name, ClipLibrary.resultOf(listed, listed.first { it.name == name })?.name)
                    // From the cut at 1.5 s: 0.75 s of time lapse take half as long, then 0.75 s as recorded.
                    val expectedUs = edited.plan(3_000_000L).playbackDurationUs
                    assertEquals(1_125_000.0, expectedUs.toDouble(), 80_000.0)
                    assertEquals(expectedUs.toDouble(), durationUs(other.uri).toDouble(), 120_000.0)
                    assertEquals(expectedUs.toDouble(), durationUs(other.uri, "audio/").toDouble(), 150_000.0)
                    val pictures = frameCount(other.uri)
                    val wanted = expectedUs * 30 / 1_000_000.0
                    assertTrue("$pictures pictures where about $wanted are meant", pictures > wanted * 0.8 && pictures < wanted * 1.2)

                    // The wand looks for movement. The stripes of the test clip move all the time, so whatever it
                    // says, it has to come back and leave the editor usable.
                    onView(withId(R.id.btnSuggest)).perform(click())
                    assertTrue("the search for movement did not end", waitFor(60_000L) { !isBusy(scenario) })
                    SystemClock.sleep(500)
                    LockedPhone.screenshot("editor_suggested")

                    // A tap on the name renames the original: "_Original" stays, whatever is typed.
                    onView(withId(R.id.title)).perform(click())
                    eventually { onView(withId(R.id.nameInput)).inRoot(isDialog()).check(matches(withText(stem))) }
                    settle()
                    // Its own name is no name that is taken.
                    onView(withText(R.string.clip_rename)).inRoot(isDialog()).check(matches(isEnabled()))
                    LockedPhone.screenshot("rename_dialog")
                    // The name of the finished clip beside it can be had: that one never ends with "_Original".
                    onView(withId(R.id.nameInput)).inRoot(isDialog()).perform(replaceText(otherStem))
                    onView(withText(R.string.clip_rename)).inRoot(isDialog()).check(matches(isEnabled()))
                    onView(withId(R.id.nameInput)).inRoot(isDialog()).perform(replaceText(renamedStem + "_Original.mp4"))
                    SystemClock.sleep(500)
                    onView(withText(R.string.clip_rename)).inRoot(isDialog()).perform(click())
                    assertTrue("the original was not renamed", waitFor(10_000L) {
                        ClipLibrary.list(context, null).any { it.name == ClipNames.original(renamedStem) }
                    })
                    val afterRename = ClipLibrary.list(context, null)
                    val renamed = afterRename.first { it.name == ClipNames.original(renamedStem) }
                    assertTrue("the old name is still there", afterRename.none { it.name == name })
                    assertTrue("renamed original lost its mark", renamed.isOriginal && renamed.notes?.result == other.name)
                    assertEquals(other.name, ClipLibrary.resultOf(afterRename, renamed)?.name)
                    onView(withId(R.id.title)).check(matches(withText(renamedStem)))
                    SystemClock.sleep(300)
                    LockedPhone.screenshot("editor_renamed")
                }
            }
        } finally {
            // Everything the test made, under whatever name it has by now.
            ClipLibrary.list(context, null)
                .filter { it.name.startsWith(stem) || it.name.startsWith(otherStem) }
                .forEach { ClipLibrary.delete(context, it) }
            ClipLibrary.delete(context, ClipItem(name, original, 0L, null))
        }
    }

    private fun isBusy(scenario: ActivityScenario<ClipActivity>): Boolean {
        var busy = false
        scenario.onActivity { busy = it.findViewById<android.view.View>(R.id.renderPanel).visibility == android.view.View.VISIBLE }
        return busy
    }

    /** Repeats [check] until it passes, for up to ten seconds: a dialog comes up a moment after its button. */
    /** A dialog with a name field moves once more when the keyboard comes; a tap during that goes nowhere. */
    private fun settle() = SystemClock.sleep(1200)

    private fun eventually(check: () -> Unit) {
        val end = SystemClock.elapsedRealtime() + 10_000
        while (true) {
            try {
                check()
                return
            } catch (e: Throwable) {
                if (SystemClock.elapsedRealtime() > end) throw e
                SystemClock.sleep(200)
            }
        }
    }

    private fun frameCount(uri: Uri): Int {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).first {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/")
            }
            extractor.selectTrack(track)
            var frames = 0
            while (extractor.sampleTime >= 0) {
                frames++
                extractor.advance()
            }
            return frames
        } finally {
            extractor.release()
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

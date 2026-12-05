package com.precorderone

import android.content.Intent
import android.content.pm.ActivityInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.preference.PreferenceManager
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
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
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
import com.precorderone.ui.TimelineWindow
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.containsString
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
 * and makes the finished clip (both from the menu, where the help is as well), the ends can be cut, a region can be a
 * time lapse, the finished clip gets the frame rate that is chosen, and the original can be renamed. Turned to
 * landscape, the same editor has its timeline beside the picture, from top to bottom, and its bars on the picture.
 *
 * And a clip filmed upright: held upright, its bars lie on the picture as well, which so has the room above the
 * timeline. Its timeline is pulled open with two fingers, as that of any clip can be.
 */
@RunWith(AndroidJUnit4::class)
class EditorUiTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun originalIsMarkedRenderedListedEditedAndCut(): Unit = KeptSettings.restoringAfter { editing() }

    @Test
    fun uprightClipHasTheScreenAndItsTimelinePullsOpen(): Unit = KeptSettings.restoringAfter { upright() }

    private fun upright() {
        // Four seconds at 30 fps, higher than wide, as an original without regions.
        val source = ExportTestSupport.sourceClip(fps = 30, frameCount = 120, width = 360, height = 640)
        val original = ExportTestSupport.newClip("upright", ClipLibrary.ORIGINAL_SUFFIX)
        context.contentResolver.openOutputStream(original)!!.use { out -> source.inputStream().use { it.copyTo(out) } }
        source.delete()
        val name = ClipLibrary.nameOf(context, original)!!
        try {
            assertTrue(ClipStore.saveNotes(context, original, name, ClipNotes(30, emptyList())))
            LockedPhone.showingActivities {
                ActivityScenario.launch<ClipActivity>(Intent(context, ClipActivity::class.java).setData(original)).use { scenario ->
                    turn(scenario, landscape = false)
                    // The bars lie on the picture, which so is nearly as wide as the screen.
                    assertEquals(R.id.stage, parentOf(scenario, R.id.topBar))
                    assertEquals(R.id.stage, parentOf(scenario, R.id.lowerBar))
                    var pictureWidth = 0
                    var stageWidth = 0
                    scenario.onActivity {
                        pictureWidth = it.findViewById<View>(R.id.video).width
                        stageWidth = it.findViewById<View>(R.id.stage).width
                    }
                    assertTrue("picture $pictureWidth wide in a room of $stageWidth", pictureWidth > stageWidth * 0.85)
                    // The clip plays: the bars have stepped aside, the timeline below the picture stays.
                    SystemClock.sleep(2500)
                    onView(withId(R.id.topBar)).check(matches(not(isDisplayed())))
                    onView(withId(R.id.btnAddRegion)).check(matches(not(isDisplayed())))
                    onView(withId(R.id.timeline)).check(matches(isDisplayed()))
                    LockedPhone.screenshot("upright_playing")
                    standStill(scenario)
                    eventually { onView(withId(R.id.btnAddRegion)).check(matches(isDisplayed())) }
                    SystemClock.sleep(400)
                    LockedPhone.screenshot("upright")

                    // The line to the middle of the clip. Then two fingers around it, which part to twice as far: the
                    // strip shows half of the clip, two seconds, with the middle still between the fingers.
                    val lengthUs = timeline(scenario) { it.durationUs }
                    assertEquals(4_000_000.0, lengthUs.toDouble(), 60_000.0)
                    onView(withId(R.id.timeline)).perform(touchTimeline(0.5f, 0.5f))
                    SystemClock.sleep(500)
                    assertEquals(2_000_000.0, timeline(scenario) { it.playheadUs }.toDouble(), 50_000.0)
                    assertEquals(TimelineWindow(0L, lengthUs), timeline(scenario) { it.window })
                    pinch(scenario, 0.4f, 0.6f, 0.3f, 0.7f)
                    val open = timeline(scenario) { it.window }
                    assertEquals(lengthUs / 2.0, open.spanUs.toDouble(), 20_000.0)
                    assertEquals(lengthUs / 4.0, open.startUs.toDouble(), 20_000.0)
                    // The first of the two fingers moved the line when it came down; it is back where it was.
                    SystemClock.sleep(700)
                    assertEquals(2_000_000.0, timeline(scenario) { it.playheadUs }.toDouble(), 50_000.0)

                    // A new region is a fifth of what the strip shows, around the line.
                    onView(withId(R.id.btnAddRegion)).perform(click())
                    val added = timelineRegions(scenario).single()
                    assertEquals(open.spanUs / 5, added.lengthUs)
                    assertEquals(2_000_000.0 - open.spanUs / 10, added.startUs.toDouble(), 50_000.0)
                    // Its end handle goes where the finger points to in what the strip shows: to eight tenths of it.
                    onView(withId(R.id.timeline)).perform(touchTimeline((added.endUs - open.startUs).toFloat() / open.spanUs, 0.8f))
                    val dragged = timelineRegions(scenario).single()
                    assertEquals(added.startUs, dragged.startUs)
                    assertEquals(open.startUs + open.spanUs * 0.8, dragged.endUs.toDouble(), 15_000.0)
                    assertEquals(open, timeline(scenario) { it.window })
                    SystemClock.sleep(500)
                    LockedPhone.screenshot("upright_pulled_open")

                    // Dragged on to the end of the strip and held there, the strip moves along under the handle: the
                    // region then ends beyond what the strip showed, still under the finger.
                    dragAndHold(scenario, 0.8f, 0.99f, holdMs = 500)
                    val along = timeline(scenario) { it.window }
                    val reaching = timelineRegions(scenario).single()
                    assertEquals(open.spanUs, along.spanUs)
                    assertTrue("the strip did not move along: $along", along.startUs > open.startUs + 150_000L)
                    assertTrue("the region ends at ${reaching.endUs}", reaching.endUs > open.endUs)
                    assertEquals(along.startUs + along.spanUs * 0.99, reaching.endUs.toDouble(), 20_000.0)
                    assertEquals(added.startUs, reaching.startUs)
                    SystemClock.sleep(500)
                    LockedPhone.screenshot("upright_moved_along")

                    // Turned to landscape, the strip shows the same part of the clip, and the picture stands in the
                    // middle with the bars on it.
                    turn(scenario, landscape = true)
                    assertEquals(along, timeline(scenario) { it.window })
                    assertEquals(listOf(reaching), timelineRegions(scenario))
                    standStill(scenario)
                    eventually { onView(withId(R.id.btnAddRegion)).check(matches(isDisplayed())) }
                    SystemClock.sleep(400)
                    LockedPhone.screenshot("upright_landscape")
                    // Two fingers that come together: the whole clip again, also where the strip stands up.
                    pinch(scenario, 0.2f, 0.8f, 0.45f, 0.55f)
                    assertEquals(TimelineWindow(0L, lengthUs), timeline(scenario) { it.window })
                    assertEquals(listOf(reaching), timelineRegions(scenario))
                    SystemClock.sleep(400)
                    LockedPhone.screenshot("upright_landscape_whole")
                    turn(scenario, landscape = false)
                    assertEquals(R.id.stage, parentOf(scenario, R.id.topBar))
                }
            }
        } finally {
            ClipLibrary.delete(context, ClipItem(name, original, 0L, null))
        }
    }

    private fun editing() {
        // The gallery as pictures, whichever way it was left on this phone; that is put back afterwards.
        PreferenceManager.getDefaultSharedPreferences(context).edit().putBoolean("gallery_list", false).commit()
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
                ActivityScenario.launch<ClipActivity>(Intent(context, ClipActivity::class.java).setData(rendered.uri)).use { scenario ->
                    SystemClock.sleep(2000)
                    onView(withId(R.id.btnEditOriginal)).check(matches(isDisplayed()))
                    onView(withId(R.id.btnAddRegion)).check(matches(not(isDisplayed())))
                    LockedPhone.screenshot("viewer")
                    // Its menu has nothing to save, and its help says where the clip can be edited.
                    onView(withId(R.id.btnMore)).perform(click())
                    eventually { onView(withText(R.string.clip_help)).inRoot(isPlatformPopup()).check(matches(isDisplayed())) }
                    onView(withText(R.string.clip_save_result)).check(doesNotExist())
                    onView(withText(R.string.clip_help)).inRoot(isPlatformPopup()).perform(click())
                    eventually {
                        onView(withText(containsString(context.getString(R.string.clip_edit_original)))).inRoot(isDialog()).check(matches(isDisplayed()))
                    }
                    onView(withText(R.string.clip_help_close)).inRoot(isDialog()).perform(click())
                    // In landscape the way to the original is on the picture, while the clip stands.
                    turn(scenario, landscape = true)
                    standStill(scenario)
                    eventually { onView(withId(R.id.btnEditOriginal)).check(matches(isDisplayed())) }
                    SystemClock.sleep(300)
                    LockedPhone.screenshot("viewer_landscape")
                }
                ActivityScenario.launch<ClipActivity>(Intent(context, ClipActivity::class.java).setData(original)).use { scenario ->
                    // Upright, whichever way the clip before it was held.
                    turn(scenario, landscape = false)
                    // A picture that lies keeps its bars beside it, and they stay while the clip plays.
                    SystemClock.sleep(1500)
                    assertEquals(R.id.lowerBar, parentOf(scenario, R.id.editRow))
                    assertTrue("bars on a picture that lies", parentOf(scenario, R.id.topBar) != R.id.stage)
                    assertTrue("bars on a picture that lies", parentOf(scenario, R.id.lowerBar) != R.id.stage)
                    onView(withId(R.id.topBar)).check(matches(isDisplayed()))
                    onView(withId(R.id.btnAddRegion)).check(matches(isDisplayed()))
                    LockedPhone.screenshot("editor_playing")
                    // Nothing changed yet: nothing to save, and nothing that says so.
                    onView(withId(R.id.moreDot)).check(matches(not(isDisplayed())))
                    onView(withId(R.id.stateText)).check(matches(withText("")))
                    // The one region is in hand: its factor can be changed, which is a change to save.
                    onView(withText("2×")).perform(click())
                    onView(withId(R.id.moreDot)).check(matches(isDisplayed()))
                    onView(withId(R.id.stateText)).check(matches(withText(R.string.clip_state_changed)))
                    LockedPhone.screenshot("editor_changed")

                    // The help is in the menu, with what stood below the timeline before.
                    pickFromMenu(R.string.clip_help, "editor_menu")
                    eventually { onView(withText(containsString("Zauberstab"))).inRoot(isDialog()).check(matches(isDisplayed())) }
                    SystemClock.sleep(300)
                    LockedPhone.screenshot("editor_help")
                    onView(withText(R.string.clip_help_close)).inRoot(isDialog()).perform(click())

                    // "Speichern" keeps the edit in the original and leaves the finished clip alone.
                    pickFromMenu(R.string.clip_save)
                    SystemClock.sleep(500)
                    val kept = ClipStore.notes(context, original, name)!!
                    assertEquals(2.0, kept.regions.single().factor, 0.0)
                    assertTrue("finished clip counts as current", !kept.resultIsCurrent)
                    assertEquals(4_500_000.0, durationUs(rendered.uri).toDouble(), 100_000.0)
                    onView(withId(R.id.moreDot)).check(matches(not(isDisplayed())))
                    // Saved, but the finished clip does not show it yet.
                    onView(withId(R.id.stateText)).check(matches(withText(R.string.clip_result_stale)))
                    LockedPhone.screenshot("editor_saved")

                    // "Ergebnis speichern" asks for the name. The one of the clip there is stands in the field, so the
                    // button says that this clip is written over.
                    pickFromMenu(R.string.clip_save_result)
                    eventually { onView(withId(R.id.nameInput)).inRoot(isDialog()).check(matches(withText(stem))) }
                    settle()
                    LockedPhone.screenshot("save_dialog")
                    onView(withText(R.string.clip_overwrite)).inRoot(isDialog()).perform(click())
                    assertTrue("the finished clip was not made anew", waitFor { ClipStore.notes(context, original, name)?.resultIsCurrent == true })
                    SystemClock.sleep(1000)
                    // Half a second twice as slow: 3.5 s.
                    assertEquals(3_500_000.0, durationUs(rendered.uri).toDouble(), 100_000.0)
                    assertEquals(1, ClipLibrary.list(context, null).count { !it.isOriginal && it.name.startsWith(stem) })
                    onView(withId(R.id.stateText)).check(matches(withText("")))

                    // The start of the clip, dragged to the middle of the recording by its grip above the strip.
                    onView(withId(R.id.timeline)).perform(dragCutStart(0f, 0.5f))
                    val cutStartUs = timeline(scenario) { it.cutStartUs }
                    assertEquals(1_500_000.0, cutStartUs.toDouble(), 60_000.0)
                    onView(withId(R.id.moreDot)).check(matches(isDisplayed()))
                    SystemClock.sleep(500)
                    LockedPhone.screenshot("editor_cut")
                    pickFromMenu(R.string.clip_save_result)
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
                    pickFromMenu(R.string.clip_save_result)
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

                    // Turned to landscape, the editor is the same one: what was edited is still there, the timeline
                    // stands beside the picture and the bars lie on it.
                    val upright = timelineRegions(scenario)
                    val uprightCut = timeline(scenario) { it.cutStartUs }
                    assertEquals(1, upright.size)
                    turn(scenario, landscape = true)
                    assertEquals(upright, timelineRegions(scenario))
                    assertEquals(uprightCut, timeline(scenario) { it.cutStartUs })
                    standStill(scenario)
                    eventually { onView(withId(R.id.topBar)).check(matches(isDisplayed())) }
                    onView(withId(R.id.btnAddRegion)).check(matches(isDisplayed()))
                    onView(withId(R.id.moreDot)).check(matches(not(isDisplayed())))
                    SystemClock.sleep(500)
                    LockedPhone.screenshot("landscape")
                    // The clip runs from top to bottom there. The region is touched, which takes it in hand, and
                    // its end is dragged down to nine tenths of the clip.
                    val middle = (upright.single().startUs + upright.single().endUs) / 2 / 3_000_000f
                    onView(withId(R.id.timeline)).perform(touchTimeline(middle, middle, upright = true))
                    onView(withId(R.id.timeline)).perform(touchTimeline(upright.single().endUs / 3_000_000f, 0.9f, upright = true))
                    val lowered = timelineRegions(scenario).single()
                    assertEquals(upright.single().startUs, lowered.startUs)
                    assertEquals(2_700_000.0, lowered.endUs.toDouble(), 60_000.0)
                    onView(withId(R.id.moreDot)).check(matches(isDisplayed()))
                    onView(withId(R.id.stateText)).check(matches(withText(R.string.clip_state_changed)))
                    // The start of the clip by its grip, which stands left of the strip: up to a quarter of the clip.
                    onView(withId(R.id.timeline)).perform(dragCutStart(uprightCut / 3_000_000f, 0.25f, upright = true))
                    assertEquals(750_000.0, timeline(scenario) { it.cutStartUs }.toDouble(), 60_000.0)
                    // How fast the region runs is chosen in the lower bar.
                    onView(withText(context.getString(R.string.clip_factor_time_lapse, 4))).perform(scrollTo(), click())
                    assertEquals(0.25, timelineRegions(scenario).single().factor, 0.0)
                    SystemClock.sleep(500)
                    LockedPhone.screenshot("landscape_edited")
                    // While the clip plays the bars step aside, and with them their buttons; standing, it has them back.
                    onView(withId(R.id.videoFrame)).perform(click())
                    SystemClock.sleep(4000)
                    onView(withId(R.id.topBar)).check(matches(not(isDisplayed())))
                    onView(withId(R.id.btnAddRegion)).check(matches(not(isDisplayed())))
                    LockedPhone.screenshot("landscape_playing")
                    standStill(scenario)
                    eventually { onView(withId(R.id.btnAddRegion)).check(matches(isDisplayed())) }
                    // Saved from the menu, as upright.
                    pickFromMenu(R.string.clip_save, "landscape_menu")
                    assertTrue("the edit made in landscape was not saved", waitFor(5_000L) {
                        ClipStore.notes(context, original, name)?.let { it.regions == timelineRegions(scenario) && it.trimStartUs in 690_000L..810_000L } == true
                    })
                    onView(withId(R.id.moreDot)).check(matches(not(isDisplayed())))
                    // And upright again, with what was done in landscape.
                    turn(scenario, landscape = false)
                    assertEquals(lowered.copy(factor = 0.25), timelineRegions(scenario).single())
                    onView(withId(R.id.stateText)).check(matches(withText(R.string.clip_result_stale)))
                    SystemClock.sleep(500)
                    LockedPhone.screenshot("editor_upright_again")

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

    /** Picks [item] from the menu behind the three dots; with a [tag] the open menu is kept as a picture. */
    private fun pickFromMenu(item: Int, tag: String? = null) {
        onView(withId(R.id.btnMore)).perform(click())
        eventually { onView(withText(item)).inRoot(isPlatformPopup()).check(matches(isDisplayed())) }
        if (tag != null) {
            SystemClock.sleep(300)
            LockedPhone.screenshot(tag)
        }
        onView(withText(item)).inRoot(isPlatformPopup()).perform(click())
    }

    /** Turns the editor as if the phone were turned, and waits until its other layout is there and the player ready. */
    private fun turn(scenario: ActivityScenario<ClipActivity>, landscape: Boolean) {
        scenario.onActivity {
            it.requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        assertTrue("the editor did not turn", waitFor(10_000L) { timeline(scenario) { it.vertical } == landscape })
        SystemClock.sleep(2000)
    }

    /** The id of what holds view [id] in the editor. */
    private fun parentOf(scenario: ActivityScenario<ClipActivity>, id: Int): Int {
        var parent = View.NO_ID
        scenario.onActivity { parent = (it.findViewById<View>(id).parent as View).id }
        return parent
    }

    /**
     * A touch on the timeline made by hand, where Espresso has no gesture for it: one finger at each of [shares] of
     * the strip's length, whichever way the strip runs; the last of them is the one a finger coming or going is.
     */
    private fun fingers(scenario: ActivityScenario<ClipActivity>, downTime: Long, action: Int, vararg shares: Float) {
        scenario.onActivity { activity ->
            val view = activity.findViewById<TimelineView>(R.id.timeline)
            // The strip is inset by 20 dp at both ends and lies below the lane for the cuts (right of it standing up).
            val inset = 20 * view.resources.displayMetrics.density
            val properties = Array(shares.size) { index ->
                MotionEvent.PointerProperties().apply {
                    id = index
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                }
            }
            val places = Array(shares.size) { index ->
                MotionEvent.PointerCoords().apply {
                    if (view.vertical) {
                        x = view.width * 0.66f
                        y = inset + (view.height - 2 * inset) * shares[index]
                    } else {
                        x = inset + (view.width - 2 * inset) * shares[index]
                        y = view.height * 0.66f
                    }
                    pressure = 1f
                    size = 1f
                }
            }
            val which = if (action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_POINTER_UP) {
                action or ((shares.size - 1) shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            } else {
                action
            }
            val event = MotionEvent.obtain(
                downTime, SystemClock.uptimeMillis(), which, shares.size, properties, places, 0, 0, 1f, 1f, 0, 0,
                InputDevice.SOURCE_TOUCHSCREEN, 0
            )
            view.dispatchTouchEvent(event)
            event.recycle()
        }
    }

    /** Two fingers on the strip that go from [fromA] and [fromB] to [toA] and [toB], shares of its length. */
    private fun pinch(scenario: ActivityScenario<ClipActivity>, fromA: Float, fromB: Float, toA: Float, toB: Float) {
        val down = SystemClock.uptimeMillis()
        fingers(scenario, down, MotionEvent.ACTION_DOWN, fromA)
        fingers(scenario, down, MotionEvent.ACTION_POINTER_DOWN, fromA, fromB)
        for (step in 1..10) {
            SystemClock.sleep(20)
            fingers(scenario, down, MotionEvent.ACTION_MOVE, fromA + (toA - fromA) * step / 10f, fromB + (toB - fromB) * step / 10f)
        }
        fingers(scenario, down, MotionEvent.ACTION_POINTER_UP, toA, toB)
        fingers(scenario, down, MotionEvent.ACTION_UP, toA)
    }

    /** One finger that comes down on the strip at [from], drags to [to] and stays there for [holdMs] before it leaves. */
    private fun dragAndHold(scenario: ActivityScenario<ClipActivity>, from: Float, to: Float, holdMs: Long) {
        val down = SystemClock.uptimeMillis()
        fingers(scenario, down, MotionEvent.ACTION_DOWN, from)
        for (step in 1..10) {
            SystemClock.sleep(20)
            fingers(scenario, down, MotionEvent.ACTION_MOVE, from + (to - from) * step / 10f)
        }
        SystemClock.sleep(holdMs)
        fingers(scenario, down, MotionEvent.ACTION_UP, to)
    }

    /** Stops the clip if it plays: in landscape the bars are on the picture only while it stands. */
    private fun standStill(scenario: ActivityScenario<ClipActivity>) {
        var playing = false
        scenario.onActivity { playing = it.findViewById<android.view.View>(R.id.playIcon).visibility != android.view.View.VISIBLE }
        if (playing) onView(withId(R.id.videoFrame)).perform(click())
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

    /**
     * A finger down at [from] and up at [to], both as a share of the clip's length on the timeline's strip. With
     * [upright] the strip stands up, as it does in landscape: the clip then runs from top to bottom.
     */
    private fun touchTimeline(from: Float, to: Float, upright: Boolean = false): GeneralSwipeAction {
        fun at(share: Float) = CoordinatesProvider { view ->
            // The strip is inset by 20 dp at both ends, see TimelineView.
            val inset = 20 * view.resources.displayMetrics.density
            val location = IntArray(2).also { view.getLocationOnScreen(it) }
            // The strip lies below the lane for the cuts (right of it when it stands up), which takes 32 dp.
            if (upright) {
                floatArrayOf(location[0] + view.width * 0.66f, location[1] + inset + (view.height - 2 * inset) * share)
            } else {
                floatArrayOf(location[0] + inset + (view.width - 2 * inset) * share, location[1] + view.height * 0.66f)
            }
        }
        return GeneralSwipeAction(Swipe.SLOW, at(from), at(to), Press.FINGER)
    }

    /** The grip of the clip's start in the lane beside the strip, dragged between two shares of the clip's length. */
    private fun dragCutStart(from: Float, to: Float, upright: Boolean = false): GeneralSwipeAction {
        fun at(share: Float) = CoordinatesProvider { view ->
            val density = view.resources.displayMetrics.density
            // The strip is inset by 20 dp at both ends; the grip is 14 dp long and stands before the start.
            val inset = 20 * density
            val location = IntArray(2).also { view.getLocationOnScreen(it) }
            if (upright) {
                floatArrayOf(location[0] + 16 * density, location[1] + inset + (view.height - 2 * inset) * share - 7 * density)
            } else {
                floatArrayOf(location[0] + inset + (view.width - 2 * inset) * share - 7 * density, location[1] + 16 * density)
            }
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

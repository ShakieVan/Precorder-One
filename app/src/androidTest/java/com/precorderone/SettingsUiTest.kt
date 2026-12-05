package com.precorderone

import android.Manifest
import android.os.SystemClock
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.preference.ListPreference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import androidx.preference.SwitchPreferenceCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isChecked
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withParent
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.precorderone.camera.Corner
import com.precorderone.data.SettingsRepository
import com.precorderone.ui.SettingsActivity
import org.hamcrest.Matchers.allOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The buffer lengths up to a minute, the timecode with its corner and the speed label, in the settings and in the quick menu. */
@ExperimentalCamera2Interop
@RunWith(AndroidJUnit4::class)
class SettingsUiTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test
    fun settingsOfferAMinuteOfBufferAndTheTimecodeSwitch(): Unit = KeptSettings.restoringAfter {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        LockedPhone.showingActivities {
            ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val fragment = activity.supportFragmentManager.fragments.filterIsInstance<PreferenceFragmentCompat>().single()
                    val loop = fragment.findPreference<ListPreference>("loop_seconds")!!
                    assertEquals(listOf("5", "10", "30", "60"), loop.entryValues.map { it.toString() })
                    assertEquals(loop.entryValues.size, loop.entries.size)
                    val timecode = fragment.findPreference<SwitchPreferenceCompat>("burn_timecode")
                    assertNotNull(timecode)
                    // On unless switched off, the same default the camera screen uses when it saves.
                    assertTrue(timecode!!.isChecked)
                    assertTrue(SettingsRepository(activity).burnTimecode())

                    // Top left unless changed, and every corner on offer.
                    val corner = fragment.findPreference<ListPreference>("timecode_corner")!!
                    assertEquals("top_left", corner.value)
                    assertEquals(Corner.values().map { it.key }, corner.entryValues.map { it.toString() })
                    assertEquals(corner.entryValues.size, corner.entries.size)
                    assertTrue(corner.isEnabled)
                    assertEquals(Corner.TOP_LEFT, SettingsRepository(activity).timecodeCorner())
                    val speedLabel = fragment.findPreference<SwitchPreferenceCompat>("speed_label")
                    assertNotNull(speedLabel)
                    assertTrue(speedLabel!!.isChecked)
                    assertTrue(SettingsRepository(activity).showSpeedLabel())
                    // The list is longer than the screen by now.
                    fragment.scrollToPreference("burn_timecode")
                }
                SystemClock.sleep(500)
                onView(withText(R.string.pref_timecode_title)).check(matches(isDisplayed()))
                LockedPhone.screenshot("settings")
                onView(withText(R.string.pref_timecode_title)).perform(click())
                assertFalse(SettingsRepository(context).burnTimecode())
                scenario.onActivity { activity ->
                    val fragment = activity.supportFragmentManager.fragments.filterIsInstance<PreferenceFragmentCompat>().single()
                    // Without timecode there is no corner to choose.
                    assertFalse(fragment.findPreference<ListPreference>("timecode_corner")!!.isEnabled)
                }
            }
        }
    }

    /**
     * "Ergebnis automatisch erzeugen" hangs on "Original mitspeichern": without an original it is on and locked,
     * switching the original on switches it off, and from there it can be switched on again.
     */
    @Test
    fun resultIsMadeRightAwayUnlessTheOriginalIsKept(): Unit = KeptSettings.restoringAfter {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        val repository = SettingsRepository(context)
        LockedPhone.showingActivities {
            ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
                fun switches(check: (SwitchPreferenceCompat, SwitchPreferenceCompat) -> Unit) = scenario.onActivity { activity ->
                    val fragment = activity.supportFragmentManager.fragments.filterIsInstance<PreferenceFragmentCompat>().single()
                    check(fragment.findPreference("keep_original")!!, fragment.findPreference("auto_result")!!)
                }
                scenario.onActivity { activity ->
                    activity.supportFragmentManager.fragments.filterIsInstance<PreferenceFragmentCompat>().single().scrollToPreference("auto_result")
                }
                SystemClock.sleep(500)
                // As installed: sound, time lapse off, the original and the finished clip.
                assertTrue(repository.load().recordAudio)
                assertEquals(1, repository.load().timeLapse)
                switches { original, result ->
                    assertTrue(original.isChecked)
                    assertTrue(result.isChecked)
                    assertTrue(result.isEnabled)
                }
                assertTrue(repository.autoResult())
                LockedPhone.screenshot("settings_result")

                // Without an original the finished clip is all there is: on, and not to be changed.
                onView(withText(R.string.pref_keep_original_title)).perform(click())
                switches { original, result ->
                    assertFalse(original.isChecked)
                    assertTrue(result.isChecked)
                    assertFalse(result.isEnabled)
                }
                assertTrue(repository.autoResult())
                SystemClock.sleep(300)
                LockedPhone.screenshot("settings_result_locked")

                // The original switched on again switches the finished clip off ...
                onView(withText(R.string.pref_keep_original_title)).perform(click())
                switches { original, result ->
                    assertTrue(original.isChecked)
                    assertFalse(result.isChecked)
                    assertTrue(result.isEnabled)
                }
                assertFalse(repository.autoResult())

                // ... and it can be switched on again.
                onView(withText(R.string.pref_auto_result_title)).perform(click())
                switches { _, result -> assertTrue(result.isChecked) }
                assertTrue(repository.autoResult())
            }
        }
    }

    @Test
    fun quickMenuSetsBufferLengthAndTimecode(): Unit = KeptSettings.restoringAfter {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.CAMERA)
        // Sound is on unless switched off, and the camera screen asks for the microphone when it starts.
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        LockedPhone.showingActivities {
            ActivityScenario.launch(MainActivity::class.java).use {
                // The sheet slides in, at full height: the timecode row is on the screen without dragging. On a locked
                // phone the lock screen is still fading out when the activity reports itself ready, and a tap sent
                // in that moment goes nowhere: tap again until the sheet is there (a tap with the sheet in front
                // finds no chip and does nothing).
                eventually {
                    runCatching { onView(withId(R.id.statusChip)).perform(click()) }
                    SystemClock.sleep(1_000)
                    onView(withText(R.string.quick_timecode)).inRoot(isDialog()).check(matches(isDisplayed()))
                }
                LockedPhone.screenshot("quickmenu")
                val inTimecodeRow = withParent(withId(R.id.timecodeGroup))
                onView(allOf(withText("Oben links"), inTimecodeRow)).inRoot(isDialog()).check(matches(isChecked()))

                val repository = SettingsRepository(context)
                onView(withText("60 s")).inRoot(isDialog()).perform(click())
                assertEquals(60, repository.load().loopSeconds)

                onView(allOf(withText("Unten rechts"), inTimecodeRow)).inRoot(isDialog()).perform(scrollTo(), click())
                assertEquals(Corner.BOTTOM_RIGHT, repository.timecodeCorner())
                assertTrue(repository.burnTimecode())

                // "Aus" exists twice, for the post-roll and for the timecode.
                onView(allOf(withText(R.string.quick_post_roll_off), inTimecodeRow)).inRoot(isDialog()).perform(scrollTo(), click())
                assertFalse(repository.burnTimecode())
                // The corner is kept for the next time the timecode is switched on.
                assertEquals(Corner.BOTTOM_RIGHT, repository.timecodeCorner())
                // Switching the timecode does not touch the recording settings.
                assertEquals(60, repository.load().loopSeconds)

                // A time lapse of its own, at any frame rate: "Aus", "2×", "4×".
                val inTimeLapseRow = withParent(withId(R.id.timeLapseGroup))
                onView(allOf(withText(R.string.quick_post_roll_off), inTimeLapseRow)).inRoot(isDialog()).perform(scrollTo()).check(matches(isChecked()))
                onView(allOf(withText("4×"), inTimeLapseRow)).inRoot(isDialog()).perform(scrollTo(), click())
                assertEquals(4, repository.load().timeLapse)
                assertEquals(0.25, repository.load().timeScale, 0.0)
                SystemClock.sleep(500)
                LockedPhone.screenshot("quickmenu_timelapse")
            }
        }
    }

    /** Repeats [check] until it passes, for up to ten seconds. */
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
}

package com.precorderone.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class ClipNamesTest {
    private val berlin = TimeZone.getTimeZone("Europe/Berlin")

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int = 0): Long =
        Calendar.getInstance(berlin).apply {
            clear()
            set(year, month - 1, day, hour, minute, second)
        }.timeInMillis

    @Test
    fun newClipIsNamedByDayAndMinute() {
        val stem = ClipNames.stem(at(2026, 12, 5, 14, 32, 48), berlin)
        assertEquals("261205_1432_Precorder", stem)
        assertEquals("261205_1432_Precorder.mp4", ClipNames.result(stem))
        assertEquals("261205_1432_Precorder_Original.mp4", ClipNames.original(stem))
        // Morning hours and single-digit days keep their zeros.
        assertEquals("260103_0705_Precorder", ClipNames.stem(at(2026, 1, 3, 7, 5), berlin))
    }

    @Test
    fun originalIsKnownByTheEndOfItsName() {
        assertTrue(ClipNames.isOriginalName("261205_1432_Precorder_Original.mp4"))
        assertTrue(ClipNames.isOriginalName("Crash_original.MP4"))
        assertFalse(ClipNames.isOriginalName("261205_1432_Precorder.mp4"))
        // The word somewhere else in the name does not make an original.
        assertFalse(ClipNames.isOriginalName("Original_Crash.mp4"))
    }

    @Test
    fun stemIsTheNameWithoutSuffixAndExtension() {
        assertEquals("261205_1432_Precorder", ClipNames.stemOf("261205_1432_Precorder_Original.mp4"))
        assertEquals("261205_1432_Precorder", ClipNames.stemOf("261205_1432_Precorder.mp4"))
        assertEquals("Crash", ClipNames.stemOf("Crash_Original_Original.mp4"))
        assertEquals("precorder_1764930000000", ClipNames.stemOf("precorder_1764930000000_Original.mp4"))
    }

    @Test
    fun secondClipOfAMinuteGetsANumber() {
        val stem = "261205_1432_Precorder"
        assertEquals(stem, ClipNames.free(stem, emptyList()))
        assertEquals(stem, ClipNames.free(stem, listOf("261205_1431_Precorder.mp4")))
        assertEquals("${stem}_2", ClipNames.free(stem, listOf("261205_1432_Precorder.mp4")))
        // An original alone takes the name as well: its finished clip may still be made.
        assertEquals("${stem}_2", ClipNames.free(stem, listOf("261205_1432_precorder_original.MP4")))
        assertEquals(
            "${stem}_3",
            ClipNames.free(stem, listOf("261205_1432_Precorder.mp4", "261205_1432_Precorder_2_Original.mp4"))
        )
    }

    @Test
    fun typedNameIsCleaned() {
        assertEquals("Crash Band 3", ClipNames.cleaned("  Crash Band 3  "))
        assertEquals("Crash", ClipNames.cleaned("Crash_Original"))
        assertEquals("Crash", ClipNames.cleaned("Crash_Original.mp4"))
        assertEquals("Crash", ClipNames.cleaned("Crash.mp4"))
        assertEquals("Band 3 Kiste12", ClipNames.cleaned("Band 3: Kiste/12?"))
        assertEquals("Crash", ClipNames.cleaned("Crash."))
        assertNull(ClipNames.cleaned("   "))
        assertNull(ClipNames.cleaned("_Original"))
        assertNull(ClipNames.cleaned(".mp4"))
        assertEquals(100, ClipNames.cleaned("x".repeat(300))!!.length)
    }

    @Test
    fun wordOfTheAppIsMarkedToBeTypedOver() {
        assertEquals(12 to 21, ClipNames.selection("261205_1432_Precorder"))
        assertEquals(12 to 21, ClipNames.selection("261205_1432_Precorder_2"))
        // A name somebody gave is left alone: the cursor stands at its end.
        assertEquals(5 to 5, ClipNames.selection("Crash"))
        assertEquals(17 to 17, ClipNames.selection("261205_1432_Crash"))
        assertEquals(15 to 15, ClipNames.selection("Precorder_Crash"))
    }

    @Test
    fun nameTellsWhenTheClipWasSaved() {
        assertEquals(at(2026, 12, 5, 14, 32), ClipNames.timeOf("261205_1432_Precorder_Original.mp4", berlin))
        assertEquals(at(2026, 12, 5, 14, 32), ClipNames.timeOf("261205_1432_Crash Band 3.mp4", berlin))
        assertEquals(at(2026, 12, 5, 14, 32), ClipNames.timeOf("261205_1432.mp4", berlin))
        // Names of the first versions carry the milliseconds.
        assertEquals(1_764_930_000_000L, ClipNames.timeOf("precorder_1764930000000.mp4", berlin))
        assertEquals(1_764_930_000_000L, ClipNames.timeOf("precorder_1764930000000_Original.mp4", berlin))
        assertNull(ClipNames.timeOf("Crash.mp4", berlin))
        // Digits that are no date are no date.
        assertNull(ClipNames.timeOf("269999_9999_Precorder.mp4", berlin))
    }
}

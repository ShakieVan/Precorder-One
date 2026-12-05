package com.precorderone.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineWindowTest {
    private val second = 1_000_000L
    private val minute = 60 * second

    @Test
    fun aWindowStaysInsideItsClipAndIsNeverTooShort() {
        assertEquals(TimelineWindow(0L, minute), TimelineWindow.whole(minute))
        assertEquals(TimelineWindow(0L, minute), TimelineWindow.of(minute, -5 * second, 2 * minute))
        assertEquals(TimelineWindow(50 * second, 10 * second), TimelineWindow.of(minute, 55 * second, 10 * second))
        assertEquals(TimelineWindow(0L, 10 * second), TimelineWindow.of(minute, -second, 10 * second))
        assertEquals(TimelineWindow.MIN_SPAN_US, TimelineWindow.of(minute, 30 * second, 1L).spanUs)
        // A clip shorter than the least a strip shows is shown whole, and a clip without a length not at all.
        assertEquals(TimelineWindow(0L, 300_000L), TimelineWindow.of(300_000L, 100_000L, 1L))
        assertEquals(TimelineWindow(0L, 0L), TimelineWindow.of(0L, 5L, 5L))
    }

    @Test
    fun fingersThatPartPullTheStripOpenAroundWhatLiesBetweenThem() {
        // The whole minute; the fingers came down around second 30 in the middle of the strip and are now four times
        // as far apart: a quarter of the clip, with second 30 still in the middle.
        val open = TimelineWindow.pinched(minute, minute, 4f, 30 * second, 0.5f)
        assertEquals(TimelineWindow(22_500_000L, 15 * second), open)
        // Together again: everything.
        assertEquals(TimelineWindow.whole(minute), TimelineWindow.pinched(minute, open.spanUs, 0.25f, 30 * second, 0.5f))
        assertEquals(TimelineWindow.whole(minute), TimelineWindow.pinched(minute, open.spanUs, 0.01f, 30 * second, 0.5f))
    }

    @Test
    fun fingersThatWanderTakeTheStripAlong() {
        // As far apart as they came down, but now at a quarter of the strip: second 30 lies there.
        val moved = TimelineWindow.pinched(minute, 20 * second, 1f, 30 * second, 0.25f)
        assertEquals(TimelineWindow(25 * second, 20 * second), moved)
        // Not past the ends of the clip.
        assertEquals(0L, TimelineWindow.pinched(minute, 20 * second, 1f, 2 * second, 0.9f).startUs)
        assertEquals(minute, TimelineWindow.pinched(minute, 20 * second, 1f, 58 * second, 0.1f).endUs)
    }

    @Test
    fun pullingOpenEndsAtHalfASecond() {
        val open = TimelineWindow.pinched(minute, minute, 10_000f, 30 * second, 0.5f)
        assertEquals(TimelineWindow.MIN_SPAN_US, open.spanUs)
        assertEquals(30 * second - TimelineWindow.MIN_SPAN_US / 2, open.startUs)
        // Fingers that lie on each other pull nothing apart.
        assertEquals(TimelineWindow.whole(minute), TimelineWindow.pinched(minute, minute, 0f, 30 * second, 0.5f))
    }

    @Test
    fun theStripTurnsThePageWhenThePlayerLeavesIt() {
        val window = TimelineWindow(16 * second, 8 * second)
        assertTrue(window.holds(16 * second))
        assertTrue(window.holds(24 * second))
        assertFalse(window.holds(24 * second + 1))
        assertSame(window, window.showing(minute, 20 * second))
        // Past its end: the next stretch, with the player an eighth in. Sent back to the start of a cut: there.
        assertEquals(TimelineWindow(23 * second + 100_000L, 8 * second), window.showing(minute, 24 * second + 100_000L))
        assertEquals(TimelineWindow(0L, 8 * second), window.showing(minute, 500_000L))
        assertEquals(TimelineWindow(52 * second, 8 * second), window.showing(minute, 59 * second))
    }

    @Test
    fun aStripMovesAlongAsFarAsTheClipGoes() {
        val window = TimelineWindow(16 * second, 8 * second)
        assertEquals(TimelineWindow(18 * second, 8 * second), window.moved(minute, 2 * second))
        assertEquals(TimelineWindow(0L, 8 * second), window.moved(minute, -minute))
        assertEquals(TimelineWindow(52 * second, 8 * second), window.moved(minute, minute))
    }

    @Test
    fun aStripPulledOpenIsCutIntoMorePictures() {
        assertEquals(8, TimelineWindow.whole(minute).cells(minute))
        // Up to about 1.4 times as wide the pictures stay; from there on there are twice as many.
        assertEquals(8, TimelineWindow(0L, 45 * second).cells(minute))
        assertEquals(16, TimelineWindow(0L, 40 * second).cells(minute))
        assertEquals(16, TimelineWindow(0L, 30 * second).cells(minute))
        assertEquals(32, TimelineWindow(0L, 15 * second).cells(minute))
        // Between about six and eleven pictures are in sight, however far the strip is pulled open.
        var spanUs = minute
        while (spanUs >= TimelineWindow.MIN_SPAN_US) {
            val inSight = TimelineWindow(0L, spanUs).cells(minute) * spanUs.toDouble() / minute
            assertTrue("$inSight pictures in sight of $spanUs", inSight > 5.6 && inSight < 11.4)
            spanUs = spanUs * 9 / 10
        }
        assertEquals(8, TimelineWindow(0L, 0L).cells(0L))
    }
}

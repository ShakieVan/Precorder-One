package com.precorderone.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedPlanTest {
    private val second = 1_000_000L

    @Test
    fun clipWithoutRegionsPlaysAsRecorded() {
        val plan = SpeedPlan(emptyList(), 5 * second)
        assertEquals(0L, plan.playbackUs(0L))
        assertEquals(3 * second, plan.playbackUs(3 * second))
        assertEquals(5 * second, plan.playbackDurationUs)
        assertNull(plan.regionAt(2 * second))
    }

    @Test
    fun timeStretchesOnlyInsideARegion() {
        val plan = SpeedPlan(listOf(SlowRegion(1 * second, 2 * second, 4.0)), 5 * second)
        assertEquals(1 * second, plan.playbackUs(1 * second))
        // Half way through the region: half a second of recording takes two seconds.
        assertEquals(3 * second, plan.playbackUs(1_500_000L))
        assertEquals(5 * second, plan.playbackUs(2 * second))
        assertEquals(6 * second, plan.playbackUs(3 * second))
        assertEquals(8 * second, plan.playbackDurationUs)
    }

    @Test
    fun severalRegionsAddUp() {
        val plan = SpeedPlan(
            listOf(SlowRegion(3 * second, 4 * second, 8.0), SlowRegion(1 * second, 2 * second, 2.0)),
            5 * second
        )
        assertEquals(listOf(1 * second, 3 * second), plan.regions.map { it.startUs })
        assertEquals(3 * second, plan.playbackUs(2 * second))
        assertEquals(4 * second, plan.playbackUs(3 * second))
        assertEquals(12 * second, plan.playbackUs(4 * second))
        assertEquals(13 * second, plan.playbackDurationUs)
    }

    @Test
    fun regionEndsBeforeItsEnd() {
        val plan = SpeedPlan(listOf(SlowRegion(1 * second, 2 * second, 4.0)), 5 * second)
        assertNull(plan.regionAt(1 * second - 1))
        assertNotNull(plan.regionAt(1 * second))
        assertNotNull(plan.regionAt(2 * second - 1))
        assertNull(plan.regionAt(2 * second))
        assertEquals(0, plan.indexAt(1_500_000L))
        assertEquals(-1, plan.indexAt(0L))
    }

    @Test
    fun regionsAreCutToTheClipAndKeptApart() {
        val plan = SpeedPlan(
            listOf(
                SlowRegion(-second, second, 2.0),
                SlowRegion(second / 2, 2 * second, 4.0),
                SlowRegion(4 * second, 9 * second, 8.0),
                // Too short, and no slow motion at all: both are dropped.
                SlowRegion(3 * second, 3 * second + 10_000L, 2.0),
                SlowRegion(2_200_000L, 2_800_000L, 1.0)
            ),
            5 * second
        )
        assertEquals(
            listOf(
                SlowRegion(0L, second, 2.0),
                SlowRegion(second, 2 * second, 4.0),
                SlowRegion(4 * second, 5 * second, 8.0)
            ),
            plan.regions
        )
    }

    @Test
    fun cutClipStartsAtItsCutAndKeepsItsRegionsInPlace() {
        // Recording of 5 s, slow motion from 1 s to 2 s; the finished clip shows 1.5 s to 4 s.
        val plan = SpeedPlan(listOf(SlowRegion(1 * second, 2 * second, 4.0)), 5 * second, 1_500_000L, 4 * second)
        assertEquals(1_500_000L, plan.startUs)
        assertEquals(4 * second, plan.endUs)
        // What lies before the cut is shown at the first picture's time, what lies behind at the last one's.
        assertEquals(0L, plan.playbackUs(0L))
        assertEquals(0L, plan.playbackUs(1_500_000L))
        // Half a second of slow motion is left: two seconds.
        assertEquals(2 * second, plan.playbackUs(2 * second))
        assertEquals(4 * second, plan.playbackUs(4 * second))
        assertEquals(4 * second, plan.playbackUs(5 * second))
        assertEquals(4 * second, plan.playbackDurationUs)
        assertEquals(4 * second, plan.untilUs)
        assertEquals(
            listOf(SlowRegion(1_500_000L, 2 * second, 4.0), SlowRegion(2 * second, 4 * second, 1.0)),
            plan.stretches()
        )
    }

    @Test
    fun clipWithoutCutRunsToItsEnd() {
        val plan = SpeedPlan(listOf(SlowRegion(1 * second, 2 * second, 2.0)), 5 * second, 0L, 0L)
        assertEquals(0L, plan.startUs)
        assertEquals(5 * second, plan.endUs)
        assertEquals(Long.MAX_VALUE, plan.untilUs)
        // A last picture a little past the stated length still gets a later time than the one before it.
        assertEquals(6 * second + 20_000L, plan.playbackUs(5 * second + 20_000L))
        assertEquals(
            listOf(SlowRegion(0L, second, 1.0), SlowRegion(second, 2 * second, 2.0), SlowRegion(2 * second, 5 * second, 1.0)),
            plan.stretches()
        )
        // An end at or past the last picture is no cut either.
        assertEquals(Long.MAX_VALUE, SpeedPlan(emptyList(), 5 * second, 0L, 5 * second).untilUs)
    }

    @Test
    fun cutsKeepAMinimumLengthAndStayInTheRecording() {
        assertEquals(0L, ClipCut.start(-second, 5 * second))
        assertEquals(5 * second - SpeedPlan.MIN_CLIP_US, ClipCut.start(9 * second, 5 * second))
        assertEquals(5 * second, ClipCut.end(9 * second, second, 5 * second))
        assertEquals(second + SpeedPlan.MIN_CLIP_US, ClipCut.end(0L, second, 5 * second))
    }

    @Test
    fun stepsOnOfferLeaveEnoughRealPictures() {
        assertEquals(listOf(2, 4, 8, 16), SpeedPlan.factorsFor(240))
        assertEquals(listOf(2, 4, 8), SpeedPlan.factorsFor(120))
        assertEquals(listOf(2, 4), SpeedPlan.factorsFor(60))
        assertEquals(listOf(2), SpeedPlan.factorsFor(30))
        assertEquals(listOf(2), SpeedPlan.factorsFor(24))
    }

    @Test
    fun regionCanAlsoBeATimeLapse() {
        assertEquals(listOf(2.0, 4.0, 8.0, 16.0, 0.5, 0.25), SpeedPlan.speedsFor(240))
        assertEquals(listOf(2.0, 0.5, 0.25), SpeedPlan.speedsFor(30))

        // Two seconds of recording at twice the speed take one second.
        val plan = SpeedPlan(listOf(SlowRegion(1 * second, 3 * second, 0.5)), 5 * second)
        assertTrue(plan.regions.single().isTimeLapse)
        assertEquals(1 * second, plan.playbackUs(1 * second))
        assertEquals(1_500_000L, plan.playbackUs(2 * second))
        assertEquals(2 * second, plan.playbackUs(3 * second))
        assertEquals(4 * second, plan.playbackDurationUs)
        assertEquals(
            listOf(SlowRegion(0L, 1 * second, 1.0), SlowRegion(1 * second, 3 * second, 0.5), SlowRegion(3 * second, 5 * second, 1.0)),
            plan.stretches()
        )

        // Slow motion and time lapse side by side, and a cut inside the time lapse.
        val mixed = SpeedPlan(
            listOf(SlowRegion(0L, 1 * second, 4.0), SlowRegion(1 * second, 5 * second, 0.25)),
            5 * second, trimStartUs = 0L, trimEndUs = 3 * second
        )
        assertEquals(4 * second, mixed.playbackUs(1 * second))
        assertEquals(4_500_000L, mixed.playbackDurationUs)
    }

    @Test
    fun regionsThatChangeNothingOrRaceAreDropped() {
        val plan = SpeedPlan(
            listOf(
                SlowRegion(0L, 1 * second, 1.0),
                SlowRegion(1 * second, 2 * second, 0.1),
                SlowRegion(2 * second, 3 * second, 0.25),
                SlowRegion(3 * second, 4 * second, 0.0)
            ),
            5 * second
        )
        assertEquals(listOf(SlowRegion(2 * second, 3 * second, 0.25)), plan.regions)
    }

    @Test
    fun frameRateOfTheResultIsPartOfTheEdit() {
        val recorded = ClipNotes(recordFps = 240, regions = listOf(SlowRegion(second, 2 * second, 4.0)))
        // Nothing chosen: as many pictures as recorded, but not more than a screen shows.
        assertEquals(60, recorded.resultFps)
        assertEquals(30, ClipNotes(recordFps = 30).resultFps)
        assertEquals(24, recorded.copy(playbackFps = 24).resultFps)
        // Notes without a frame rate read like the ones older versions wrote, so their clips stay up to date.
        assertEquals("0-0|1000000-2000000x4.0", recorded.edit)
        assertEquals("0-0|1000000-2000000x4.0@30", recorded.copy(playbackFps = 30).edit)
        val made = recorded.copy(result = "a.mp4", rendered = recorded.edit)
        assertTrue(made.resultIsCurrent)
        assertFalse(made.copy(playbackFps = 30).resultIsCurrent)
        // When it was recorded does not change the clip.
        assertTrue(made.copy(recordedAtMs = 5L).resultIsCurrent)
    }

    @Test
    fun newRegionGoesAroundThePlayhead() {
        val added = SpeedRegions.add(emptyList(), 5 * second, 2 * second, second, 4.0)
        assertEquals(listOf(SlowRegion(1_500_000L, 2_500_000L, 4.0)), added)
    }

    @Test
    fun newRegionMakesWayForNeighboursAndTheEnds() {
        // At the very start and the very end it is moved into the clip.
        assertEquals(listOf(SlowRegion(0L, second, 2.0)), SpeedRegions.add(emptyList(), 5 * second, 0L, second, 2.0))
        assertEquals(listOf(SlowRegion(4 * second, 5 * second, 2.0)), SpeedRegions.add(emptyList(), 5 * second, 5 * second, second, 2.0))

        val existing = listOf(SlowRegion(second, 2 * second, 4.0), SlowRegion(2_400_000L, 3 * second, 4.0))
        // In the gap of 0.4 s between two regions there is only room for that much.
        assertEquals(SlowRegion(2 * second, 2_400_000L, 2.0), SpeedRegions.add(existing, 5 * second, 2_200_000L, second, 2.0)!![1])
        // On a region nothing is added, and neither into a gap that is too small.
        assertNull(SpeedRegions.add(existing, 5 * second, 1_500_000L, second, 2.0))
        val tight = listOf(SlowRegion(second, 2 * second, 4.0), SlowRegion(2_050_000L, 3 * second, 4.0))
        assertNull(SpeedRegions.add(tight, 5 * second, 2_020_000L, second, 2.0))
    }

    @Test
    fun handlesStopAtNeighboursAndKeepAMinimumLength() {
        val regions = listOf(SlowRegion(second, 2 * second, 4.0), SlowRegion(3 * second, 4 * second, 8.0))
        assertEquals(2 * second, SpeedRegions.moveStart(regions, 1, 0L)[1].startUs)
        assertEquals(4 * second - SpeedPlan.MIN_REGION_US, SpeedRegions.moveStart(regions, 1, 9 * second)[1].startUs)
        assertEquals(0L, SpeedRegions.moveStart(regions, 0, -second)[0].startUs)
        assertEquals(3 * second, SpeedRegions.moveEnd(regions, 5 * second, 0, 9 * second)[0].endUs)
        assertEquals(second + SpeedPlan.MIN_REGION_US, SpeedRegions.moveEnd(regions, 5 * second, 0, 0L)[0].endUs)
        assertEquals(5 * second, SpeedRegions.moveEnd(regions, 5 * second, 1, 9 * second)[1].endUs)
    }

    @Test
    fun factorAndRemoveOnlyTouchTheirRegion() {
        val regions = listOf(SlowRegion(second, 2 * second, 4.0), SlowRegion(3 * second, 4 * second, 8.0))
        assertEquals(listOf(SlowRegion(second, 2 * second, 2.0), regions[1]), SpeedRegions.setFactor(regions, 0, 2.0))
        assertEquals(listOf(regions[1]), SpeedRegions.remove(regions, 0))
    }

    @Test
    fun pacerThinsOutRealTimeAndLetsSlowMotionPass() {
        // 240 fps at its own speed, meant for 60 pictures per second: every fourth one stays.
        val realTime = FramePacer(second / 60)
        assertEquals(60, (0 until 240).count { realTime.keep(it * second / 240) })
        // The same recording four times slower: the pictures are 1/60 s apart, all of them stay.
        val slow = FramePacer(second / 60)
        assertEquals(240, (0 until 240).count { slow.keep(it * second / 60) })
        // 30 fps is below the limit anyway.
        val low = FramePacer(second / 60)
        assertEquals(30, (0 until 30).count { low.keep(it * second / 30) })
    }

    @Test
    fun pacerToleratesJitter() {
        val pacer = FramePacer(second / 60)
        // Nominally 60 fps, each picture up to a millisecond early or late.
        val times = (0 until 60).map { it * second / 60 + if (it % 2 == 0) 1_000L else -1_000L }
        assertEquals(60, times.count { pacer.keep(it) })
    }
}

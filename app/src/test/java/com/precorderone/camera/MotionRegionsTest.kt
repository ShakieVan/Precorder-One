package com.precorderone.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Where a clip is worth slowing down, on curves that are made up: what moves in them is known, so what has to be
 * found is known too.
 */
class MotionRegionsTest {
    private val second = 1_000_000L

    /** Time between two looks, as [MotionFinder] takes them. */
    private val step = 33_333L

    /** How far the edge of a region may lie from where the event starts or ends: evening out moves it by a look. */
    private val slack = 70_000L
    private val pad = 250_000L

    /** A stretch of the clip in which [level] moves, from [fromUs] until [untilUs] (not included). */
    private class Event(val fromUs: Long, val untilUs: Long, val level: Float)

    /**
     * The curve of a clip of [durationUs] looked at 30 times per second: [usual] moves all the time, give or take
     * [noise], and in each of [events] what the event says.
     */
    private fun curve(durationUs: Long, usual: Float, noise: Float, vararg events: Event): MotionCurve =
        curve(durationUs) { timeUs, random ->
            val level = events.firstOrNull { timeUs >= it.fromUs && timeUs < it.untilUs }?.level ?: usual
            level + (random.nextFloat() * 2f - 1f) * noise
        }

    private fun curve(durationUs: Long, motion: (Long, Random) -> Float): MotionCurve {
        // The same noise every time: a test that fails must fail again.
        val random = Random(7)
        val count = (durationUs / step).toInt()
        // A value belongs to the time between two looks.
        val times = LongArray(count) { step / 2 + it * step }
        return MotionCurve(times, FloatArray(count) { motion(times[it], random).coerceAtLeast(0f) })
    }

    private fun suggest(curve: MotionCurve, durationUs: Long, factor: Double = 4.0): List<SlowRegion> {
        val regions = MotionRegions.suggest(curve, durationUs, factor)
        // What is suggested must be what the editor keeps: in order, apart, long enough and inside the clip.
        assertEquals(regions, SpeedPlan(regions, durationUs).regions)
        return regions
    }

    private fun assertNear(expectedUs: Long, actualUs: Long) =
        assertTrue("expected about $expectedUs us but was $actualUs us", abs(expectedUs - actualUs) <= slack)

    @Test
    fun oneEventInTheMiddleBecomesOneRegionWithRoomAroundIt() {
        val duration = 6 * second
        val regions = suggest(curve(duration, 1f, 0.03f, Event(2_500_000L, 3_000_000L, 6f)), duration, factor = 8.0)
        assertEquals(1, regions.size)
        assertNear(2_500_000L - pad, regions[0].startUs)
        assertNear(3_000_000L + pad, regions[0].endUs)
        assertEquals(8.0, regions[0].factor, 0.0)
    }

    @Test
    fun twoEventsBecomeTwoRegionsInOrder() {
        val duration = 6 * second
        // The second is half as strong as the first, and still an event.
        val regions = suggest(
            curve(duration, 1f, 0.03f, Event(4_000_000L, 4_400_000L, 4f), Event(1_000_000L, 1_300_000L, 8f)),
            duration
        )
        assertEquals(2, regions.size)
        assertNear(1_000_000L - pad, regions[0].startUs)
        assertNear(1_300_000L + pad, regions[0].endUs)
        assertNear(4_000_000L - pad, regions[1].startUs)
        assertNear(4_400_000L + pad, regions[1].endUs)
    }

    @Test
    fun aLittleMoreBesideAStrongEventIsLeftOut() {
        val duration = 6 * second
        // Twice the usual level, but next to an impact of ten times that it is no event.
        val regions = suggest(
            curve(duration, 1f, 0.03f, Event(1_000_000L, 1_300_000L, 10f), Event(4_000_000L, 4_400_000L, 2f)),
            duration
        )
        assertEquals(1, regions.size)
        assertNear(1_000_000L - pad, regions[0].startUs)
    }

    @Test
    fun eventsAtTheVeryStartAndEndStayInsideTheClip() {
        val duration = 5 * second
        val regions = suggest(
            curve(duration, 0.5f, 0.02f, Event(0L, 300_000L, 5f), Event(duration - 300_000L, duration, 5f)),
            duration
        )
        assertEquals(2, regions.size)
        assertEquals(0L, regions[0].startUs)
        assertNear(300_000L + pad, regions[0].endUs)
        assertNear(duration - 300_000L - pad, regions[1].startUs)
        assertEquals(duration, regions[1].endUs)
    }

    @Test
    fun movementThatIsTheSameAllTheTimeGivesNothing() {
        val duration = 6 * second
        // A conveyor that runs: a lot moves, but never more than usual.
        assertEquals(emptyList<SlowRegion>(), suggest(curve(duration, 5f, 0.5f), duration))
    }

    @Test
    fun aStillClipGivesNothing() {
        val duration = 6 * second
        assertEquals(emptyList<SlowRegion>(), suggest(curve(duration, 0.8f, 0.02f), duration))
        // Not a single step of brightness changes: there is no scatter to measure a peak by.
        assertEquals(emptyList<SlowRegion>(), suggest(curve(duration, 0f, 0f), duration))
        // Noise that is far stronger than its usual level wavers, as in a dark hall.
        assertEquals(emptyList<SlowRegion>(), suggest(curve(duration, 3f, 0.4f), duration))
    }

    @Test
    fun aSlowDriftGivesNothing() {
        val duration = 6 * second
        // More and more moves, a little at a time: there is no moment that stands out.
        val rising = curve(duration) { timeUs, random -> 1f + 2f * timeUs / duration + (random.nextFloat() - 0.5f) * 0.05f }
        assertEquals(emptyList<SlowRegion>(), suggest(rising, duration))
        val falling = curve(duration) { timeUs, random -> 4f - 3.5f * timeUs / duration + (random.nextFloat() - 0.5f) * 0.05f }
        assertEquals(emptyList<SlowRegion>(), suggest(falling, duration))
    }

    @Test
    fun aMachineThatGoesRoundAndRoundGivesNothing() {
        val duration = 6 * second
        val swinging = curve(duration) { timeUs, _ -> 2f + 1.5f * sin(2 * PI * timeUs / 700_000.0).toFloat() }
        assertEquals(emptyList<SlowRegion>(), suggest(swinging, duration))
    }

    @Test
    fun aLoneJumpIsNoEventButTwoInARowAre() {
        val duration = 6 * second
        // One look far off between two ordinary ones: a dropped picture, or a picture the video draws afresh.
        val alone = curve(duration, 1f, 0.03f, Event(3_000_000L, 3_000_000L + step, 30f))
        assertEquals(1, alone.motion.count { it > 10f })
        assertEquals(emptyList<SlowRegion>(), suggest(alone, duration))
        // The same at the first and at the last look.
        assertEquals(emptyList<SlowRegion>(), suggest(curve(duration, 1f, 0.03f, Event(0L, step, 30f)), duration))
        assertEquals(emptyList<SlowRegion>(), suggest(curve(duration, 1f, 0.03f, Event(duration - step, duration, 30f)), duration))

        // Something that moves shows in the next look too, however short it is.
        val twice = curve(duration, 1f, 0.03f, Event(3_000_000L, 3_000_000L + 2 * step, 30f))
        assertEquals(2, twice.motion.count { it > 10f })
        val regions = suggest(twice, duration)
        assertEquals(1, regions.size)
        assertTrue(regions[0].startUs < 3_000_000L && regions[0].endUs > 3_000_000L + 2 * step)
    }

    @Test
    fun eventsCloseToEachOtherBecomeOneRegion() {
        val duration = 6 * second
        // 0.6 s apart: with the room around each of them nothing is left in between.
        val regions = suggest(
            curve(duration, 1f, 0.03f, Event(2_000_000L, 2_300_000L, 6f), Event(2_900_000L, 3_200_000L, 6f)),
            duration
        )
        assertEquals(1, regions.size)
        assertNear(2_000_000L - pad, regions[0].startUs)
        assertNear(3_200_000L + pad, regions[0].endUs)
    }

    @Test
    fun ofManyEventsTheThreeStrongestStay() {
        val duration = 10 * second
        val regions = suggest(
            curve(
                duration, 1f, 0.03f,
                Event(1_000_000L, 1_200_000L, 5f),
                Event(3_000_000L, 3_200_000L, 9f),
                Event(5_000_000L, 5_200_000L, 4f),
                Event(7_000_000L, 7_200_000L, 8f),
                Event(9_000_000L, 9_200_000L, 6f)
            ),
            duration
        )
        assertEquals(3, regions.size)
        assertNear(3_000_000L - pad, regions[0].startUs)
        assertNear(7_000_000L - pad, regions[1].startUs)
        assertNear(9_000_000L - pad, regions[2].startUs)
    }

    @Test
    fun eventsAllOverTheClipGiveNothing() {
        val duration = 6 * second
        // Something happens every 0.9 s: with the room around each, the whole clip would run in slow motion.
        val events = (0 until 6).map { Event(300_000L + it * 900_000L, 500_000L + it * 900_000L, 6f) }.toTypedArray()
        assertEquals(emptyList<SlowRegion>(), suggest(curve(duration, 1f, 0.03f, *events), duration))
    }

    @Test
    fun whatCannotBeJudgedGivesNothing() {
        val duration = 6 * second
        val event = curve(duration, 1f, 0.03f, Event(2_500_000L, 3_000_000L, 6f))
        // No slow motion asked for.
        assertEquals(emptyList<SlowRegion>(), suggest(event, duration, factor = 1.0))
        // A clip of a third of a second has no rest to stand out from.
        val short = 300_000L
        assertEquals(emptyList<SlowRegion>(), suggest(curve(short, 1f, 0.03f, Event(100_000L, 200_000L, 6f)), short))
        assertEquals(emptyList<SlowRegion>(), suggest(MotionCurve(LongArray(0), FloatArray(0)), duration))
        assertEquals(emptyList<SlowRegion>(), suggest(event, 0L))
    }

    // --- Two looks side by side ---

    private val columns = 48
    private val rows = 27

    /** A picture with something to see in every cell, between dark and bright. */
    private fun scene(): FloatArray = FloatArray(columns * rows) { 60f + (it % columns * 7 + it / columns * 13) % 11 * 12f }

    /** [grid] with a bright thing of four by four cells whose top left corner is at [column], [row]. */
    private fun withThing(grid: FloatArray, column: Int, row: Int): FloatArray = grid.copyOf().also {
        for (down in 0 until 4) for (across in 0 until 4) it[(row + down) * columns + column + across] = 220f
    }

    private fun change(before: FloatArray, after: FloatArray) = MotionGrid.change(before, after, columns, rows)

    @Test
    fun thePictureThatStaysTheSameDoesNotMove() {
        assertEquals(0f, change(scene(), scene()), 0f)
    }

    @Test
    fun lightThatGetsBrighterOrDarkerIsNoMovement() {
        val scene = scene()
        assertEquals(0f, change(scene, FloatArray(scene.size) { scene[it] * 1.25f }), 0.01f)
        assertEquals(0f, change(scene, FloatArray(scene.size) { scene[it] * 0.7f }), 0.01f)
        // Bands that wander through the picture: every row has its own light, as under lamps at 240 pictures per second.
        val banded = FloatArray(scene.size) { scene[it] * (1f + 0.2f * sin(it / columns * 0.5f)) }
        assertEquals(0f, change(scene, banded), 0.01f)
        assertEquals(0f, change(banded, scene), 0.01f)
    }

    @Test
    fun aThingThatMovesIsSeenAlsoWhileTheLightChanges() {
        val before = withThing(scene(), 10, 10)
        val after = withThing(scene(), 12, 10)
        val steady = change(before, after)
        // Eight cells are left, eight are entered, each about a hundred steps off: 16 * 100 / 1296.
        assertTrue("moved $steady", steady > 0.8f)
        val flickering = change(before, FloatArray(after.size) { after[it] * 1.25f })
        assertTrue("moved $flickering under changing light", flickering > 0.8f && flickering < steady * 1.6f)
        // A thing that stands still under changing light does not move.
        assertEquals(0f, change(before, FloatArray(before.size) { before[it] * 1.25f }), 0.01f)
    }

    @Test
    fun aLampInThePictureStaysWhiteWhenTheLightChanges() {
        val before = scene()
        // A burnt-out patch: it shows 255 whatever the light does.
        for (row in 2 until 8) for (column in 20 until 30) before[row * columns + column] = 255f
        val darker = FloatArray(before.size) { if (before[it] == 255f) 255f else before[it] * 0.8f }
        assertEquals(0f, change(before, darker), 0.01f)
        assertEquals(0f, change(darker, before), 0.01f)
    }

    /**
     * Looks at a scene for six seconds, thirty times per second, as a phone would see it in a hall: every cell with
     * noise, and lamps that flicker in bands through the picture. With [thing] something of four by four cells
     * crosses the picture from 2.5 s until 3.0 s, a cell per look.
     */
    private fun watched(thing: Boolean): MotionCurve {
        val random = Random(11)
        val scene = scene()
        val looks = 180
        fun look(index: Int): FloatArray {
            val moving = thing && index in 75..90
            val picture = if (moving) withThing(scene, 5 + (index - 75), 10) else scene
            return FloatArray(picture.size) {
                val light = 1f + 0.15f * sin(index * 2.1f + it / columns * 0.4f)
                (picture[it] + random.nextGaussian().toFloat() * 0.4f) * light
            }
        }
        var before = look(0)
        val times = LongArray(looks - 1) { step / 2 + it * step }
        val motion = FloatArray(looks - 1) {
            val now = look(it + 1)
            change(before, now).also { before = now }
        }
        return MotionCurve(times, motion)
    }

    @Test
    fun aThingThatCrossesTheSceneIsFoundUnderFlickeringLamps() {
        val duration = 6 * second
        val regions = suggest(watched(thing = true), duration)
        assertEquals(1, regions.size)
        // The thing comes into the picture just before 2.5 s and has left it just after 3.0 s.
        assertTrue("starts at ${regions[0].startUs}", regions[0].startUs in 2_100_000L..2_300_000L)
        assertTrue("ends at ${regions[0].endUs}", regions[0].endUs in 3_200_000L..3_400_000L)
        // The same hall with nothing going on.
        assertEquals(emptyList<SlowRegion>(), suggest(watched(thing = false), duration))
    }

    @Test
    fun aRowInTheDarkIsTakenAsItIs() {
        val before = FloatArray(columns * rows) { 5f }
        val after = FloatArray(columns * rows) { 5f }
        // Something bright comes into the dark: there is no light to compare it with, and it counts in full.
        for (column in 0 until 4) after[10 * columns + column] = 105f
        assertEquals(4 * 100f / (columns * rows), change(before, after), 0.001f)
    }
}

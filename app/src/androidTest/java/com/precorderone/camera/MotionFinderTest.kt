package com.precorderone.camera

import android.media.Image
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile

/**
 * Movement has to be found where it is, with the phone's own decoder. The clips here show a scene that stands still,
 * through which a bright block passes in a known stretch of time.
 */
@RunWith(AndroidJUnit4::class)
class MotionFinderTest {
    /**
     * Five seconds at 30 pictures per second. With [moves] the block stands at the left until [MOVE_FROM_US], crosses
     * the picture until [MOVE_UNTIL_US] and stands at the right from then on; without, it never leaves its place.
     * [light] is the brightness of picture [index] as a factor: lamps that flicker change it from one picture to the
     * next.
     */
    private fun clip(moves: Boolean = true, light: (Int) -> Double = { 1.0 }): File {
        val ring = ExportTestSupport.ring(16 * 1024 * 1024, retentionUs = 60_000_000L)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            // Plenty for a picture this small: what the encoder changes on its own must stay small beside the block.
            setInteger(MediaFormat.KEY_BIT_RATE, 8_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val videoFormat = ExportTestSupport.encode(MediaFormat.MIMETYPE_VIDEO_AVC, format, ring, FRAMES, { it * 1_000_000L / FPS }) { codec, inIndex, index ->
            draw(codec.getInputImage(inIndex)!!, if (moves) blockLeft(index) else BLOCK_START, light(index))
            WIDTH * HEIGHT * 3 / 2
        }
        val file = File(ExportTestSupport.context.cacheDir, "motion_test_${System.nanoTime()}.mp4")
        ring.beginRead()!!.use { lease ->
            RandomAccessFile(file, "rw").use {
                ClipMuxer.write(lease, ClipMuxer.framesToExport(lease)!!, videoFormat, it.fd, 0, 1.0, null)
            }
        }
        ring.close()
        return file
    }

    /** Where the left edge of the block is in picture [index]. */
    private fun blockLeft(index: Int): Int {
        val first = (MOVE_FROM_US * FPS / 1_000_000L).toInt()
        val last = (MOVE_UNTIL_US * FPS / 1_000_000L).toInt()
        return BLOCK_START + (index.coerceIn(first, last) - first) * BLOCK_STEP
    }

    /** Squares and a slope of grey that never change, and the block on top at [left]; grey in the colour planes. */
    private fun draw(image: Image, left: Int, light: Double) {
        val luma = image.planes[0]
        for (row in 0 until image.height) {
            for (col in 0 until image.width) {
                val block = row in BLOCK_TOP until BLOCK_TOP + BLOCK_SIZE && col in left until left + BLOCK_SIZE
                val value = if (block) 200 else 60 + (col / 16 + row / 16) % 2 * 40 + col * 40 / image.width
                luma.buffer.put(row * luma.rowStride + col * luma.pixelStride, (value * light).toInt().coerceIn(0, 255).toByte())
            }
        }
        for (planeIndex in 1..2) {
            val plane = image.planes[planeIndex]
            for (row in 0 until image.height / 2) {
                for (col in 0 until image.width / 2) {
                    plane.buffer.put(row * plane.rowStride + col * plane.pixelStride, 128.toByte())
                }
            }
        }
    }

    /** The curve of [clip], also written to the log: on a phone where a test fails it shows by how much. */
    private fun curveOf(clip: File, name: String): MotionCurve {
        val startMs = SystemClock.elapsedRealtime()
        var lastProgress = 0f
        val curve = MotionFinder.curve(ClipSource.of(clip), onProgress = {
            assertTrue("progress went back from $lastProgress to $it", it >= lastProgress)
            lastProgress = it
        })
        assertNotNull("no curve for $name", curve)
        Log.i(TAG, "$name: ${curve!!.motion.size} values in ${SystemClock.elapsedRealtime() - startMs} ms")
        Log.i(TAG, "$name: " + curve.motion.indices.joinToString(" ") { "${curve.timesUs[it] / 1000}:${"%.2f".format(curve.motion[it])}" })
        assertEquals("progress at the end", 1f, lastProgress, 0f)
        return curve
    }

    private fun median(values: List<Float>): Float = values.sorted()[values.size / 2]

    /**
     * The curve is at least [times] as high while the block moves as while it stands, and [MotionRegions] puts a
     * region over that stretch only.
     */
    private fun assertMovementFound(curve: MotionCurve, name: String, times: Float) {
        // One value per pair of pictures, each in the middle between the two. (An encoder may leave a picture out.)
        assertTrue("${curve.motion.size} values ($name)", curve.motion.size in FRAMES - 4 until FRAMES)
        assertEquals("first time ($name)", 500_000.0 / FPS, curve.timesUs.first().toDouble(), 2_000.0)
        assertTrue("times in order ($name)", (1 until curve.timesUs.size).all { curve.timesUs[it] > curve.timesUs[it - 1] })

        val moving = curve.motion.indices.filter { curve.timesUs[it] in MOVE_FROM_US + EDGE_US..MOVE_UNTIL_US - EDGE_US }.map { curve.motion[it] }
        val still = curve.motion.indices.filter { curve.timesUs[it] < MOVE_FROM_US - EDGE_US || curve.timesUs[it] > MOVE_UNTIL_US + EDGE_US }.map { curve.motion[it] }
        val movingLevel = median(moving)
        val stillLevel = median(still)
        Log.i(TAG, "$name: moving $movingLevel, still $stillLevel")
        // The block leaves and enters 16 x 120 pixels per picture, each 60 to 140 steps off: about 1.5 on average.
        assertTrue("moving $movingLevel ($name)", movingLevel > 0.7f)
        assertTrue("moving $movingLevel, still $stillLevel ($name)", movingLevel > times * stillLevel)

        val regions = MotionRegions.suggest(curve, CLIP_US, 4.0)
        Log.i(TAG, "$name: regions $regions")
        assertEquals("regions $regions ($name)", 1, regions.size)
        val region = regions.single()
        assertTrue("region $region ($name)", region.startUs in MOVE_FROM_US - 400_000L..MOVE_FROM_US)
        assertTrue("region $region ($name)", region.endUs in MOVE_UNTIL_US..MOVE_UNTIL_US + 400_000L)
        assertEquals(regions, SpeedPlan(regions, CLIP_US).regions)
    }

    @Test
    fun movementIsFoundWhereItIs() {
        val clip = clip()
        try {
            assertMovementFound(curveOf(clip, "steady light"), "steady light", times = 4f)
        } finally {
            clip.delete()
        }
    }

    @Test
    fun lightThatFlickersIsNoMovement() {
        // Darker, as recorded, brighter, picture after picture: every look sees another light. The encoder has to
        // write every picture anew, so more of its own doing is left in the curve than under steady light.
        val clip = clip { index -> 0.8 + 0.2 * (index % 3) }
        try {
            assertMovementFound(curveOf(clip, "flickering light"), "flickering light", times = 2f)
        } finally {
            clip.delete()
        }
    }

    @Test
    fun clipInWhichNothingMovesGetsNoRegion() {
        for ((name, light) in listOf<Pair<String, (Int) -> Double>>("still" to { _ -> 1.0 }, "still, flickering" to { index -> 0.8 + 0.2 * (index % 3) })) {
            val clip = clip(moves = false, light = light)
            try {
                val regions = MotionRegions.suggest(curveOf(clip, name), CLIP_US, 4.0)
                assertEquals("regions ($name)", emptyList<SlowRegion>(), regions)
            } finally {
                clip.delete()
            }
        }
    }

    @Test
    fun stoppingGivesNoCurve() {
        val clip = clip()
        try {
            assertNull(MotionFinder.curve(ClipSource.of(clip), cancelled = { true }))
            // Stopped on the way: after the tenth picture.
            var pictures = 0
            assertNull(MotionFinder.curve(ClipSource.of(clip), cancelled = { ++pictures > 10 }))
        } finally {
            clip.delete()
        }
    }

    @Test
    fun whatIsNoVideoGivesNoCurve() {
        val file = File(ExportTestSupport.context.cacheDir, "motion_test_${System.nanoTime()}.mp4").apply { writeText("no video") }
        try {
            assertNull(MotionFinder.curve(ClipSource.of(file)))
        } finally {
            file.delete()
        }
    }

    private companion object {
        const val TAG = "MotionFinderTest"
        const val WIDTH = 640
        const val HEIGHT = 360
        const val FPS = 30
        const val FRAMES = 150
        const val CLIP_US = FRAMES * 1_000_000L / FPS
        const val MOVE_FROM_US = 2_000_000L
        const val MOVE_UNTIL_US = 3_000_000L

        /** Right at the start and the end of the movement a value may belong to either side. */
        const val EDGE_US = 100_000L
        const val BLOCK_SIZE = 120
        const val BLOCK_TOP = 120
        const val BLOCK_START = 20
        const val BLOCK_STEP = 16
    }
}

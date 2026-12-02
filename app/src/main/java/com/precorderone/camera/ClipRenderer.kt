package com.precorderone.camera

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import java.io.File
import java.io.RandomAccessFile

/**
 * Makes a finished clip anew from its original: slow motion in the regions the editor set, the label only there and
 * the timecode all the way through.
 */
internal object ClipRenderer {
    private const val TAG = "ClipRenderer"
    private const val MIN_BIT_RATE = 4_000_000L
    private const val MAX_BIT_RATE = 80_000_000L

    /** More pictures per second than this make many players stumble; the finished clip never has more. */
    const val MAX_PLAYBACK_FPS = 60

    /** [timecode]: its corner, null for none. [labelOf]: the text for a slow-motion factor, null for no labels. */
    class Overlay(val timecode: Corner?, val labelOf: ((Double) -> String)?)

    /**
     * Renders [original] with [regions] and replaces the clip at [target] with the result. The new clip is made in a
     * file of its own first, so a failure leaves the old one as it was. Returns false on failure.
     */
    fun render(
        context: Context,
        name: String,
        target: Uri,
        original: File,
        recordFps: Int,
        regions: List<SlowRegion>,
        overlay: Overlay,
        onProgress: (Float) -> Unit = {}
    ): Boolean {
        val temp = ClipStore.newTemp(context)
        try {
            val source = describe(original)
            val plan = SpeedPlan(regions, source.durationUs)
            val playbackFps = recordFps.coerceIn(1, MAX_PLAYBACK_FPS)
            // Bits per picture as recorded plus a reserve, so that encoding a second time costs no visible quality.
            val recordedBitRate = original.length() * 8_000_000L / source.durationUs.coerceAtLeast(1L)
            val bitRate = (recordedBitRate * playbackFps / recordFps.coerceAtLeast(1) * 13 / 10)
                .coerceIn(MIN_BIT_RATE, MAX_BIT_RATE).toInt()
            val burnPlan = BurnPlan.regions(plan, overlay.timecode, 1_000_000L / playbackFps, overlay.labelOf)
            RandomAccessFile(temp, "rw").use { file ->
                TimecodeBurner.burn(original, file.fd, source.rotation, burnPlan, playbackFps, bitRate, onProgress)
            }
            val out = context.contentResolver.openOutputStream(target, "wt") ?: error("Clip cannot be written")
            out.use { stream -> temp.inputStream().use { it.copyTo(stream) } }
            ClipStore.saveMeta(context, name, ClipMeta(recordFps, plan.regions))
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Rendering $name failed", e)
            return false
        } finally {
            temp.delete()
        }
    }

    class Source(val durationUs: Long, val rotation: Int, val width: Int, val height: Int)

    /** Length, turn and size of the video in [file]. */
    fun describe(file: File): Source {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val index = TimecodeBurner.trackIndex(extractor, "video/")
            check(index >= 0) { "No video track" }
            val format = extractor.getTrackFormat(index)
            return Source(
                durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L,
                rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0,
                width = format.getInteger(MediaFormat.KEY_WIDTH),
                height = format.getInteger(MediaFormat.KEY_HEIGHT)
            )
        } finally {
            extractor.release()
        }
    }
}

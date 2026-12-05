package com.precorderone.camera

import android.content.Context
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import com.precorderone.audio.SlowSound
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * Makes the finished clip of an original: slow motion or time lapse in the regions the editor set, cut where it was
 * cut, the label only in the regions and the timecode all the way through. The original itself stays as it is.
 */
internal object ClipRenderer {
    private const val TAG = "ClipRenderer"
    private const val MIN_BIT_RATE = 4_000_000L
    private const val MAX_BIT_RATE = 80_000_000L

    /** [timecode]: its corner, null for none. [labelOf]: the text for a slow-motion factor, null for no labels. */
    class Overlay(val timecode: Corner?, val labelOf: ((Double) -> String)?)

    /** The finished clip at [uri] called [name], and the [notes] its original now carries. */
    class Result(val uri: Uri, val name: String, val notes: ClipNotes)

    /**
     * Makes the finished clip of the original at [original] called [originalName] as [notes] say, as the file
     * [resultName] (null: the clip made from this original before, or the name of the original without its
     * "_Original"). A finished clip of that name is replaced; otherwise the clip becomes a new file beside the
     * original ([outputFolderUri]: the folder picked in the settings, if any). The clip is made in a file of its own
     * first, so a failure leaves an old one as it was.
     *
     * [sound]: how the sound is slowed down with the pictures, null for a clip without sound. Afterwards the notes
     * in the original say which clip shows them. Returns null on failure.
     */
    fun render(
        context: Context,
        original: Uri,
        originalName: String,
        notes: ClipNotes,
        outputFolderUri: String?,
        overlay: Overlay,
        sound: SlowSound?,
        resultName: String? = null,
        onProgress: (Float) -> Unit = {}
    ): Result? {
        val temp = ClipStore.newTemp(context)
        var pictures: File? = null
        var pending: SlowSoundTrack.Pending? = null
        try {
            val source = ClipSource.of(context, original)
            val described = describe(source)
            val tidy = notes.tidied(described.durationUs)
            val plan = tidy.plan(described.durationUs)
            val recordFps = tidy.recordFps.coerceAtLeast(1)
            val playbackFps = tidy.resultFps
            // Bits per picture as recorded plus a reserve, so that encoding a second time costs no visible quality.
            val recordedBitRate = source.length() * 8_000_000L / described.durationUs.coerceAtLeast(1L)
            val bitRate = (recordedBitRate * playbackFps.coerceAtMost(recordFps) / recordFps * 13 / 10)
                .coerceIn(MIN_BIT_RATE, MAX_BIT_RATE).toInt()
            val burnPlan = BurnPlan.regions(plan, overlay.timecode, 1_000_000L / playbackFps, overlay.labelOf)

            val withSound = sound != null && described.hasSound
            if (withSound && !SlowSoundTrack.staysAsItIs(plan)) {
                // Sound and pictures at the same time, each into a file of its own; putting the two together is quick.
                val progress = SideBySide(onProgress)
                val making = SlowSoundTrack.inBackground { SlowSoundTrack.forPlan(context, source, plan, sound!!) { progress.first(it) } }
                pending = making
                val burnt = ClipStore.newTemp(context).also { pictures = it }
                RandomAccessFile(burnt, "rw").use { file ->
                    TimecodeBurner.burn(source, file.fd, described.rotation, burnPlan, playbackFps, bitRate, null) { progress.second(it) }
                }
                val made = making.await()
                progress.first(1f)
                RandomAccessFile(temp, "rw").use { file ->
                    ClipMuxer.copy(ClipSource.of(burnt), file.fd, described.rotation, 1.0, made?.source)
                }
            } else {
                val made = if (withSound) SlowSoundTrack.forPlan(context, source, plan, sound!!) else null
                pending = SlowSoundTrack.Pending.of(made)
                RandomAccessFile(temp, "rw").use { file ->
                    TimecodeBurner.burn(source, file.fd, described.rotation, burnPlan, playbackFps, bitRate, made?.source, onProgress)
                }
            }

            val wanted = resultName ?: tidy.result ?: ClipLibrary.resultName(originalName)
            val (uri, name) = replaceResult(context, wanted, outputFolderUri, temp)
                ?: newResult(context, wanted, outputFolderUri, temp)
                ?: error("Clip cannot be written")
            val saved = tidy.copy(result = name, rendered = tidy.edit)
            if (!ClipStore.saveNotes(context, original, originalName, saved)) Log.w(TAG, "Notes of $originalName not saved")
            forgetResult(context, outputFolderUri, name, originalName)
            return Result(uri, name, saved)
        } catch (e: Exception) {
            Log.e(TAG, "Rendering $originalName failed", e)
            return null
        } finally {
            pending?.await()?.discard()
            pictures?.delete()
            temp.delete()
        }
    }

    /**
     * The clip called [resultName] now shows the original [keeper]. Any other original that named it as its finished
     * clip has lost it: its notes say so, or its editor would claim the clip shows an edit it no longer does.
     */
    private fun forgetResult(context: Context, outputFolderUri: String?, resultName: String, keeper: String) {
        runCatching {
            ClipLibrary.list(context, outputFolderUri)
                .filter { it.isOriginal && !it.name.equals(keeper, ignoreCase = true) }
                .forEach { other ->
                    val notes = other.notes ?: return@forEach
                    if (!notes.result.equals(resultName, ignoreCase = true)) return@forEach
                    ClipStore.saveNotes(context, other.uri, other.name, notes.copy(result = null, rendered = null))
                }
        }.onFailure { Log.w(TAG, "Other originals of $resultName not updated", it) }
    }

    /**
     * Puts [temp] in the place of the finished clip called [name]; null if there is no such clip. An original is
     * never written over: its name is not to be had for a finished clip.
     */
    private fun replaceResult(context: Context, name: String, outputFolderUri: String?, temp: File): Pair<Uri, String>? {
        val old = ClipLibrary.list(context, outputFolderUri).firstOrNull { it.name.equals(name, ignoreCase = true) } ?: return null
        check(!old.isOriginal) { "$name is an original" }
        return runCatching {
            val out = context.contentResolver.openOutputStream(old.uri, "wt") ?: error("Clip cannot be opened")
            out.use { stream -> temp.inputStream().use { it.copyTo(stream) } }
            old.uri to old.name
        }.onFailure { Log.w(TAG, "$name cannot be replaced, the clip becomes a new file", it) }.getOrNull()
    }

    private fun newResult(context: Context, wanted: String, outputFolderUri: String?, temp: File): Pair<Uri, String>? {
        val output = ClipOutput.create(context, outputFolderUri, wanted) ?: return null
        try {
            // The stream is not closed: the descriptor belongs to the output.
            temp.inputStream().use { it.copyTo(FileOutputStream(output.fileDescriptor)) }
            output.complete()
        } catch (e: Exception) {
            output.abandon()
            throw e
        }
        // A folder gives a file another name if there already is one of that name.
        return output.uri to (ClipLibrary.nameOf(context, output.uri) ?: wanted)
    }

    class Source(val durationUs: Long, val rotation: Int, val width: Int, val height: Int, val hasSound: Boolean)

    /** Length, turn and size of the video in [source], and whether it has sound. */
    fun describe(source: ClipSource): Source {
        val extractor = source.extractor()
        try {
            val index = TimecodeBurner.trackIndex(extractor, "video/")
            check(index >= 0) { "No video track" }
            val format = extractor.getTrackFormat(index)
            return Source(
                durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L,
                rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0,
                width = format.getInteger(MediaFormat.KEY_WIDTH),
                height = format.getInteger(MediaFormat.KEY_HEIGHT),
                hasSound = TimecodeBurner.trackIndex(extractor, "audio/") >= 0
            )
        } finally {
            extractor.release()
        }
    }
}

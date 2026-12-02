package com.precorderone.camera

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.net.toUri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** What the editor needs to know about an original: the rate it was recorded at and its slow-motion [regions]. */
class ClipMeta(val recordFps: Int, val regions: List<SlowRegion>)

/**
 * The originals of saved clips: every picture as recorded, at the speed it was recorded at. A finished clip in the
 * gallery has its slow motion and its overlay burnt in and cannot be changed any more; from its original the editor
 * makes it anew with other slow-motion regions.
 *
 * Originals live in the app's own folder, out of sight of gallery apps, under the name of their finished clip, each
 * with a small file of notes ([ClipMeta]) beside it. They go when the app is uninstalled.
 */
internal object ClipStore {
    private const val TAG = "ClipStore"
    private const val TEMP_PREFIX = "tmp_"
    private const val STALE_TEMP_MS = 10 * 60_000L

    fun dir(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "originals").apply { mkdirs() }

    /** A file to work in, on the same volume as the originals so it can become one without copying. */
    fun newTemp(context: Context): File {
        val dir = dir(context)
        // Left behind when the app was killed while saving.
        val staleBefore = System.currentTimeMillis() - STALE_TEMP_MS
        dir.listFiles()?.filter { it.name.startsWith(TEMP_PREFIX) && it.lastModified() < staleBefore }?.forEach { it.delete() }
        return File(dir, "$TEMP_PREFIX${System.nanoTime()}.mp4")
    }

    /** The original of the clip called [name], or null if none was kept. */
    fun original(context: Context, name: String): File? = File(dir(context), name).takeIf { it.isFile }

    /** Makes [temp] the original of the clip called [name]. On failure [temp] is deleted. */
    fun adopt(context: Context, temp: File, name: String, meta: ClipMeta): Boolean {
        val target = File(dir(context), name)
        if (!temp.renameTo(target)) {
            // From another volume a file cannot simply be renamed.
            val copied = runCatching { temp.copyTo(target, overwrite = true) }.isSuccess
            temp.delete()
            if (!copied) {
                target.delete()
                return false
            }
        }
        saveMeta(context, name, meta)
        return true
    }

    fun meta(context: Context, name: String): ClipMeta? = runCatching {
        val json = JSONObject(metaFile(context, name).readText())
        val regions = json.optJSONArray("regions") ?: JSONArray()
        ClipMeta(
            recordFps = json.getInt("recordFps"),
            regions = (0 until regions.length()).map { index ->
                val region = regions.getJSONObject(index)
                SlowRegion(region.getLong("startUs"), region.getLong("endUs"), region.getDouble("factor"))
            }
        )
    }.getOrNull()

    fun saveMeta(context: Context, name: String, meta: ClipMeta) {
        val json = JSONObject()
            .put("recordFps", meta.recordFps)
            .put("regions", JSONArray().apply {
                meta.regions.forEach { put(JSONObject().put("startUs", it.startUs).put("endUs", it.endUs).put("factor", it.factor)) }
            })
        runCatching { metaFile(context, name).writeText(json.toString()) }.onFailure { Log.w(TAG, "Notes of $name not saved", it) }
    }

    fun delete(context: Context, name: String) {
        File(dir(context), name).delete()
        metaFile(context, name).delete()
    }

    /** Deletes the oldest originals until all of them together take at most [limitBytes]. */
    fun purge(context: Context, limitBytes: Long) {
        val originals = dir(context).listFiles()
            ?.filter { it.isFile && it.name.endsWith(".mp4") && !it.name.startsWith(TEMP_PREFIX) }
            ?.sortedByDescending { it.lastModified() }
            ?: return
        var total = 0L
        originals.forEach { file ->
            total += file.length()
            if (total > limitBytes) delete(context, file.name)
        }
    }

    private fun metaFile(context: Context, name: String) = File(dir(context), name.substringBeforeLast('.') + ".json")
}

/** A saved clip as the app's gallery lists it. [original] is set when the clip can still be edited. */
class ClipItem(val name: String, val uri: Uri, val durationMs: Long, val original: File?) {
    /** When the clip was saved: its name carries the time. 0 if the name is not one of ours. */
    val savedAtMs: Long get() = name.removePrefix(ClipLibrary.PREFIX).substringBefore('.').toLongOrNull() ?: 0L
}

/** Finds the saved clips: in the default folder through MediaStore, and in a folder picked in the settings. */
internal object ClipLibrary {
    const val PREFIX = "precorder_"
    private const val TAG = "ClipLibrary"

    /** All clips, newest first. [outputFolderUri]: the folder picked in the settings, if any. */
    fun list(context: Context, outputFolderUri: String?): List<ClipItem> {
        val found = LinkedHashMap<String, ClipItem>()
        fun add(name: String, uri: Uri, durationMs: Long) {
            if (name.startsWith(PREFIX) && name.endsWith(".mp4")) {
                found.putIfAbsent(name, ClipItem(name, uri, durationMs, ClipStore.original(context, name)))
            }
        }
        if (!outputFolderUri.isNullOrBlank()) {
            runCatching { listFolder(context, outputFolderUri.toUri(), ::add) }.onFailure { Log.w(TAG, "Folder not readable", it) }
        }
        runCatching { listMediaStore(context, ::add) }.onFailure { Log.w(TAG, "MediaStore not readable", it) }
        return found.values.sortedByDescending { it.name }
    }

    /** Name of the clip behind [uri], as the folder shows it. */
    fun nameOf(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()

    /** Deletes the clip and its original. False if the clip itself could not be deleted. */
    fun delete(context: Context, item: ClipItem): Boolean {
        val deleted = runCatching {
            if (DocumentsContract.isDocumentUri(context, item.uri)) {
                DocumentsContract.deleteDocument(context.contentResolver, item.uri)
            } else {
                context.contentResolver.delete(item.uri, null, null) > 0
            }
        }.getOrDefault(false)
        if (deleted) ClipStore.delete(context, item.name)
        return deleted
    }

    private fun listMediaStore(context: Context, add: (String, Uri, Long) -> Unit) {
        // Without media permissions MediaStore only lists the app's own files: exactly the saved clips.
        context.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.DURATION),
            "${MediaStore.Video.Media.DISPLAY_NAME} LIKE ?",
            arrayOf("$PREFIX%"),
            null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cursor.getLong(0))
                add(cursor.getString(1) ?: continue, uri, cursor.getLong(2))
            }
        }
    }

    private fun listFolder(context: Context, tree: Uri, add: (String, Uri, Long) -> Unit) {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        context.contentResolver.query(
            children,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val uri = DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0))
                // A folder does not tell how long its videos are.
                add(cursor.getString(1) ?: continue, uri, 0L)
            }
        }
    }
}

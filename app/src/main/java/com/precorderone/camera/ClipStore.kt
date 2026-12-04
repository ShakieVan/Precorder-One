package com.precorderone.camera

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.net.toUri
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * The notes of originals, and the app's own folder for files it works in.
 *
 * An original is an ordinary video beside its finished clip, called "…_Original.mp4": every picture as recorded, at
 * the speed it was recorded at, without timecode or label. What makes it an original for this app is the mark at its
 * end ([OriginalTag]), which also holds its [ClipNotes]. Only where a file cannot be written to (a folder on a card
 * that does not allow it) the notes lie in the app's folder under the file's name instead.
 */
internal object ClipStore {
    private const val TAG = "ClipStore"
    private const val TEMP_PREFIX = "tmp_"
    private const val STALE_TEMP_MS = 10 * 60_000L

    fun dir(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "work").apply { mkdirs() }

    /** A file to work in; what the app was killed over is cleared away on the way. */
    fun newTemp(context: Context, extension: String = "mp4"): File {
        val dir = dir(context)
        val staleBefore = System.currentTimeMillis() - STALE_TEMP_MS
        dir.listFiles()?.filter { it.name.startsWith(TEMP_PREFIX) && it.lastModified() < staleBefore }?.forEach { it.delete() }
        return File(dir, "$TEMP_PREFIX${System.nanoTime()}.$extension")
    }

    /** Marks the file behind [descriptor] (open to read and write) as an original with [notes]. */
    fun mark(descriptor: FileDescriptor, notes: ClipNotes): Boolean = runCatching {
        // The channels are not closed: that is up to whoever owns the descriptor.
        OriginalTag.write(FileInputStream(descriptor).channel, FileOutputStream(descriptor).channel, notes.toJson())
    }.onFailure { Log.w(TAG, "Mark not written", it) }.getOrDefault(false)

    /** The notes of the clip at [uri] called [name], or null if it is no original. */
    fun notes(context: Context, uri: Uri, name: String?): ClipNotes? {
        val marked = runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { descriptor ->
                OriginalTag.read(FileInputStream(descriptor.fileDescriptor).channel)
            }
        }.getOrNull()?.let { ClipNotes.fromJson(it) }
        if (marked != null) return marked
        val beside = name?.let { besideFile(context, it) }?.takeIf { it.isFile } ?: return null
        return runCatching { ClipNotes.fromJson(beside.readText()) }.getOrNull()
    }

    /** Saves [notes] into the original at [uri]; in the app's folder if the file does not take them. */
    fun saveNotes(context: Context, uri: Uri, name: String, notes: ClipNotes): Boolean {
        val marked = runCatching {
            context.contentResolver.openFileDescriptor(uri, "rw")?.use { mark(it.fileDescriptor, notes) } ?: false
        }.onFailure { Log.w(TAG, "$name cannot be written to", it) }.getOrDefault(false)
        val beside = besideFile(context, name)
        if (marked) {
            beside.delete()
            return true
        }
        return runCatching {
            beside.parentFile?.mkdirs()
            beside.writeText(notes.toJson())
            true
        }.onFailure { Log.w(TAG, "Notes of $name not saved", it) }.getOrDefault(false)
    }

    /** Clears away what the app kept for the deleted clip called [name]. */
    fun forget(context: Context, name: String) {
        besideFile(context, name).delete()
    }

    private fun besideFile(context: Context, name: String) = File(File(dir(context), "notes"), "$name.json")
}

/** A clip in the folder of the saved clips. With [notes] it is an original, which the editor makes clips from. */
class ClipItem(val name: String, val uri: Uri, val durationMs: Long, val notes: ClipNotes?) {
    val isOriginal: Boolean get() = notes != null

    /** When the clip was saved: its name carries the time. 0 if the name is not one of ours. */
    val savedAtMs: Long get() = name.removePrefix(ClipLibrary.PREFIX).takeWhile { it.isDigit() }.toLongOrNull() ?: 0L
}

/** Finds the saved clips: in the default folder through MediaStore, and in a folder picked in the settings. */
internal object ClipLibrary {
    const val PREFIX = "precorder_"
    const val ORIGINAL_SUFFIX = "_Original"
    private const val TAG = "ClipLibrary"

    private class Entry(val name: String, val uri: Uri, val durationMs: Long, val size: Long, val modified: Long)

    /** Notes once read, until the file changes: reading them means opening every clip. */
    private class Known(val size: Long, val modified: Long, val notes: ClipNotes?)

    private val known = HashMap<String, Known>()

    fun originalName(resultName: String): String = resultName.substringBeforeLast('.') + ORIGINAL_SUFFIX + ".mp4"

    /** The name for the finished clip of the original called [originalName]. */
    fun resultName(originalName: String): String {
        val stem = originalName.substringBeforeLast('.')
        // An original that was renamed still gets a clip beside it that does not take its place.
        return if (stem.endsWith(ORIGINAL_SUFFIX)) stem.removeSuffix(ORIGINAL_SUFFIX) + ".mp4" else stem + "_Zeitlupe.mp4"
    }

    /**
     * All clips, newest first, an original right behind its finished clip. [outputFolderUri]: the folder picked in
     * the settings, if any.
     */
    fun list(context: Context, outputFolderUri: String?): List<ClipItem> {
        val found = LinkedHashMap<String, Entry>()
        fun add(entry: Entry) {
            if (entry.name.endsWith(".mp4", ignoreCase = true)) found.putIfAbsent(entry.name, entry)
        }
        if (!outputFolderUri.isNullOrBlank()) {
            runCatching { listFolder(context, outputFolderUri.toUri(), ::add) }.onFailure { Log.w(TAG, "Folder not readable", it) }
        }
        runCatching { listMediaStore(context, ::add) }.onFailure { Log.w(TAG, "MediaStore not readable", it) }
        return inOrder(found.values.map { ClipItem(it.name, it.uri, it.durationMs, notesOf(context, it)) })
    }

    /**
     * Newest first. An original follows the clip made from it, whatever the two are called; an original without a
     * clip stands where its own time puts it.
     */
    internal fun inOrder(items: List<ClipItem>): List<ClipItem> {
        val originalOfClip = HashMap<ClipItem, ClipItem>()
        val paired = HashSet<ClipItem>()
        items.filter { !it.isOriginal }.forEach { clip ->
            originalOf(items, clip)?.takeIf { paired.add(it) }?.let { originalOfClip[clip] = it }
        }
        return items.filter { it !in paired }
            .sortedWith(compareByDescending<ClipItem> { it.savedAtMs }.thenByDescending { it.name })
            .flatMap { listOfNotNull(it, originalOfClip[it]) }
    }

    /** The finished clip made from [original], if it is still among [clips]. */
    fun resultOf(clips: List<ClipItem>, original: ClipItem): ClipItem? {
        val name = original.notes?.result ?: return null
        return clips.firstOrNull { !it.isOriginal && it.name == name }
    }

    /** The original [clip] was made from, if it is still among [clips]. */
    fun originalOf(clips: List<ClipItem>, clip: ClipItem): ClipItem? {
        if (clip.isOriginal) return null
        return clips.firstOrNull { it.isOriginal && it.notes?.result == clip.name }
            ?: clips.firstOrNull { it.isOriginal && it.name == originalName(clip.name) }
    }

    /** Name of the clip behind [uri], as the folder shows it. */
    fun nameOf(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()

    /** Deletes the file of [item], and nothing else: an original and its finished clip are two videos. */
    fun delete(context: Context, item: ClipItem): Boolean {
        val deleted = runCatching {
            if (DocumentsContract.isDocumentUri(context, item.uri)) {
                DocumentsContract.deleteDocument(context.contentResolver, item.uri)
            } else {
                context.contentResolver.delete(item.uri, null, null) > 0
            }
        }.getOrDefault(false)
        if (deleted) {
            ClipStore.forget(context, item.name)
            synchronized(known) { known.remove(item.uri.toString()) }
        }
        return deleted
    }

    private fun notesOf(context: Context, entry: Entry): ClipNotes? {
        val key = entry.uri.toString()
        // Without a size or a date nobody can tell whether the file changed.
        val comparable = entry.size > 0L && entry.modified > 0L
        if (comparable) {
            synchronized(known) { known[key] }?.let { if (it.size == entry.size && it.modified == entry.modified) return it.notes }
        }
        val notes = ClipStore.notes(context, entry.uri, entry.name)
        if (comparable) synchronized(known) { known[key] = Known(entry.size, entry.modified, notes) }
        return notes
    }

    private fun listMediaStore(context: Context, add: (Entry) -> Unit) {
        // Without media permissions MediaStore only lists the app's own files: exactly the saved clips. By name, and
        // from Android 10 on by folder too, so a renamed clip stays in the list.
        val byName = "${MediaStore.Video.Media.DISPLAY_NAME} LIKE ?"
        val (selection, arguments) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "$byName OR ${MediaStore.Video.Media.RELATIVE_PATH} = ?" to arrayOf("$PREFIX%", ClipOutput.DEFAULT_FOLDER + "/")
        } else {
            byName to arrayOf("$PREFIX%")
        }
        context.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            arrayOf(
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.DURATION,
                MediaStore.Video.Media.SIZE,
                MediaStore.Video.Media.DATE_MODIFIED
            ),
            selection,
            arguments,
            null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cursor.getLong(0))
                add(Entry(cursor.getString(1) ?: continue, uri, cursor.getLong(2), cursor.getLong(3), cursor.getLong(4)))
            }
        }
    }

    private fun listFolder(context: Context, tree: Uri, add: (Entry) -> Unit) {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        context.contentResolver.query(
            children,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            ),
            null, null, null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val uri = DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0))
                // A folder does not tell how long its videos are.
                add(Entry(cursor.getString(1) ?: continue, uri, 0L, cursor.getLong(2), cursor.getLong(3)))
            }
        }
    }
}

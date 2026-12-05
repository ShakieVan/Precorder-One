package com.precorderone.camera

import android.content.ContentUris
import android.content.ContentValues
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

    /** The clip called [oldName] is now called [newName]: notes kept beside it follow. */
    fun renamed(context: Context, oldName: String, newName: String) {
        val old = besideFile(context, oldName)
        if (old.isFile && !old.renameTo(besideFile(context, newName))) Log.w(TAG, "Notes of $oldName did not follow to $newName")
    }

    private fun besideFile(context: Context, name: String) = File(File(dir(context), "notes"), "$name.json")
}

/**
 * A clip in the folder of the saved clips. With [notes] it is an original, which the editor makes clips from.
 * [modifiedMs]: when the file was last written, 0 if the folder does not tell.
 */
class ClipItem(val name: String, val uri: Uri, val durationMs: Long, val notes: ClipNotes?, val modifiedMs: Long = 0L) {
    val isOriginal: Boolean get() = notes != null

    /** The name as people see and type it: without ".mp4" and without "_Original". */
    val stem: String get() = ClipNames.stemOf(name)

    /**
     * When the clip was saved: an original knows it exactly, a name the app gave tells it to the minute, and for
     * anything else the date of the file has to do.
     */
    val savedAtMs: Long get() = notes?.recordedAtMs?.takeIf { it > 0L } ?: ClipNames.timeOf(name) ?: modifiedMs
}

/** Finds the saved clips: in the default folder through MediaStore, and in a folder picked in the settings. */
internal object ClipLibrary {
    const val ORIGINAL_SUFFIX = ClipNames.ORIGINAL_SUFFIX
    private const val LEGACY_PREFIX = "precorder_"
    private const val TAG = "ClipLibrary"

    private class Entry(val name: String, val uri: Uri, val durationMs: Long, val size: Long, val modifiedMs: Long)

    /** Notes once read, until the file changes: reading them means opening every clip. */
    private class Known(val size: Long, val modifiedMs: Long, val notes: ClipNotes?)

    private val known = HashMap<String, Known>()

    fun originalName(resultName: String): String = ClipNames.original(ClipNames.stemOf(resultName))

    /** The name a finished clip of the original called [originalName] gets when nobody says another. */
    fun resultName(originalName: String): String {
        val stem = ClipNames.stemOf(originalName)
        // An original that lost its "_Original" somewhere else still gets a clip that does not take its place.
        return ClipNames.result(if (ClipNames.isOriginalName(originalName)) stem else stem + "_Ergebnis")
    }

    /**
     * All clips, newest first, an original right behind its finished clip. [outputFolderUri]: the folder picked in
     * the settings, if any.
     */
    fun list(context: Context, outputFolderUri: String?): List<ClipItem> =
        inOrder(entries(context, outputFolderUri).map { ClipItem(it.name, it.uri, it.durationMs, notesOf(context, it), it.modifiedMs) })

    /** The names of the videos among the saved clips: a new one must not take any of them. */
    fun names(context: Context, outputFolderUri: String?): Set<String> =
        entries(context, outputFolderUri).mapTo(HashSet()) { it.name }

    /** The clip that was written last, for the thumbnail of the camera; null if there is none. */
    fun newest(context: Context, outputFolderUri: String?): Uri? =
        entries(context, outputFolderUri).maxByOrNull { it.modifiedMs }?.uri

    private fun entries(context: Context, outputFolderUri: String?): Collection<Entry> {
        val found = LinkedHashMap<String, Entry>()
        fun add(entry: Entry) {
            if (entry.name.endsWith(ClipNames.EXTENSION, ignoreCase = true)) found.putIfAbsent(entry.name, entry)
        }
        if (!outputFolderUri.isNullOrBlank()) {
            runCatching { listFolder(context, outputFolderUri.toUri(), ::add) }.onFailure { Log.w(TAG, "Folder not readable", it) }
        }
        runCatching { listMediaStore(context, ::add) }.onFailure { Log.w(TAG, "MediaStore not readable", it) }
        return found.values
    }

    /**
     * Newest first. An original follows the clip made from it: the one its notes name, otherwise the one called like
     * it; an original without a clip stands where its own time puts it. A pair stands where the original was
     * recorded, so making the clip anew does not move it.
     */
    internal fun inOrder(items: List<ClipItem>): List<ClipItem> {
        val originalOfClip = HashMap<ClipItem, ClipItem>()
        val paired = HashSet<ClipItem>()
        fun pair(clip: ClipItem?, original: ClipItem) {
            if (clip == null || clip in originalOfClip || original in paired) return
            originalOfClip[clip] = original
            paired += original
        }
        val originals = items.filter { it.isOriginal }
        // What the notes say comes first: a clip saved under another name belongs to its original all the same.
        originals.forEach { original -> pair(resultOf(items, original), original) }
        originals.forEach { original -> pair(items.firstOrNull { !it.isOriginal && originalName(it.name) == original.name }, original) }
        return items.filter { it !in paired }
            .sortedWith(
                compareByDescending<ClipItem> { (originalOfClip[it] ?: it).savedAtMs }
                    .thenByDescending { it.modifiedMs }
                    .thenByDescending { it.name }
            )
            .flatMap { listOfNotNull(it, originalOfClip[it]) }
    }

    /** The finished clip last made from [original], if it is still among [clips]. */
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

    /** The file name [item] gets with the stem [stem]: an original ends with "_Original", a finished clip never. */
    fun fileName(item: ClipItem, stem: String): String = if (item.isOriginal) ClipNames.original(stem) else ClipNames.result(stem)

    /** Whether [item] can be called [stem] among [clips]: no other file may have that name. */
    fun nameIsFree(clips: List<ClipItem>, item: ClipItem, stem: String): Boolean {
        val wanted = fileName(item, stem)
        // Its own name, at most written differently: a folder has every name once, so that is the clip itself.
        if (wanted.equals(item.name, ignoreCase = true)) return true
        return clips.none { it.name.equals(wanted, ignoreCase = true) }
    }

    /**
     * Gives [item] the name [stem]: an original keeps its "_Original" whatever was typed, a finished clip never gets
     * one. The original whose notes name a renamed clip is told the new name, so the two stay a pair. Returns the
     * clip as it is called now, or null if the folder refuses or the name is taken.
     */
    fun rename(context: Context, clips: List<ClipItem>, item: ClipItem, stem: String): ClipItem? {
        val wanted = fileName(item, stem)
        if (wanted == item.name) return item
        if (!nameIsFree(clips, item, stem)) return null
        val uri = runCatching { renameFile(context, item.uri, wanted) }
            .onFailure { Log.w(TAG, "${item.name} cannot be renamed", it) }
            .getOrNull() ?: return null
        val name = nameOf(context, uri) ?: wanted
        ClipStore.renamed(context, item.name, name)
        synchronized(known) { known.remove(item.uri.toString()) }
        if (!item.isOriginal) {
            clips.filter { it.isOriginal && it.notes?.result == item.name }.forEach { original ->
                ClipStore.saveNotes(context, original.uri, original.name, original.notes!!.copy(result = name))
            }
        }
        return ClipItem(name, uri, item.durationMs, item.notes, item.modifiedMs)
    }

    /** The address of the file once it is called [name]; null if nothing was renamed. */
    private fun renameFile(context: Context, uri: Uri, name: String): Uri? {
        val resolver = context.contentResolver
        if (DocumentsContract.isDocumentUri(context, uri)) return DocumentsContract.renameDocument(resolver, uri, name)
        fun update(values: ContentValues) = resolver.update(uri, values, null, null) > 0
        // Android 10 only renames a file of the app while it is marked as not finished.
        val viaPending = Build.VERSION.SDK_INT == Build.VERSION_CODES.Q
        if (viaPending) update(ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 1) })
        try {
            return if (update(ContentValues().apply { put(MediaStore.Video.Media.DISPLAY_NAME, name) })) uri else null
        } finally {
            if (viaPending) update(ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) })
        }
    }

    private fun notesOf(context: Context, entry: Entry): ClipNotes? {
        val key = entry.uri.toString()
        // Without a size or a date nobody can tell whether the file changed.
        val comparable = entry.size > 0L && entry.modifiedMs > 0L
        if (comparable) {
            synchronized(known) { known[key] }?.let { if (it.size == entry.size && it.modifiedMs == entry.modifiedMs) return it.notes }
        }
        val notes = ClipStore.notes(context, entry.uri, entry.name)
        if (comparable) synchronized(known) { known[key] = Known(entry.size, entry.modifiedMs, notes) }
        return notes
    }

    private fun listMediaStore(context: Context, add: (Entry) -> Unit) {
        // Without media permissions MediaStore only lists the app's own files: exactly the saved clips. By folder,
        // so a clip can have any name; the clips of the first versions, which a gallery may have moved, by name.
        val byName = "${MediaStore.Video.Media.DISPLAY_NAME} LIKE ?"
        val (selection, arguments) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "$byName OR ${MediaStore.Video.Media.RELATIVE_PATH} = ?" to arrayOf("$LEGACY_PREFIX%", ClipOutput.DEFAULT_FOLDER + "/")
        } else {
            @Suppress("DEPRECATION")
            "$byName OR ${MediaStore.Video.Media.DATA} LIKE ?" to arrayOf("$LEGACY_PREFIX%", "%/" + ClipOutput.DEFAULT_FOLDER + "/%")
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
                // MediaStore counts the date in seconds.
                add(Entry(cursor.getString(1) ?: continue, uri, cursor.getLong(2), cursor.getLong(3), cursor.getLong(4) * 1000L))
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

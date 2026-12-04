package com.precorderone.camera

import android.content.ContentValues
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileDescriptor

/**
 * A clip to read: a file of the app's own, or one in the folder of the saved clips, which the app only reaches
 * through its address (MediaStore, or a folder picked in the settings).
 */
class ClipSource private constructor(private val context: Context?, private val uri: Uri?, private val file: File?) {
    /** A new extractor on the clip; the caller releases it. */
    fun extractor(): MediaExtractor {
        val extractor = MediaExtractor()
        try {
            if (file != null) extractor.setDataSource(file.absolutePath) else extractor.setDataSource(context!!, uri!!, null)
        } catch (e: Exception) {
            extractor.release()
            throw e
        }
        return extractor
    }

    fun retriever(): MediaMetadataRetriever {
        val retriever = MediaMetadataRetriever()
        try {
            if (file != null) retriever.setDataSource(file.absolutePath) else retriever.setDataSource(context!!, uri!!)
        } catch (e: Exception) {
            retriever.release()
            throw e
        }
        return retriever
    }

    /** Size of the file in bytes, 0 if it cannot be told. */
    fun length(): Long = runCatching {
        file?.length() ?: context!!.contentResolver.openFileDescriptor(uri!!, "r")?.use { it.statSize } ?: 0L
    }.getOrDefault(0L).coerceAtLeast(0L)

    override fun toString(): String = file?.name ?: uri.toString()

    companion object {
        fun of(file: File) = ClipSource(null, null, file)
        fun of(context: Context, uri: Uri) = ClipSource(context.applicationContext, uri, null)
    }
}

/**
 * A new file among the saved clips: in the folder picked in the settings, otherwise in DCIM/Precorder-One. It only
 * shows up in galleries once it is [complete]; a file that is given up ([abandon]) leaves nothing behind.
 */
internal class ClipOutput private constructor(
    val uri: Uri,
    private val descriptor: ParcelFileDescriptor,
    private val publish: (() -> Unit)?,
    private val discard: () -> Unit
) {
    val fileDescriptor: FileDescriptor get() = descriptor.fileDescriptor

    fun complete() {
        descriptor.close()
        publish?.invoke()
    }

    fun abandon() {
        runCatching { descriptor.close() }
        runCatching { discard() }
    }

    companion object {
        private const val TAG = "ClipOutput"
        const val DEFAULT_FOLDER = "DCIM/Precorder-One"

        fun create(context: Context, folderUri: String?, fileName: String): ClipOutput? {
            val resolver = context.contentResolver
            if (!folderUri.isNullOrBlank()) {
                try {
                    val file = DocumentFile.fromTreeUri(context, folderUri.toUri())?.createFile("video/mp4", fileName)
                    // Read as well as write: the mark of an original is put behind what the muxer wrote.
                    val descriptor = file?.let { resolver.openFileDescriptor(it.uri, "rw") }
                    if (file != null && descriptor != null) {
                        return ClipOutput(file.uri, descriptor, publish = null, discard = { file.delete() })
                    }
                    file?.delete()
                } catch (e: Exception) {
                    Log.w(TAG, "Configured folder unavailable, fallback to MediaStore", e)
                }
            }
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, DEFAULT_FOLDER)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            val descriptor = runCatching { resolver.openFileDescriptor(uri, "rw") }.getOrNull()
            if (descriptor == null) {
                resolver.delete(uri, null, null)
                return null
            }
            return ClipOutput(
                uri,
                descriptor,
                publish = {
                    resolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
                },
                discard = { resolver.delete(uri, null, null) }
            )
        }
    }
}

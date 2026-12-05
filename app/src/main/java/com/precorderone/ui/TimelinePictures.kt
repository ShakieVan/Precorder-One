package com.precorderone.ui

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.util.TreeMap
import java.util.concurrent.Executors

/**
 * The pictures on the strip of a [TimelineView]. They are read from the clip as the strip asks for them, one at a
 * time on a thread of their own, and the one asked for last comes first: pulled open or moved along, a strip wants
 * other pictures than a moment ago.
 *
 * [near] and [close] are called on the main thread, and [onRead] is called there.
 */
class TimelinePictures(context: Context, private val uri: Uri, private val onRead: () -> Unit) {
    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val reader = Executors.newSingleThreadExecutor()

    /** The pictures read so far, by their time in the clip, and the times at which there was none to read. */
    private val read = TreeMap<Long, Bitmap>()
    private val missing = HashSet<Long>()

    /**
     * Guards what follows. [wanted] are the times still to read, the newest wish last, each with whether it has to
     * be exactly that picture; [underway] are those being read or on their way to [read].
     */
    private val lock = Any()
    private val wanted = LinkedHashMap<Long, Boolean>()
    private val underway = HashSet<Long>()
    private var reading = false
    private var closed = false

    /** Only touched on the reader's thread. */
    private var retriever: MediaMetadataRetriever? = null

    /**
     * The picture of the clip at [atUs]. While that is not read, the one read nearest to it stands in (null: none
     * yet), and [onRead] is called once it is there. With [exact] it is the picture of just that moment, which takes
     * the longer the further it lies from a picture the clip can be entered at; without, the nearest one of those.
     */
    fun near(atUs: Long, exact: Boolean): Bitmap? {
        read[atUs]?.let { return it }
        if (atUs !in missing) {
            synchronized(lock) {
                if (!closed && atUs !in underway) {
                    wanted.remove(atUs)
                    wanted[atUs] = exact
                    // What was asked for long ago is no longer on the strip.
                    while (wanted.size > MAX_WAITING) wanted.remove(wanted.keys.first())
                    if (!reading) {
                        reading = true
                        reader.execute(::readWanted)
                    }
                }
            }
        }
        val before = read.floorEntry(atUs)
        val after = read.ceilingEntry(atUs)
        return when {
            before == null -> after?.value
            after == null -> before.value
            atUs - before.key <= after.key - atUs -> before.value
            else -> after.value
        }
    }

    private fun readWanted() {
        while (true) {
            var atUs = 0L
            var exact = false
            synchronized(lock) {
                val newest = wanted.keys.lastOrNull()
                if (newest == null || closed) {
                    reading = false
                    return
                }
                atUs = newest
                exact = wanted.remove(newest) == true
                underway.add(newest)
            }
            val option = if (exact) MediaMetadataRetriever.OPTION_CLOSEST else MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            val picture = runCatching { opened().getScaledFrameAtTime(atUs, option, PICTURE_PX, PICTURE_PX) }.getOrNull()
            main.post { keep(atUs, picture) }
        }
    }

    private fun opened(): MediaMetadataRetriever =
        retriever ?: MediaMetadataRetriever().also {
            try {
                it.setDataSource(context, uri)
            } catch (e: Exception) {
                it.release()
                throw e
            }
            retriever = it
        }

    private fun keep(atUs: Long, picture: Bitmap?) {
        synchronized(lock) {
            underway.remove(atUs)
            if (closed) return
        }
        if (picture == null) {
            missing.add(atUs)
            return
        }
        read[atUs] = picture
        // Of too many, those go that lie furthest from what the strip shows now.
        while (read.size > MAX_KEPT) {
            val first = read.firstKey()
            val last = read.lastKey()
            read.remove(if (atUs - first > last - atUs) first else last)
        }
        onRead()
    }

    /** Nothing is read any more, and the clip is let go once the picture being read is done. */
    fun close() {
        synchronized(lock) {
            closed = true
            wanted.clear()
        }
        reader.execute {
            runCatching { retriever?.release() }
            retriever = null
        }
        reader.shutdown()
    }

    private companion object {
        /** The longer side of a picture, in pixels: a cell of the strip is smaller than that. */
        const val PICTURE_PX = 160
        const val MAX_WAITING = 24
        const val MAX_KEPT = 160
    }
}

package com.precorderone.camera

import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * The mark that makes an MP4 file an original, with a short text behind it (the clip's notes): a box of its own at
 * the very end of the file. Players and galleries skip boxes they do not know, so the file stays an ordinary video,
 * and the mark travels with it when it is renamed, copied or moved.
 *
 * It is a "uuid" box, which the MP4 format sets aside for such additions, with [USER_TYPE] as its sixteen bytes.
 * Free of Android classes, tested on the PC.
 */
internal object OriginalTag {
    /** Readable in a hex dump of the file. */
    val USER_TYPE: ByteArray = "PrecorderOneOrig".toByteArray(Charsets.US_ASCII)

    private const val TYPE_UUID = 0x75756964 // "uuid"
    private const val TYPE_FREE = 0x66726565 // "free"
    private const val HEADER = 8
    private const val MAX_TEXT_BYTES = 1 shl 20

    private class Box(val position: Long, val size: Long, val headerSize: Int)

    /** What a walk over the boxes of a file found: our box if there is one, and where the last sound box ends. */
    private class Scan(val tag: Box?, val end: Long, val openEnded: Boolean)

    /** The text behind the mark, or null if the file carries none. */
    fun read(file: FileChannel): String? {
        val tag = scan(file).tag ?: return null
        val length = tag.size - tag.headerSize - USER_TYPE.size
        if (length < 0 || length > MAX_TEXT_BYTES) return null
        val bytes = ByteBuffer.allocate(length.toInt())
        if (!readFully(file, tag.position + tag.headerSize + USER_TYPE.size, bytes)) return null
        return String(bytes.array(), Charsets.UTF_8)
    }

    /**
     * Puts the mark with [text] at the end of the file, in place of an older one. [reader] and [writer] are the same
     * file (on Android a file descriptor gives one channel to read and one to write). False if the file is no MP4
     * that can take it; it is then left as it was.
     */
    fun write(reader: FileChannel, writer: FileChannel, text: String): Boolean {
        val payload = text.toByteArray(Charsets.UTF_8)
        if (payload.size > MAX_TEXT_BYTES) return false
        val fileSize = reader.size()
        val scan = scan(reader)
        // Nothing can follow a box that says it runs to the end of the file, and what does not end on a box
        // (another maker's own trailer, a cut-off file) is not ours to add to.
        if (scan.openEnded || scan.end != fileSize || fileSize == 0L) return false
        var at = fileSize
        val old = scan.tag
        if (old != null) {
            if (old.position + old.size == fileSize) {
                at = old.position
                writer.truncate(at)
            } else {
                // Something was added behind it since: it stays where it is, as free space.
                val type = ByteBuffer.allocate(4).putInt(TYPE_FREE)
                type.flip()
                writeFully(writer, old.position + 4, type)
            }
        }
        val box = ByteBuffer.allocate(HEADER + USER_TYPE.size + payload.size)
        box.putInt(box.capacity()).putInt(TYPE_UUID).put(USER_TYPE).put(payload)
        box.flip()
        writeFully(writer, at, box)
        return true
    }

    private fun scan(file: FileChannel): Scan {
        val fileSize = file.size()
        val header = ByteBuffer.allocate(16)
        val userType = ByteBuffer.allocate(USER_TYPE.size)
        var position = 0L
        var tag: Box? = null
        while (position + HEADER <= fileSize) {
            header.clear()
            header.limit(HEADER)
            if (!readFully(file, position, header)) break
            val size32 = header.getInt(0).toLong() and 0xFFFFFFFFL
            val type = header.getInt(4)
            var headerSize = HEADER
            val size = when (size32) {
                0L -> return Scan(tag, position, openEnded = true)
                1L -> {
                    header.clear()
                    if (!readFully(file, position, header)) break
                    headerSize = 16
                    header.getLong(8)
                }
                else -> size32
            }
            if (size < headerSize || position + size > fileSize) break
            if (type == TYPE_UUID && size >= headerSize + USER_TYPE.size) {
                userType.clear()
                if (readFully(file, position + headerSize, userType) && userType.array().contentEquals(USER_TYPE)) {
                    tag = Box(position, size, headerSize)
                }
            }
            position += size
        }
        return Scan(tag, position, openEnded = false)
    }

    private fun readFully(file: FileChannel, position: Long, buffer: ByteBuffer): Boolean {
        var at = position
        while (buffer.hasRemaining()) {
            val read = file.read(buffer, at)
            if (read < 0) return false
            at += read
        }
        return true
    }

    private fun writeFully(file: FileChannel, position: Long, buffer: ByteBuffer) {
        var at = position
        while (buffer.hasRemaining()) at += file.write(buffer, at)
    }
}

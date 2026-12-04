package com.precorderone.camera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

class OriginalTagTest {
    @get:Rule
    val folder = TemporaryFolder()

    /** A box with [type] and [bodySize] bytes of content, each of them [fill]. */
    private fun box(type: String, bodySize: Int, fill: Byte = 7): ByteArray =
        ByteBuffer.allocate(8 + bodySize).putInt(8 + bodySize).put(type.toByteArray(Charsets.US_ASCII))
            .put(ByteArray(bodySize) { fill }).array()

    /** The same with its length in the long form, as a muxer writes it for big video data. */
    private fun bigBox(type: String, bodySize: Int): ByteArray =
        ByteBuffer.allocate(16 + bodySize).putInt(1).put(type.toByteArray(Charsets.US_ASCII)).putLong(16L + bodySize)
            .put(ByteArray(bodySize) { 3 }).array()

    private fun file(vararg parts: ByteArray): File = folder.newFile().apply { writeBytes(parts.reduce { all, part -> all + part }) }

    private fun read(file: File): String? = RandomAccessFile(file, "r").use { OriginalTag.read(it.channel) }

    private fun write(file: File, text: String): Boolean =
        RandomAccessFile(file, "rw").use { OriginalTag.write(it.channel, it.channel, text) }

    @Test
    fun fileWithoutMarkHasNoText() {
        assertNull(read(file(box("ftyp", 16), box("mdat", 100), box("moov", 40))))
    }

    @Test
    fun markGoesBehindTheVideoAndLeavesItAlone() {
        val video = box("ftyp", 16) + bigBox("mdat", 300) + box("moov", 40)
        val file = file(video)
        assertTrue(write(file, "{\"recordFps\":240}"))
        assertEquals("{\"recordFps\":240}", read(file))
        val bytes = file.readBytes()
        assertArrayEquals(video, bytes.copyOf(video.size))
        // Box length, "uuid", the sixteen bytes that say whose it is, the text.
        assertEquals(video.size + 8 + 16 + 17, bytes.size)
        assertEquals("uuidPrecorderOneOrig", String(bytes, video.size + 4, 20, Charsets.US_ASCII))
    }

    @Test
    fun newTextReplacesTheOldOne() {
        val video = box("ftyp", 16) + box("moov", 40) + box("mdat", 100)
        val file = file(video)
        assertTrue(write(file, "first, and rather long"))
        assertTrue(write(file, "second"))
        assertEquals("second", read(file))
        assertEquals(video.size + 8 + 16 + 6, file.length().toInt())
        assertTrue(write(file, "Bereich 1–2 s, 4×"))
        assertEquals("Bereich 1–2 s, 4×", read(file))
    }

    @Test
    fun markWithSomethingBehindItIsGivenUpAndWrittenAnew() {
        val file = file(box("ftyp", 16), box("moov", 40))
        assertTrue(write(file, "old"))
        file.appendBytes(box("free", 12))
        assertTrue(write(file, "new"))
        assertEquals("new", read(file))
        // The old box is still there, as free space.
        assertEquals(24 + 48 + (8 + 16 + 3) + 20 + (8 + 16 + 3), file.length().toInt())
    }

    @Test
    fun filesThatDoNotEndOnABoxAreLeftAsTheyAre() {
        // Another maker's trailer behind the last box.
        val trailer = file(box("ftyp", 16), box("moov", 40), ByteArray(5) { 1 })
        val before = trailer.readBytes()
        assertFalse(write(trailer, "text"))
        assertArrayEquals(before, trailer.readBytes())
        // A last box that claims the rest of the file.
        val open = file(box("ftyp", 16), ByteBuffer.allocate(8).putInt(0).put("mdat".toByteArray()).array(), ByteArray(50))
        assertFalse(write(open, "text"))
        // No video at all.
        assertFalse(write(folder.newFile(), "text"))
        assertNull(read(trailer))
    }
}

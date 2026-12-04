package com.precorderone.camera

import android.content.ContentValues
import android.content.Context
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.Uri
import android.os.SharedMemory
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/** Real encoders and ring buffers for the export tests, without camera and microphone. */
internal object ExportTestSupport {
    const val SAMPLE_RATE = 48_000
    val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    fun ring(bytes: Int, retentionUs: Long): EncodedFrameRingBuffer {
        val shared = SharedMemory.create("export-test", bytes)
        val memory = shared.mapReadWrite()
        return EncodedFrameRingBuffer(memory, 4096, retentionUs) {
            SharedMemory.unmap(memory)
            shared.close()
        }
    }

    /** [suffix] goes behind the name, e.g. "_Original". */
    fun newClip(tag: String, suffix: String = ""): Uri {
        // Public Downloads: the clip outlives the test app, which Gradle uninstalls after the run.
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "precorder_export_test_${tag}_${System.currentTimeMillis()}$suffix.mp4")
            put(MediaStore.Downloads.MIME_TYPE, "video/mp4")
        }
        return context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)!!
    }

    /**
     * A real-time clip as the engine keeps it before it burns the overlay in: [frameCount] pictures of moving
     * stripes at [fps], with [toneSeconds] of sound if wanted: a tone of 440 Hz, or what [sound] gives for each
     * sample (-1..1). See [fillFrame] for what the picture shows.
     */
    fun sourceClip(
        fps: Int,
        frameCount: Int,
        toneSeconds: Int = 0,
        width: Int = 640,
        height: Int = 360,
        sound: (Int) -> Double = { sample -> sin(2 * PI * 440 * sample / SAMPLE_RATE) * 0.37 }
    ): File {
        val videoRing = ring(8 * 1024 * 1024, retentionUs = 60_000_000L)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 3_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val videoFormat = encode(MediaFormat.MIMETYPE_VIDEO_AVC, format, videoRing, frameCount, { index -> index * 1_000_000L / fps }) { codec, inIndex, index ->
            fillFrame(codec.getInputImage(inIndex)!!, index)
            width * height * 3 / 2
        }
        val audioRing = if (toneSeconds > 0) ring(1024 * 1024, retentionUs = 60_000_000L) else null
        val audioFormat = audioRing?.let { encodeSound(it, toneSeconds, sound) }
        val file = File(context.cacheDir, "timecode_test_${System.nanoTime()}.mp4")
        val audioLease = audioRing?.beginRead()
        videoRing.beginRead()!!.use { lease ->
            val audio = if (audioLease != null && audioFormat != null) ClipMuxer.AudioInput(audioLease, audioFormat) else null
            RandomAccessFile(file, "rw").use {
                ClipMuxer.write(lease, ClipMuxer.framesToExport(lease)!!, videoFormat, it.fd, 0, 1.0, audio)
            }
        }
        audioLease?.close()
        videoRing.close()
        audioRing?.close()
        return file
    }

    /**
     * Moving stripes on a background that changes from frame to frame, at most mid grey, and a brighter block at
     * the top left that tells a flipped or turned picture from a correct one.
     */
    private fun fillFrame(image: Image, index: Int) {
        val luma = image.planes[0]
        val base = 30 + index % 40
        for (row in 0 until image.height) {
            for (col in 0 until image.width) {
                val value = if (row < 80 && col < 80) 150 else base + ((col + row + index * 6) / 24) % 2 * 30
                luma.buffer.put(row * luma.rowStride + col * luma.pixelStride, value.toByte())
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

    /** 440 Hz sine as AAC, timestamps from 0 like the video, so the muxer aligns both. */
    fun encodeTone(ring: EncodedFrameRingBuffer, seconds: Int): MediaFormat =
        encodeSound(ring, seconds) { sample -> sin(2 * PI * 440 * sample / SAMPLE_RATE) * 0.37 }

    /** [seconds] of sound as AAC, each sample (-1..1) as [sound] gives it; timestamps from 0 like the video. */
    fun encodeSound(ring: EncodedFrameRingBuffer, seconds: Int, sound: (Int) -> Double): MediaFormat {
        val sampleRate = SAMPLE_RATE
        val samplesPerChunk = 1024
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, samplesPerChunk * 2)
        }
        val chunks = seconds * sampleRate / samplesPerChunk
        return encode(MediaFormat.MIMETYPE_AUDIO_AAC, format, ring, chunks, { index -> index * samplesPerChunk * 1_000_000L / sampleRate }) { codec, inIndex, index ->
            val input: ByteBuffer = codec.getInputBuffer(inIndex)!!.order(ByteOrder.LITTLE_ENDIAN)
            input.clear()
            repeat(samplesPerChunk) { i ->
                val sample = sound(index * samplesPerChunk + i).coerceIn(-1.0, 1.0) * 32_767
                input.putShort(sample.toInt().toShort())
            }
            samplesPerChunk * 2
        }
    }

    /** Runs an encoder over [count] inputs and appends its output to [ring]; returns the output format. */
    fun encode(
        mime: String,
        format: MediaFormat,
        ring: EncodedFrameRingBuffer,
        count: Int,
        ptsUs: (Int) -> Long,
        fill: (MediaCodec, Int, Int) -> Int
    ): MediaFormat {
        val codec = MediaCodec.createEncoderByType(mime)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        var outputFormat: MediaFormat? = null
        val info = MediaCodec.BufferInfo()
        var queued = 0
        var done = false
        while (!done) {
            if (queued <= count) {
                val inIndex = codec.dequeueInputBuffer(10_000)
                if (inIndex >= 0) {
                    if (queued == count) {
                        codec.queueInputBuffer(inIndex, 0, 0, ptsUs(queued), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    } else {
                        codec.queueInputBuffer(inIndex, 0, fill(codec, inIndex, queued), ptsUs(queued), 0)
                    }
                    queued++
                }
            }
            val outIndex = codec.dequeueOutputBuffer(info, 10_000)
            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) outputFormat = codec.outputFormat
            if (outIndex >= 0) {
                val buffer = codec.getOutputBuffer(outIndex)!!
                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                if (info.size > 0 && !isConfig) {
                    buffer.limit(info.offset + info.size)
                    buffer.position(info.offset)
                    ring.append(buffer, info.size, info.presentationTimeUs, info.flags)
                }
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) done = true
                codec.releaseOutputBuffer(outIndex, false)
            }
        }
        codec.stop()
        codec.release()
        return outputFormat!!
    }
}

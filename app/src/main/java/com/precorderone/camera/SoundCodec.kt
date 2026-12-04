package com.precorderone.camera

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Sound between its compressed form in a clip (AAC) and plain samples, with the phone's own codecs. */
internal object SoundCodec {
    const val SAMPLE_RATE = 48_000
    const val BIT_RATE = 128_000
    private const val TAG = "SoundCodec"
    private const val TIMEOUT_US = 10_000L
    private const val STALL_MS = 10_000L

    /** Mono AAC as the app records and writes it. */
    fun aacFormat(sampleRate: Int = SAMPLE_RATE): MediaFormat =
        MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
        }

    /** A compressed frame as [decode] asks for it. */
    class Frame {
        var size = 0
        var ptsUs = 0L
    }

    /** Decoded sound, mixed to one channel: [count] samples at [rate] per second, the first one at [startUs]. */
    class Pcm(val samples: FloatArray, val count: Int, val rate: Int, val startUs: Long)

    /** The sound in track [audioIndex] of the clip behind [extractor], from its start; times are those of the clip. */
    fun decode(extractor: MediaExtractor, audioIndex: Int): Pcm {
        extractor.selectTrack(audioIndex)
        extractor.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val format = extractor.getTrackFormat(audioIndex)
        val statedUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
        val statedRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        return decode(format, (statedUs * statedRate / 1_000_000L + statedRate).toInt()) { buffer, frame ->
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) return@decode false
            frame.size = size
            frame.ptsUs = extractor.sampleTime.coerceAtLeast(0L)
            extractor.advance()
            true
        }
    }

    /**
     * Decodes sound of [format]. [next] puts the next compressed frame at the start of the buffer and fills in its
     * size and time; false ends the sound. [expectedSamples] only saves copying while the sound grows.
     */
    fun decode(format: MediaFormat, expectedSamples: Int, next: (ByteBuffer, Frame) -> Boolean): Pcm {
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            val frame = Frame()
            var samples = FloatArray(max(expectedSamples, 4096))
            var count = 0
            var startUs = -1L
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var floats = false
            var inputDone = false
            var outputDone = false
            var lastActivityMs = SystemClock.elapsedRealtime()
            while (!outputDone) {
                var active = false
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (index >= 0) {
                        val buffer = codec.getInputBuffer(index)!!
                        buffer.clear()
                        if (next(buffer, frame)) {
                            codec.queueInputBuffer(index, 0, frame.size, frame.ptsUs, 0)
                        } else {
                            codec.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        }
                        active = true
                    }
                }
                val index = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val output = codec.outputFormat
                    channels = output.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    rate = output.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    floats = output.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        output.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    active = true
                } else if (index >= 0) {
                    if (info.size > 0) {
                        val buffer = codec.getOutputBuffer(index)!!
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        buffer.order(ByteOrder.nativeOrder())
                        if (startUs < 0L) startUs = info.presentationTimeUs
                        val frames = info.size / (if (floats) 4 else 2) / channels
                        if (count + frames > samples.size) samples = samples.copyOf(max(count + frames, samples.size + samples.size / 2))
                        if (floats) {
                            val data = buffer.asFloatBuffer()
                            for (i in 0 until frames) {
                                var sum = 0f
                                for (c in 0 until channels) sum += data.get()
                                samples[count++] = sum / channels
                            }
                        } else {
                            val data = buffer.asShortBuffer()
                            for (i in 0 until frames) {
                                var sum = 0
                                for (c in 0 until channels) sum += data.get()
                                samples[count++] = sum / (32768f * channels)
                            }
                        }
                    }
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                    codec.releaseOutputBuffer(index, false)
                    active = true
                }
                val nowMs = SystemClock.elapsedRealtime()
                if (active) lastActivityMs = nowMs else check(nowMs - lastActivityMs < STALL_MS) { "Sound decoder stalled" }
            }
            return Pcm(samples, count, rate, max(startUs, 0L))
        } finally {
            runCatching { codec.stop() }
            codec.release()
        }
    }

    /**
     * Compresses mono sound to AAC. [onFormat] gets the format of the track before the first frame, [onFrame] each
     * frame with its time, counted from the first sample written.
     */
    class AacWriter(
        private val sampleRate: Int,
        private val onFormat: (MediaFormat) -> Unit,
        private val onFrame: (ByteBuffer, MediaCodec.BufferInfo) -> Unit
    ) {
        private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        private val info = MediaCodec.BufferInfo()
        private var written = 0L
        private var ended = false

        init {
            try {
                codec.configure(aacFormat(sampleRate), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
            } catch (e: Exception) {
                codec.release()
                throw e
            }
        }

        fun write(samples: FloatArray, offset: Int, count: Int) {
            var at = offset
            val end = offset + count
            var lastActivityMs = SystemClock.elapsedRealtime()
            while (at < end) {
                val index = codec.dequeueInputBuffer(TIMEOUT_US)
                if (index >= 0) {
                    val buffer = codec.getInputBuffer(index)!!
                    buffer.clear()
                    val data = buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
                    val length = min(end - at, data.remaining())
                    for (i in 0 until length) data.put((samples[at + i].coerceIn(-1f, 1f) * 32767f).roundToInt().toShort())
                    codec.queueInputBuffer(index, 0, length * 2, written * 1_000_000L / sampleRate, 0)
                    written += length
                    at += length
                    lastActivityMs = SystemClock.elapsedRealtime()
                } else {
                    check(SystemClock.elapsedRealtime() - lastActivityMs < STALL_MS) { "Sound encoder stalled" }
                }
                drain(toEnd = false)
            }
        }

        /** Ends the sound; every frame has been handed out when this returns. */
        fun finish() {
            var lastActivityMs = SystemClock.elapsedRealtime()
            while (true) {
                val index = codec.dequeueInputBuffer(TIMEOUT_US)
                if (index >= 0) {
                    codec.queueInputBuffer(index, 0, 0, written * 1_000_000L / sampleRate, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    break
                }
                check(SystemClock.elapsedRealtime() - lastActivityMs < STALL_MS) { "Sound encoder stalled" }
                drain(toEnd = false)
            }
            drain(toEnd = true)
        }

        fun release() {
            runCatching { codec.stop() }
            codec.release()
        }

        private fun drain(toEnd: Boolean) {
            var lastActivityMs = SystemClock.elapsedRealtime()
            while (!ended) {
                val index = codec.dequeueOutputBuffer(info, if (toEnd) TIMEOUT_US else 0L)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> onFormat(codec.outputFormat)
                    index >= 0 -> {
                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (info.size > 0 && !isConfig) {
                            val buffer = codec.getOutputBuffer(index)!!
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            onFrame(buffer, info)
                        }
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) ended = true
                        codec.releaseOutputBuffer(index, false)
                        lastActivityMs = SystemClock.elapsedRealtime()
                    }
                    !toEnd -> return
                    else -> check(SystemClock.elapsedRealtime() - lastActivityMs < STALL_MS) { "Sound encoder stalled" }
                }
            }
        }
    }

    /**
     * How late sound comes out of the AAC encoder and a decoder behind it, in samples at [SAMPLE_RATE]. The encoder
     * needs a run-up, and nothing in an MP4 as this app writes it tells a player to skip it: left alone, sound lags
     * the picture by this much, and by eight times as much in an 8x slow motion made from such a clip. So whoever
     * writes sound moves it forward by this.
     *
     * Measured once on the phone itself: a click goes through encoder and decoder, and where it comes out is counted.
     */
    val delaySamples: Int by lazy {
        runCatching { measureDelay() }
            .onFailure { Log.w(TAG, "Sound delay not measured", it) }
            .getOrDefault(0)
            .also { Log.i(TAG, "SOUND DELAY of encoder and decoder: $it samples") }
    }

    /** [delaySamples] as time. */
    val delayUs: Long get() = delaySamples * 1_000_000L / SAMPLE_RATE

    private fun measureDelay(): Int {
        val clickAt = SAMPLE_RATE / 5
        val sound = FloatArray(SAMPLE_RATE / 2)
        floatArrayOf(0.3f, -0.7f, 0.9f, -0.7f, 0.3f).forEachIndexed { i, value -> sound[clickAt - 2 + i] = value }

        var format: MediaFormat? = null
        val frames = ArrayList<Pair<ByteArray, Long>>()
        val writer = AacWriter(
            SAMPLE_RATE,
            onFormat = { format = it },
            onFrame = { buffer, info -> frames += ByteArray(buffer.remaining()).also { buffer.get(it) } to info.presentationTimeUs }
        )
        try {
            writer.write(sound, 0, sound.size)
            writer.finish()
        } finally {
            writer.release()
        }

        var at = 0
        val pcm = decode(format ?: error("Encoder gave no format"), sound.size) { buffer, frame ->
            val (data, ptsUs) = frames.getOrNull(at++) ?: return@decode false
            buffer.put(data)
            frame.size = data.size
            frame.ptsUs = ptsUs
            true
        }
        var peak = 0
        for (i in 0 until pcm.count) if (abs(pcm.samples[i]) > abs(pcm.samples[peak])) peak = i
        check(abs(pcm.samples[peak]) > 0.1f) { "Click got lost" }
        val heardAt = peak + (pcm.startUs * pcm.rate / 1_000_000.0).roundToInt()
        return (heardAt - clickAt).coerceIn(0, 8192)
    }
}

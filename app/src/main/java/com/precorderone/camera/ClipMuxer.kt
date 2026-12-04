package com.precorderone.camera

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.FileDescriptor
import java.nio.ByteBuffer

/** Writes frames of ring buffer leases as MP4 without copying them. */
internal object ClipMuxer {
    private const val MIN_FRAMES = 8

    /** Audio to mux beside the video: its own lease and the AAC encoder's output format. */
    class AudioInput(val lease: EncodedFrameRingBuffer.Lease, val format: MediaFormat)

    /** Frames from the first key frame on (a clip must start with one), or null if too few remain. */
    fun framesToExport(lease: EncodedFrameRingBuffer.Lease): List<EncodedFrameRingBuffer.Frame>? {
        val firstKeyIndex = lease.frames.indexOfFirst { it.isKeyFrame }
        if (firstKeyIndex < 0 || lease.frames.size - firstKeyIndex < MIN_FRAMES) return null
        return lease.frames.subList(firstKeyIndex, lease.frames.size)
    }

    /**
     * Muxes [frames] into [fd]. Timestamps keep their real spacing, stretched by [timeScale]
     * (recording fps / playback fps): 120 -> 30 fps plays four times slower, and a dropped frame keeps its gap.
     * [audio] is only written at real-time speed (timeScale 1), cut to the video's time span: slowed down it is made
     * from such a real-time clip, see [SlowSoundTrack]. Throws on failure.
     */
    fun write(
        lease: EncodedFrameRingBuffer.Lease,
        frames: List<EncodedFrameRingBuffer.Frame>,
        format: MediaFormat,
        fd: FileDescriptor,
        orientationHint: Int,
        timeScale: Double,
        audio: AudioInput? = null
    ) {
        val firstPts = frames.first().presentationTimeUs
        val lastPts = frames.last().presentationTimeUs
        // Sound comes out of its encoder late by the encoder's run-up; written that much earlier it is on time.
        val soundDelayUs = if (audio != null && timeScale == 1.0) SoundCodec.delayUs else 0L
        val audioFrames = audio?.takeIf { timeScale == 1.0 }?.lease?.frames
            ?.filter { it.presentationTimeUs - soundDelayUs in firstPts..lastPts }
            .orEmpty()

        val muxer = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var started = false
        var wroteSamples = false
        try {
            muxer.setOrientationHint(orientationHint)
            val videoTrack = muxer.addTrack(format)
            val audioTrack = if (audioFrames.isNotEmpty()) muxer.addTrack(audio!!.format) else -1
            muxer.start()
            started = true

            // Interleave by time, as a player reads the file.
            val samples = frames.map { Sample(it, lease, videoTrack, ((it.presentationTimeUs - firstPts) * timeScale).toLong()) } +
                audioFrames.map { Sample(it, audio!!.lease, audioTrack, it.presentationTimeUs - soundDelayUs - firstPts) }
            samples.sortedBy { it.outputPtsUs }.forEach { sample ->
                val info = MediaCodec.BufferInfo().apply {
                    // Offset 0: lease.data() is a slice that starts at the frame (see EncodedFrameRingBuffer.Lease).
                    offset = 0
                    size = sample.frame.size
                    presentationTimeUs = sample.outputPtsUs
                    flags = if (sample.frame.isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                }
                muxer.writeSampleData(sample.track, sample.lease.data(sample.frame), info)
                wroteSamples = true
            }
            if (!wroteSamples) error("No media samples written")
        } finally {
            if (started && wroteSamples) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
    }

    /**
     * Copies the pictures of the clip [input] into [fd] without touching them, stretched by [timeScale] like
     * [write]. The sound track of [sound] (null: none) goes beside them as it is: it has to be in the time of the
     * new clip already, see [SlowSoundTrack]. Used for a clip without overlay, and when burning one in failed.
     */
    fun copy(input: ClipSource, fd: FileDescriptor, orientationHint: Int, timeScale: Double, sound: ClipSource? = null) {
        var video: MediaExtractor? = null
        var audio: MediaExtractor? = null
        val muxer = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var started = false
        var wroteSamples = false
        try {
            val pictures = input.extractor().also { video = it }
            muxer.setOrientationHint(orientationHint)
            val videoIndex = TimecodeBurner.trackIndex(pictures, "video/")
            check(videoIndex >= 0) { "No video track" }
            val videoFormat = pictures.getTrackFormat(videoIndex)
            // The turn is set for the whole file above.
            videoFormat.setInteger(MediaFormat.KEY_ROTATION, 0)
            pictures.selectTrack(videoIndex)
            var maxSize = TimecodeBurner.maxInputSize(videoFormat, 1 shl 20)
            val videoTrack = muxer.addTrack(videoFormat)

            var audioTrack = -1
            if (sound != null) {
                val source = sound.extractor().also { audio = it }
                val audioIndex = TimecodeBurner.trackIndex(source, "audio/")
                if (audioIndex >= 0) {
                    val audioFormat = source.getTrackFormat(audioIndex)
                    source.selectTrack(audioIndex)
                    maxSize = TimecodeBurner.maxInputSize(audioFormat, maxSize)
                    audioTrack = muxer.addTrack(audioFormat)
                }
            }
            muxer.start()
            started = true

            val buffer = ByteBuffer.allocateDirect(maxSize)
            val info = MediaCodec.BufferInfo()
            fun write(source: MediaExtractor, track: Int, ptsUs: Long) {
                val size = source.readSampleData(buffer, 0)
                if (size >= 0) {
                    val flags = if ((source.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    info.set(0, size, ptsUs.coerceAtLeast(0L), flags)
                    muxer.writeSampleData(track, buffer, info)
                    wroteSamples = true
                }
                source.advance()
            }

            val firstVideoUs = pictures.sampleTime.coerceAtLeast(0L)
            val sounds = audio.takeIf { audioTrack >= 0 }
            // Interleaved by time, as a player reads the file.
            while (true) {
                val videoUs = pictures.sampleTime
                val audioUs = sounds?.sampleTime ?: -1L
                if (videoUs < 0 && audioUs < 0) break
                val videoPtsUs = ((videoUs - firstVideoUs) * timeScale).toLong()
                if (audioUs >= 0 && (videoUs < 0 || audioUs <= videoPtsUs)) {
                    write(sounds!!, audioTrack, audioUs)
                } else {
                    write(pictures, videoTrack, videoPtsUs)
                }
            }
            if (!wroteSamples) error("No media samples written")
        } finally {
            if (started && wroteSamples) runCatching { muxer.stop() }
            runCatching { muxer.release() }
            runCatching { video?.release() }
            runCatching { audio?.release() }
        }
    }

    private class Sample(
        val frame: EncodedFrameRingBuffer.Frame,
        val lease: EncodedFrameRingBuffer.Lease,
        val track: Int,
        val outputPtsUs: Long
    )
}

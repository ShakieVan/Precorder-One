package com.precorderone.camera

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaMuxer
import android.os.Process
import android.util.Log
import com.precorderone.audio.SlowSound
import com.precorderone.audio.SlowSoundRenderer
import com.precorderone.audio.SoundSegment
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * The sound of a finished clip, made from the sound of its original: slowed down wherever the pictures are, so that
 * what is heard stays with what is seen, and cut where the clip is cut.
 *
 * The original's sound is unpacked into samples, [SlowSoundRenderer] stretches them, and the result is packed again
 * into a file of its own, whose track [TimecodeBurner] and [ClipMuxer] put beside the pictures as it is.
 */
internal object SlowSoundTrack {
    private const val TAG = "SlowSoundTrack"

    /** Between an ordinary thread (0) and one in the background (10), which the phone would starve. */
    private const val THREAD_PRIORITY = 5

    /** The sound for a finished clip: [source] holds its track; [discard] clears away what was made for it. */
    class Made(val source: ClipSource, private val temp: File?) {
        fun discard() {
            temp?.delete()
        }
    }

    /** Sound that is being made on a thread of its own while the pictures of the clip are burnt. */
    class Pending internal constructor(private val task: FutureTask<Made?>) {
        /** Waits until the sound is made and returns it; null if there is none. */
        fun await(): Made? = runCatching { task.get() }.getOrNull()

        companion object {
            /** Sound that is there already. */
            fun of(made: Made?) = Pending(FutureTask(Callable { made }).also { it.run() })
        }
    }

    /**
     * Starts [make] on a thread of its own. Slowed-down sound takes about as long to make as the pictures take to
     * burn in; one after the other, a clip would take nearly twice as long to save.
     */
    fun inBackground(make: () -> Made?): Pending {
        val task = FutureTask(Callable { make() })
        Thread({
            // Behind the threads of the camera, which must not lose pictures over this.
            Process.setThreadPriority(THREAD_PRIORITY)
            task.run()
        }, "precorder-sound").start()
        return Pending(task)
    }

    /** Whether the sound of the clip that [plan] makes can stay as it is in the original. */
    fun staysAsItIs(plan: SpeedPlan): Boolean =
        plan.startUs == 0L && plan.untilUs == Long.MAX_VALUE && plan.stretches().all { it.factor == 1.0 }

    /** The sound for the clip that [plan] makes of [original]; null if there is none. */
    fun forPlan(context: Context, original: ClipSource, plan: SpeedPlan, mode: SlowSound, onProgress: (Float) -> Unit = {}): Made? {
        val stretches = plan.stretches()
        return make(context, original, staysAsItIs(plan), mode, onProgress) { stretches }
    }

    /**
     * The sound for [original] played [timeScale] times slower from start to end; null if there is none. A time
     * lapse has no sound: nothing can be understood in it.
     */
    fun forWholeClip(context: Context, original: ClipSource, timeScale: Double, mode: SlowSound, onProgress: (Float) -> Unit = {}): Made? {
        if (timeScale < 1.0) return null
        return make(context, original, timeScale == 1.0, mode, onProgress) { soundUs -> listOf(SlowRegion(0L, soundUs, timeScale)) }
    }

    /**
     * [untouched]: the finished clip plays like the original from start to end, so its sound can stay as it is.
     * [stretchesOf] gives the stretches of the finished clip for sound that is this long.
     */
    private fun make(
        context: Context,
        original: ClipSource,
        untouched: Boolean,
        mode: SlowSound,
        onProgress: (Float) -> Unit,
        stretchesOf: (Long) -> List<SlowRegion>
    ): Made? {
        var extractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var writer: SoundCodec.AacWriter? = null
        val temp = ClipStore.newTemp(context)
        var kept = false
        try {
            val source = original.extractor().also { extractor = it }
            val audioIndex = TimecodeBurner.trackIndex(source, "audio/")
            if (audioIndex < 0) return null
            if (untouched) return Made(original, null)

            // Sound counts from the first picture, as everything about a clip does.
            var firstPictureUs = 0L
            val videoIndex = TimecodeBurner.trackIndex(source, "video/")
            if (videoIndex >= 0) {
                source.selectTrack(videoIndex)
                firstPictureUs = source.sampleTime.coerceAtLeast(0L)
                source.unselectTrack(videoIndex)
            }
            val pcm = SoundCodec.decode(source, audioIndex)
            source.release()
            extractor = null
            if (pcm.count == 0) return null

            val rate = pcm.rate
            // Where the first decoded sample lies among samples that count from the first picture.
            val lead = ((pcm.startUs - firstPictureUs) * rate / 1_000_000.0).roundToLong().toInt()
            val soundUs = (lead + pcm.count).coerceAtLeast(0) * 1_000_000L / rate
            val segments = stretchesOf(soundUs)
                .map { SoundSegment(samplesAt(it.startUs, rate), samplesAt(it.endUs, rate), it.factor) }
                .filter { it.end > it.start }
            if (segments.isEmpty()) return null
            val needed = segments.last().end
            val samples = if (lead == 0 && pcm.samples.size >= needed) {
                pcm.samples.also { if (pcm.count < needed) it.fill(0f, pcm.count, needed) }
            } else {
                FloatArray(needed).also { aligned ->
                    val from = max(0, -lead)
                    val until = min(pcm.count, needed - lead)
                    if (until > from) System.arraycopy(pcm.samples, from, aligned, from + lead, until - from)
                }
            }

            val total = SlowSoundRenderer.outputLength(segments).coerceAtLeast(1L)
            val output = MediaMuxer(temp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also { muxer = it }
            var track = -1
            var started = false
            var wrote = false
            val packer = SoundCodec.AacWriter(
                rate,
                onFormat = {
                    track = output.addTrack(it)
                    output.start()
                    started = true
                },
                onFrame = { buffer, info ->
                    output.writeSampleData(track, buffer, info)
                    wrote = true
                }
            ).also { writer = it }
            // The run-up of the encoder would make everything late (see SoundCodec.delaySamples): that many samples
            // are left out at the start and added as silence at the end, so the track stays as long as the pictures.
            val delay = (SoundCodec.delaySamples.toLong() * rate / SoundCodec.SAMPLE_RATE).toInt()
            var skip = delay
            var done = 0L
            var lastPercent = -1
            val startMs = System.currentTimeMillis()
            SlowSoundRenderer.render(samples, rate, segments, mode) { block, count ->
                val skipped = min(skip, count)
                skip -= skipped
                if (count > skipped) packer.write(block, skipped, count - skipped)
                done += count
                val percent = (done * 100 / total).toInt().coerceIn(0, 100)
                if (percent != lastPercent) {
                    lastPercent = percent
                    onProgress(percent / 100f)
                }
            }
            if (delay > skip) packer.write(FloatArray(delay - skip), 0, delay - skip)
            packer.finish()
            check(started && wrote) { "No sound written" }
            output.stop()
            Log.i(
                TAG,
                "SOUND ${mode.key}: ${needed * 1000L / rate} ms in ${segments.size} stretches -> ${total * 1000L / rate} ms " +
                    "in ${System.currentTimeMillis() - startMs} ms"
            )
            kept = true
            return Made(ClipSource.of(temp), temp)
        } catch (e: Throwable) {
            // A clip without sound is better than no clip, also when the memory does not hold a long sound.
            Log.w(TAG, "No sound for the finished clip", e)
            return null
        } finally {
            runCatching { writer?.release() }
            runCatching { muxer?.release() }
            runCatching { extractor?.release() }
            if (!kept) temp.delete()
        }
    }

    private fun samplesAt(timeUs: Long, rate: Int): Int = (timeUs * rate / 1_000_000.0).roundToInt()
}

/**
 * Two works that run side by side and report as one: the one that is further behind says how far both are.
 */
internal class SideBySide(private val onProgress: (Float) -> Unit) {
    private var first = 0f
    private var second = 0f

    @Synchronized
    fun first(done: Float) {
        first = done
        onProgress(min(first, second))
    }

    @Synchronized
    fun second(done: Float) {
        second = done
        onProgress(min(first, second))
    }
}

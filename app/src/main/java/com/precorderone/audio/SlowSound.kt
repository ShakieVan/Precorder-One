package com.precorderone.audio

import kotlin.math.min

/** How the sound of a slow-motion or time-lapse stretch is made. [key] is what the settings store. */
enum class SlowSound(val key: String) {
    /** Stretched or squeezed in time, the pitch as recorded. */
    PITCH_KEPT("pitch"),

    /**
     * Slowed or sped up like a tape: lower or higher by the factor. Slowed, it is exactly what the microphone heard;
     * sped up, what the faster tape can still hold of it.
     */
    NATURAL("natural");

    companion object {
        fun of(key: String?): SlowSound = values().firstOrNull { it.key == key } ?: PITCH_KEPT
    }
}

/**
 * Samples [start] until [end] (not included) of the recording, played [factor] times slower (1.0: as recorded).
 * Below 1 it is a time lapse: 0.25 plays four times faster.
 */
class SoundSegment(val start: Int, val end: Int, val factor: Double)

/**
 * Makes the sound of a clip with slow-motion and time-lapse regions. Free of Android classes, tested on the PC.
 *
 * The sound keeps step with the picture: every segment starts where the segments before it end, counted in whole
 * samples of the rounded sum, and inside a segment a moment of the recording is heard its distance from the
 * segment's start times the factor later. (With the pitch kept, a bang is heard exactly there and its first
 * hundredths of a second pass at the recording's speed, see [WarpMap].)
 */
object SlowSoundRenderer {
    private const val BLOCK = 4096

    /** At a join of recording and stretched sound both are the same already; this many samples blend them anyway. */
    private const val FADE = 64

    /** How many samples [render] writes for [segments]. */
    fun outputLength(segments: List<SoundSegment>): Long = outputStarts(segments).last()

    /**
     * The sound of a clip as it plays: [samples] is the mono recording (-1..1) at [sampleRate]; [segments] lie one
     * after the other without gaps (the first need not start at 0, the last need not end at samples.size: the clip
     * may be trimmed) and are written in order. [sink] gets consecutive blocks (array, count); the array may be reused.
     */
    fun render(samples: FloatArray, sampleRate: Int, segments: List<SoundSegment>, mode: SlowSound, sink: (FloatArray, Int) -> Unit) =
        render(samples, sampleRate, segments, mode, StretchOptions(), sink)

    internal fun render(
        samples: FloatArray,
        sampleRate: Int,
        segments: List<SoundSegment>,
        mode: SlowSound,
        options: StretchOptions,
        sink: (FloatArray, Int) -> Unit
    ) {
        // A factor that is no speed means "as recorded".
        var parts = segments.filter { it.end > it.start }.map { if (it.factor > 0.0) it else SoundSegment(it.start, it.end, 1.0) }
        if (parts.isEmpty()) return
        var starts = outputStarts(parts)
        // In a time lapse a part of a few samples may come out as no sample at all: it is not heard.
        if (parts.indices.any { starts[it + 1] == starts[it] }) {
            val all = starts
            val heard = parts.indices.filter { all[it + 1] > all[it] }
            if (heard.isEmpty()) return
            starts = LongArray(heard.size + 1) { if (it < heard.size) all[heard[it]] else all.last() }
            parts = heard.map { parts[it] }
        }
        val writer = Writer(sink)
        when (mode) {
            SlowSound.NATURAL -> parts.forEachIndexed { index, part ->
                val length = (starts[index + 1] - starts[index]).toInt()
                if (changed(part)) writer.atOtherSpeed(samples, part, length) else writer.recorded(samples, part.start, length)
            }
            SlowSound.PITCH_KEPT -> pitchKept(samples, sampleRate, parts, starts, options, writer)
        }
        writer.flush()
    }

    /**
     * Where each segment starts in the output, and behind the last one where the output ends: the rounded running
     * sum, so that rounding never adds up.
     */
    internal fun outputStarts(segments: List<SoundSegment>): LongArray {
        val starts = LongArray(segments.size + 1)
        var exact = 0.0
        segments.forEachIndexed { index, segment ->
            exact += (segment.end - segment.start).coerceAtLeast(0) * (if (segment.factor > 0.0) segment.factor else 1.0)
            starts[index + 1] = Math.round(exact)
        }
        return starts
    }

    /** Slow motion or time lapse: anything but the recording's own speed. */
    private fun changed(segment: SoundSegment) = segment.factor != 1.0

    /**
     * Slow-motion and time-lapse segments go through the stretcher in runs; a part at the recording's speed only
     * joins a run when it is too short to stand between two of them. Everything else is copied as it is. A run hands
     * over to the recording a little before its first and behind its last segment, where its own sound is the
     * recording already.
     */
    private fun pitchKept(
        samples: FloatArray,
        sampleRate: Int,
        parts: List<SoundSegment>,
        starts: LongArray,
        options: StretchOptions,
        writer: Writer
    ) {
        val reach = PitchKeptRun.reach(sampleRate) + FADE
        val shortest = 4 * reach
        val block = FloatArray(BLOCK)
        var index = 0
        // Samples at the start of the next copied part that the run before it has already written.
        var written = 0
        while (index < parts.size) {
            var lead = 0
            if (!changed(parts[index])) {
                val length = (starts[index + 1] - starts[index]).toInt()
                val runFollows = index + 1 < parts.size && changed(parts[index + 1])
                // The run that follows starts inside this part.
                if (runFollows) lead = min(reach, length - written)
                writer.recorded(samples, parts[index].start + written, length - written - lead)
                written = 0
                index++
                if (!runFollows) continue
            }
            val next = run(samples, sampleRate, parts, starts, index, lead, reach, shortest, options, writer, block)
            index = next.first
            written = next.second
        }
    }

    /**
     * Writes the run that starts with segment [first], beginning [lead] samples before it. Returns the segment that
     * comes next and how many of its samples are written already.
     */
    private fun run(
        samples: FloatArray,
        sampleRate: Int,
        parts: List<SoundSegment>,
        starts: LongArray,
        first: Int,
        lead: Int,
        reach: Int,
        shortest: Int,
        options: StretchOptions,
        writer: Writer,
        block: FloatArray
    ): Pair<Int, Int> {
        var last = first
        while (last + 1 < parts.size) {
            val next = parts[last + 1]
            val joins = changed(next) ||
                (next.end - next.start < shortest && last + 2 < parts.size && changed(parts[last + 2]))
            if (!joins) break
            last++
        }
        val following = if (last + 1 < parts.size) (starts[last + 2] - starts[last + 1]).toInt() else 0
        val tail = min(reach, following)
        val segments = parts.subList(first, last + 1)
        val runStarts = LongArray(segments.size + 1) { starts[first + it] - starts[first] }
        val length = runStarts.last().toInt()
        val stretcher = PitchKeptRun(samples, sampleRate, segments, runStarts, -lead, BLOCK, options)

        var position = -lead
        val end = length + tail
        while (position < end) {
            val count = min(BLOCK, end - position)
            stretcher.read(block, count)
            // At both ends of the run its sound has become the recording; blend the two over a few samples.
            for (i in 0 until count) {
                val at = position + i
                val fadeIn = at + lead
                val fadeOut = end - 1 - at
                if (lead > 0 && fadeIn < FADE) {
                    val weight = (fadeIn + 0.5f) / FADE
                    block[i] = block[i] * weight + sample(samples, segments.first().start + at) * (1f - weight)
                } else if (tail > 0 && fadeOut < FADE) {
                    val weight = (fadeOut + 0.5f) / FADE
                    block[i] = block[i] * weight + sample(samples, segments.last().end + at - length) * (1f - weight)
                }
            }
            writer.write(block, count)
            position += count
        }
        return Pair(last + 1, tail)
    }

    private fun sample(samples: FloatArray, index: Int): Float = if (index >= 0 && index < samples.size) samples[index] else 0f

    /** Collects the output in blocks for the sink. */
    private class Writer(private val sink: (FloatArray, Int) -> Unit) {
        private val block = FloatArray(BLOCK)
        private var filled = 0

        fun write(values: FloatArray, count: Int) {
            var done = 0
            while (done < count) {
                val part = min(count - done, BLOCK - filled)
                System.arraycopy(values, done, block, filled, part)
                filled += part
                done += part
                if (filled == BLOCK) flush()
            }
        }

        /** [count] samples of the recording from [from] on, as they are; silence where the recording ends. */
        fun recorded(samples: FloatArray, from: Int, count: Int) {
            for (i in 0 until count) put(sample(samples, from + i))
        }

        /** [segment] slowed down or sped up like a tape to [length] samples. */
        fun atOtherSpeed(samples: FloatArray, segment: SoundSegment, length: Int) {
            val step = (segment.end - segment.start).toDouble() / length
            if (step <= 1.0) {
                for (i in 0 until length) put(SincInterpolator.at(samples, segment.start + i * step))
            } else {
                for (i in 0 until length) put(SincInterpolator.at(samples, segment.start + i * step, step))
            }
        }

        private fun put(value: Float) {
            block[filled++] = value
            if (filled == BLOCK) flush()
        }

        fun flush() {
            if (filled > 0) sink(block, filled)
            filled = 0
        }
    }
}

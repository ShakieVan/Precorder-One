package com.precorderone.audio

import kotlin.math.abs
import kotlin.math.max

/**
 * Which moment of the recording is heard at which moment of the stretched sound, for one run of segments.
 *
 * It is a chain of straight pieces between knots. A slow-motion segment is one piece that rises slowly, a time-lapse
 * segment one that rises fast; around a bang lies a short piece that runs at the recording's own speed, so the bang
 * passes as it was recorded, with the bang itself exactly where the slow motion or the time lapse puts it. The
 * pieces next to it make up for that: in a slow motion they stretch a little more, in a time lapse they run faster
 * still. Positions are counted from the start of the run (stretched sound) and of the recording.
 */
internal class WarpMap private constructor(
    private val outAt: DoubleArray,
    private val inAt: DoubleArray,
    private val kinds: IntArray
) {
    private var hint = 0

    /**
     * The piece that holds the stretched position [out]: -1 before the first knot, [pieces] behind the last one.
     * Asked for rising positions this is quick.
     */
    fun pieceAt(out: Double): Int {
        if (out <= outAt[0]) return -1
        if (out >= outAt[outAt.size - 1]) return pieces
        if (out < outAt[hint]) hint = 0
        while (out >= outAt[hint + 1]) hint++
        return hint
    }

    val pieces: Int get() = kinds.size

    /** Before and behind the run the sound is the recording itself. */
    fun kind(piece: Int): Int = if (piece < 0 || piece >= pieces) RAW else kinds[piece]

    /** The recording position heard at [out], which lies in [piece]. */
    fun inputAt(piece: Int, out: Double): Double = when {
        piece < 0 -> inAt[0] + (out - outAt[0])
        piece >= pieces -> inAt[inAt.size - 1] + (out - outAt[outAt.size - 1])
        else -> inAt[piece] + (out - outAt[piece]) * (inAt[piece + 1] - inAt[piece]) / (outAt[piece + 1] - outAt[piece])
    }

    /** How many times slower than recorded [piece] plays. */
    fun stretch(piece: Int): Double {
        if (piece < 0 || piece >= pieces) return 1.0
        val length = inAt[piece + 1] - inAt[piece]
        return if (length <= 0.0) MAX_STRETCH else ((outAt[piece + 1] - outAt[piece]) / length).coerceAtMost(MAX_STRETCH)
    }

    /** Where the recording position [input] of a bang is heard, or -1 if no piece was made for it. */
    fun bangAt(input: Int): Double {
        for (piece in 0 until pieces) {
            if (kinds[piece] == STRETCH) continue
            if (input >= inAt[piece] && input <= inAt[piece + 1] && inAt[piece + 1] - inAt[piece] == outAt[piece + 1] - outAt[piece]) {
                return outAt[piece] + (input - inAt[piece])
            }
        }
        return -1.0
    }

    /**
     * A stretch around the bang at [pin] that runs at the recording's speed. [before] and [after]: how much of the
     * recording on either side the map needs at the least to get from its line to the zone and back (see [runIn]).
     */
    private class Zone(
        val outFrom: Double,
        val outTo: Double,
        val inFrom: Double,
        val inTo: Double,
        val kind: Int,
        val pin: Int,
        val before: Double = 0.0,
        val after: Double = 0.0
    )

    companion object {
        /** Slowed down or sped up: the stretcher makes this sound. */
        const val STRETCH = 0

        /** The recording itself, untouched. */
        const val RAW = 1

        /** The recording's own speed around a bang: what the bang makes louder is taken as recorded. */
        const val BANG = 2

        private const val MAX_STRETCH = 1000.0

        /** Bangs closer together than this many half zones share one zone or go without. */
        private const val ZONE_SPACING = 3

        /** After a bang the map is back on the line of its segment this many half zones later. */
        private const val RECOVERY = 6

        /**
         * Next to a bang a time lapse runs faster still, to make up for the bang's zone. What lies there never gets
         * less than this share of the time the time lapse alone would give it: a bang without that much room goes
         * without a zone. A small share, so that of two bangs in a row both are heard as bangs where that can be.
         */
        private const val LEAST_SHARE = 0.1

        /** Where there is room, the map takes this many times the least it needs, which leaves half the time. */
        private const val EASY_RUN_IN = (1.0 - LEAST_SHARE) / 0.5

        /**
         * How much of the recording the map needs at the least to make up for a zone that takes [excess] samples
         * more than the line of its segment gives it. Only a time lapse has to make up for a zone, by running faster:
         * a slow motion simply stretches what lies next to the zone a little more, however little that is.
         */
        private fun runIn(excess: Double, ratio: Double): Double =
            if (excess <= 0.0) 0.0 else excess / (ratio * (1.0 - LEAST_SHARE))

        /**
         * The map for [segments], which start in the stretched sound at [outStarts] (one entry more than segments:
         * the end). Each of [onsets] gets a zone of [halfZone] samples to either side if there is room: the strongest
         * first. A bang right at the border to a part that plays as recorded simply joins that part, as long as that
         * moves it by no more than [maxShift] samples.
         */
        fun build(segments: List<SoundSegment>, outStarts: LongArray, onsets: List<Onset>, halfZone: Int, maxShift: Int): WarpMap {
            val zones = ArrayList<Zone>()
            fun changed(index: Int) = index in segments.indices && segments[index].factor != 1.0
            for (onset in onsets.sortedByDescending { it.strength }) {
                val index = segments.indexOfFirst { onset.position >= it.start && onset.position < it.end && it.factor != 1.0 }
                if (index < 0) continue
                val segment = segments[index]
                val ratio = (outStarts[index + 1] - outStarts[index]).toDouble() / (segment.end - segment.start)
                // A time lapse that leaves nothing of the segment has no place for a bang either.
                if (ratio <= 0.0) continue
                val pin = onset.position
                if (zones.any { abs(it.pin - pin) < ZONE_SPACING * halfZone }) continue
                val pinOut = outStarts[index] + (pin - segment.start) * ratio
                // What a zone to either side of the bang takes more than the line gives it, and the room that costs.
                val room = runIn(halfZone * (1.0 - ratio), ratio)
                val roomBefore = pin - halfZone - room >= segment.start
                val roomAfter = pin + halfZone + room <= segment.end
                // The same for a zone that reaches from the bang to the border of the segment.
                val fromStart = runIn((pin + halfZone - segment.start) * (1.0 - ratio), ratio)
                val toEnd = runIn((segment.end - (pin - halfZone)) * (1.0 - ratio), ratio)
                val zone = when {
                    roomBefore && roomAfter ->
                        Zone(
                            pinOut - halfZone, pinOut + halfZone, (pin - halfZone).toDouble(), (pin + halfZone).toDouble(), BANG, pin,
                            room, room
                        )
                    !roomBefore && pin + halfZone + fromStart <= segment.end && !changed(index - 1) &&
                        (pin - segment.start) * abs(ratio - 1.0) <= maxShift ->
                        Zone(
                            outStarts[index].toDouble(), outStarts[index] + (pin + halfZone - segment.start).toDouble(),
                            segment.start.toDouble(), (pin + halfZone).toDouble(), RAW, pin, 0.0, fromStart
                        )
                    !roomAfter && pin - halfZone - toEnd >= segment.start && !changed(index + 1) &&
                        (segment.end - pin) * abs(ratio - 1.0) <= maxShift ->
                        Zone(
                            outStarts[index + 1] - (segment.end - (pin - halfZone)).toDouble(), outStarts[index + 1].toDouble(),
                            (pin - halfZone).toDouble(), segment.end.toDouble(), RAW, pin, toEnd, 0.0
                        )
                    else -> null
                } ?: continue
                // Zones keep half a zone apart, and those of a time lapse the room both need between them.
                if (zones.none {
                        zone.inFrom < it.inTo + max(halfZone.toDouble(), it.after + zone.before) &&
                            it.inFrom < zone.inTo + max(halfZone.toDouble(), zone.after + it.before)
                    }
                ) {
                    zones += zone
                }
            }

            val outAt = ArrayList<Double>()
            val inAt = ArrayList<Double>()
            val kinds = ArrayList<Int>()
            // A knot and the kind of the piece that starts at it.
            fun knot(out: Double, input: Double, kind: Int) {
                if (outAt.isNotEmpty() && out <= outAt.last()) {
                    kinds[kinds.size - 1] = kind
                    return
                }
                outAt += out
                inAt += input
                kinds += kind
            }
            segments.forEachIndexed { index, segment ->
                val plain = if (segment.factor != 1.0) STRETCH else RAW
                val length = segment.end - segment.start
                if (length <= 0) return@forEachIndexed
                val ratio = (outStarts[index + 1] - outStarts[index]).toDouble() / length
                fun onLine(input: Double) = outStarts[index] + (input - segment.start) * ratio
                knot(outStarts[index].toDouble(), segment.start.toDouble(), plain)
                val own = zones.filter { it.pin >= segment.start && it.pin < segment.end }.sortedBy { it.inFrom }
                // Back on the line after the usual stretch, or after as much as a time lapse likes to have for it.
                val recovery = (RECOVERY * halfZone).toDouble()
                fun before(zone: Zone) = max(recovery, EASY_RUN_IN * zone.before)
                fun after(zone: Zone) = max(recovery, EASY_RUN_IN * zone.after)
                own.forEachIndexed { number, zone ->
                    val freeFrom = if (number > 0) own[number - 1].inTo + after(own[number - 1]) else segment.start.toDouble()
                    if (zone.inFrom - before(zone) > freeFrom + halfZone) knot(onLine(zone.inFrom - before(zone)), zone.inFrom - before(zone), plain)
                    knot(zone.outFrom, zone.inFrom, zone.kind)
                    knot(zone.outTo, zone.inTo, plain)
                    val freeTo = if (number < own.lastIndex) own[number + 1].inFrom - before(own[number + 1]) else segment.end.toDouble()
                    if (zone.inTo + after(zone) < freeTo - halfZone) knot(onLine(zone.inTo + after(zone)), zone.inTo + after(zone), plain)
                }
            }
            val last = segments.last()
            knot(outStarts[segments.size].toDouble(), last.end.toDouble(), RAW)
            kinds.removeAt(kinds.size - 1)
            return WarpMap(outAt.toDoubleArray(), inAt.toDoubleArray(), kinds.toIntArray())
        }
    }
}

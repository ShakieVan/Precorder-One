package com.precorderone.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Stretches or squeezes one range of pitches of a recording in time without changing the pitch: a phase vocoder.
 *
 * The sound is cut into overlapping frames, a few hundredths of a second each. For a slow motion the frames are taken
 * from the recording close together and put into the stretched sound further apart ([map] says from where); for a
 * time lapse they are taken further apart than they are put together, so nothing is heard twice and what lies
 * between two of them is left out. So that they join without clicks or a hollow sound, each pitch in a frame gets the
 * phase it would have reached by then:
 *  - a pitch that was already loud in the frame before turns on by its own frequency, measured in the frame itself;
 *  - the pitches next to a loud one keep the phase they had relative to it in the recording, so a tone that spreads
 *    over several bins stays one tone. Loud pitches are served first (after Průša and Holighaus, "Phase Vocoder Done
 *    Right").
 * What [noise] calls noise is made anew with random phases: stretched like a tone, hiss would whistle.
 * Around a bang the frames run at the recording's speed, and what the bang made louder keeps the phase it was
 * recorded with, so the bang comes out as sharp as it went in.
 *
 * [gain] picks the range: one value per pitch from 0 Hz to half the sample rate ([window] + 1 values). Several
 * vocoders with different windows share the work: a long window tells low tones apart, a short one keeps fast
 * events in place.
 */
internal class BandVocoder(
    private val samples: FloatArray,
    private val window: Int,
    private val gain: FloatArray,
    private val map: WarpMap,
    private val noise: NoiseMap?,
    sampleRate: Int,
    firstOut: Int,
    largestRead: Int,
    seed: Int
) {
    private val fftSize = window * 2
    private val half = window / 2
    private val hop = window / 4
    private val fft = Fft(fftSize)
    private val lowest = (gain.indexOfFirst { it > 0f }).coerceAtLeast(1)
    private val highest = (gain.indexOfLast { it > 0f }).coerceAtMost(window - 1)
    private val binRadians = 2.0 * PI / fftSize

    /** The window a frame is cut out with, its slope (which measures frequencies) and the one a frame is put back with. */
    private val cut = DoubleArray(window) { 0.5 + 0.5 * cos(2.0 * PI * (it - half) / window) }
    private val slope = DoubleArray(window) { -PI / window * sin(2.0 * PI * (it - half) / window) }
    private val paste = DoubleArray(window) { cut[it] / OVERLAP_SUM }

    private val re = DoubleArray(fftSize)
    private val im = DoubleArray(fftSize)
    private val backRe = DoubleArray(fftSize)
    private val backIm = DoubleArray(fftSize)
    private var waiting = false
    private var waitingCenter = 0
    private val bins = window + 1

    // Each pitch of the current frame and of the one before: the recording's spectrum, its size, the frequency that
    // really sounds there and the direction (a point on the unit circle) it gets in the stretched sound.
    private val xr = DoubleArray(bins)
    private val xi = DoubleArray(bins)
    private var size = DoubleArray(bins)
    private var sizeBefore = DoubleArray(bins)
    private var frequency = DoubleArray(bins)
    private var frequencyBefore = DoubleArray(bins)
    private var ur = DoubleArray(bins)
    private var ui = DoubleArray(bins)
    private var urBefore = DoubleArray(bins)
    private var uiBefore = DoubleArray(bins)
    private val settled = BooleanArray(bins)
    private val struck = BooleanArray(bins)
    private val sizeBeforeBang = DoubleArray(bins)
    private val queueHead = IntArray(QUEUE_ROWS)
    private val queueNext = IntArray(2 * bins + 2)
    private var queueCount = 0
    private var queueTop = 0
    private var queueBase = 0
    private var primed = false
    private var bangPiece = Int.MIN_VALUE

    private val noiseBin = IntArray(bins) { bin ->
        if (noise == null) 0 else (bin * (sampleRate.toDouble() / fftSize) / noise.binHz + 0.5).toInt().coerceIn(0, noise.bins - 1)
    }
    private var random = seed or 1

    /** The stretched sound from [emitted] on, as far as frames have been added. */
    private val pending = DoubleArray(largestRead + window + hop)
    private var emitted = firstOut
    private var nextCenter = Math.floorDiv(firstOut - half, hop) * hop + hop

    /** Adds the next [count] samples of this band to [target]. */
    fun read(target: FloatArray, count: Int) {
        val end = emitted + count
        while (nextCenter - half < end) {
            frame(nextCenter)
            nextCenter += hop
        }
        pasteWaiting()
        for (i in 0 until count) target[i] += pending[i].toFloat()
        System.arraycopy(pending, count, pending, 0, pending.size - count)
        java.util.Arrays.fill(pending, pending.size - count, pending.size, 0.0)
        emitted = end
    }

    private fun frame(center: Int) {
        val piece = map.pieceAt(center.toDouble())
        val from = Math.round(map.inputAt(piece, center.toDouble())).toInt()
        analyse(from)
        val kind = map.kind(piece)
        if (!primed || kind == WarpMap.RAW) {
            asRecorded()
        } else {
            val bang = kind == WarpMap.BANG
            if (bang && piece != bangPiece) {
                bangPiece = piece
                System.arraycopy(sizeBefore, 0, sizeBeforeBang, 0, bins)
                java.util.Arrays.fill(struck, false)
            }
            turn(bang)
            mix(bang, from, map.stretch(piece))
        }
        primed = true
        paste(center)

        var swap = size
        size = sizeBefore
        sizeBefore = swap
        swap = frequency
        frequency = frequencyBefore
        frequencyBefore = swap
        swap = ur
        ur = urBefore
        urBefore = swap
        swap = ui
        ui = uiBefore
        uiBefore = swap
    }

    /**
     * The spectrum of the frame around [center] of the recording, and for each pitch the frequency that sounds
     * there: one transform does both, the frame cut with the window as the real part and with the window's slope as
     * the imaginary part.
     */
    private fun analyse(center: Int) {
        java.util.Arrays.fill(re, 0.0)
        java.util.Arrays.fill(im, 0.0)
        val mask = fftSize - 1
        for (i in 0 until window) {
            val index = center - half + i
            if (index < 0 || index >= samples.size) continue
            val value = samples[index].toDouble()
            // The middle of the frame sits at position 0, so a phase tells where in the frame something happens.
            val at = (i - half) and mask
            re[at] = cut[i] * value
            im[at] = slope[i] * value
        }
        fft.forward(re, im)
        for (bin in lowest - 1..highest + 1) {
            val mirror = (fftSize - bin) and mask
            val a = re[bin]
            val b = im[bin]
            val c = re[mirror]
            val d = im[mirror]
            val r = 0.5 * (a + c)
            val i = 0.5 * (b - d)
            val dr = 0.5 * (b + d)
            val di = 0.5 * (c - a)
            xr[bin] = r
            xi[bin] = i
            val power = r * r + i * i
            size[bin] = sqrt(power)
            val offset = if (power > 0.0) (di * r - dr * i) / power else 0.0
            frequency[bin] = bin * binRadians - offset.coerceIn(-MAX_OFFSET_BINS * binRadians, MAX_OFFSET_BINS * binRadians)
        }
    }

    /** The frame as it is in the recording. */
    private fun asRecorded() {
        clearSpectrum()
        for (bin in lowest..highest) {
            val magnitude = size[bin]
            if (magnitude > 0.0) {
                ur[bin] = xr[bin] / magnitude
                ui[bin] = xi[bin] / magnitude
            } else {
                ur[bin] = 1.0
                ui[bin] = 0.0
            }
            put(bin, xr[bin] * gain[bin], xi[bin] * gain[bin])
        }
    }

    /** Gives every pitch of the frame its direction, see the class comment. With [bang] the frame lies around a bang. */
    private fun turn(bang: Boolean) {
        var loudest = 0.0
        for (bin in lowest..highest) {
            if (size[bin] > loudest) loudest = size[bin]
            if (sizeBefore[bin] > loudest) loudest = sizeBefore[bin]
        }
        val silence = loudest * SILENCE
        queueCount = 0
        queueTop = 0
        queueBase = step(silence)
        java.util.Arrays.fill(queueHead, 0, (step(loudest) - queueBase + 2).coerceAtMost(queueHead.size), -1)
        var open = 0
        for (bin in lowest..highest) {
            val magnitude = size[bin]
            if (magnitude <= silence) {
                // Too soft to be heard: any direction will do.
                val r = nextRandom()
                ur[bin] = COS[r]
                ui[bin] = SIN[r]
                settled[bin] = true
            } else if (bang && (struck[bin] || magnitude > BANG_GAIN * sizeBeforeBang[bin])) {
                // What the bang makes louder keeps its recorded phase for the whole zone.
                struck[bin] = true
                ur[bin] = xr[bin] / magnitude
                ui[bin] = xi[bin] / magnitude
                settled[bin] = true
                push(bin * 2 + 1)
            } else {
                settled[bin] = false
                open++
                push(bin * 2)
            }
        }
        while (open > 0 && queueCount > 0) {
            val entry = pop()
            val bin = entry shr 1
            if (entry and 1 == 0) {
                if (settled[bin]) continue
                // Turned on from the frame before by the frequency that sounds here.
                val angle = hop * 0.5 * (frequencyBefore[bin] + frequency[bin])
                val c = cos(angle)
                val s = sin(angle)
                ur[bin] = urBefore[bin] * c - uiBefore[bin] * s
                ui[bin] = urBefore[bin] * s + uiBefore[bin] * c
                settled[bin] = true
                open--
                push(bin * 2 + 1)
            } else {
                if (bin > lowest && !settled[bin - 1]) {
                    lock(bin - 1, bin)
                    open--
                }
                if (bin < highest && !settled[bin + 1]) {
                    lock(bin + 1, bin)
                    open--
                }
            }
        }
    }

    /** [bin] gets the direction it has relative to its louder neighbour [anchor] in the recording. */
    private fun lock(bin: Int, anchor: Int) {
        // Recorded phase of bin minus that of anchor, as a direction.
        val pr = xr[bin] * xr[anchor] + xi[bin] * xi[anchor]
        val pi = xi[bin] * xr[anchor] - xr[bin] * xi[anchor]
        val length = sqrt(pr * pr + pi * pi)
        if (length > 0.0) {
            ur[bin] = (ur[anchor] * pr - ui[anchor] * pi) / length
            ui[bin] = (ur[anchor] * pi + ui[anchor] * pr) / length
        } else {
            ur[bin] = ur[anchor]
            ui[bin] = ui[anchor]
        }
        settled[bin] = true
        push(bin * 2 + 1)
    }

    /** Builds the frame's new spectrum: tones with their direction, noise with a random one. */
    private fun mix(bang: Boolean, center: Int, stretch: Double) {
        clearSpectrum()
        // Hardly stretched, noise still sounds like noise without help. Squeezed, it does not whistle, but its frames
        // no longer fit each other and it gets softer; made anew it keeps its loudness.
        val needed = if (stretch >= 1.0) {
            ((stretch - NOISE_FROM_STRETCH) / (NOISE_FULL_STRETCH - NOISE_FROM_STRETCH)).coerceIn(0.0, 1.0)
        } else {
            ((NOISE_FROM_SQUEEZE - stretch) / (NOISE_FROM_SQUEEZE - NOISE_FULL_SQUEEZE)).coerceIn(0.0, 1.0)
        }
        val noiseFrame = if (noise != null && needed > 0.0) noise.frameAt(center) else -1
        for (bin in lowest..highest) {
            val level = size[bin] * gain[bin]
            val share = if (noiseFrame < 0 || (bang && struck[bin])) 0.0 else noise!!.share(noiseFrame, noiseBin[bin]) * needed
            if (share <= 0.0) {
                put(bin, level * ur[bin], level * ui[bin])
            } else {
                val r = nextRandom()
                val tone = sqrt(1.0 - share)
                val hiss = sqrt(share) * NOISE_GAIN
                put(bin, level * (tone * ur[bin] + hiss * COS[r]), level * (tone * ui[bin] + hiss * SIN[r]))
            }
        }
    }

    // Two frames are turned back into sound by one transform, which halves that work: the first frame's spectrum
    // goes in as it is and comes out as the real part, the second goes in turned by a quarter circle and comes out
    // as the imaginary part.
    private fun clearSpectrum() {
        if (waiting) return
        java.util.Arrays.fill(backRe, 0.0)
        java.util.Arrays.fill(backIm, 0.0)
    }

    /** A pitch and its mirror image, which together make a real sound. */
    private fun put(bin: Int, r: Double, i: Double) {
        if (!waiting) {
            backRe[bin] = r
            backIm[bin] = i
            backRe[fftSize - bin] = r
            backIm[fftSize - bin] = -i
        } else {
            backRe[bin] -= i
            backIm[bin] += r
            backRe[fftSize - bin] += i
            backIm[fftSize - bin] += r
        }
    }

    /** The spectrum just built belongs to the frame around [center]: it waits for a second one, or goes out with the first. */
    private fun paste(center: Int) {
        if (!waiting) {
            waiting = true
            waitingCenter = center
        } else {
            fft.inverse(backRe, backIm)
            add(backRe, waitingCenter)
            add(backIm, center)
            waiting = false
        }
    }

    /** A frame that still waits for a second one goes out alone. */
    private fun pasteWaiting() {
        if (!waiting) return
        fft.inverse(backRe, backIm)
        add(backRe, waitingCenter)
        waiting = false
    }

    /** Adds a frame of sound to the stretched sound around [center]. */
    private fun add(frame: DoubleArray, center: Int) {
        val mask = fftSize - 1
        val start = center - half - emitted
        for (i in 0 until window) {
            val at = start + i
            if (at < 0) continue
            pending[at] += frame[(i - half) and mask] * paste[i]
        }
    }

    // The pitches waiting for their turn, the loudest first. An entry is 2 * bin for the pitch in the frame before and
    // 2 * bin + 1 for the pitch in this frame. They wait in rows by loudness, sixteen rows to each doubling: a sorted
    // heap would be exact to the last digit, but it took more time than everything else together.
    private fun step(loudness: Double): Int = (java.lang.Double.doubleToRawLongBits(loudness) ushr 48).toInt()

    private fun push(entry: Int) {
        val loudness = if (entry and 1 == 0) sizeBefore[entry shr 1] else size[entry shr 1]
        val row = (step(loudness) - queueBase).coerceIn(0, queueHead.size - 1)
        queueNext[entry] = queueHead[row]
        queueHead[row] = entry
        if (row > queueTop) queueTop = row
        queueCount++
    }

    private fun pop(): Int {
        while (queueHead[queueTop] < 0) queueTop--
        val entry = queueHead[queueTop]
        queueHead[queueTop] = queueNext[entry]
        queueCount--
        return entry
    }

    private fun nextRandom(): Int {
        // Xorshift: quick, and the same sound comes out every time a clip is rendered.
        random = random xor (random shl 13)
        random = random xor (random ushr 17)
        random = random xor (random shl 5)
        return random and (CIRCLE - 1)
    }

    private companion object {
        /** Frames a quarter window apart, each cut and pasted with the same window, add up to this. */
        const val OVERLAP_SUM = 1.5

        /** Softer than this share of the loudest pitch of a frame cannot be heard. */
        const val SILENCE = 1e-6

        /** Rows for everything between the loudest pitch and [SILENCE]: twenty doublings, and some to spare. */
        const val QUEUE_ROWS = 16 * 22

        /** A measured frequency further than this from its bin is a slip of the measurement. */
        const val MAX_OFFSET_BINS = 4.0

        /** A pitch belongs to a bang when the bang makes it this many times louder than it was. */
        const val BANG_GAIN = 2.0

        /** Noise is made anew from this stretch on, and fully from the second value on. */
        const val NOISE_FROM_STRETCH = 1.25
        const val NOISE_FULL_STRETCH = 2.0

        /** The same for a time lapse: from this stretch down, and fully from the second value down. */
        const val NOISE_FROM_SQUEEZE = 0.8
        const val NOISE_FULL_SQUEEZE = 0.5

        /**
         * A frame of noise made with random phases is spread over the whole transform, twice the window, and frames
         * of noise do not add up like those of a tone. This factor brings it back to the loudness it had.
         */
        val NOISE_GAIN = sqrt(8.0)

        const val CIRCLE = 1024
        val COS = DoubleArray(CIRCLE) { cos(2.0 * PI * it / CIRCLE) }
        val SIN = DoubleArray(CIRCLE) { sin(2.0 * PI * it / CIRCLE) }
    }
}

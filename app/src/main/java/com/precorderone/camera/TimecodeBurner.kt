package com.precorderone.camera

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * What [TimecodeBurner] makes of a clip: where the timecode goes ([timecode], null: none), which speed labels there
 * are ([labels], e.g. "Zeitlupe 4×") and, for each picture by its recording time since the first one, when it is
 * shown ([playbackUs]) and which label it carries ([labelAt]: index into [labels], -1 for none).
 *
 * With [minFrameGapUs] above 0 pictures that would follow each other faster than that are left out, see [FramePacer].
 * Only the pictures recorded from [fromUs] until [untilUs] go into the new clip, whose timecode counts from the
 * first of them.
 */
internal class BurnPlan(
    val timecode: Corner?,
    val labels: List<String>,
    val minFrameGapUs: Long = 0L,
    val fromUs: Long = 0L,
    val untilUs: Long = Long.MAX_VALUE,
    val playbackUs: (Long) -> Long,
    val labelAt: (Long) -> Int
) {
    /** The speed label sits in an upper corner: top right, or top left when the timecode is top right. */
    val speedCorner: Corner get() = if (timecode == Corner.TOP_RIGHT) Corner.TOP_LEFT else Corner.TOP_RIGHT

    companion object {
        /**
         * A clip stretched by [timeScale] from start to end (below 1: a time lapse), with [overlay]'s label on every
         * picture; [minFrameGapUs] as above, for a time lapse that brings more pictures than the clip is to show.
         */
        fun constant(overlay: ClipOverlay, timeScale: Double, minFrameGapUs: Long = 0L) = BurnPlan(
            timecode = overlay.timecode,
            labels = listOfNotNull(overlay.speedLabel),
            minFrameGapUs = minFrameGapUs,
            playbackUs = { clipUs -> (clipUs * timeScale).toLong() },
            labelAt = { if (overlay.speedLabel != null) 0 else -1 }
        )

        /**
         * A clip with slow-motion regions, cut as [plan] says: each region carries the label [labelOf] gives for its
         * factor (null: no labels at all), everything else plays as recorded and carries none.
         */
        fun regions(plan: SpeedPlan, timecode: Corner?, minFrameGapUs: Long, labelOf: ((Double) -> String)?): BurnPlan {
            val factors = if (labelOf != null) plan.regions.map { it.factor }.distinct() else emptyList()
            return BurnPlan(
                timecode = timecode,
                labels = factors.map { labelOf!!(it) },
                minFrameGapUs = minFrameGapUs,
                fromUs = plan.startUs,
                untilUs = plan.untilUs,
                playbackUs = plan::playbackUs,
                labelAt = { clipUs -> plan.regionAt(clipUs)?.let { factors.indexOf(it.factor) } ?: -1 }
            )
        }
    }
}

/**
 * Burns the running time and the speed label into a saved clip: decoder -> OpenGL (picture plus overlay) -> encoder
 * -> MP4.
 *
 * This happens when a clip is saved, never while recording: the live path (camera -> encoder surface -> ring) stays
 * as lean as it is. The picture never leaves the graphics memory; only the compressed frames pass through the CPU.
 */
internal object TimecodeBurner {
    private const val MIME_TYPE = "video/avc"
    private const val DEQUEUE_TIMEOUT_US = 10_000L
    private const val FRAME_WAIT_MS = 5_000L
    private const val STALL_TIMEOUT_MS = 15_000L
    private const val LEVEL_5_2_MACROBLOCKS_PER_SECOND = 2_073_600

    /**
     * Re-encodes [input] (a real-time clip as [ClipMuxer.write] makes it) into [output] with [overlay] in the
     * corners of the picture as it is shown with [orientationHint].
     *
     * The timecode counts the recording time from the first frame. The clip itself is stretched by [timeScale]
     * (recording fps / playback fps), so in slow motion the timecode runs slower than the playback; the dot of the
     * speed label blinks in the time of the playback. The sound track of [sound] (null: none) is copied as it is: it
     * has to be in the time of the new clip already, see [SlowSoundTrack].
     * Throws on failure; [output] is then incomplete.
     */
    fun burn(
        input: ClipSource,
        output: FileDescriptor,
        orientationHint: Int,
        timeScale: Double,
        frameRate: Int,
        bitRate: Int,
        overlay: ClipOverlay,
        sound: ClipSource? = null,
        onProgress: (Float) -> Unit = {}
    ) = burn(input, output, orientationHint, BurnPlan.constant(overlay, timeScale), frameRate, bitRate, sound, onProgress)

    /**
     * The same for any [plan]: slow motion in some regions only, each with its own label, pictures thinned out
     * where the clip plays at its own speed, and the clip cut at its ends.
     */
    fun burn(
        input: ClipSource,
        output: FileDescriptor,
        orientationHint: Int,
        plan: BurnPlan,
        frameRate: Int,
        bitRate: Int,
        sound: ClipSource? = null,
        onProgress: (Float) -> Unit = {}
    ) {
        var extractorRef: MediaExtractor? = null
        var audioExtractor: MediaExtractor? = null
        var decoderRef: MediaCodec? = null
        var encoderRef: MediaCodec? = null
        var encoderSurfaceRef: Surface? = null
        var stageRef: GlStage? = null
        var muxerRef: MediaMuxer? = null
        var failed = false
        var muxerStarted = false
        var wroteVideo = false
        try {
            val extractor = input.extractor().also { extractorRef = it }
            val videoIndex = trackIndex(extractor, "video/")
            check(videoIndex >= 0) { "No video track" }
            extractor.selectTrack(videoIndex)
            val sourceFormat = extractor.getTrackFormat(videoIndex)
            val width = sourceFormat.getInteger(MediaFormat.KEY_WIDTH)
            val height = sourceFormat.getInteger(MediaFormat.KEY_HEIGHT)
            val durationUs = if (sourceFormat.containsKey(MediaFormat.KEY_DURATION)) sourceFormat.getLong(MediaFormat.KEY_DURATION) else 0L
            // Recording time counts from the first picture of the file, also when the clip starts later.
            val firstPtsUs = extractor.sampleTime.coerceAtLeast(0L)
            if (plan.fromUs > 0L) extractor.seekTo(firstPtsUs + plan.fromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val shownUs = (if (plan.untilUs == Long.MAX_VALUE) durationUs else plan.untilUs) - plan.fromUs

            var soundFormat: MediaFormat? = null
            if (sound != null) {
                val source = sound.extractor().also { audioExtractor = it }
                val audioIndex = trackIndex(source, "audio/")
                if (audioIndex >= 0) {
                    source.selectTrack(audioIndex)
                    soundFormat = source.getTrackFormat(audioIndex)
                }
            }
            val audioFormat = soundFormat

            val encoder = MediaCodec.createEncoderByType(MIME_TYPE).also { encoderRef = it }
            encoder.configure(encoderFormat(sourceFormat, width, height, frameRate, bitRate), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val encoderSurface = encoder.createInputSurface().also { encoderSurfaceRef = it }
            encoder.start()

            val stage = GlStage(encoderSurface, width, height, orientationHint, plan).also { stageRef = it }

            // With a rotation in its format the decoder would turn the frames on their way to the surface. They have
            // to stay as stored; the turn remains a note in the new file, as in the original.
            sourceFormat.setInteger(MediaFormat.KEY_ROTATION, 0)
            val decoder = MediaCodec.createDecoderByType(sourceFormat.getString(MediaFormat.KEY_MIME)!!).also { decoderRef = it }
            decoder.configure(sourceFormat, stage.decoderSurface, null, 0)
            decoder.start()

            val muxer = MediaMuxer(output, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also { muxerRef = it }
            muxer.setOrientationHint(orientationHint)
            var videoTrack = -1
            var audioTrack = -1

            val info = MediaCodec.BufferInfo()
            val audioInfo = MediaCodec.BufferInfo()
            val audioBuffer = audioFormat?.let { ByteBuffer.allocateDirect(maxInputSize(it, 64 * 1024)) }
            val glyphs = IntArray(Timecode.LENGTH)
            val pacer = if (plan.minFrameGapUs > 0L) FramePacer(plan.minFrameGapUs) else null
            var inputDone = false
            var decoderDone = false
            var encoderDone = false
            var lastPercent = -1
            var lastActivityMs = SystemClock.elapsedRealtime()

            // Sound up to the picture that is written next, so both tracks lie side by side in the file.
            fun writeAudioUntil(videoPtsUs: Long) {
                val source = audioExtractor ?: return
                val buffer = audioBuffer ?: return
                if (audioTrack < 0) return
                while (true) {
                    val sampleTimeUs = source.sampleTime
                    if (sampleTimeUs < 0) return
                    val ptsUs = sampleTimeUs.coerceAtLeast(0L)
                    if (ptsUs > videoPtsUs) return
                    val size = source.readSampleData(buffer, 0)
                    if (size < 0) return
                    val flags = if ((source.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    audioInfo.set(0, size, ptsUs, flags)
                    muxer.writeSampleData(audioTrack, buffer, audioInfo)
                    source.advance()
                }
            }

            while (!encoderDone) {
                var active = false

                if (!inputDone) {
                    val inIndex = decoder.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (inIndex >= 0) {
                        val sampleTimeUs = extractor.sampleTime
                        // Past the cut at the end nothing needs decoding any more.
                        val pastEnd = sampleTimeUs >= 0 && sampleTimeUs - firstPtsUs >= plan.untilUs
                        val size = if (pastEnd) -1 else extractor.readSampleData(decoder.getInputBuffer(inIndex)!!, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inIndex, 0, size, sampleTimeUs, 0)
                            extractor.advance()
                        }
                        active = true
                    }
                }

                if (!decoderDone) {
                    val outIndex = decoder.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
                    if (outIndex >= 0) {
                        val clipUs = info.presentationTimeUs - firstPtsUs
                        // Decoding starts at the key frame before the cut; what lies before the cut is not shown.
                        val render = info.size > 0 && clipUs >= plan.fromUs && clipUs < plan.untilUs
                        val endOfStream = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val playbackUs = plan.playbackUs(clipUs)
                        // A picture that is left out never reaches the graphics chip.
                        val shown = render && (pacer?.keep(playbackUs) ?: true)
                        decoder.releaseOutputBuffer(outIndex, shown)
                        if (shown) {
                            stage.awaitFrame()
                            stage.draw(Timecode.glyphs(clipUs - plan.fromUs, glyphs), plan.labelAt(clipUs), SpeedLabel.dotVisible(playbackUs))
                            stage.present(playbackUs * 1000L)
                        }
                        if (render) {
                            if (shownUs > 0) {
                                val percent = ((clipUs - plan.fromUs) * 100 / shownUs).toInt().coerceIn(0, 100)
                                if (percent != lastPercent) {
                                    lastPercent = percent
                                    onProgress(percent / 100f)
                                }
                            }
                        }
                        if (endOfStream) {
                            encoder.signalEndOfInputStream()
                            decoderDone = true
                        }
                        active = true
                    }
                }

                // Without waiting while pictures still come in; the encoder must never run full.
                while (true) {
                    val encIndex = encoder.dequeueOutputBuffer(info, if (decoderDone) DEQUEUE_TIMEOUT_US else 0L)
                    if (encIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        check(!muxerStarted) { "Encoder changed its format twice" }
                        videoTrack = muxer.addTrack(encoder.outputFormat)
                        if (audioFormat != null) audioTrack = muxer.addTrack(audioFormat)
                        muxer.start()
                        muxerStarted = true
                        active = true
                    } else if (encIndex >= 0) {
                        val data = encoder.getOutputBuffer(encIndex)!!
                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (info.size > 0 && !isConfig) {
                            check(muxerStarted) { "Encoder delivered a frame before its format" }
                            writeAudioUntil(info.presentationTimeUs)
                            muxer.writeSampleData(videoTrack, data, info)
                            wroteVideo = true
                        }
                        val endOfStream = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        encoder.releaseOutputBuffer(encIndex, false)
                        active = true
                        if (endOfStream) {
                            encoderDone = true
                            break
                        }
                    } else {
                        break
                    }
                }

                val nowMs = SystemClock.elapsedRealtime()
                if (active) lastActivityMs = nowMs else check(nowMs - lastActivityMs < STALL_TIMEOUT_MS) { "Codecs stalled" }
            }
            check(wroteVideo) { "No picture written" }
            writeAudioUntil(Long.MAX_VALUE)
            onProgress(1f)
        } catch (e: Throwable) {
            failed = true
            throw e
        } finally {
            runCatching { decoderRef?.stop() }
            runCatching { decoderRef?.release() }
            runCatching { stageRef?.release() }
            runCatching { encoderRef?.stop() }
            runCatching { encoderRef?.release() }
            runCatching { encoderSurfaceRef?.release() }
            // stop() throws when nothing was written; the caller sees the first error instead.
            val stopError = if (muxerStarted && wroteVideo) runCatching { muxerRef?.stop() }.exceptionOrNull() else null
            runCatching { muxerRef?.release() }
            runCatching { extractorRef?.release() }
            runCatching { audioExtractor?.release() }
            if (stopError != null && !failed) throw stopError
        }
    }

    private fun encoderFormat(source: MediaFormat, width: Int, height: Int, frameRate: Int, bitRate: Int): MediaFormat {
        // The frame rate is only what the encoder plans with; the pictures bring their own times. Planning with more
        // macroblocks per second than H.264 level 5.2 allows makes the encoder pick level 6, and the one in the Galaxy
        // S10 then fails on the first picture (4032x2268 played at 60 fps, a time lapse). So it plans with a rate
        // inside level 5.2 and a bit rate lowered by the same share, which leaves every picture its bits. A clip
        // saved without overlay is no different: recorded at 30 fps, played at 60.
        val wantedRate = frameRate.coerceAtLeast(1)
        val macroblocks = ((width + 15) / 16) * ((height + 15) / 16)
        val plannedRate = min(wantedRate, LEVEL_5_2_MACROBLOCKS_PER_SECOND / macroblocks).coerceAtLeast(1)
        val plannedBitRate = (bitRate.toLong() * plannedRate / wantedRate).toInt()
        return MediaFormat.createVideoFormat(MIME_TYPE, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, plannedBitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, plannedRate)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            // Same colours as the original: otherwise decoder and encoder may each assume another standard.
            listOf(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.KEY_COLOR_RANGE, MediaFormat.KEY_COLOR_TRANSFER).forEach { key ->
                if (source.containsKey(key)) setInteger(key, source.getInteger(key))
            }
        }
    }

    internal fun trackIndex(extractor: MediaExtractor, mimePrefix: String): Int =
        (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(mimePrefix) == true
        } ?: -1

    internal fun maxInputSize(format: MediaFormat, fallback: Int): Int =
        if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtLeast(fallback) else fallback

    /** A piece of the atlas texture; v runs downwards, as the bitmap does. */
    private class Cell(val u0: Float, val v0: Float, val u1: Float, val v1: Float)

    /**
     * Everything the overlay is drawn from, in one texture: the glyphs 0..9 and the colon side by side, a filled cell
     * for the boxes behind the text and the dot; below them each speed label of [labelTexts] in one piece.
     */
    private class OverlayAtlas(textSize: Float, labelTexts: List<String>) {
        val digitWidth: Int
        val colonWidth: Int
        val glyphHeight: Int
        val dotSize: Int
        val labelWidths: List<Int>
        val bitmap: Bitmap
        val glyphs: Array<Cell>
        val solid: Cell
        val dot: Cell
        val labels: List<Cell>

        init {
            // Monospace: every digit is equally wide, so the text does not wobble while it counts. It is also the one
            // typeface a user's system font setting does not replace.
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                this.textSize = textSize
                color = Color.WHITE
                textAlign = Paint.Align.CENTER
            }
            val metrics = paint.fontMetricsInt
            glyphHeight = metrics.descent - metrics.ascent
            digitWidth = ceil((0..9).maxOf { paint.measureText(it.toString()) }).toInt()
            colonWidth = (digitWidth * 0.6f).roundToInt()
            dotSize = SpeedLabel.dotSize(glyphHeight)
            labelWidths = labelTexts.map { ceil(paint.measureText(it)).toInt() }
            val firstRow = 10 * (digitWidth + GAP) + colonWidth + GAP + SOLID_WIDTH + GAP + dotSize
            val width = max(firstRow, labelWidths.maxOrNull() ?: 0)
            val height = glyphHeight + labelTexts.size * (glyphHeight + GAP)
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            fun cell(x: Int, y: Int, cellWidth: Int, cellHeight: Int) =
                Cell(x / width.toFloat(), y / height.toFloat(), (x + cellWidth) / width.toFloat(), (y + cellHeight) / height.toFloat())

            var x = 0
            glyphs = Array(Timecode.COLON + 1) { glyph ->
                val cellWidth = if (glyph == Timecode.COLON) colonWidth else digitWidth
                canvas.drawText(if (glyph == Timecode.COLON) ":" else glyph.toString(), x + cellWidth / 2f, -metrics.ascent.toFloat(), paint)
                cell(x, 0, cellWidth, glyphHeight).also { x += cellWidth + GAP }
            }
            canvas.drawRect(x.toFloat(), 0f, (x + SOLID_WIDTH).toFloat(), glyphHeight.toFloat(), paint)
            // One point in the middle of the filled cell: a box has the same colour all over.
            val solidU = (x + SOLID_WIDTH / 2f) / width
            val solidV = glyphHeight / 2f / height
            solid = Cell(solidU, solidV, solidU, solidV)
            x += SOLID_WIDTH + GAP
            canvas.drawCircle(x + dotSize / 2f, dotSize / 2f, dotSize / 2f, paint)
            dot = cell(x, 0, dotSize, dotSize)
            paint.textAlign = Paint.Align.LEFT
            labels = labelTexts.mapIndexed { row, text ->
                val top = (row + 1) * (glyphHeight + GAP)
                canvas.drawText(text, 0f, (top - metrics.ascent).toFloat(), paint)
                cell(0, top, labelWidths[row], glyphHeight)
            }
        }

        private companion object {
            const val GAP = 2
            const val SOLID_WIDTH = 4
        }
    }

    /**
     * The OpenGL step between decoder and encoder, bound to the thread that creates it: [decoderSurface] takes the
     * decoded frames, [draw] paints the newest one with the overlay on the encoder's surface, [present] hands it over.
     */
    private class GlStage(
        encoderSurface: Surface,
        private val width: Int,
        private val height: Int,
        orientationHint: Int,
        private val plan: BurnPlan
    ) {
        private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var context: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        private val callbackThread = HandlerThread("precorder-timecode").apply { start() }
        private val lock = ReentrantLock()
        private val frameArrived = lock.newCondition()
        private var frameAvailable = false
        private var surfaceTexture: SurfaceTexture? = null
        var decoderSurface: Surface? = null
            private set

        private var videoProgram = 0
        private var overlayProgram = 0
        private var videoTexture = 0
        private var atlasTexture = 0
        private val texMatrix = FloatArray(16)
        private val videoVertices = floatBuffer(
            floatArrayOf(
                -1f, -1f, 0f, 0f,
                1f, -1f, 1f, 0f,
                -1f, 1f, 0f, 1f,
                1f, 1f, 1f, 1f
            )
        )
        private val overlayVertices = floatBuffer(FloatArray(MAX_OVERLAY_QUADS * VERTICES_PER_QUAD * FLOATS_PER_VERTEX))
        private val quad = FloatArray(VERTICES_PER_QUAD * FLOATS_PER_VERTEX)
        private val corners = FloatArray(8)
        private lateinit var atlas: OverlayAtlas
        private var timecodeLayout: TimecodeLayout? = null
        private var speedLayouts: List<SpeedLabelLayout> = emptyList()

        init {
            try {
                setUpEgl(encoderSurface)
                setUpGl(orientationHint)
            } catch (e: Exception) {
                release()
                throw e
            }
        }

        private fun setUpEgl(encoderSurface: Surface) {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(display != EGL14.EGL_NO_DISPLAY) { "No EGL display" }
            val version = IntArray(2)
            check(EGL14.eglInitialize(display, version, 0, version, 1)) { "EGL init failed" }
            val attributes = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] > 0) { "No EGL config for recording" }
            context = EGL14.eglCreateContext(
                display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
            )
            check(context != EGL14.EGL_NO_CONTEXT) { "No EGL context" }
            eglSurface = EGL14.eglCreateWindowSurface(display, configs[0], encoderSurface, intArrayOf(EGL14.EGL_NONE), 0)
            check(eglSurface != EGL14.EGL_NO_SURFACE) { "No EGL surface on the encoder" }
            check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) { "EGL makeCurrent failed" }
        }

        private fun setUpGl(orientationHint: Int) {
            videoProgram = program(VIDEO_VERTEX_SHADER, VIDEO_FRAGMENT_SHADER)
            overlayProgram = program(OVERLAY_VERTEX_SHADER, OVERLAY_FRAGMENT_SHADER)

            val textures = IntArray(2)
            GLES20.glGenTextures(2, textures, 0)
            videoTexture = textures[0]
            atlasTexture = textures[1]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTexture)
            setTextureParameters(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)

            val turned = orientationHint == 90 || orientationHint == 270
            atlas = OverlayAtlas(Timecode.textSize(if (turned) height else width, if (turned) width else height), plan.labels)
            timecodeLayout = plan.timecode?.let { corner ->
                TimecodeLayout(width, height, orientationHint, corner, atlas.digitWidth, atlas.colonWidth, atlas.glyphHeight)
            }
            speedLayouts = atlas.labelWidths.map { labelWidth ->
                SpeedLabelLayout(width, height, orientationHint, plan.speedCorner, labelWidth, atlas.dotSize, atlas.glyphHeight)
            }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, atlasTexture)
            setTextureParameters(GLES20.GL_TEXTURE_2D)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, atlas.bitmap, 0)
            atlas.bitmap.recycle()
            checkGl("textures")

            val texture = SurfaceTexture(videoTexture)
            surfaceTexture = texture
            // Without a handler the callback would go to the main thread, or get lost on a thread without a looper.
            texture.setOnFrameAvailableListener({
                lock.withLock {
                    frameAvailable = true
                    frameArrived.signalAll()
                }
            }, Handler(callbackThread.looper))
            decoderSurface = Surface(texture)
        }

        /** Waits for the frame the decoder was just told to render and makes it the current texture. */
        fun awaitFrame() {
            lock.withLock {
                var remainingNs = TimeUnit.MILLISECONDS.toNanos(FRAME_WAIT_MS)
                while (!frameAvailable) {
                    check(remainingNs > 0) { "Decoder delivered no frame" }
                    remainingNs = frameArrived.awaitNanos(remainingNs)
                }
                frameAvailable = false
            }
            surfaceTexture!!.updateTexImage()
        }

        /**
         * Paints the current frame with the timecode [glyphs] and speed label number [labelIndex] (-1: none), its dot
         * only if [dotVisible].
         */
        fun draw(glyphs: IntArray, labelIndex: Int, dotVisible: Boolean) {
            surfaceTexture!!.getTransformMatrix(texMatrix)
            GLES20.glViewport(0, 0, width, height)

            GLES20.glDisable(GLES20.GL_BLEND)
            GLES20.glUseProgram(videoProgram)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTexture)
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(videoProgram, "uTexMatrix"), 1, false, texMatrix, 0)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(videoProgram, "uTexture"), 0)
            bindVertices(videoProgram, "aPosition", "aTexCoord", videoVertices)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            // Boxes first, then all that is white, then the dot. From frame to frame only the cells of the timecode
            // change, and whether the dot is there.
            val timecode = timecodeLayout
            val speed = speedLayouts.getOrNull(labelIndex)
            val label = atlas.labels.getOrNull(labelIndex)
            var boxes = 0
            var whites = 0
            var dots = 0
            overlayVertices.clear()
            if (timecode != null) {
                putQuad(timecode.box, atlas.solid)
                boxes++
            }
            if (speed != null) {
                putQuad(speed.box, atlas.solid)
                boxes++
            }
            if (timecode != null) {
                for (slot in 0 until Timecode.LENGTH) {
                    timecode.glyph(slot, corners)
                    putQuad(corners, atlas.glyphs[glyphs[slot]])
                }
                whites += Timecode.LENGTH
            }
            if (speed != null && label != null) {
                putQuad(speed.text, label)
                whites++
                if (dotVisible) {
                    putQuad(speed.dot, atlas.dot)
                    dots++
                }
            }
            overlayVertices.flip()
            if (boxes == 0) return

            GLES20.glEnable(GLES20.GL_BLEND)
            // The atlas only carries coverage; colours are given premultiplied.
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            GLES20.glUseProgram(overlayProgram)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, atlasTexture)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(overlayProgram, "uAtlas"), 0)
            bindVertices(overlayProgram, "aPosition", "aUv", overlayVertices)
            val color = GLES20.glGetUniformLocation(overlayProgram, "uColor")
            GLES20.glUniform4f(color, 0f, 0f, 0f, BOX_ALPHA)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, boxes * VERTICES_PER_QUAD)
            GLES20.glUniform4f(color, 1f, 1f, 1f, 1f)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, boxes * VERTICES_PER_QUAD, whites * VERTICES_PER_QUAD)
            if (dots > 0) {
                GLES20.glUniform4f(color, DOT_RED, DOT_GREEN, DOT_BLUE, 1f)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, (boxes + whites) * VERTICES_PER_QUAD, dots * VERTICES_PER_QUAD)
            }
            checkGl("draw")
        }

        /** Hands the drawn picture to the encoder with its time in the new clip. */
        fun present(ptsNs: Long) {
            EGLExt.eglPresentationTimeANDROID(display, eglSurface, ptsNs)
            check(EGL14.eglSwapBuffers(display, eglSurface)) { "EGL swap failed" }
        }

        fun release() {
            runCatching { decoderSurface?.release() }
            runCatching { surfaceTexture?.release() }
            decoderSurface = null
            surfaceTexture = null
            if (display != EGL14.EGL_NO_DISPLAY) {
                // The display is shared with the app's own drawing, so it is not terminated here.
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglReleaseThread()
            }
            eglSurface = EGL14.EGL_NO_SURFACE
            context = EGL14.EGL_NO_CONTEXT
            display = EGL14.EGL_NO_DISPLAY
            callbackThread.quitSafely()
        }

        /** [corners]: top left, top right, bottom left, bottom right; as two triangles filled with the atlas [cell]. */
        private fun putQuad(corners: FloatArray, cell: Cell) {
            var offset = 0
            fun vertex(corner: Int, u: Float, v: Float) {
                quad[offset++] = corners[corner * 2]
                quad[offset++] = corners[corner * 2 + 1]
                quad[offset++] = u
                quad[offset++] = v
            }
            vertex(0, cell.u0, cell.v0)
            vertex(2, cell.u0, cell.v1)
            vertex(1, cell.u1, cell.v0)
            vertex(1, cell.u1, cell.v0)
            vertex(2, cell.u0, cell.v1)
            vertex(3, cell.u1, cell.v1)
            overlayVertices.put(quad)
        }

        private fun bindVertices(program: Int, positionName: String, texCoordName: String, vertices: FloatBuffer) {
            val stride = FLOATS_PER_VERTEX * 4
            val position = GLES20.glGetAttribLocation(program, positionName)
            val texCoord = GLES20.glGetAttribLocation(program, texCoordName)
            vertices.position(0)
            GLES20.glEnableVertexAttribArray(position)
            GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, stride, vertices)
            vertices.position(2)
            GLES20.glEnableVertexAttribArray(texCoord)
            GLES20.glVertexAttribPointer(texCoord, 2, GLES20.GL_FLOAT, false, stride, vertices)
            vertices.position(0)
        }

        private fun setTextureParameters(target: Int) {
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }

        private fun program(vertexSource: String, fragmentSource: String): Int {
            val program = GLES20.glCreateProgram()
            check(program != 0) { "No GL program" }
            GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, vertexSource))
            GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, fragmentSource))
            GLES20.glLinkProgram(program)
            val status = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
            check(status[0] == GLES20.GL_TRUE) { "GL program: " + GLES20.glGetProgramInfoLog(program) }
            return program
        }

        private fun shader(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            check(shader != 0) { "No GL shader" }
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            val status = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
            check(status[0] == GLES20.GL_TRUE) { "GL shader: " + GLES20.glGetShaderInfoLog(shader) }
            return shader
        }

        private fun checkGl(step: String) {
            val error = GLES20.glGetError()
            check(error == GLES20.GL_NO_ERROR) { "GL error 0x${Integer.toHexString(error)} at $step" }
        }

        private companion object {
            const val EGL_RECORDABLE_ANDROID = 0x3142
            const val FLOATS_PER_VERTEX = 4
            const val VERTICES_PER_QUAD = 6
            const val BOX_ALPHA = 0.5f

            // Two boxes, the nine characters of the timecode, the speed label in one piece and its dot.
            const val MAX_OVERLAY_QUADS = 2 + Timecode.LENGTH + 2

            // The dot: a signal red that stands out from the white text.
            const val DOT_RED = 1f
            const val DOT_GREEN = 0.23f
            const val DOT_BLUE = 0.19f

            fun floatBuffer(values: FloatArray): FloatBuffer =
                ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                    put(values)
                    position(0)
                }

            val VIDEO_VERTEX_SHADER = """
                attribute vec4 aPosition;
                attribute vec4 aTexCoord;
                uniform mat4 uTexMatrix;
                varying vec2 vTexCoord;
                void main() {
                    gl_Position = aPosition;
                    vTexCoord = (uTexMatrix * aTexCoord).xy;
                }
            """.trimIndent()

            val VIDEO_FRAGMENT_SHADER = """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                uniform samplerExternalOES uTexture;
                varying vec2 vTexCoord;
                void main() {
                    gl_FragColor = texture2D(uTexture, vTexCoord);
                }
            """.trimIndent()

            val OVERLAY_VERTEX_SHADER = """
                attribute vec2 aPosition;
                attribute vec2 aUv;
                varying vec2 vUv;
                void main() {
                    gl_Position = vec4(aPosition, 0.0, 1.0);
                    vUv = aUv;
                }
            """.trimIndent()

            val OVERLAY_FRAGMENT_SHADER = """
                precision mediump float;
                uniform sampler2D uAtlas;
                uniform vec4 uColor;
                varying vec2 vUv;
                void main() {
                    gl_FragColor = uColor * texture2D(uAtlas, vUv).a;
                }
            """.trimIndent()
        }
    }
}

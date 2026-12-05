package com.precorderone.data

import android.content.Context
import androidx.camera.core.CameraSelector
import androidx.preference.PreferenceManager
import com.precorderone.audio.SlowSound
import com.precorderone.camera.Corner

class SettingsRepository(context: Context) {
    private val prefs = PreferenceManager.getDefaultSharedPreferences(context)

    fun load(): PrecorderSettings = PrecorderSettings(
        loopSeconds = prefs.getString(KEY_LOOP_SECONDS, "5")?.toIntOrNull()?.coerceIn(5, 60) ?: 5,
        targetFps = prefs.getString(KEY_TARGET_FPS, "60")?.toIntOrNull()?.coerceIn(24, 240) ?: 60,
        playbackFps = prefs.getString(KEY_PLAYBACK_FPS, "30")?.toIntOrNull()?.coerceIn(24, 120) ?: 30,
        outputFolderUri = prefs.getString(KEY_OUTPUT_URI, null),
        lensFacing = prefs.getString(KEY_LENS_FACING, "back")
            ?.let { if (it == "front") CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK }
            ?: CameraSelector.LENS_FACING_BACK,
        cameraId = prefs.getString(KEY_CAMERA_ID, null),
        torchEnabled = prefs.getBoolean(KEY_TORCH, false),
        triggerWithVolumeDown = prefs.getBoolean(KEY_VOLUME_TRIGGER, true),
        aspectRatio = prefs.getString(KEY_ASPECT_RATIO, "16:9") ?: "16:9",
        postRollSeconds = prefs.getString(KEY_POST_ROLL, "0")?.toIntOrNull()?.coerceIn(0, 10) ?: 0,
        recordAudio = prefs.getBoolean(KEY_RECORD_AUDIO, true),
        timeLapse = prefs.getString(KEY_TIME_LAPSE, "1")?.toIntOrNull()?.takeIf { it in TIME_LAPSE_STEPS } ?: 1
    )

    /** False while the frame rate is still the preset, which not every camera offers. */
    fun hasStoredFps(): Boolean = prefs.contains(KEY_TARGET_FPS)

    /** UI-only option, kept out of [PrecorderSettings] so toggling it never restarts the camera. */
    fun showDiagnostics(): Boolean = prefs.getBoolean(KEY_SHOW_DIAGNOSTICS, false)

    /** Applied when a clip is saved, so it is kept out of [PrecorderSettings] too: switching it keeps the buffer. */
    fun burnTimecode(): Boolean = prefs.getBoolean(KEY_BURN_TIMECODE, true)

    fun setBurnTimecode(enabled: Boolean) = prefs.edit().putBoolean(KEY_BURN_TIMECODE, enabled).apply()

    /** Where the timecode stands in the picture; top left unless changed. */
    fun timecodeCorner(): Corner = Corner.of(prefs.getString(KEY_TIMECODE_CORNER, null))

    fun setTimecodeCorner(corner: Corner) = prefs.edit().putString(KEY_TIMECODE_CORNER, corner.key).apply()

    /** "Zeitlupe 8×" / "Zeitraffer 2×" in clips that do not play at the speed they were recorded at. */
    fun showSpeedLabel(): Boolean = prefs.getBoolean(KEY_SPEED_LABEL, true)

    fun setShowSpeedLabel(enabled: Boolean) = prefs.edit().putBoolean(KEY_SPEED_LABEL, enabled).apply()

    /** How sound is slowed down with the pictures: at its pitch, or lower as a tape played slowly. */
    fun slowSound(): SlowSound = SlowSound.of(prefs.getString(KEY_SLOW_SOUND, null))

    fun setSlowSound(mode: SlowSound) = prefs.edit().putString(KEY_SLOW_SOUND, mode.key).apply()

    /** Thumbnail and "Ansehen" open the app's own gallery with the editor; false: the phone's gallery, as before. */
    fun useOwnGallery(): Boolean = prefs.getString(KEY_GALLERY_APP, "own") != "system"

    /**
     * Whether a clip is saved with its original beside it ("…_Original.mp4"). Without its original a clip cannot be
     * edited later.
     */
    fun keepOriginal(): Boolean = prefs.getBoolean(KEY_KEEP_ORIGINAL, true)

    /**
     * Whether the finished clip is made right when a recording is saved. Without an original there is nothing else
     * to save, so then always; with one it can be left for the editor, which saves the recording much faster.
     */
    fun autoResult(): Boolean = !keepOriginal() || prefs.getBoolean(KEY_AUTO_RESULT, true)

    /** Sound is on but the microphone was not allowed: off again, so the settings say what happens. */
    fun setRecordAudio(enabled: Boolean) = prefs.edit().putBoolean(KEY_RECORD_AUDIO, enabled).apply()

    /** The gallery as a list with file names; false: as a grid of pictures. */
    fun galleryAsList(): Boolean = prefs.getBoolean(KEY_GALLERY_LIST, false)

    fun setGalleryAsList(enabled: Boolean) = prefs.edit().putBoolean(KEY_GALLERY_LIST, enabled).apply()

    fun save(settings: PrecorderSettings) {
        prefs.edit()
            .putString(KEY_LOOP_SECONDS, settings.loopSeconds.toString())
            .putString(KEY_TARGET_FPS, settings.targetFps.toString())
            .putString(KEY_PLAYBACK_FPS, settings.playbackFps.toString())
            .putString(KEY_OUTPUT_URI, settings.outputFolderUri)
            .putString(KEY_LENS_FACING, if (settings.lensFacing == CameraSelector.LENS_FACING_FRONT) "front" else "back")
            .putString(KEY_CAMERA_ID, settings.cameraId)
            .putBoolean(KEY_TORCH, settings.torchEnabled)
            .putBoolean(KEY_VOLUME_TRIGGER, settings.triggerWithVolumeDown)
            .putString(KEY_ASPECT_RATIO, settings.aspectRatio)
            .putString(KEY_POST_ROLL, settings.postRollSeconds.toString())
            .putBoolean(KEY_RECORD_AUDIO, settings.recordAudio)
            .putString(KEY_TIME_LAPSE, settings.timeLapse.toString())
            .apply()
    }

    companion object {
        const val KEY_LOOP_SECONDS = "loop_seconds"
        const val KEY_TARGET_FPS = "target_fps"
        const val KEY_PLAYBACK_FPS = "playback_fps"
        const val KEY_OUTPUT_URI = "output_uri"
        const val KEY_LENS_FACING = "lens_facing"
        const val KEY_CAMERA_ID = "camera_id"
        const val KEY_TORCH = "torch"
        const val KEY_VOLUME_TRIGGER = "volume_trigger"
        const val KEY_ASPECT_RATIO = "aspect_ratio"
        const val KEY_SHOW_DIAGNOSTICS = "show_diagnostics"
        const val KEY_POST_ROLL = "post_roll"
        const val KEY_RECORD_AUDIO = "record_audio"
        const val KEY_BURN_TIMECODE = "burn_timecode"
        const val KEY_TIMECODE_CORNER = "timecode_corner"
        const val KEY_SPEED_LABEL = "speed_label"
        const val KEY_GALLERY_APP = "gallery_app"
        const val KEY_KEEP_ORIGINAL = "keep_original"
        const val KEY_SLOW_SOUND = "slow_sound"
        const val KEY_TIME_LAPSE = "time_lapse"
        const val KEY_AUTO_RESULT = "auto_result"
        const val KEY_GALLERY_LIST = "gallery_list"

        /** 1: no time lapse. */
        val TIME_LAPSE_STEPS = listOf(1, 2, 4)
    }
}

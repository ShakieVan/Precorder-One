package com.precorderone.data

data class PrecorderSettings(
    val loopSeconds: Int = 5,
    val targetFps: Int = 60,
    val playbackFps: Int = 30,
    val outputFolderUri: String? = null,
    val lensFacing: Int = androidx.camera.core.CameraSelector.LENS_FACING_BACK,
    val cameraId: String? = null,
    val torchEnabled: Boolean = false,
    val triggerWithVolumeDown: Boolean = true,
    val aspectRatio: String = "16:9",
    /** Seconds recorded after the trigger before the clip is saved. */
    val postRollSeconds: Int = 0,
    /** Microphone into its own ring buffer; the sound is slowed down or sped up with the pictures. */
    val recordAudio: Boolean = true,
    /** The saved clip plays this many times faster than recorded (2, 4); 1: no time lapse. */
    val timeLapse: Int = 1
) {
    /**
     * How many times slower than recorded the saved clip plays; below 1 it plays faster. A time lapse that is set
     * wins; otherwise every recorded picture is shown once at [playbackFps]: 120 -> 30 fps is 4× slow motion, real
     * time stays real time, and a recording with fewer pictures than the playback shows runs faster.
     */
    val timeScale: Double
        get() = if (timeLapse > 1) 1.0 / timeLapse else targetFps.toDouble() / playbackFps.coerceAtLeast(1)
}

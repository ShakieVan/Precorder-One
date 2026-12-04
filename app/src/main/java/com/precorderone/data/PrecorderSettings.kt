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
    /** Microphone into its own ring buffer; in slow motion the sound is slowed down with the pictures. */
    val recordAudio: Boolean = false
)

package com.precorderone.ui

import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.precorderone.R
import com.precorderone.camera.ClipItem
import com.precorderone.camera.ClipLibrary
import com.precorderone.camera.ClipOverlay
import com.precorderone.camera.ClipRenderer
import com.precorderone.camera.ClipStore
import com.precorderone.camera.Corner
import com.precorderone.camera.SlowRegion
import com.precorderone.camera.SpeedLabel
import com.precorderone.camera.SpeedPlan
import com.precorderone.camera.SpeedRegions
import com.precorderone.camera.Timecode
import com.precorderone.data.SettingsRepository
import com.precorderone.databinding.ActivityClipBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.text.DecimalFormatSymbols
import java.util.Date

/**
 * Plays one saved clip and, while its original is kept, lets the user set where it runs in slow motion.
 *
 * With an original the player shows the original, not the finished clip: it slows down inside the regions on the
 * timeline, so what is seen is what "Speichern" then burns into the finished clip, together with the label and the
 * timecode. A clip without original only plays.
 */
class ClipActivity : AppCompatActivity(), SurfaceHolder.Callback, TimelineView.Listener {
    private lateinit var binding: ActivityClipBinding
    private lateinit var clipUri: Uri
    private var clipName: String? = null
    private var original: File? = null
    private var recordFps = 30
    private var factors: List<Int> = emptyList()

    private var regions: List<SlowRegion> = emptyList()
    private var savedRegions: List<SlowRegion> = emptyList()
    private var durationUs = 0L
    private var rendering = false

    private var player: MediaPlayer? = null
    private var prepared = false
    private var playing = false
    private var resumePlaying = true
    private var positionMs = 0
    private var appliedSpeed = 0f
    private var touching = false
    private var playingBeforeTouch = false
    private var seekRunning = false
    private var pendingSeekMs = -1

    private val decimalSeparator = DecimalFormatSymbols.getInstance().decimalSeparator
    private val ticker = object : Runnable {
        override fun run() {
            tick()
            binding.root.postOnAnimation(this)
        }
    }

    private val backGuard = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            // Nothing leaves while the clip is being written.
            if (rendering) return
            MaterialAlertDialogBuilder(this@ClipActivity)
                .setTitle(R.string.clip_discard_title)
                .setPositiveButton(R.string.clip_discard) { _, _ -> finish() }
                .setNegativeButton(R.string.clip_keep_editing, null)
                .show()
        }
    }

    private val isDirty: Boolean get() = regions != savedRegions

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.data
        if (uri == null) {
            finish()
            return
        }
        clipUri = uri
        binding = ActivityClipBinding.inflate(layoutInflater)
        setContentView(binding.root)
        onBackPressedDispatcher.addCallback(this, backGuard)

        val name = ClipLibrary.nameOf(this, uri)
        clipName = name
        original = name?.let { ClipStore.original(this, it) }
        val meta = name?.let { ClipStore.meta(this, it) }
        recordFps = meta?.recordFps ?: 30
        factors = SpeedPlan.factorsFor(recordFps)

        val savedAt = name?.let { ClipItem(it, uri, 0L, original).savedAtMs } ?: 0L
        binding.title.text = if (savedAt > 0L) {
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(savedAt))
        } else {
            name.orEmpty()
        }

        val editable = original != null
        binding.timeline.listener = this
        binding.timeline.editable = editable
        binding.editRow.visibility = if (editable) View.VISIBLE else View.GONE
        binding.btnSave.visibility = if (editable) View.VISIBLE else View.GONE
        binding.hint.setText(if (editable) R.string.clip_edit_hint else R.string.clip_no_original)

        original?.let { file ->
            // The exact length; the player only tells it in milliseconds, and only once it is ready.
            durationUs = runCatching { ClipRenderer.describe(file).durationUs }.getOrDefault(0L)
            regions = SpeedPlan(meta?.regions.orEmpty(), durationUs).regions
            savedRegions = regions
        }

        binding.btnBack.setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.btnShare.setOnClickListener { share() }
        binding.btnDelete.setOnClickListener { confirmDelete() }
        binding.btnSave.setOnClickListener { save() }
        binding.btnAddRegion.setOnClickListener { addRegion() }
        binding.btnRemoveRegion.setOnClickListener { removeRegion() }
        binding.videoFrame.setOnClickListener { if (playing) pause() else play() }
        binding.video.holder.addCallback(this)

        buildFactorChips()
        showRegions(selected = if (regions.size == 1) 0 else -1)
        loadTimelinePictures()
    }

    override fun onResume() {
        super.onResume()
        placeSpeedBadge()
        binding.root.postOnAnimation(ticker)
    }

    /** The note of a slow-motion region lies on the picture, in the corner the saved clip shows its label in. */
    private fun placeSpeedBadge() {
        val repository = SettingsRepository(this)
        val timecode = if (repository.burnTimecode()) repository.timecodeCorner() else null
        val side = if (ClipOverlay(timecode, null).speedCorner == Corner.TOP_LEFT) Gravity.LEFT else Gravity.RIGHT
        val params = binding.speedBadge.layoutParams as FrameLayout.LayoutParams
        if (params.gravity != (Gravity.TOP or side)) {
            params.gravity = Gravity.TOP or side
            binding.speedBadge.layoutParams = params
        }
    }

    override fun onPause() {
        super.onPause()
        binding.root.removeCallbacks(ticker)
        if (playing) {
            pause()
            resumePlaying = true
        }
    }

    // --- Player ---

    override fun surfaceCreated(holder: SurfaceHolder) {
        val mediaPlayer = MediaPlayer()
        player = mediaPlayer
        prepared = false
        runCatching {
            val file = original
            if (file != null) mediaPlayer.setDataSource(file.absolutePath) else mediaPlayer.setDataSource(this, clipUri)
            mediaPlayer.setDisplay(holder)
            mediaPlayer.isLooping = true
            mediaPlayer.setOnVideoSizeChangedListener { _, width, height ->
                if (width > 0 && height > 0) binding.video.setAspectRatio(width.toFloat() / height)
            }
            mediaPlayer.setOnSeekCompleteListener {
                seekRunning = false
                if (pendingSeekMs >= 0) seekTo(pendingSeekMs)
            }
            mediaPlayer.setOnPreparedListener {
                prepared = true
                if (durationUs <= 0L) durationUs = it.duration * 1000L
                binding.timeline.durationUs = durationUs
                if (positionMs > 0) seekTo(positionMs)
                if (resumePlaying && !rendering) play() else showPlayIcon()
            }
            mediaPlayer.setOnErrorListener { _, what, extra ->
                Log.w(TAG, "Player error $what/$extra")
                Toast.makeText(this, R.string.clip_play_failed, Toast.LENGTH_LONG).show()
                true
            }
            mediaPlayer.prepareAsync()
        }.onFailure {
            Log.w(TAG, "Clip cannot be played", it)
            Toast.makeText(this, R.string.clip_play_failed, Toast.LENGTH_LONG).show()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (prepared) positionMs = runCatching { player?.currentPosition ?: 0 }.getOrDefault(0)
        resumePlaying = resumePlaying || playing
        playing = false
        prepared = false
        seekRunning = false
        pendingSeekMs = -1
        runCatching { player?.release() }
        player = null
    }

    private fun play() {
        val mediaPlayer = player ?: return
        if (!prepared) return
        runCatching { mediaPlayer.start() }
        playing = true
        resumePlaying = false
        // The speed is set anew on the next tick.
        appliedSpeed = 0f
        showPlayIcon()
    }

    private fun pause() {
        if (prepared) runCatching { player?.pause() }
        playing = false
        resumePlaying = false
        showPlayIcon()
    }

    private fun showPlayIcon() {
        binding.playIcon.visibility = if (playing || rendering) View.GONE else View.VISIBLE
    }

    /** One seek at a time: the newest wish waits until the player has shown the last one. */
    private fun seekTo(ms: Int) {
        val mediaPlayer = player ?: return
        if (!prepared) return
        if (seekRunning) {
            pendingSeekMs = ms
            return
        }
        pendingSeekMs = -1
        seekRunning = true
        runCatching { mediaPlayer.seekTo(ms.toLong(), MediaPlayer.SEEK_CLOSEST) }.onFailure { seekRunning = false }
    }

    /** Every picture of the display: where the player is, and how fast it has to run there. */
    private fun tick() {
        val mediaPlayer = player ?: return
        if (!prepared) return
        val clipUs = if (touching) binding.timeline.playheadUs else runCatching { mediaPlayer.currentPosition * 1000L }.getOrDefault(0L)
        if (!touching) binding.timeline.playheadUs = clipUs
        val region = regions.firstOrNull { clipUs >= it.startUs && clipUs < it.endUs }
        binding.timeText.text = getString(R.string.clip_time, Timecode.text(clipUs), Timecode.text(durationUs))
        if (region != null) {
            binding.speedBadge.text = slowMotionLabel(region.factor)
            binding.speedBadge.visibility = View.VISIBLE
        } else {
            binding.speedBadge.visibility = View.GONE
        }
        if (playing) {
            // Only while it plays: a speed given to a paused player would start it.
            val speed = if (region != null) (1.0 / region.factor).toFloat() else 1f
            if (speed != appliedSpeed) {
                runCatching { mediaPlayer.playbackParams = PlaybackParams().setSpeed(speed) }
                    .onFailure { Log.w(TAG, "Speed $speed not accepted", it) }
                appliedSpeed = speed
            }
        }
    }

    private fun slowMotionLabel(factor: Double): String =
        getString(R.string.overlay_slow_motion, SpeedLabel.factor(factor, decimalSeparator))

    // --- Timeline ---

    override fun onTouchStart() {
        touching = true
        playingBeforeTouch = playing
        if (playing) pause()
    }

    override fun onSeek(clipUs: Long) = seekTo((clipUs / 1000L).toInt())

    override fun onTouchEnd() {
        touching = false
        if (playingBeforeTouch) play()
    }

    override fun onRegionsChanged(regions: List<SlowRegion>) {
        this.regions = regions
        updateEditState()
    }

    override fun onRegionSelected(index: Int) = showRegions(index)

    private fun loadTimelinePictures() {
        lifecycleScope.launch {
            val pictures = withContext(Dispatchers.IO) {
                runCatching {
                    val retriever = MediaMetadataRetriever()
                    try {
                        val file = original
                        if (file != null) retriever.setDataSource(file.absolutePath) else retriever.setDataSource(this@ClipActivity, clipUri)
                        val lengthUs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.times(1000L) ?: 0L
                        (0 until TIMELINE_PICTURES).mapNotNull { index ->
                            val atUs = lengthUs * (2 * index + 1) / (2 * TIMELINE_PICTURES)
                            retriever.getScaledFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, PICTURE_PX, PICTURE_PX)
                        }
                    } finally {
                        retriever.release()
                    }
                }.getOrDefault(emptyList<Bitmap>())
            }
            binding.timeline.thumbnails = pictures
        }
    }

    // --- Regions ---

    private fun buildFactorChips() {
        factors.forEach { factor ->
            val chip = layoutInflater.inflate(R.layout.item_choice_chip, binding.factorGroup, false) as Chip
            chip.id = View.generateViewId()
            chip.tag = factor
            chip.text = getString(R.string.clip_factor, factor)
            chip.setOnClickListener {
                val index = binding.timeline.selected
                if (index in regions.indices) {
                    regions = SpeedRegions.setFactor(regions, index, factor.toDouble())
                    showRegions(index)
                }
            }
            binding.factorGroup.addView(chip)
        }
    }

    /** Puts [regions] on the timeline with region [selected] (-1: none) in hand, and the buttons in line with it. */
    private fun showRegions(selected: Int) {
        binding.timeline.regions = regions
        binding.timeline.selected = selected
        val region = regions.getOrNull(selected)
        binding.factorGroup.visibility = if (region != null) View.VISIBLE else View.INVISIBLE
        binding.btnRemoveRegion.visibility = if (region != null) View.VISIBLE else View.INVISIBLE
        if (region != null) {
            for (index in 0 until binding.factorGroup.childCount) {
                val chip = binding.factorGroup.getChildAt(index) as Chip
                chip.isChecked = (chip.tag as Int).toDouble() == region.factor
            }
        }
        appliedSpeed = 0f
        updateEditState()
    }

    private fun updateEditState() {
        binding.btnSave.isEnabled = isDirty && !rendering
        backGuard.isEnabled = isDirty || rendering
    }

    private fun addRegion() {
        val atUs = binding.timeline.playheadUs
        val length = (durationUs / 5).coerceAtLeast(3 * SpeedPlan.MIN_REGION_US)
        // Four times slower where the recording has the pictures for it, otherwise as slow as it goes.
        val factor = (factors.lastOrNull { it <= 4 } ?: 2).toDouble()
        val added = SpeedRegions.add(regions, durationUs, atUs, length, factor)
        if (added == null) {
            Toast.makeText(this, R.string.clip_no_room, Toast.LENGTH_SHORT).show()
            return
        }
        regions = added
        showRegions(added.indexOfFirst { atUs >= it.startUs && atUs <= it.endUs })
    }

    private fun removeRegion() {
        val index = binding.timeline.selected
        if (index !in regions.indices) return
        regions = SpeedRegions.remove(regions, index)
        showRegions(-1)
    }

    // --- Save, share, delete ---

    private fun save() {
        val name = clipName ?: return
        val file = original ?: return
        if (rendering) return
        val wanted = regions
        val repository = SettingsRepository(this)
        val overlay = ClipRenderer.Overlay(
            timecode = if (repository.burnTimecode()) repository.timecodeCorner() else null,
            labelOf = if (repository.showSpeedLabel()) ::slowMotionLabel else null
        )
        pause()
        setRendering(true, 0)
        lifecycleScope.launch {
            val done = withContext(Dispatchers.IO) {
                ClipRenderer.render(applicationContext, name, clipUri, file, recordFps, wanted, overlay) { progress ->
                    runOnUiThread { setRendering(true, (progress * 100).toInt()) }
                }
            }
            if (done) savedRegions = wanted
            setRendering(false, 0)
            Toast.makeText(this@ClipActivity, if (done) R.string.saved_success else R.string.saved_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun setRendering(active: Boolean, percent: Int) {
        if (!active && !rendering) return
        rendering = active
        binding.renderPanel.visibility = if (active) View.VISIBLE else View.GONE
        binding.renderText.text = getString(R.string.clip_rendering, percent.coerceIn(0, 100))
        binding.renderProgress.setProgressCompat(percent.coerceIn(0, 100), true)
        listOf(binding.btnShare, binding.btnDelete, binding.btnAddRegion, binding.btnRemoveRegion, binding.factorGroup, binding.timeline)
            .forEach { it.isEnabled = !active }
        if (active) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showPlayIcon()
        updateEditState()
    }

    private fun share() {
        val send = Intent(Intent.ACTION_SEND)
            .setType("video/mp4")
            .putExtra(Intent.EXTRA_STREAM, clipUri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(Intent.createChooser(send, getString(R.string.clip_share))) }
    }

    private fun confirmDelete() {
        val name = clipName ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.clip_delete_title)
            .setMessage(R.string.clip_delete_message)
            .setPositiveButton(R.string.clip_delete) { _, _ ->
                if (ClipLibrary.delete(this, ClipItem(name, clipUri, 0L, original))) {
                    finish()
                } else {
                    Toast.makeText(this, R.string.clip_delete_failed, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(R.string.clip_cancel, null)
            .show()
    }

    private companion object {
        const val TAG = "ClipActivity"
        const val TIMELINE_PICTURES = 8
        const val PICTURE_PX = 160
    }
}

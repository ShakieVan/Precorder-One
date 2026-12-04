package com.precorderone.ui

import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.precorderone.R
import com.precorderone.camera.ClipItem
import com.precorderone.camera.ClipLibrary
import com.precorderone.camera.ClipNotes
import com.precorderone.camera.ClipRenderer
import com.precorderone.camera.ClipSource
import com.precorderone.camera.ClipStore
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
import java.text.DateFormat
import java.text.DecimalFormatSymbols
import java.util.Date

/**
 * Shows one saved clip. A finished clip only plays. An original is edited here: where it runs in slow motion and
 * where it is cut at its ends.
 *
 * The original itself never changes. "Speichern" writes the edit into its notes, "Ergebnis speichern" also makes the
 * finished clip from it, with the timecode, the note of the slow motion and the sound as the app's settings say
 * (reachable from here through the button in the bar). The player shows the original and slows down inside the
 * regions on the timeline; what will be burnt in lies on the picture, so what is seen is what the finished clip shows.
 */
class ClipActivity : AppCompatActivity(), SurfaceHolder.Callback, TimelineView.Listener {
    private lateinit var binding: ActivityClipBinding
    private lateinit var repository: SettingsRepository
    private lateinit var clipUri: Uri
    private var clipName: String? = null

    /** The notes as the opened original holds them; null for a clip that is no original. */
    private var saved: ClipNotes? = null

    /** For a finished clip: its original, once it is found. */
    private var originalOfResult: ClipItem? = null

    /** For an original: whether the finished clip its notes name is still there. */
    private var resultExists = true
    private var hasSound = false
    private var factors: List<Int> = emptyList()

    private var regions: List<SlowRegion> = emptyList()
    private var cutStartUs = 0L

    /** Where the finished clip ends in the recording; the length of the recording while the end is not cut. */
    private var cutEndUs = 0L
    private var plan = SpeedPlan(emptyList(), 0L)
    private var showLabel = true
    private var durationUs = 0L
    private var rendering = false

    private var player: MediaPlayer? = null
    private var prepared = false
    private var playing = false
    private var resumePlaying = true
    private var positionMs = 0
    private var appliedSpeed = 0f
    private var appliedVolume = -1f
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
                .setPositiveButton(R.string.clip_save) { _, _ -> if (saveEdit()) finish() }
                .setNegativeButton(R.string.clip_discard) { _, _ -> finish() }
                .setNeutralButton(R.string.clip_keep_editing, null)
                .show()
        }
    }

    private val isEditor: Boolean get() = saved != null

    /** The edit as it stands on the timeline, as notes for the original. */
    private fun edited(): ClipNotes? =
        saved?.copy(regions = regions, trimStartUs = cutStartUs, trimEndUs = cutEndUs)?.tidied(durationUs)

    private val isDirty: Boolean get() = saved?.let { edited()?.edit != it.edit } ?: false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.data
        if (uri == null) {
            finish()
            return
        }
        clipUri = uri
        repository = SettingsRepository(this)
        binding = ActivityClipBinding.inflate(layoutInflater)
        setContentView(binding.root)
        onBackPressedDispatcher.addCallback(this, backGuard)

        val name = ClipLibrary.nameOf(this, uri)
        clipName = name
        // The exact length; the player only tells it in milliseconds, and only once it is ready.
        val described = runCatching { ClipRenderer.describe(ClipSource.of(this, uri)) }.getOrNull()
        durationUs = described?.durationUs ?: 0L
        hasSound = described?.hasSound ?: false
        // Without its length an original cannot be edited: it then only plays.
        val notes = if (durationUs > 0L) ClipStore.notes(this, uri, name)?.tidied(durationUs) else null
        saved = notes
        if (notes != null) {
            regions = notes.regions
            cutStartUs = notes.trimStartUs
            cutEndUs = if (notes.trimEndUs > 0L) notes.trimEndUs else durationUs
            factors = SpeedPlan.factorsFor(notes.recordFps)
        }
        updatePlan()

        val savedAt = name?.let { ClipItem(it, uri, 0L, notes).savedAtMs } ?: 0L
        binding.title.text = if (savedAt > 0L) {
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(savedAt))
        } else {
            name.orEmpty()
        }

        val editor = isEditor
        binding.originalBadge.visibility = if (editor) View.VISIBLE else View.GONE
        binding.btnOverlay.visibility = if (editor) View.VISIBLE else View.GONE
        binding.overlayPreview.visibility = if (editor) View.VISIBLE else View.GONE
        binding.timeline.listener = this
        binding.timeline.editable = editor
        if (!editor) {
            // Without the lane for the cuts the strip needs less room.
            binding.timeline.layoutParams = binding.timeline.layoutParams.apply { height = (68 * resources.displayMetrics.density).toInt() }
        }
        binding.timeline.cutStartUs = cutStartUs
        binding.timeline.cutEndUs = cutEndUs
        binding.editRow.visibility = if (editor) View.VISIBLE else View.GONE
        if (editor) {
            binding.hintRoom.text = usageHint()
            binding.hintRoom.visibility = View.INVISIBLE
        }
        binding.btnSave.visibility = if (editor) View.VISIBLE else View.GONE
        binding.btnSaveResult.visibility = if (editor) View.VISIBLE else View.GONE

        binding.btnBack.setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.btnOverlay.setOnClickListener { OverlaySheet(this, repository, hasSound) { applyOverlaySettings() }.show() }
        binding.btnShare.setOnClickListener { share() }
        binding.btnDelete.setOnClickListener { confirmDelete() }
        binding.btnSave.setOnClickListener { saveEdit() }
        binding.btnSaveResult.setOnClickListener { saveResult() }
        binding.btnEditOriginal.setOnClickListener {
            originalOfResult?.let { startActivity(Intent(this, ClipActivity::class.java).setData(it.uri)) }
        }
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
        applyOverlaySettings()
        lookForPartner()
        binding.root.postOnAnimation(ticker)
    }

    /** What the finished clip gets burnt in, as the settings say right now. */
    private fun applyOverlaySettings() {
        binding.overlayPreview.timecode = if (repository.burnTimecode()) repository.timecodeCorner() else null
        showLabel = repository.showSpeedLabel()
    }

    /**
     * An original and its finished clip are two files in one folder: for an original, whether its finished clip is
     * still there; for a finished clip, the original it can be edited at.
     */
    private fun lookForPartner() {
        val name = clipName ?: return
        val notes = saved
        lifecycleScope.launch {
            val folder = repository.load().outputFolderUri
            val clips = withContext(Dispatchers.IO) { ClipLibrary.list(applicationContext, folder) }
            val item = ClipItem(name, clipUri, 0L, notes)
            if (notes != null) {
                resultExists = ClipLibrary.resultOf(clips, item) != null
            } else {
                originalOfResult = ClipLibrary.originalOf(clips, item)
                binding.btnEditOriginal.visibility = if (originalOfResult != null) View.VISIBLE else View.GONE
            }
            updateEditState()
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
            mediaPlayer.setDataSource(this, clipUri)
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
                if (positionMs <= 0 && cutStartUs > 0L) positionMs = (cutStartUs / 1000L).toInt()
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
        // Speed and volume are set anew on the next tick.
        appliedSpeed = 0f
        appliedVolume = -1f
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

    /** Every picture of the display: where the player is, how fast it has to run there and what lies on the picture. */
    private fun tick() {
        val mediaPlayer = player ?: return
        if (!prepared) return
        val clipUs = if (touching) binding.timeline.playheadUs else runCatching { mediaPlayer.currentPosition * 1000L }.getOrDefault(0L)
        if (!touching) binding.timeline.playheadUs = clipUs
        binding.timeText.text = getString(R.string.clip_time, Timecode.text(clipUs), Timecode.text(durationUs))
        if (!isEditor) return

        val region = regions.firstOrNull { clipUs >= it.startUs && clipUs < it.endUs }
        binding.overlayPreview.timecodeUs = (clipUs - cutStartUs).coerceAtLeast(0L)
        binding.overlayPreview.label = if (region != null && showLabel) slowMotionLabel(region.factor) else null
        binding.overlayPreview.dotVisible = SpeedLabel.dotVisible(plan.playbackUs(clipUs))
        if (!playing) return

        // The finished clip only shows what lies between the cuts, so that is what plays, round and round.
        if (!touching && !seekRunning && (clipUs >= cutEndUs || clipUs < cutStartUs - CUT_SLACK_US)) {
            seekTo((cutStartUs / 1000L).toInt())
            return
        }
        // Only while it plays: a speed given to a paused player would start it.
        val speed = if (region != null) (1.0 / region.factor).toFloat() else 1f
        if (speed != appliedSpeed) {
            runCatching { mediaPlayer.playbackParams = PlaybackParams().setSpeed(speed) }
                .onFailure { Log.w(TAG, "Speed $speed not accepted", it) }
            appliedSpeed = speed
        }
        // The player would slow the sound down in its own, rough way. That is not how the finished clip sounds, so
        // the preview is silent there.
        val volume = if (region != null) 0f else 1f
        if (volume != appliedVolume) {
            runCatching { mediaPlayer.setVolume(volume, volume) }
            appliedVolume = volume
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
        updatePlan()
        updateEditState()
    }

    override fun onRegionSelected(index: Int) = showRegions(index)

    override fun onCutChanged(startUs: Long, endUs: Long) {
        cutStartUs = startUs
        cutEndUs = endUs
        updatePlan()
        updateEditState()
    }

    private fun updatePlan() {
        plan = SpeedPlan(regions, durationUs, cutStartUs, cutEndUs)
    }

    private fun loadTimelinePictures() {
        lifecycleScope.launch {
            val pictures = withContext(Dispatchers.IO) {
                runCatching {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(this@ClipActivity, clipUri)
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
        updatePlan()
        updateEditState()
    }

    /** The buttons and the line below the timeline, in line with what is saved and what is not. */
    private fun updateEditState() {
        val notes = saved
        if (notes == null) {
            binding.hint.setText(if (originalOfResult != null) R.string.clip_result_hint else R.string.clip_no_original)
            backGuard.isEnabled = rendering
            return
        }
        val dirty = isDirty
        binding.btnSave.isEnabled = dirty && !rendering
        binding.btnSaveResult.isEnabled = !rendering
        backGuard.isEnabled = dirty || rendering
        binding.hint.text = when {
            dirty -> getString(R.string.clip_state_dirty)
            !resultExists -> getString(R.string.clip_state_no_result)
            !notes.resultIsCurrent -> getString(R.string.clip_state_stale)
            else -> usageHint()
        }
    }

    /** How the editor is used: the longest of the notes below the timeline. */
    private fun usageHint(): String =
        if (hasSound) getString(R.string.clip_edit_hint) + " " + getString(R.string.clip_edit_hint_sound) else getString(R.string.clip_edit_hint)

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

    /** "Speichern": the edit goes into the notes of the original, and nothing else happens. */
    private fun saveEdit(): Boolean {
        val name = clipName ?: return false
        val wanted = edited() ?: return false
        if (rendering) return false
        val done = ClipStore.saveNotes(this, clipUri, name, wanted)
        if (done) saved = wanted
        // That it is saved, the line below the timeline says.
        if (!done) Toast.makeText(this, R.string.clip_edit_save_failed, Toast.LENGTH_SHORT).show()
        updateEditState()
        return done
    }

    /** "Ergebnis speichern": the finished clip is made from the edit as it stands, which is saved along. */
    private fun saveResult() {
        val name = clipName ?: return
        val wanted = edited() ?: return
        if (rendering) return
        val overlay = ClipRenderer.Overlay(
            timecode = if (repository.burnTimecode()) repository.timecodeCorner() else null,
            labelOf = if (repository.showSpeedLabel()) ::slowMotionLabel else null
        )
        val sound = repository.slowSound()
        val folder = repository.load().outputFolderUri
        pause()
        setRendering(true, 0)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                ClipRenderer.render(applicationContext, clipUri, name, wanted, folder, overlay, sound) { progress ->
                    runOnUiThread { setRendering(true, (progress * 100).toInt()) }
                }
            }
            if (result != null) {
                saved = result.notes
                resultExists = true
            }
            setRendering(false, 0)
            if (result == null) {
                Toast.makeText(this@ClipActivity, R.string.saved_failed, Toast.LENGTH_SHORT).show()
            } else {
                Snackbar.make(binding.root, R.string.clip_result_saved, Snackbar.LENGTH_LONG)
                    .setAnchorView(binding.saveRow)
                    .setAction(R.string.saved_open) { startActivity(Intent(this@ClipActivity, ClipActivity::class.java).setData(result.uri)) }
                    .show()
            }
        }
    }

    private fun setRendering(active: Boolean, percent: Int) {
        if (!active && !rendering) return
        rendering = active
        binding.renderPanel.visibility = if (active) View.VISIBLE else View.GONE
        binding.renderText.text = getString(R.string.clip_rendering, percent.coerceIn(0, 100))
        binding.renderProgress.setProgressCompat(percent.coerceIn(0, 100), true)
        listOf(
            binding.btnOverlay, binding.btnShare, binding.btnDelete, binding.btnAddRegion, binding.btnRemoveRegion,
            binding.factorGroup, binding.timeline
        ).forEach { it.isEnabled = !active }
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

    /** Only the opened file is deleted: an original and its finished clip are two videos. */
    private fun confirmDelete() {
        val name = clipName ?: return
        val message = when {
            isEditor -> R.string.clip_delete_original_message
            originalOfResult != null -> R.string.clip_delete_result_message
            else -> R.string.clip_delete_message
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(if (isEditor) R.string.clip_delete_original_title else R.string.clip_delete_title)
            .setMessage(message)
            .setPositiveButton(R.string.clip_delete) { _, _ ->
                if (ClipLibrary.delete(this, ClipItem(name, clipUri, 0L, saved))) {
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

        /** The player may land a little before the cut it was sent to. */
        const val CUT_SLACK_US = 150_000L
    }
}

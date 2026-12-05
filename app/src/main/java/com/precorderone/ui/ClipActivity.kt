package com.precorderone.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.precorderone.R
import com.precorderone.camera.ClipItem
import com.precorderone.camera.ClipLibrary
import com.precorderone.camera.ClipNames
import com.precorderone.camera.ClipNotes
import com.precorderone.camera.ClipRenderer
import com.precorderone.camera.ClipSource
import com.precorderone.camera.ClipStore
import com.precorderone.camera.MotionFinder
import com.precorderone.camera.MotionRegions
import com.precorderone.camera.SlowRegion
import com.precorderone.camera.SpeedLabel
import com.precorderone.camera.SpeedPlan
import com.precorderone.camera.SpeedRegions
import com.precorderone.camera.Timecode
import com.precorderone.data.SettingsRepository
import com.precorderone.databinding.ActivityClipBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DecimalFormatSymbols
import kotlin.math.roundToInt

/**
 * Shows one saved clip. A finished clip only plays. An original is edited here: where it runs in slow motion or as a
 * time lapse, where it is cut at its ends and how many pictures per second its finished clip shows.
 *
 * The original itself never changes. "Speichern" writes the edit into its notes, "Ergebnis speichern" also makes the
 * finished clip from it, under a name that is asked for, with the timecode, the note of the speed and the sound as
 * the app's settings say (reachable from here through the button in the bar). Both are in the menu of the bar, with
 * the help. The player shows the original and changes its speed inside the regions on the timeline; what will be
 * burnt in lies on the picture, so what is seen is what the finished clip shows.
 *
 * There are two layouts of the same views. Held upright, the picture is above and the timeline with its buttons
 * below. Held in landscape, the picture takes the height of the screen, the timeline stands beside it and runs from
 * top to bottom, and the two bars lie on the picture: they step aside while the clip plays. Turning the phone puts
 * the other layout on the screen, see [showLayout]; the activity itself stays, with all that is edited.
 *
 * A picture that stands up has little of an upright screen while the bars lie above and below it. For such a clip
 * they lie on the picture there as well ([layBarsOnPicture]), and step aside like in landscape.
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

    /** What a region can be set to, as factors: slow motion above 1, time lapse below. */
    private var speeds: List<Double> = emptyList()

    /** The clips of the folder as last listed: the names that are taken, and the list of "Ergebnis speichern". */
    private var clips: List<ClipItem> = emptyList()

    private var regions: List<SlowRegion> = emptyList()
    private var cutStartUs = 0L

    /** Where the finished clip ends in the recording; the length of the recording while the end is not cut. */
    private var cutEndUs = 0L

    /** Pictures per second of the finished clip; null while neither the notes nor anybody here named a rate. */
    private var chosenFps: Int? = null
    private var plan = SpeedPlan(emptyList(), 0L)
    private var showLabel = true
    private var durationUs = 0L

    /** What the editor is busy with, as the text shown with its progress; 0 while it is not. */
    private var busyText = 0
    private var busyPercent = 0
    private val busy: Boolean get() = busyText != 0

    /** Whether the phone is held in landscape: the layout with the timeline beside the picture and the bars on it. */
    private var landscape = false

    /**
     * Whether the two bars lie on the picture: in landscape always, upright for a picture that stands up. Then:
     * whether they are there right now, and until when they stay although the clip plays.
     */
    private var onPicture = false
    private var barsShown = true
    private var barsUntil = 0L

    /** Where the timeline gets its pictures, and the shape of the picture: width over height, 0 while not known. */
    private var pictures: TimelinePictures? = null
    private var videoAspect = 0f

    /** The search for movement, while it runs: it can be given up. */
    private var search: Job? = null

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
            // The search for movement can be given up; nothing leaves while the clip is being written.
            if (busy) {
                search?.cancel()
                return
            }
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
        saved?.copy(regions = regions, trimStartUs = cutStartUs, trimEndUs = cutEndUs, playbackFps = chosenFps)?.tidied(durationUs)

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
        onBackPressedDispatcher.addCallback(this, backGuard)

        val name = ClipLibrary.nameOf(this, uri)
        clipName = name
        // The exact length; the player only tells it in milliseconds, and only once it is ready.
        val described = runCatching { ClipRenderer.describe(ClipSource.of(this, uri)) }.getOrNull()
        durationUs = described?.durationUs ?: 0L
        hasSound = described?.hasSound ?: false
        // The shape of the picture as it is shown decides where the bars go, so it is asked for before the player
        // tells it.
        if (described != null && described.width > 0 && described.height > 0) {
            val turned = described.rotation % 180 != 0
            videoAspect = if (turned) described.height.toFloat() / described.width else described.width.toFloat() / described.height
        }
        // Without its length an original cannot be edited: it then only plays.
        val notes = if (durationUs > 0L) ClipStore.notes(this, uri, name)?.tidied(durationUs) else null
        saved = notes
        if (notes != null) {
            regions = notes.regions
            cutStartUs = notes.trimStartUs
            cutEndUs = if (notes.trimEndUs > 0L) notes.trimEndUs else durationUs
            chosenFps = notes.playbackFps
            speeds = SpeedPlan.speedsFor(notes.recordFps)
        }
        updatePlan()
        landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        openPictures()
        showLayout(selected = if (regions.size == 1) 0 else -1)
    }

    override fun onDestroy() {
        pictures?.close()
        pictures = null
        super.onDestroy()
    }

    /** The pictures of the timeline are read from the clip as the strip asks for them; it is told of each new one. */
    private fun openPictures() {
        pictures?.close()
        pictures = TimelinePictures(this, clipUri) { binding.timeline.invalidate() }
    }

    /**
     * Puts the layout for the way the phone is held on the screen, with everything as it stands, region [selected]
     * in hand (-1: none) and the timeline showing [window] of the clip (null: all of it). The two layouts hold the
     * same views, placed differently.
     */
    private fun showLayout(selected: Int, window: TimelineWindow? = null) {
        binding = ActivityClipBinding.inflate(layoutInflater)
        setContentView(binding.root)
        onPicture = landscape || (videoAspect > 0f && videoAspect < 1f)
        if (onPicture && !landscape) layBarsOnPicture()
        val editor = isEditor
        showName()
        binding.originalBadge.visibility = if (editor) View.VISIBLE else View.GONE
        binding.btnOverlay.visibility = if (editor) View.VISIBLE else View.GONE
        binding.overlayPreview.visibility = if (editor) View.VISIBLE else View.GONE
        // A finished clip has none of the buttons of the editor; its row only leads to its original.
        listOf(binding.btnAddRegion, binding.btnSuggest, binding.btnRemoveRegion, binding.speedRow, binding.stateText).forEach {
            it.visibility = if (editor) View.VISIBLE else View.GONE
        }
        binding.timeline.listener = this
        binding.timeline.vertical = landscape
        binding.timeline.editable = editor
        if (!editor) {
            // Without the lane for the cuts the strip needs less room across it.
            val lane = (32 * resources.displayMetrics.density).toInt()
            val column = binding.timelineColumn
            if (column != null) {
                column.layoutParams = column.layoutParams.apply { width -= lane }
            } else {
                binding.timeline.layoutParams = binding.timeline.layoutParams.apply { height -= lane }
            }
        }
        binding.timeline.durationUs = durationUs
        if (window != null) binding.timeline.window = window
        binding.timeline.cutStartUs = cutStartUs
        binding.timeline.cutEndUs = cutEndUs
        binding.timeline.pictures = pictures
        binding.timeline.playheadUs = positionMs * 1000L
        if (videoAspect > 0f) binding.video.setAspectRatio(videoAspect)

        binding.btnBack.setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.title.setOnClickListener { rename() }
        binding.btnOverlay.setOnClickListener { showResultSheet() }
        binding.btnMore.setOnClickListener { showMenu() }
        binding.btnEditOriginal.setOnClickListener {
            originalOfResult?.let { startActivity(Intent(this, ClipActivity::class.java).setData(it.uri)) }
        }
        binding.btnAddRegion.setOnClickListener { addRegion() }
        binding.btnSuggest.setOnClickListener { suggestRegions() }
        binding.btnRemoveRegion.setOnClickListener { removeRegion() }
        binding.videoFrame.setOnClickListener { if (playing) pause() else play() }
        binding.video.holder.addCallback(this)

        buildFactorChips()
        applyOverlaySettings()
        showRegions(selected)
        if (busy) {
            binding.renderPanel.visibility = View.VISIBLE
            setControlsEnabled(false)
            showProgress(busyText, busyPercent)
        }
        showPlayIcon()
        barsShown = true
        barsUntil = SystemClock.uptimeMillis() + BARS_STAY_MS
        showPartner()
        showSystemBars()
    }

    /**
     * The phone upright and a picture that stands up: the two bars move from above the picture and from below the
     * timeline onto the picture, as they lie in landscape. Each gets a dark backdrop that opens towards the picture.
     */
    private fun layBarsOnPicture() {
        val stage = binding.stage ?: return
        val lower = binding.lowerBar ?: return
        val upper = binding.topBar
        val density = resources.displayMetrics.density
        val fade = (16 * density).toInt()
        val height = upper.layoutParams.height + fade
        (upper.parent as ViewGroup).removeView(upper)
        upper.setBackgroundResource(R.drawable.bg_bar_top)
        upper.setPaddingRelative(upper.paddingStart, upper.paddingTop, upper.paddingEnd, fade)
        stage.addView(upper, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height, Gravity.TOP))
        (lower.parent as ViewGroup).removeView(lower)
        lower.setBackgroundResource(R.drawable.bg_bar_bottom)
        lower.setPadding(0, (20 * density).toInt(), 0, 0)
        stage.addView(lower, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
    }

    /**
     * The phone was turned: the other layout takes over. The player starts anew on the new picture, where it was;
     * nothing else starts over.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val turned = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (turned == landscape) return
        landscape = turned
        val selected = binding.timeline.selected
        val window = binding.timeline.window
        binding.root.removeCallbacks(ticker)
        binding.video.holder.removeCallback(this)
        releasePlayer()
        touching = false
        showLayout(selected, window)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) binding.root.postOnAnimation(ticker)
    }

    /** In landscape the status bar steps aside, so the picture has the whole height; a swipe from the edge brings it back. */
    private fun showSystemBars() {
        val controller = WindowCompat.getInsetsController(window, binding.root)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (landscape) controller.hide(WindowInsetsCompat.Type.statusBars()) else controller.show(WindowInsetsCompat.Type.statusBars())
    }

    /** Whatever is touched, the bars on the picture stay for a moment. */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_UP) keepBars()
        return super.dispatchTouchEvent(event)
    }

    private fun keepBars() {
        barsUntil = SystemClock.uptimeMillis() + BARS_STAY_MS
    }

    /** The bar with the buttons of the editor: upright it also holds the row with the speeds, in landscape that is in the row. */
    private val lowerBar: View get() = binding.lowerBar ?: binding.editRow

    /**
     * Shows the two bars. Where they lie on the picture they step aside while [barsShown] is not set; they are then
     * out of reach as well, so a touch where a button was goes to the picture.
     */
    private fun placeBars(animate: Boolean) {
        val aside = onPicture && !barsShown
        placeBar(binding.topBar, true, aside, animate)
        // A finished clip without its original has nothing in this bar.
        placeBar(lowerBar, isEditor || originalOfResult != null, aside, animate)
        // What will be burnt in has its place in the corners, under the bars: it shows while they are aside.
        val preview = if (onPicture && barsShown) 0f else 1f
        binding.overlayPreview.animate().cancel()
        if (animate) binding.overlayPreview.animate().alpha(preview).setDuration(150L) else binding.overlayPreview.alpha = preview
    }

    private fun placeBar(bar: View, wanted: Boolean, aside: Boolean, animate: Boolean) {
        bar.animate().cancel()
        when {
            !wanted -> bar.visibility = View.GONE
            !aside -> {
                bar.visibility = View.VISIBLE
                if (animate) bar.animate().alpha(1f).setDuration(150L) else bar.alpha = 1f
            }
            animate -> bar.animate().alpha(0f).setDuration(300L).withEndAction { bar.visibility = View.INVISIBLE }
            else -> {
                bar.alpha = 0f
                bar.visibility = View.INVISIBLE
            }
        }
    }

    /** The way from a finished clip to its original, once that is found. */
    private fun showPartner() {
        binding.btnEditOriginal.visibility = if (originalOfResult != null) View.VISIBLE else View.GONE
        placeBars(animate = false)
    }

    override fun onResume() {
        super.onResume()
        applyOverlaySettings()
        lookForPartner()
        binding.root.postOnAnimation(ticker)
    }

    /** The name as it is typed and seen: an original's "_Original" is what the badge beside it says. */
    private fun showName() {
        binding.title.text = clipName?.let { ClipNames.stemOf(it) }.orEmpty()
    }

    /** What the finished clip gets burnt in, as the settings say right now. */
    private fun applyOverlaySettings() {
        binding.overlayPreview.timecode = if (repository.burnTimecode()) repository.timecodeCorner() else null
        showLabel = repository.showSpeedLabel()
    }

    private fun showResultSheet() {
        val notes = saved ?: return
        OverlaySheet(
            this,
            repository,
            hasSound,
            resultFps = chosenFps ?: notes.resultFps,
            onResultFps = {
                chosenFps = it
                updateEditState()
            }
        ) { applyOverlaySettings() }.show()
    }

    /**
     * An original and its finished clip are two files in one folder: for an original, whether its finished clip is
     * still there; for a finished clip, the original it can be edited at.
     */
    private fun lookForPartner() {
        lifecycleScope.launch {
            listClips()
            updateEditState()
        }
    }

    /** Lists the folder anew and finds the partner of the clip that is open. */
    private suspend fun listClips(): List<ClipItem> {
        val folder = repository.load().outputFolderUri
        val listed = withContext(Dispatchers.IO) { ClipLibrary.list(applicationContext, folder) }
        clips = listed
        val name = clipName ?: return listed
        val item = ClipItem(name, clipUri, 0L, saved)
        if (saved != null) {
            resultExists = ClipLibrary.resultOf(listed, item) != null
        } else {
            originalOfResult = ClipLibrary.originalOf(listed, item)
            showPartner()
        }
        return listed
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
                if (width > 0 && height > 0) {
                    videoAspect = width.toFloat() / height
                    binding.video.setAspectRatio(videoAspect)
                }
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
                // A clip that does not go on playing shows the picture it stands at.
                if (positionMs > 0 || !resumePlaying) seekTo(positionMs)
                if (resumePlaying && !busy) play() else showPlayIcon()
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

    override fun surfaceDestroyed(holder: SurfaceHolder) = releasePlayer()

    /** Lets the player go and keeps where it was, and whether it played: the next one goes on from there. */
    private fun releasePlayer() {
        if (prepared) positionMs = runCatching { player?.currentPosition ?: 0 }.getOrDefault(0)
        resumePlaying = resumePlaying || playing
        playing = false
        prepared = false
        seekRunning = false
        pendingSeekMs = -1
        runCatching { player?.release() }
        player = null
    }

    /** Plays on. A timeline that is pulled open moves to where the player is, unless it is to stay where it [stays]. */
    private fun play(stays: Boolean = false) {
        val mediaPlayer = player ?: return
        if (!prepared) return
        runCatching { mediaPlayer.start() }
        playing = true
        resumePlaying = false
        keepBars()
        if (!stays) binding.timeline.showPlayhead()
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
        binding.playIcon.visibility = if (playing || busy) View.GONE else View.VISIBLE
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
        if (onPicture) {
            // The bars lie on the picture. While it plays they step aside, a moment after the last touch.
            val wanted = !playing || touching || busy || SystemClock.uptimeMillis() < barsUntil
            if (wanted != barsShown) {
                barsShown = wanted
                placeBars(animate = true)
            }
        }
        val mediaPlayer = player ?: return
        if (!prepared) return
        val clipUs = if (touching) binding.timeline.playheadUs else runCatching { mediaPlayer.currentPosition * 1000L }.getOrDefault(0L)
        if (!touching) binding.timeline.playheadUs = clipUs
        // Beside the picture there is room for one time below the other.
        val time = if (landscape) R.string.clip_time_stacked else R.string.clip_time
        binding.timeText.text = getString(time, Timecode.text(clipUs), Timecode.text(durationUs))
        if (!isEditor) return

        val region = regions.firstOrNull { clipUs >= it.startUs && clipUs < it.endUs }
        binding.overlayPreview.timecodeUs = (clipUs - cutStartUs).coerceAtLeast(0L)
        binding.overlayPreview.label = if (region != null && showLabel) speedLabel(region.factor) else null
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
        // The player would change the speed of the sound in its own, rough way. That is not how the finished clip
        // sounds, so the preview is silent there.
        val volume = if (region != null) 0f else 1f
        if (volume != appliedVolume) {
            runCatching { mediaPlayer.setVolume(volume, volume) }
            appliedVolume = volume
        }
    }

    /** "Zeitlupe 4×" or "Zeitraffer 2×", as it is burnt into a region of this [factor]. */
    private fun speedLabel(factor: Double): String =
        if (factor >= 1.0) {
            getString(R.string.overlay_slow_motion, SpeedLabel.factor(factor, decimalSeparator))
        } else {
            getString(R.string.overlay_time_lapse, SpeedLabel.factor(1.0 / factor, decimalSeparator))
        }

    // --- Timeline ---

    override fun onTouchStart() {
        touching = true
        playingBeforeTouch = playing
        if (playing) pause()
    }

    override fun onSeek(clipUs: Long) = seekTo((clipUs / 1000L).toInt())

    override fun onTouchEnd() {
        touching = false
        // The strip stays as the fingers left it, also when they moved it away from the player.
        if (playingBeforeTouch && !busy) play(stays = true)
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

    // --- Regions ---

    private fun buildFactorChips() {
        speeds.forEach { speed ->
            val chip = layoutInflater.inflate(R.layout.item_choice_chip, binding.factorGroup, false) as Chip
            chip.id = View.generateViewId()
            chip.tag = speed
            if (onPicture) {
                // On the picture a chip that is not chosen needs something behind its writing.
                chip.chipBackgroundColor = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(MaterialColors.getColor(chip, com.google.android.material.R.attr.colorSecondaryContainer), CHIP_ON_PICTURE)
                )
            }
            chip.text = if (speed >= 1.0) {
                getString(R.string.clip_factor, speed.roundToInt())
            } else {
                getString(R.string.clip_factor_time_lapse, (1.0 / speed).roundToInt())
            }
            chip.setOnClickListener {
                val index = binding.timeline.selected
                if (index in regions.indices && !busy) {
                    regions = SpeedRegions.setFactor(regions, index, speed)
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
        if (isEditor) {
            // The whole row steps aside, not only its chips: on the picture a touch there then goes to the picture.
            binding.speedRow.visibility = if (region != null) View.VISIBLE else View.INVISIBLE
            binding.btnRemoveRegion.visibility = if (region != null) View.VISIBLE else View.INVISIBLE
        }
        if (region != null) {
            for (index in 0 until binding.factorGroup.childCount) {
                val chip = binding.factorGroup.getChildAt(index) as Chip
                chip.isChecked = (chip.tag as Double) == region.factor
            }
        }
        appliedSpeed = 0f
        updatePlan()
        updateEditState()
    }

    /**
     * What there is to save, in a word beside the buttons and as a dot at the menu, where saving is. What the words
     * mean, the help says.
     */
    private fun updateEditState() {
        val notes = saved
        if (notes == null) {
            backGuard.isEnabled = busy
            return
        }
        val dirty = isDirty
        backGuard.isEnabled = dirty || busy
        binding.moreDot.visibility = if (dirty) View.VISIBLE else View.GONE
        val state = when {
            dirty -> R.string.clip_state_changed
            notes.result == null || !resultExists -> R.string.clip_result_missing
            !notes.resultIsCurrent -> R.string.clip_result_stale
            else -> 0
        }
        binding.stateText.text = if (state != 0) getString(state) else ""
        binding.stateText.setTextColor(ContextCompat.getColor(this, if (dirty) R.color.buffer_amber else R.color.text_secondary))
    }

    /** Four times slower where the recording has the pictures for it, otherwise as slow as it goes. */
    private fun defaultFactor(): Double = speeds.lastOrNull { it > 1.0 && it <= 4.0 } ?: 2.0

    private fun addRegion() {
        if (busy) return
        // The new region goes around the line, which is brought into sight for it, and takes a fifth of what the
        // strip shows: a strip that is pulled open gets a region that fits it.
        binding.timeline.showPlayhead()
        val atUs = binding.timeline.playheadUs
        val length = (binding.timeline.window.spanUs / 5).coerceAtLeast(3 * SpeedPlan.MIN_REGION_US)
        val added = SpeedRegions.add(regions, durationUs, atUs, length, defaultFactor())
        if (added == null) {
            Toast.makeText(this, R.string.clip_no_room, Toast.LENGTH_SHORT).show()
            return
        }
        regions = added
        showRegions(added.indexOfFirst { atUs >= it.startUs && atUs <= it.endUs })
    }

    private fun removeRegion() {
        val index = binding.timeline.selected
        if (index !in regions.indices || busy) return
        regions = SpeedRegions.remove(regions, index)
        showRegions(-1)
    }

    /**
     * Looks through the clip for where clearly more moves than in the rest of it and sets slow motion there, in the
     * place of the regions there were. Nothing is saved by this, and it can be taken back.
     */
    private fun suggestRegions() {
        if (busy) return
        pause()
        val before = regions
        val factor = defaultFactor()
        startBusy(R.string.clip_searching)
        search = lifecycleScope.launch {
            try {
                val found = withContext(Dispatchers.IO) {
                    val job = coroutineContext[Job]
                    MotionFinder.curve(
                        ClipSource.of(applicationContext, clipUri),
                        onProgress = { progress -> runOnUiThread { showProgress(R.string.clip_searching, (progress * 100).toInt()) } },
                        cancelled = { job?.isActive == false }
                    )?.let { MotionRegions.suggest(it, durationUs, factor) }
                }
                // Not reached when the search was given up.
                showSuggestion(found, before)
            } finally {
                search = null
                endBusy()
            }
        }
    }

    private fun showSuggestion(found: List<SlowRegion>?, before: List<SlowRegion>) {
        when {
            found == null -> Toast.makeText(this, R.string.clip_suggest_failed, Toast.LENGTH_LONG).show()
            found.isEmpty() -> Toast.makeText(this, R.string.clip_suggest_none, Toast.LENGTH_LONG).show()
            else -> {
                regions = found
                // They may lie anywhere in the clip: all of it is shown.
                binding.timeline.showAll()
                showRegions(if (found.size == 1) 0 else -1)
                // The first place found is what the player shows.
                binding.timeline.playheadUs = found.first().startUs
                seekTo((found.first().startUs / 1000L).toInt())
                note(resources.getQuantityString(R.plurals.clip_suggested, found.size, found.size), R.string.clip_undo) {
                    regions = before
                    showRegions(-1)
                }
            }
        }
    }

    // --- Rename, save, share, delete ---

    /** Saving first, for an original; then what can be done with the file, and the help. */
    private fun showMenu() {
        val popup = PopupMenu(this, binding.btnMore)
        val menu = popup.menu
        if (isEditor) {
            menu.add(0, MENU_SAVE, 0, R.string.clip_save).isEnabled = isDirty
            menu.add(0, MENU_SAVE_RESULT, 1, R.string.clip_save_result)
        }
        menu.add(0, MENU_RENAME, 2, R.string.clip_rename)
        menu.add(0, MENU_SHARE, 3, R.string.clip_share)
        menu.add(0, MENU_DELETE, 4, R.string.clip_delete)
        menu.add(0, MENU_HELP, 5, R.string.clip_help)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_SAVE -> saveEdit()
                MENU_SAVE_RESULT -> saveResult()
                MENU_RENAME -> rename()
                MENU_SHARE -> share()
                MENU_DELETE -> confirmDelete()
                MENU_HELP -> showHelp()
            }
            true
        }
        popup.show()
    }

    /** How the editor is used and what its short notes mean; for a finished clip, where it can be edited. */
    private fun showHelp() {
        val text = SpannableStringBuilder()
        if (isEditor) {
            text.append(getText(R.string.clip_help_editor))
            if (hasSound) text.append(getText(R.string.clip_help_sound))
        } else {
            text.append(getText(if (originalOfResult != null) R.string.clip_result_hint else R.string.clip_no_original))
            text.append(getText(R.string.clip_help_playing))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.clip_help)
            .setMessage(text)
            .setPositiveButton(R.string.clip_help_close, null)
            .show()
    }

    /**
     * A note at the bottom with one thing to do about it. It keeps above what is touched down there: above the
     * timeline, or above the lower bar where that lies on the picture.
     */
    private fun note(text: String, action: Int, onAction: () -> Unit) {
        Snackbar.make(binding.root, text, Snackbar.LENGTH_LONG)
            .setAnchorView(if (onPicture) lowerBar else binding.timeText)
            .setAction(action) { onAction() }
            .show()
    }

    /** A new name for the opened clip. An original keeps its "_Original"; only what stands before it is typed. */
    private fun rename() {
        val name = clipName ?: return
        if (busy) return
        lifecycleScope.launch {
            val listed = listClips()
            val item = ClipItem(name, clipUri, 0L, saved)
            ClipNameDialog.rename(this@ClipActivity, item, isFree = { ClipLibrary.nameIsFree(listed, item, it) }) { stem ->
                lifecycleScope.launch {
                    val renamed = withContext(Dispatchers.IO) { ClipLibrary.rename(applicationContext, listed, item, stem) }
                    if (renamed == null) {
                        Toast.makeText(this@ClipActivity, R.string.clip_rename_failed, Toast.LENGTH_LONG).show()
                    } else {
                        clipName = renamed.name
                        if (renamed.uri != clipUri) {
                            clipUri = renamed.uri
                            openPictures()
                            binding.timeline.pictures = pictures
                        }
                        showName()
                        listClips()
                        updateEditState()
                    }
                }
            }
        }
    }

    /** "Speichern": the edit goes into the notes of the original, and nothing else happens. */
    private fun saveEdit(): Boolean {
        val name = clipName ?: return false
        val wanted = edited() ?: return false
        if (busy) return false
        val done = ClipStore.saveNotes(this, clipUri, name, wanted)
        if (done) saved = wanted
        // That it is saved, the note beside the buttons says: it is gone.
        if (!done) Toast.makeText(this, R.string.clip_edit_save_failed, Toast.LENGTH_SHORT).show()
        updateEditState()
        return done
    }

    /**
     * "Ergebnis speichern": asks under which name, then makes the finished clip from the edit as it stands, which is
     * saved along. The name used last for this original is offered again; for an original without a finished clip
     * its own name without "_Original".
     */
    private fun saveResult() {
        val name = clipName ?: return
        val wanted = edited() ?: return
        if (busy) return
        pause()
        lifecycleScope.launch {
            val listed = listClips()
            val proposal = ClipNames.stemOf(wanted.result ?: ClipLibrary.resultName(name))
            ClipNameDialog.saveResult(this@ClipActivity, proposal, listed) { stem ->
                renderResult(name, wanted, ClipNames.result(stem))
            }
        }
    }

    private fun renderResult(name: String, wanted: ClipNotes, resultName: String) {
        if (busy) return
        val overlay = ClipRenderer.Overlay(
            timecode = if (repository.burnTimecode()) repository.timecodeCorner() else null,
            labelOf = if (repository.showSpeedLabel()) ::speedLabel else null
        )
        val sound = repository.slowSound()
        val folder = repository.load().outputFolderUri
        pause()
        startBusy(R.string.clip_rendering)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                ClipRenderer.render(applicationContext, clipUri, name, wanted, folder, overlay, sound, resultName) { progress ->
                    runOnUiThread { showProgress(R.string.clip_rendering, (progress * 100).toInt()) }
                }
            }
            if (result != null) {
                saved = result.notes
                resultExists = true
            }
            endBusy()
            if (result == null) {
                Toast.makeText(this@ClipActivity, R.string.saved_failed, Toast.LENGTH_SHORT).show()
            } else {
                note(getString(R.string.clip_result_saved_as, ClipNames.stemOf(result.name)), R.string.saved_open) {
                    startActivity(Intent(this@ClipActivity, ClipActivity::class.java).setData(result.uri))
                }
            }
        }
    }

    private fun startBusy(text: Int) {
        busyText = text
        binding.renderPanel.visibility = View.VISIBLE
        showProgress(text, 0)
        setControlsEnabled(false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showPlayIcon()
        updateEditState()
    }

    /** Progress of what was started with [text]; a late report of something that is over is dropped. */
    private fun showProgress(text: Int, percent: Int) {
        if (busyText != text) return
        busyPercent = percent
        binding.renderText.text = getString(text, percent.coerceIn(0, 100))
        binding.renderProgress.setProgressCompat(percent.coerceIn(0, 100), true)
    }

    private fun endBusy() {
        if (!busy) return
        busyText = 0
        binding.renderPanel.visibility = View.GONE
        setControlsEnabled(true)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showPlayIcon()
        updateEditState()
    }

    private fun setControlsEnabled(enabled: Boolean) {
        listOf(
            binding.title, binding.btnOverlay, binding.btnMore, binding.btnAddRegion, binding.btnSuggest, binding.btnRemoveRegion,
            binding.factorGroup, binding.timeline
        ).forEach { it.isEnabled = enabled }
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
        const val MENU_RENAME = 1
        const val MENU_SHARE = 2
        const val MENU_DELETE = 3
        const val MENU_SAVE = 4
        const val MENU_SAVE_RESULT = 5
        const val MENU_HELP = 6

        /** How long the bars stay on the picture after a touch while the clip plays. */
        const val BARS_STAY_MS = 2500L
        const val CHIP_ON_PICTURE = 0x99000000.toInt()

        /** The player may land a little before the cut it was sent to. */
        const val CUT_SLACK_US = 150_000L
    }
}

package com.precorderone.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.precorderone.R
import com.precorderone.audio.SlowSound
import com.precorderone.camera.Corner
import com.precorderone.data.SettingsRepository
import com.precorderone.databinding.SheetOverlayBinding

/**
 * Bottom sheet of the editor: how the finished clip is made.
 *
 * Its frame rate ([resultFps], changes go to [onResultFps]) belongs to the original in the editor and is saved with
 * its edit. What gets burnt in (timecode and its corner, the note of a slow motion or time lapse) and how the sound
 * changes its speed are the app's settings, the same the camera saves new clips with; each of those changes is stored
 * at once and reported through [onChanged]. With [withSound] false the sound is left out: the clip in the editor has
 * none.
 */
class OverlaySheet(
    private val context: Context,
    private val repository: SettingsRepository,
    private val withSound: Boolean,
    private val resultFps: Int,
    private val onResultFps: (Int) -> Unit,
    private val onChanged: () -> Unit
) {
    fun show() {
        val inflater = LayoutInflater.from(context)
        val dialog = BottomSheetDialog(context)
        val binding = SheetOverlayBinding.inflate(inflater)

        // A rate the clip already has stays on offer, whatever it is.
        val rates = (RESULT_FPS + resultFps).distinct().sorted()
        binding.fpsGroup.fillChoices(inflater, rates.map { it.toString() to context.getString(R.string.profile_realtime, it) }, resultFps.toString()) {
            onResultFps(it.toInt())
        }

        val cornerNames = context.resources.getStringArray(R.array.corner_entries)
        val timecodeOptions = listOf(OFF to context.getString(R.string.quick_post_roll_off)) +
            context.resources.getStringArray(R.array.corner_values).mapIndexed { index, key -> key to cornerNames[index] }
        val timecode = if (repository.burnTimecode()) repository.timecodeCorner().key else OFF
        binding.timecodeGroup.fillChoices(inflater, timecodeOptions, timecode) {
            repository.setBurnTimecode(it != OFF)
            if (it != OFF) repository.setTimecodeCorner(Corner.of(it))
            onChanged()
        }

        val labelOptions = listOf(ON to context.getString(R.string.overlay_sheet_on), OFF to context.getString(R.string.quick_post_roll_off))
        binding.labelGroup.fillChoices(inflater, labelOptions, if (repository.showSpeedLabel()) ON else OFF) {
            repository.setShowSpeedLabel(it == ON)
            onChanged()
        }

        val soundVisibility = if (withSound) View.VISIBLE else View.GONE
        binding.soundTitle.visibility = soundVisibility
        binding.soundGroup.visibility = soundVisibility
        val soundNames = context.resources.getStringArray(R.array.slow_sound_entries)
        val soundOptions = context.resources.getStringArray(R.array.slow_sound_values).mapIndexed { index, key -> key to soundNames[index] }
        binding.soundGroup.fillChoices(inflater, soundOptions, repository.slowSound().key) {
            repository.setSlowSound(SlowSound.of(it))
            onChanged()
        }

        dialog.setContentView(binding.root)
        dialog.behavior.skipCollapsed = true
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.show()
    }

    private companion object {
        const val ON = "on"
        const val OFF = "off"

        /** Frame rates a finished clip can be given. */
        val RESULT_FPS = listOf(24, 30, 60)
    }
}

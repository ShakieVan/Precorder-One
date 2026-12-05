package com.precorderone.ui

import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.precorderone.R
import com.precorderone.camera.ClipItem
import com.precorderone.camera.ClipNames
import com.precorderone.databinding.DialogClipNameBinding
import com.precorderone.databinding.ItemFileRowBinding
import java.text.DateFormat
import java.util.Date

/**
 * The two dialogs that ask for the name of a clip: a new name for a clip there is, and the name under which
 * "Ergebnis speichern" saves a finished clip.
 *
 * Only the stem of a name is typed (see [ClipNames]). Below the field stands the file name that comes of it: with
 * ".mp4", for an original with "_Original.mp4", neither of which can be changed or left out. In a name the app
 * gave, the word "Precorder" is marked, so typing replaces just that.
 */
internal object ClipNameDialog {
    /** At most this many rows of the file list are shown at once; the rest scrolls. */
    private const val VISIBLE_ROWS = 4

    /** Room left between the dialog and the edges of what the keyboard leaves of the screen. */
    private const val DIALOG_EDGE_DP = 12

    /**
     * Asks for a new name for [item]. [isFree] says whether a stem can be had; [onName] gets the stem that was
     * chosen, cleaned of what a file name must not have.
     */
    fun rename(activity: AppCompatActivity, item: ClipItem, isFree: (String) -> Boolean, onName: (String) -> Unit) {
        val suffix = (if (item.isOriginal) ClipNames.ORIGINAL_SUFFIX else "") + ClipNames.EXTENSION
        show(
            activity,
            title = if (item.isOriginal) R.string.clip_rename_original_title else R.string.clip_rename_title,
            stem = item.stem,
            suffix = suffix,
            existing = emptyList(),
            state = { stem -> if (isFree(stem)) State(R.string.clip_rename) else State(R.string.clip_rename, R.string.clip_name_taken) },
            onName = onName
        )
    }

    /**
     * Asks under which name the finished clip is saved: [proposal] to start with, or the name of one of [clips],
     * picked from the list. A name a finished clip already has means that clip is written over, and the button says
     * so; the name of an original cannot be had. [onName] gets the stem.
     */
    fun saveResult(activity: AppCompatActivity, proposal: String, clips: List<ClipItem>, onName: (String) -> Unit) {
        val results = clips.filter { !it.isOriginal }.sortedByDescending { it.modifiedMs }
        show(
            activity,
            title = R.string.clip_save_result,
            stem = proposal,
            suffix = ClipNames.EXTENSION,
            existing = results,
            state = { stem ->
                val name = ClipNames.result(stem)
                val taken = clips.firstOrNull { it.name.equals(name, ignoreCase = true) }
                when {
                    taken == null -> State(R.string.clip_save)
                    taken.isOriginal -> State(R.string.clip_save, R.string.clip_name_is_original)
                    else -> State(R.string.clip_overwrite)
                }
            },
            onName = onName
        )
    }

    /** What the dialog shows for a name: the text of its button, and what is wrong with the name (0: nothing). */
    private class State(val button: Int, val error: Int = 0)

    private fun show(
        activity: AppCompatActivity,
        title: Int,
        stem: String,
        suffix: String,
        existing: List<ClipItem>,
        state: (String) -> State,
        onName: (String) -> Unit
    ) {
        val binding = DialogClipNameBinding.inflate(LayoutInflater.from(activity))
        binding.nameInput.setText(stem)
        val (from, until) = ClipNames.selection(stem)
        binding.nameInput.setSelection(from, until)

        val edge = (DIALOG_EDGE_DP * activity.resources.displayMetrics.density).toInt()
        val dialog = MaterialAlertDialogBuilder(activity)
            // Close to the top and the keyboard: the list of clips needs the room.
            .setBackgroundInsetTop(edge)
            .setBackgroundInsetBottom(edge)
            .setTitle(title)
            .setView(binding.root)
            .setPositiveButton(R.string.clip_save, null)
            .setNegativeButton(R.string.clip_cancel, null)
            .create()

        fun typed(): String? = ClipNames.cleaned(binding.nameInput.text?.toString().orEmpty())

        fun refresh() {
            val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE) ?: return
            val name = typed()
            val current = name?.let(state)
            button.setText(current?.button ?: R.string.clip_save)
            button.isEnabled = current != null && current.error == 0
            // The file as it will be called: what was typed, and what is always put behind it. Set first: what is
            // wrong with the name stands in its place, and whatever is set last is what shows.
            binding.nameLayout.helperText = name?.let { it + suffix }
            binding.nameLayout.error = current?.error?.takeIf { it != 0 }?.let { activity.getString(it) }
        }

        fun confirm() {
            val name = typed() ?: return
            if (state(name).error != 0) return
            dialog.dismiss()
            onName(name)
        }

        if (existing.isNotEmpty()) {
            binding.listTitle.visibility = View.VISIBLE
            binding.fileList.visibility = View.VISIBLE
            binding.fileList.layoutManager = LinearLayoutManager(activity)
            binding.fileList.adapter = FileAdapter(existing) { picked ->
                binding.nameInput.setText(picked.stem)
                binding.nameInput.setSelection(picked.stem.length)
            }
            val rowHeight = activity.resources.getDimensionPixelSize(R.dimen.file_row_height)
            // Half a row more: that there is more to scroll to shows.
            binding.fileList.maxHeight = rowHeight * VISIBLE_ROWS + rowHeight / 2
        }

        binding.nameInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = refresh()
        })
        binding.nameInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                confirm()
                true
            } else {
                false
            }
        }
        dialog.setOnShowListener {
            // Set here, so a name that cannot be had keeps the dialog open.
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { confirm() }
            refresh()
        }
        // The keyboard comes with the dialog: the name is there to be typed over.
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.show()
        binding.nameInput.requestFocus()
    }

    private class FileAdapter(private val files: List<ClipItem>, private val onPick: (ClipItem) -> Unit) :
        RecyclerView.Adapter<FileAdapter.Holder>() {
        private val dates = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)

        class Holder(val row: ItemFileRowBinding) : RecyclerView.ViewHolder(row.root)

        override fun getItemCount() = files.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(ItemFileRowBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val file = files[position]
            holder.row.fileName.text = file.name
            // When the file was written; for a folder that does not tell, when its name says it was saved.
            val savedMs = file.modifiedMs.takeIf { it > 0L } ?: file.savedAtMs
            holder.row.fileDate.text = if (savedMs > 0L) dates.format(Date(savedMs)) else ""
            holder.row.root.setOnClickListener { onPick(file) }
        }
    }
}

/** A list as high as its rows, up to [maxHeight], that gives way when there is less room than that. */
class CappedRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : RecyclerView(context, attrs, defStyleAttr) {
    var maxHeight = Int.MAX_VALUE
        set(value) {
            field = value
            requestLayout()
        }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val room = if (MeasureSpec.getMode(heightSpec) == MeasureSpec.UNSPECIFIED) maxHeight else minOf(MeasureSpec.getSize(heightSpec), maxHeight)
        super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(room, MeasureSpec.AT_MOST))
    }
}

package com.precorderone.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Bundle
import android.util.AttributeSet
import android.util.LruCache
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.precorderone.R
import com.precorderone.camera.ClipItem
import com.precorderone.camera.ClipLibrary
import com.precorderone.camera.ClipNames
import com.precorderone.data.SettingsRepository
import com.precorderone.databinding.ActivityGalleryBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/**
 * The app's own gallery: the saved clips, newest first, an original right behind its finished clip, as a grid of
 * pictures or as a list with the file names (the button in the bar switches between the two). Originals stand out by
 * their badge and frame; one whose finished clip is missing or older than its edit says so. A tap opens a clip in
 * [ClipActivity]: a finished clip plays there, an original is edited.
 *
 * A long press picks a clip; from then on taps pick more, and the bar offers what can be done with them: rename (one
 * clip only), share, delete. Renaming keeps an original's "_Original" and never gives one to a finished clip.
 *
 * All of them are ordinary videos in one folder, so the phone's gallery shows them as well; the button in the bar
 * opens it.
 */
class GalleryActivity : AppCompatActivity() {
    private lateinit var binding: ActivityGalleryBinding
    private lateinit var repository: SettingsRepository
    private val thumbnails = LruCache<String, Bitmap>(120)
    private val adapter = ClipAdapter()
    private val dates = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
    private var clips: List<ClipItem> = emptyList()
    private var asList = false

    /** The clips that are picked, by their addresses. While there are any, taps pick and the bar shows what to do. */
    private val selected = LinkedHashSet<String>()
    private val selecting: Boolean get() = selected.isNotEmpty()

    private val leaveSelection = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = clearSelection()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repository = SettingsRepository(this)
        asList = repository.galleryAsList()
        binding = ActivityGalleryBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbar.setNavigationOnClickListener { if (selecting) clearSelection() else finish() }
        onBackPressedDispatcher.addCallback(this, leaveSelection)
        binding.clipGrid.adapter = adapter
        applyView()
        showBar()
    }

    override fun onResume() {
        super.onResume()
        // Every time: a clip may have been edited, renamed, deleted or saved since.
        reload()
    }

    private fun reload() {
        lifecycleScope.launch {
            val folder = repository.load().outputFolderUri
            val found = withContext(Dispatchers.IO) { ClipLibrary.list(applicationContext, folder) }
            // An edited clip keeps its name but shows another picture.
            if (found.map { it.name } == clips.map { it.name }) thumbnails.evictAll()
            clips = found
            // What is gone cannot stay picked.
            selected.retainAll(found.mapTo(HashSet()) { it.uri.toString() })
            adapter.notifyDataSetChanged()
            binding.emptyText.visibility = if (found.isEmpty()) View.VISIBLE else View.GONE
            showBar()
        }
    }

    // --- The bar ---

    /** The bar as it stands: what can be done with the picked clips, or how the gallery is shown. */
    private fun showBar() {
        val toolbar = binding.toolbar
        toolbar.menu.clear()
        if (selecting) {
            toolbar.title = resources.getQuantityString(R.plurals.gallery_selected, selected.size, selected.size)
            toolbar.setNavigationIcon(R.drawable.ic_close)
            toolbar.setNavigationContentDescription(R.string.gallery_selection_end)
            if (selected.size == 1) action(R.string.clip_rename, R.drawable.ic_edit) { renamePicked() }
            action(R.string.clip_share, R.drawable.ic_share) { sharePicked() }
            action(R.string.clip_delete, R.drawable.ic_delete) { confirmDeletePicked() }
            action(R.string.gallery_select_all, R.drawable.ic_select_all) { pickAll() }
        } else {
            toolbar.setTitle(R.string.gallery_title)
            toolbar.setNavigationIcon(R.drawable.ic_arrow_back)
            toolbar.setNavigationContentDescription(R.string.settings_back)
            if (asList) {
                action(R.string.gallery_as_grid, R.drawable.ic_view_grid) { showAsList(false) }
            } else {
                action(R.string.gallery_as_list, R.drawable.ic_view_list) { showAsList(true) }
            }
            action(R.string.gallery_open_system, R.drawable.ic_photo_library) {
                clips.firstOrNull()?.let { startActivity(Intent(this, GalleryHostActivity::class.java).setData(it.uri)) }
            }
        }
        leaveSelection.isEnabled = selecting
    }

    private fun action(title: Int, icon: Int, run: () -> Unit) {
        binding.toolbar.menu.add(title).apply {
            setIcon(icon)
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener {
                run()
                true
            }
        }
    }

    private fun showAsList(list: Boolean) {
        asList = list
        repository.setGalleryAsList(list)
        applyView()
        showBar()
    }

    private fun applyView() {
        binding.clipGrid.layoutManager = if (asList) LinearLayoutManager(this) else GridLayoutManager(this, COLUMNS)
        adapter.notifyDataSetChanged()
    }

    // --- Picking ---

    private fun picked(): List<ClipItem> = clips.filter { it.uri.toString() in selected }

    private fun toggle(clip: ClipItem) {
        val key = clip.uri.toString()
        if (!selected.remove(key)) selected += key
        adapter.notifyItemChanged(clips.indexOf(clip))
        showBar()
    }

    private fun pickAll() {
        clips.forEach { selected += it.uri.toString() }
        adapter.notifyDataSetChanged()
        showBar()
    }

    private fun clearSelection() {
        selected.clear()
        adapter.notifyDataSetChanged()
        showBar()
    }

    // --- What is done with picked clips ---

    private fun renamePicked() {
        val clip = picked().singleOrNull() ?: return
        val all = clips
        ClipNameDialog.rename(this, clip, isFree = { ClipLibrary.nameIsFree(all, clip, it) }) { stem ->
            lifecycleScope.launch {
                val renamed = withContext(Dispatchers.IO) { ClipLibrary.rename(applicationContext, all, clip, stem) }
                if (renamed == null) Toast.makeText(this@GalleryActivity, R.string.clip_rename_failed, Toast.LENGTH_LONG).show()
                selected.clear()
                reload()
            }
        }
    }

    private fun sharePicked() {
        val uris = ArrayList(picked().map { it.uri })
        if (uris.isEmpty()) return
        val send = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris.first())
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        }
        send.setType("video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(Intent.createChooser(send, getString(R.string.clip_share))) }
    }

    /** Only what is picked is deleted: an original and its finished clip are two videos. */
    private fun confirmDeletePicked() {
        val doomed = picked()
        if (doomed.isEmpty()) return
        MaterialAlertDialogBuilder(this)
            .setTitle(resources.getQuantityString(R.plurals.gallery_delete_title, doomed.size, doomed.size))
            .setMessage(R.string.gallery_delete_message)
            .setPositiveButton(R.string.clip_delete) { _, _ ->
                lifecycleScope.launch {
                    val failed = withContext(Dispatchers.IO) { doomed.count { !ClipLibrary.delete(applicationContext, it) } }
                    if (failed > 0) Toast.makeText(this@GalleryActivity, R.string.clip_delete_failed, Toast.LENGTH_LONG).show()
                    selected.clear()
                    reload()
                }
            }
            .setNegativeButton(R.string.clip_cancel, null)
            .show()
    }

    // --- The clips ---

    private inner class ClipAdapter : RecyclerView.Adapter<ClipHolder>() {
        override fun getItemCount() = clips.size

        override fun getItemViewType(position: Int) = if (asList) R.layout.item_clip_row else R.layout.item_clip

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            ClipHolder(LayoutInflater.from(parent.context).inflate(viewType, parent, false))

        override fun onBindViewHolder(holder: ClipHolder, position: Int) = holder.bind(clips[position])

        override fun onViewRecycled(holder: ClipHolder) = holder.loading?.cancel() ?: Unit
    }

    /** A cell of the grid or a row of the list: both layouts have the same views, the row a name and details more. */
    private inner class ClipHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val thumb: ImageView = view.findViewById(R.id.thumb)
        private val originalFrame: View = view.findViewById(R.id.originalFrame)
        private val originalBadge: View = view.findViewById(R.id.originalBadge)
        private val resultNote: TextView = view.findViewById(R.id.resultNote)
        private val duration: TextView = view.findViewById(R.id.duration)
        private val selectedScrim: View = view.findViewById(R.id.selectedScrim)
        private val selectedMark: View = view.findViewById(R.id.selectedMark)
        private val name: TextView? = view.findViewById(R.id.name)
        private val details: TextView? = view.findViewById(R.id.details)
        var loading: Job? = null

        fun bind(clip: ClipItem) {
            loading?.cancel()
            val original = if (clip.isOriginal) View.VISIBLE else View.GONE
            originalFrame.visibility = original
            originalBadge.visibility = original
            val note = when {
                !clip.isOriginal -> 0
                ClipLibrary.resultOf(clips, clip) == null -> R.string.clip_result_missing
                clip.notes?.resultIsCurrent != true -> R.string.clip_result_stale
                else -> 0
            }
            resultNote.visibility = if (note != 0) View.VISIBLE else View.GONE
            if (note != 0) resultNote.setText(note)
            duration.text = if (clip.durationMs > 0) formatDuration(clip.durationMs) else ""
            // The file name as the folder has it, only without ".mp4".
            name?.text = clip.name.removeSuffix(ClipNames.EXTENSION)
            details?.text = clip.savedAtMs.takeIf { it > 0L }?.let { dates.format(Date(it)) }.orEmpty()

            val picked = clip.uri.toString() in selected
            selectedScrim.visibility = if (picked) View.VISIBLE else View.GONE
            selectedMark.visibility = if (picked) View.VISIBLE else View.GONE
            itemView.setOnClickListener {
                if (selecting) toggle(clip) else startActivity(Intent(this@GalleryActivity, ClipActivity::class.java).setData(clip.uri))
            }
            itemView.setOnLongClickListener {
                toggle(clip)
                true
            }

            val cached = thumbnails.get(clip.name)
            thumb.setImageBitmap(cached)
            if (cached != null) return
            loading = lifecycleScope.launch {
                val bitmap = withContext(Dispatchers.IO) { loadThumbnail(clip) } ?: return@launch
                thumbnails.put(clip.name, bitmap)
                thumb.setImageBitmap(bitmap)
            }
        }
    }

    private fun loadThumbnail(clip: ClipItem): Bitmap? = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(this, clip.uri)
            retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, THUMBNAIL_PX, THUMBNAIL_PX)
        } finally {
            retriever.release()
        }
    }.getOrNull()

    private fun formatDuration(ms: Long): String {
        val seconds = (ms + 500) / 1000
        return "%d:%02d".format(seconds / 60, seconds % 60)
    }

    private companion object {
        const val COLUMNS = 3
        const val THUMBNAIL_PX = 320
    }
}

/** As high as it is wide: a cell of the clip grid. */
class SquareFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) = super.onMeasure(widthMeasureSpec, widthMeasureSpec)
}

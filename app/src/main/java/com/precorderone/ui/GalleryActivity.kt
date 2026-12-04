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
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.precorderone.R
import com.precorderone.camera.ClipItem
import com.precorderone.camera.ClipLibrary
import com.precorderone.data.SettingsRepository
import com.precorderone.databinding.ActivityGalleryBinding
import com.precorderone.databinding.ItemClipBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The app's own gallery: the saved clips, newest first, an original right behind its finished clip. Originals stand
 * out by their badge and frame; one whose finished clip is missing or older than its edit says so. A tap opens a clip
 * in [ClipActivity]: a finished clip plays there, an original is edited.
 *
 * All of them are ordinary videos in one folder, so the phone's gallery shows them as well; the button in the bar
 * opens it.
 */
class GalleryActivity : AppCompatActivity() {
    private lateinit var binding: ActivityGalleryBinding
    private val thumbnails = LruCache<String, Bitmap>(120)
    private val adapter = ClipAdapter()
    private var clips: List<ClipItem> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGalleryBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.toolbar.menu.add(R.string.gallery_open_system).apply {
            setIcon(R.drawable.ic_photo_library)
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener {
                clips.firstOrNull()?.let { startActivity(Intent(this@GalleryActivity, GalleryHostActivity::class.java).setData(it.uri)) }
                true
            }
        }
        binding.clipGrid.layoutManager = GridLayoutManager(this, COLUMNS)
        binding.clipGrid.adapter = adapter
    }

    override fun onResume() {
        super.onResume()
        // Every time: a clip may have been edited, deleted or saved since.
        lifecycleScope.launch {
            val folder = SettingsRepository(this@GalleryActivity).load().outputFolderUri
            val found = withContext(Dispatchers.IO) { ClipLibrary.list(applicationContext, folder) }
            // An edited clip keeps its name but shows another picture.
            if (found.map { it.name } == clips.map { it.name }) thumbnails.evictAll()
            clips = found
            adapter.notifyDataSetChanged()
            binding.emptyText.visibility = if (found.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private inner class ClipAdapter : RecyclerView.Adapter<ClipHolder>() {
        override fun getItemCount() = clips.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            ClipHolder(ItemClipBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: ClipHolder, position: Int) = holder.bind(clips[position])

        override fun onViewRecycled(holder: ClipHolder) = holder.loading?.cancel() ?: Unit
    }

    private inner class ClipHolder(private val item: ItemClipBinding) : RecyclerView.ViewHolder(item.root) {
        var loading: Job? = null

        fun bind(clip: ClipItem) {
            loading?.cancel()
            val original = if (clip.isOriginal) View.VISIBLE else View.GONE
            item.originalFrame.visibility = original
            item.originalBadge.visibility = original
            val note = when {
                !clip.isOriginal -> 0
                ClipLibrary.resultOf(clips, clip) == null -> R.string.clip_result_missing
                clip.notes?.resultIsCurrent != true -> R.string.clip_result_stale
                else -> 0
            }
            item.resultNote.visibility = if (note != 0) View.VISIBLE else View.GONE
            if (note != 0) item.resultNote.setText(note)
            item.duration.text = if (clip.durationMs > 0) formatDuration(clip.durationMs) else ""
            item.root.setOnClickListener {
                startActivity(Intent(this@GalleryActivity, ClipActivity::class.java).setData(clip.uri))
            }
            val cached = thumbnails.get(clip.name)
            item.thumb.setImageBitmap(cached)
            if (cached != null) return
            loading = lifecycleScope.launch {
                val bitmap = withContext(Dispatchers.IO) { loadThumbnail(clip) } ?: return@launch
                thumbnails.put(clip.name, bitmap)
                item.thumb.setImageBitmap(bitmap)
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

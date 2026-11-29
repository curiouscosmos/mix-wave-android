package org.videolan.vlc.gui.bookmarks

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.medialibrary.Tools
import org.videolan.tools.HttpImageLoader
import org.videolan.tools.dp
import org.videolan.vlc.R
import org.videolan.vlc.bookmarks.BookmarkedTrack
import org.videolan.vlc.gui.helpers.AudioUtil
import org.videolan.vlc.gui.helpers.UiTools

class BookmarkTrackAdapter(
    private val scope: CoroutineScope,
    private val onPlay: (BookmarkedTrack, Long) -> Unit,
    private val onDelete: (BookmarkedTrack, Long) -> Unit
) : ListAdapter<BookmarkedTrack, BookmarkTrackAdapter.ViewHolder>(Diff) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
        ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.bookmark_track_item, parent, false))

    override fun onBindViewHolder(holder: ViewHolder, position: Int) = holder.bind(getItem(position))

    override fun onViewRecycled(holder: ViewHolder) {
        holder.cancelArtwork()
        super.onViewRecycled(holder)
    }

    inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val artwork = view.findViewById<ImageView>(R.id.bookmark_track_artwork)
        private val title = view.findViewById<TextView>(R.id.bookmark_track_title)
        private val subtitle = view.findViewById<TextView>(R.id.bookmark_track_subtitle)
        private val stamps = view.findViewById<ChipGroup>(R.id.bookmark_track_stamps)
        private val textColor = ContextCompat.getColor(view.context, R.color.discourse_catalogue_text)
        private val chipBg = ColorStateList.valueOf(ContextCompat.getColor(view.context, R.color.discourse_card_badge_start))
        private val chipBorder = ColorStateList.valueOf(ContextCompat.getColor(view.context, R.color.discourse_card_badge_border))
        private val chipAccent = ColorStateList.valueOf(ContextCompat.getColor(view.context, R.color.track_card_accent))
        private var artworkJob: Job? = null

        fun cancelArtwork() {
            artworkJob?.cancel()
            artworkJob = null
        }

        fun bind(track: BookmarkedTrack) {
            title.text = track.title
            subtitle.text = track.subtitle.orEmpty()
            subtitle.visibility = if (track.subtitle.isNullOrBlank()) View.GONE else View.VISIBLE
            bindArtwork(track)
            val sorted = track.stamps.sortedBy { it.positionMs }
            while (stamps.childCount > sorted.size) {
                stamps.removeViewAt(stamps.childCount - 1)
            }
            sorted.forEachIndexed { index, stamp ->
                val chip = if (index < stamps.childCount) {
                    stamps.getChildAt(index) as Chip
                } else {
                    createChip().also { stamps.addView(it) }
                }
                bindChip(chip, track, stamp.positionMs)
            }
        }

        private fun bindArtwork(track: BookmarkedTrack) {
            cancelArtwork()
            val context = artwork.context
            artwork.setImageDrawable(UiTools.getDefaultAudioDrawable(context))
            val value = track.artwork
            artwork.tag = value
            if (value.isNullOrBlank()) return
            artworkJob = scope.launch {
                val bitmap = withContext(Dispatchers.IO) {
                    if (value.startsWith("http", true)) HttpImageLoader.downloadBitmap(value)
                    else AudioUtil.readCoverBitmap(value, 160)
                }
                if (artwork.tag == value && bitmap != null) artwork.setImageBitmap(bitmap)
            }
        }

        private fun createChip(): Chip = Chip(stamps.context).apply {
            isCheckable = false
            isClickable = true
            isLongClickable = true
            setEnsureMinTouchTargetSize(false)
            chipMinHeight = 32.dp.toFloat()
            chipIcon = ContextCompat.getDrawable(context, R.drawable.ic_bookmark_marker)
            isChipIconVisible = true
            chipIconSize = 15.dp.toFloat()
            setTextColor(textColor)
            chipBackgroundColor = chipBg
            chipStrokeColor = chipBorder
            chipStrokeWidth = 1.dp.toFloat()
            chipIconTint = chipAccent
        }

        private fun bindChip(chip: Chip, track: BookmarkedTrack, positionMs: Long) {
            chip.text = Tools.millisToString(positionMs)
            chip.setOnClickListener { onPlay(track, positionMs) }
            chip.setOnLongClickListener {
                onDelete(track, positionMs)
                true
            }
        }
    }

    private object Diff : DiffUtil.ItemCallback<BookmarkedTrack>() {
        override fun areItemsTheSame(oldItem: BookmarkedTrack, newItem: BookmarkedTrack) = oldItem.key == newItem.key
        override fun areContentsTheSame(oldItem: BookmarkedTrack, newItem: BookmarkedTrack) = oldItem == newItem
    }
}

package org.videolan.vlc.gui.cliphistory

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
import org.videolan.tools.HttpImageLoader
import org.videolan.tools.dp
import org.videolan.vlc.R
import org.videolan.vlc.discourse.clipTimestamp
import org.videolan.vlc.gui.helpers.AudioUtil
import org.videolan.vlc.gui.helpers.UiTools
import org.videolan.vlc.mediadb.models.ClipHistory

class ClipHistoryTrackAdapter(
    private val scope: CoroutineScope,
    private val onPlay: (ClipHistoryTrack, ClipHistory) -> Unit
) : ListAdapter<ClipHistoryTrack, ClipHistoryTrackAdapter.ViewHolder>(Diff) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
        ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.clip_history_track_item, parent, false))

    override fun onBindViewHolder(holder: ViewHolder, position: Int) = holder.bind(getItem(position))

    override fun onViewRecycled(holder: ViewHolder) {
        holder.cancelArtwork()
        super.onViewRecycled(holder)
    }

    inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val artwork = view.findViewById<ImageView>(R.id.clip_history_track_artwork)
        private val title = view.findViewById<TextView>(R.id.clip_history_track_title)
        private val subtitle = view.findViewById<TextView>(R.id.clip_history_track_subtitle)
        private val clips = view.findViewById<ChipGroup>(R.id.clip_history_track_clips)
        private val textColor = ContextCompat.getColor(view.context, R.color.discourse_catalogue_text)
        private val chipBg = ColorStateList.valueOf(ContextCompat.getColor(view.context, R.color.discourse_card_badge_start))
        private val chipBorder = ColorStateList.valueOf(ContextCompat.getColor(view.context, R.color.discourse_card_badge_border))
        private val chipAccent = ColorStateList.valueOf(ContextCompat.getColor(view.context, R.color.track_card_accent))
        private var artworkJob: Job? = null

        fun cancelArtwork() {
            artworkJob?.cancel()
            artworkJob = null
        }

        fun bind(track: ClipHistoryTrack) {
            title.text = track.title
            subtitle.text = track.subtitle.orEmpty()
            subtitle.visibility = if (track.subtitle.isNullOrBlank()) View.GONE else View.VISIBLE
            bindArtwork(track)
            while (clips.childCount > track.clips.size) {
                clips.removeViewAt(clips.childCount - 1)
            }
            track.clips.forEachIndexed { index, clip ->
                val chip = if (index < clips.childCount) {
                    clips.getChildAt(index) as Chip
                } else {
                    createChip().also { clips.addView(it) }
                }
                bindChip(chip, track, clip)
            }
        }

        private fun bindArtwork(track: ClipHistoryTrack) {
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

        private fun createChip(): Chip = Chip(clips.context).apply {
            isCheckable = false
            isClickable = true
            setEnsureMinTouchTargetSize(false)
            chipMinHeight = 32.dp.toFloat()
            chipIcon = ContextCompat.getDrawable(context, R.drawable.ic_player_clip)
            isChipIconVisible = true
            chipIconSize = 15.dp.toFloat()
            setTextColor(textColor)
            chipBackgroundColor = chipBg
            chipStrokeColor = chipBorder
            chipStrokeWidth = 1.dp.toFloat()
            chipIconTint = chipAccent
        }

        private fun bindChip(chip: Chip, track: ClipHistoryTrack, clip: ClipHistory) {
            val start = clipTimestamp(clip.startMs)
            val end = clipTimestamp(clip.endMs)
            chip.text = chip.context.getString(R.string.clip_range, start, end)
            chip.contentDescription = chip.context.getString(R.string.clip_history_play_description, start, end)
            chip.setOnClickListener { onPlay(track, clip) }
        }
    }

    private object Diff : DiffUtil.ItemCallback<ClipHistoryTrack>() {
        override fun areItemsTheSame(oldItem: ClipHistoryTrack, newItem: ClipHistoryTrack) =
            oldItem.audioId == newItem.audioId

        override fun areContentsTheSame(oldItem: ClipHistoryTrack, newItem: ClipHistoryTrack) =
            oldItem == newItem
    }
}

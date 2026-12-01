/*
 * *************************************************************************
 *  BaseAdapter.java
 * **************************************************************************
 *  Copyright © 2016-2017 VLC authors and VideoLAN
 *  Author: Geoffrey Métais
 *
 *  This program is free software; you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation; either version 2 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with this program; if not, write to the Free Software
 *  Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston MA 02110-1301, USA.
 *  ***************************************************************************
 */

package org.videolan.vlc.gui.audio

import android.annotation.TargetApi
import android.content.Context
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.MotionEventCompat
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.databinding.ViewDataBinding
import androidx.fragment.app.Fragment
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.videolan.vlc.discourse.discoursePlaybackIds
import org.videolan.vlc.discourse.discourseAudioSnapshot
import org.videolan.vlc.discourse.DiscoursePlaybackStore
import androidx.paging.PagedList
import androidx.paging.PagedListAdapter
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import org.videolan.libvlc.util.AndroidUtil
import org.videolan.medialibrary.Tools
import org.videolan.medialibrary.interfaces.media.Artist
import org.videolan.medialibrary.interfaces.media.Genre
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import org.videolan.medialibrary.interfaces.media.Playlist
import org.videolan.medialibrary.media.MediaLibraryItem
import org.videolan.medialibrary.media.MediaLibraryItem.FLAG_SELECTED
import org.videolan.resources.AppContextProvider
import org.videolan.resources.UPDATE_FAVORITE_STATE
import org.videolan.resources.UPDATE_REORDER
import org.videolan.resources.UPDATE_SELECTION
import org.videolan.resources.interfaces.FocusListener
import org.videolan.tools.MultiSelectAdapter
import org.videolan.tools.MultiSelectHelper
import org.videolan.tools.Settings
import org.videolan.tools.dp
import org.videolan.vlc.BR
import org.videolan.vlc.R
import org.videolan.vlc.databinding.AudioBrowserCardItemBinding
import org.videolan.vlc.databinding.AudioBrowserItemBinding
import org.videolan.vlc.gui.helpers.MARQUEE_ACTION
import org.videolan.vlc.gui.helpers.MarqueeViewHolder
import org.videolan.vlc.gui.helpers.SelectorViewHolder
import org.videolan.vlc.gui.helpers.enableMarqueeEffect
import org.videolan.vlc.gui.helpers.getAudioIconDrawable
import org.videolan.vlc.gui.view.FastScroller
import org.videolan.vlc.gui.view.MiniVisualizer
import org.videolan.vlc.interfaces.IEventsHandler
import org.videolan.vlc.interfaces.IListEventsHandler
import org.videolan.vlc.interfaces.SwipeDragHelperAdapter
import org.videolan.vlc.providers.medialibrary.isFavouriteDiscoursesPlaylist
import org.videolan.vlc.util.LifecycleAwareScheduler
import org.videolan.vlc.util.isOTG
import org.videolan.vlc.util.isSD
import org.videolan.vlc.util.isSchemeSMB
import org.videolan.vlc.util.TextUtils
import org.videolan.vlc.viewmodels.PlaylistModel

private const val SHOW_IN_LIST = -1

open class AudioBrowserAdapter @JvmOverloads constructor(
        type: Int,
        protected val eventsHandler: IEventsHandler<MediaLibraryItem>,
        protected val listEventsHandler: IListEventsHandler? = null,
        protected val reorderable: Boolean = false,
        internal var cardSize: Int = SHOW_IN_LIST,
        val playlistStyle: Boolean = false,
        internal val mixerStyle: Boolean = false,
        useTrackCards: Boolean = true,
        private val playlistTrackActions: Boolean = false
) : PagedListAdapter<MediaLibraryItem,
        AudioBrowserAdapter.AbstractMediaItemViewHolder<ViewDataBinding>>(DIFF_CALLBACK),
        FastScroller.SeparatedAdapter, MultiSelectAdapter<MediaLibraryItem>, SwipeDragHelperAdapter
{
    protected var listImageWidth: Int
    val multiSelectHelper: MultiSelectHelper<MediaLibraryItem> = MultiSelectHelper(this, UPDATE_SELECTION)
    protected val defaultCover: BitmapDrawable?
    private val defaultCoverCard: BitmapDrawable?
    private var focusNext = -1
    private var focusListener: FocusListener? = null
    lateinit var inflater: LayoutInflater
    private var scheduler: LifecycleAwareScheduler? = null
    var stopReorder = false
    var areSectionsEnabled = true
    private var currentPlayingVisu: MiniVisualizer? = null
    private var model: PlaylistModel? = null
    private val trackStyle = useTrackCards && type == MediaLibraryItem.TYPE_MEDIA && !mixerStyle
    private val owner get() = (eventsHandler as? Fragment)?.viewLifecycleOwner ?: eventsHandler as? LifecycleOwner
    private val likesUi = lazy { owner?.let { DiscourseLikesUi(AppContextProvider.appContext, it) } }
    private val playbackStore by lazy { DiscoursePlaybackStore(AppContextProvider.appContext) }

    var currentMedia:MediaWrapper? = null
        set(media) {
            if (media == currentMedia) return
            val former = currentMedia
            field = media
            if (former != null) currentList?.indexOf(former)?.let {
                notifyItemChanged(it)
            }
            if (media != null) {
                currentList?.indexOf(media)?.let {
                    notifyItemChanged(it)
                }
            }
            playbackStateChanged(former, currentMedia)
        }
    protected fun inflaterInitialized() = ::inflater.isInitialized

    open fun playbackStateChanged(former: MediaWrapper?, currentMedia: MediaWrapper?) {}

    val isEmpty: Boolean
        get() = currentList.isNullOrEmpty()

    init {
        val ctx = when (eventsHandler) {
            is Context -> eventsHandler
            is Fragment -> eventsHandler.requireContext()
            else -> AppContextProvider.appContext
        }
        listImageWidth = ctx.resources.getDimension(R.dimen.audio_browser_item_size).toInt()
        if (playlistStyle) listImageWidth = 72.dp
        if (mixerStyle) listImageWidth = 40.dp
        defaultCover = getAudioIconDrawable(ctx, type, false)
        defaultCoverCard = getAudioIconDrawable(ctx, type, true)
    }

    @Suppress("UNCHECKED_CAST")
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AbstractMediaItemViewHolder<ViewDataBinding> {
        if (!::inflater.isInitialized) {
            inflater = LayoutInflater.from(parent.context)
        }
        return if (displayInCard()) {
            val binding = AudioBrowserCardItemBinding.inflate(inflater, parent, false)
            MediaItemCardViewHolder(binding) as AbstractMediaItemViewHolder<ViewDataBinding>
        } else {
            val binding = AudioBrowserItemBinding.inflate(inflater, parent, false)
            MediaItemViewHolder(binding) as AbstractMediaItemViewHolder<ViewDataBinding>
        }
    }

    private fun displayInCard() = cardSize != SHOW_IN_LIST

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        if (Settings.listTitleEllipsize == 4) scheduler = enableMarqueeEffect(recyclerView)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        scheduler?.cancelAction("")
        currentMedia = null
        currentPlayingVisu = null
        super.onDetachedFromRecyclerView(recyclerView)
    }

    fun setCurrentlyPlaying(playing: Boolean) {
        if (playing) currentPlayingVisu?.start() else currentPlayingVisu?.stop()
    }

    fun setModel(model: PlaylistModel) {
        this.model = model
    }

    override fun onBindViewHolder(holder: AbstractMediaItemViewHolder<ViewDataBinding>, position: Int) {
        if (position >= itemCount) return
        val item = getItem(position)
        holder.setItem(item)
        if (item is Artist) item.description = holder.binding.root.context.resources.getQuantityString(R.plurals.albums_quantity, item.albumsCount, item.albumsCount)
        if (item is Genre) item.description = holder.binding.root.context.resources.getQuantityString(R.plurals.track_quantity, item.tracksCount, item.tracksCount)
        val isSelected = multiSelectHelper.isSelected(position)
        holder.selectView(isSelected)
        val played = (item as? MediaWrapper)?.playCount?.let { it > 0L } == true
        val showPlayedBadge = trackStyle && playlistTrackActions
        if (item is MediaWrapper) {
            holder.binding.setVariable(BR.isNetwork, item.uri.scheme.isSchemeSMB())
            holder.binding.setVariable(BR.isOTG, item.uri.isOTG())
            holder.binding.setVariable(BR.isSD, item.uri.isSD())
            holder.binding.setVariable(BR.isPresent, item.isPresent)
            holder.binding.setVariable(BR.played, played && !showPlayedBadge)
        } else {
            holder.binding.setVariable(BR.isPresent, true)
            holder.binding.setVariable(BR.played, false)
        }
        holder.binding.setVariable(BR.rowSubtitle,
            if (trackStyle && holder is MediaItemViewHolder) null else getSubtitle(holder.binding.root.context, item))
        val miniVisualizer: MiniVisualizer = holder.getMiniVisu()
        if (currentMedia == item) {
            if (model?.playing != false) miniVisualizer.start() else miniVisualizer.stop()
            miniVisualizer.visibility = View.VISIBLE
            holder.changePlayingVisibility(true)
            currentPlayingVisu = miniVisualizer
        } else {
            miniVisualizer.stop()
            holder.changePlayingVisibility(false)
            miniVisualizer.visibility = View.INVISIBLE
        }
        item?.let { holder.binding.setVariable(BR.isFavorite, it.isFavorite) }
        holder.binding.setVariable(BR.inSelection,multiSelectHelper.inActionMode)
        holder.binding.invalidateAll()
        holder.binding.executePendingBindings()
        if (trackStyle && holder is MediaItemViewHolder) holder.bindTrack(item as? MediaWrapper, played && showPlayedBadge)
        if (position == focusNext) {
            holder.binding.root.requestFocus()
            focusNext = -1
        }
    }

    override fun onBindViewHolder(holder: AbstractMediaItemViewHolder<ViewDataBinding>, position: Int, payloads: List<Any>) {
        if (payloads.isNullOrEmpty())
            onBindViewHolder(holder, position)
        else {
            val payload = payloads[0]
            if (payload is MediaLibraryItem) {
                val isSelected = payload.hasStateFlags(FLAG_SELECTED)
                holder.selectView(isSelected)
            } else if (payload is Int) {
                when (payload) {
                    UPDATE_SELECTION -> {
                        val isSelected = multiSelectHelper.isSelected(position)
                        holder.selectView(isSelected)
                    }
                    UPDATE_REORDER -> {
                       holder.binding.invalidateAll()
                    }
                    UPDATE_FAVORITE_STATE -> getItem(position)?.let { holder.binding.setVariable(BR.isFavorite, it.isFavorite) }
                }
            }
        }
    }

    override fun onViewRecycled(h: AbstractMediaItemViewHolder<ViewDataBinding>) {
        scheduler?.cancelAction(MARQUEE_ACTION)
        h.recycle()
        super.onViewRecycled(h)
    }

    private fun isPositionValid(position: Int): Boolean {
        return position in 0 until itemCount
    }

    override fun getItemId(position: Int): Long {
        if (!isPositionValid(position)) return -1
        val item = getItem(position)
        return item?.id ?: -1
    }

    override fun getItem(position: Int): MediaLibraryItem? {
        return if (position in 0 until itemCount) super.getItem(position) else null
    }

    override fun getItemViewType(position: Int): Int {
        val item = getItem(position)
        return item?.itemType ?: MediaLibraryItem.TYPE_MEDIA
    }

    fun clear() {
        //        getDataset().clear();
    }


    override fun onCurrentListChanged(previousList: PagedList<MediaLibraryItem>?, currentList: PagedList<MediaLibraryItem>?) {
        eventsHandler.onUpdateFinished(this@AudioBrowserAdapter)
    }

    override fun hasSections(): Boolean {
        return areSectionsEnabled
    }

    override fun onItemMove(fromPosition: Int, toPosition: Int) {
        notifyItemMoved(fromPosition, toPosition)
    }

    override fun onItemMoved(dragFrom: Int, dragTo: Int) {
        listEventsHandler!!.onMove(dragFrom, dragTo)
        preventNextAnim = true
    }

    override fun onItemDismiss(position: Int) {
        val item = getItem(position)
        listEventsHandler!!.onRemove(position, item!!)
    }


    fun setOnFocusChangeListener(focusListener: FocusListener?) {
        this.focusListener = focusListener
    }

    @TargetApi(Build.VERSION_CODES.M)
    inner class MediaItemViewHolder(binding: AudioBrowserItemBinding) : AbstractMediaItemViewHolder<AudioBrowserItemBinding>(binding) {
        var onTouchListener: View.OnTouchListener

        override val titleView: TextView? = binding.title

        init {
            binding.holder = this
            defaultCover?.let { binding.cover = it }
            if (AndroidUtil.isMarshMallowOrLater)
                itemView.setOnContextClickListener { v ->
                    onMoreClick(v)
                    true
                }

            onTouchListener = object : View.OnTouchListener {
                override fun onTouch(v: View, event: MotionEvent): Boolean {
                    if (listEventsHandler == null) {
                        return false
                    }
                    if (multiSelectHelper.getSelectionCount() != 0) {
                        return false
                    }
                    if (MotionEventCompat.getActionMasked(event) == MotionEvent.ACTION_DOWN) {
                        listEventsHandler.onStartDrag(this@MediaItemViewHolder)
                        return true
                    }
                    return false
                }
            }
            binding.imageWidth = listImageWidth
            binding.playlistStyle = playlistStyle
            binding.trackStyle = trackStyle
            if (trackStyle) {
                binding.root.setBackgroundResource(R.drawable.discourse_track_card)
                binding.root.clipToOutline = true
                (binding.root.layoutParams as RecyclerView.LayoutParams).apply {
                    marginStart = 10.dp; marginEnd = 10.dp
                    topMargin = 4.dp; bottomMargin = 4.dp
                }
                binding.root.minimumHeight = 112.dp
                binding.imageWidth = 88.dp
                binding.mediaCover.layoutParams.height = 88.dp
                binding.selectorImage.layoutParams.height = 88.dp
                binding.mediaCover.setBackgroundResource(R.drawable.track_artwork_background)
                binding.mediaCover.clipToOutline = true
                binding.title.setTextColor(binding.root.context.getColor(R.color.discourse_track_text))
                binding.title.setTypeface(binding.title.typeface, android.graphics.Typeface.BOLD)
                binding.title.textSize = 18f
                binding.title.isSingleLine = false
                binding.title.maxLines = 2
                binding.subtitle.setTextColor(binding.root.context.getColor(R.color.discourse_track_secondary))
                binding.subtitle.textSize = 12f
                binding.itemMore.imageTintList = android.content.res.ColorStateList.valueOf(binding.title.currentTextColor)
                (binding.title.layoutParams as ConstraintLayout.LayoutParams).apply {
                    endToStart = if (playlistTrackActions) R.id.discourse_like else R.id.track_play
                    verticalBias = 0f
                    topMargin = 12.dp
                }
                binding.subtitle.isSingleLine = false
                binding.subtitle.maxLines = 3
                (binding.subtitle.layoutParams as ConstraintLayout.LayoutParams).apply {
                    bottomToBottom = -1
                    bottomToTop = R.id.track_progress
                }
                (binding.linearLayout6.layoutParams as ConstraintLayout.LayoutParams).apply {
                    endToStart = -1; endToEnd = R.id.media_cover
                    topToTop = R.id.media_cover; bottomToBottom = R.id.media_cover
                    verticalBias = 0f
                }
                if (playlistTrackActions) {
                    val heart = binding.root.findViewById<View>(R.id.discourse_like)
                    (binding.itemMore.layoutParams as ConstraintLayout.LayoutParams).apply {
                        width = 48.dp; height = 48.dp
                        endToStart = -1; endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                        topToTop = -1; topToBottom = R.id.track_play
                        bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
                        verticalBias = 1f
                    }
                    (heart.layoutParams as ConstraintLayout.LayoutParams).apply {
                        endToStart = R.id.item_more; endToEnd = -1
                        topToTop = -1; topToBottom = R.id.track_play
                        bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
                        verticalBias = 1f
                    }
                } else {
                    (binding.itemMore.layoutParams as ConstraintLayout.LayoutParams).apply {
                        width = 48.dp; height = 48.dp
                        endToStart = -1; endToEnd = R.id.media_cover
                        topToTop = R.id.media_cover; bottomToBottom = R.id.media_cover
                        verticalBias = 1f
                    }
                }
            }
            if (mixerStyle) {
                binding.root.setBackgroundResource(R.drawable.audio_mixer_row_background)
                (binding.root.layoutParams as RecyclerView.LayoutParams).apply {
                    topMargin = 2.dp
                    bottomMargin = 2.dp
                }
                binding.root.minimumHeight = 64.dp
                binding.title.setTextColor(binding.root.context.getColor(R.color.audio_mixer_text))
                binding.subtitle.setTextColor(binding.root.context.getColor(R.color.audio_mixer_text_secondary))
                binding.title.textSize = 16f
                binding.mediaCover.layoutParams.height = listImageWidth
                binding.selectorImage.layoutParams.height = listImageWidth
                binding.mediaCover.setColorFilter(binding.root.context.getColor(R.color.audio_mixer_text_secondary))
                listOf(R.id.visualizer1, R.id.visualizer2, R.id.visualizer3).forEach {
                    binding.playing.findViewById<View>(it).setBackgroundColor(android.graphics.Color.rgb(235, 48, 54))
                }
            }
            if (playlistStyle) {
                binding.root.setBackgroundResource(R.drawable.playlist_row_background)
                (binding.root.layoutParams as RecyclerView.LayoutParams).bottomMargin = 20.dp
                binding.root.minimumHeight = 84.dp
                binding.mediaCover.layoutParams.height = listImageWidth
                binding.selectorImage.layoutParams.height = listImageWidth
                binding.mediaCover.setBackgroundResource(R.drawable.playlist_cover_background)
                (binding.mediaCover.layoutParams as androidx.constraintlayout.widget.ConstraintLayout.LayoutParams).marginStart = 12.dp
                (binding.selectorImage.layoutParams as androidx.constraintlayout.widget.ConstraintLayout.LayoutParams).marginStart = 12.dp
                binding.mediaCover.setPadding(0, 0, 0, 0)
                binding.mediaCover.clearColorFilter()
                binding.title.setTextColor(binding.root.context.getColor(R.color.playlist_text))
                binding.subtitle.setTextColor(binding.root.context.getColor(R.color.playlist_text_secondary))
                binding.title.textSize = 16f
                binding.subtitle.textSize = 14f
            }
        }

        override fun selectView(selected: Boolean) {
            binding.setVariable(BR.selected, selected)
            binding.itemMore.visibility = if (multiSelectHelper.inActionMode) View.INVISIBLE else View.VISIBLE
        }

        override fun setItem(item: MediaLibraryItem?) {
            binding.item = item
        }

        fun bindTrack(item: MediaWrapper?, showPlayedBadge: Boolean = false) {
            if (likesUi.isInitialized()) likesUi.value?.unbind(binding.root)
            val heart = binding.root.findViewById<TextView>(R.id.discourse_like)
            heart.visibility = if (item == null || multiSelectHelper.inActionMode) View.GONE else View.VISIBLE
            if (item == null) return
            val ids = item.discoursePlaybackIds()
            val audio = item.discourseAudioSnapshot()
            binding.subtitle.bindTrackStats(TrackCardStats(audio?.plays?.toLong() ?: item.playCount,
                audio?.totalLikes ?: 0, item.uri.scheme in listOf("file", "content"),
                played = showPlayedBadge && item.playCount > 0L,
                durationMs = audio?.durationSeconds?.toDurationMs()?.takeIf { it > 0L } ?: item.length))
            if (ids != null) {
                likesUi.value?.bind(binding.root, ids.audioId, true, item.title.orEmpty(), audio?.totalLikes ?: 0, audioItem = audio)
            } else {
                owner?.let { heart.bindLocalTrackFavourite(item, it) }
            }
            heart.visibility = if (multiSelectHelper.inActionMode) View.GONE else View.VISIBLE
            binding.trackProgress.bindTrackProgress(trackListeningProgress(item.time, item.length))
            if (ids != null) owner?.lifecycleScope?.launch {
                playbackStore.initialize()
                if (binding.item === item) binding.trackProgress.bindTrackProgress(playbackStore.audioProgress(ids.audioId))
            }
        }

        override fun recycle() {
            if (trackStyle && likesUi.isInitialized()) likesUi.value?.unbind(binding.root)
            if (trackStyle) binding.root.findViewById<TextView>(R.id.discourse_like).tag = null
            binding.cover = if (cardSize == SHOW_IN_LIST && defaultCover != null) defaultCover else null
            binding.mediaCover.resetFade()
            binding.title.isSelected = false
        }

        override fun getMiniVisu() = binding.playing

        override fun changePlayingVisibility(isCurrent: Boolean) {
            binding.root.isActivated = mixerStyle && isCurrent
            binding.mediaCover.visibility = if (isCurrent && !trackStyle) View.INVISIBLE else View.VISIBLE
        }

    }

    @TargetApi(Build.VERSION_CODES.M)
    inner class MediaItemCardViewHolder(binding: AudioBrowserCardItemBinding) : AbstractMediaItemViewHolder<AudioBrowserCardItemBinding>(binding) {

        override val titleView = binding.title

        init {
            binding.holder = this
            binding.scaleType = ImageView.ScaleType.CENTER_INSIDE
            defaultCoverCard?.let { binding.cover = it }
            if (AndroidUtil.isMarshMallowOrLater)
                itemView.setOnContextClickListener { v ->
                    onMoreClick(v)
                    true
                }
            binding.imageWidth = cardSize
            binding.container.layoutParams.width = cardSize

        }

        override fun selectView(selected: Boolean) {
            super.selectView(selected)
            binding.setVariable(BR.selected, selected)
            binding.itemMore.visibility = if (multiSelectHelper.inActionMode) View.INVISIBLE else View.VISIBLE
            binding.mainActionButton.visibility = if (multiSelectHelper.inActionMode) View.INVISIBLE else View.VISIBLE
        }

        override fun setItem(item: MediaLibraryItem?) {
            binding.item = item
        }

        override fun recycle() {
            defaultCoverCard?.let { binding.cover = it }
            binding.mediaCover.resetFade()
            binding.title.isSelected = false
        }

        override fun getMiniVisu() = binding.playing

        override fun changePlayingVisibility(isCurrent: Boolean) { }

    }

    @TargetApi(Build.VERSION_CODES.M)
    abstract inner class AbstractMediaItemViewHolder<T : ViewDataBinding>(binding: T) : SelectorViewHolder<T>(binding), MarqueeViewHolder {

        val canBeReordered: Boolean
            get() = reorderable && !stopReorder

        fun onClick(v: View) {
            getItem(layoutPosition)?.let { eventsHandler.onClick(v, layoutPosition, it) }
        }

        fun onMoreClick(v: View) {
            getItem(layoutPosition)?.let { eventsHandler.onCtxClick(v, layoutPosition, it) }
        }

        fun onLongClick(v: View): Boolean {
            return getItem(layoutPosition)?.let { eventsHandler.onLongClick(v, layoutPosition, it) } == true
        }

        fun onImageClick(v: View) {
            getItem(layoutPosition)?.let { eventsHandler.onImageClick(v, layoutPosition, it) }
        }

        fun onMainActionClick(v: View) {
            getItem(layoutPosition)?.let { eventsHandler.onMainActionClick(v, layoutPosition, it) }
        }


        override fun isSelected() = multiSelectHelper.isSelected(layoutPosition)

        abstract fun setItem(item: MediaLibraryItem?)

        abstract fun getMiniVisu():MiniVisualizer

        abstract fun recycle()
        abstract fun changePlayingVisibility(isCurrent: Boolean)

    }

    companion object {

        private const val TAG = "VLC/AudioBrowserAdapter"
        private const val UPDATE_PAYLOAD = 1
        /**
         * Awful hack to workaround the [PagedListAdapter] not keeping track of notifyItemMoved operations
         */
        private var preventNextAnim: Boolean = false

        private fun getSubtitle(context: Context, item: MediaLibraryItem?) = when (item) {
            is MediaWrapper -> if (item.length > 0L) Tools.millisToString(item.length) else null
            is Playlist -> if (isFavouriteDiscoursesPlaylist(item)) {
                context.resources.getQuantityString(R.plurals.favourite_discourses_count, item.tracksCount, item.tracksCount)
            } else if (item.duration != 0L) {
                val duration = Tools.millisToString(item.duration)
                TextUtils.separatedString(context.getString(R.string.track_number, item.tracksCount), if (item.nbDurationUnknown > 0) "$duration+" else duration)
            } else context.getString(R.string.track_number, item.tracksCount)
            else -> item?.description
        }

        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<MediaLibraryItem>() {
            override fun areItemsTheSame(
                    oldMedia: MediaLibraryItem, newMedia: MediaLibraryItem): Boolean {
                return if (preventNextAnim) {
                    true
                } else if (oldMedia is MediaWrapper && newMedia is MediaWrapper && oldMedia.isPresent != newMedia.isPresent) {
                    false
                } else oldMedia === newMedia || oldMedia.title == newMedia.title && oldMedia.itemType == newMedia.itemType && oldMedia.tracksCount == newMedia.tracksCount && oldMedia.equals(newMedia)
            }

            override fun areContentsTheSame(
                    oldMedia: MediaLibraryItem, newMedia: MediaLibraryItem): Boolean {
                return false
            }

            override fun getChangePayload(oldItem: MediaLibraryItem, newItem: MediaLibraryItem): Any {
                preventNextAnim = false
                when {
                    oldItem.isFavorite != newItem.isFavorite  -> return UPDATE_FAVORITE_STATE
                    oldItem is MediaWrapper && newItem is MediaWrapper && oldItem.playCount != newItem.playCount -> return UPDATE_PAYLOAD
                }
                return UPDATE_PAYLOAD
            }
        }
    }
}

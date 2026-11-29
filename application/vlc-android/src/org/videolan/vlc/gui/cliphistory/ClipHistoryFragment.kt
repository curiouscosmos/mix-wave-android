package org.videolan.vlc.gui.cliphistory

import android.os.Bundle
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.view.ActionMode
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.vlc.R
import org.videolan.vlc.PlaybackService
import org.videolan.vlc.bookmarks.bookmarkKey
import org.videolan.vlc.discourse.DiscourseAudio
import org.videolan.vlc.discourse.DiscourseRepository
import org.videolan.vlc.discourse.discourseAudioSnapshot
import org.videolan.vlc.discourse.discoursePlaybackIds
import org.videolan.vlc.discourse.playDiscourseAudio
import org.videolan.vlc.gui.AudioPlayerContainerActivity
import org.videolan.vlc.gui.BaseFragment
import org.videolan.vlc.gui.dialogs.ClipHistoryDialog
import org.videolan.vlc.gui.helpers.UiTools
import org.videolan.vlc.media.PlaylistManager
import org.videolan.vlc.mediadb.models.ClipHistory

class ClipHistoryFragment : BaseFragment() {
    private val model: ClipHistoryViewModel by viewModels()
    private var adapter: ClipHistoryTrackAdapter? = null
    private var hasMore = false
    private lateinit var list: RecyclerView
    private lateinit var empty: View
    private lateinit var loading: View
    private var pendingExpandKey: String? = null
    private var pendingClip: Triple<String, Long, Long>? = null

    override fun getTitle() = getString(R.string.clip_history)
    override val analyticsScreenName = "Clip History"

    override fun onCreateActionMode(mode: ActionMode, menu: Menu) = false
    override fun onActionItemClicked(mode: ActionMode, item: MenuItem) = false
    override fun onDestroyActionMode(mode: ActionMode) = Unit

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_clip_history, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        list = view.findViewById(R.id.clip_history_list)
        empty = view.findViewById(R.id.clip_history_empty)
        loading = view.findViewById(R.id.clip_history_loading)
        val trackAdapter = ClipHistoryTrackAdapter(viewLifecycleOwner.lifecycleScope, ::play)
        adapter = trackAdapter
        list.layoutManager = LinearLayoutManager(requireContext())
        list.adapter = trackAdapter
        PlaylistManager.currentPlayedMedia.observe(viewLifecycleOwner) { media ->
            val key = pendingExpandKey ?: return@observe
            if (media?.bookmarkKey() == key) {
                pendingExpandKey = null
                (activity as? AudioPlayerContainerActivity)?.expandAudioPlayerForTrack(key)
                pendingClip?.let { (audioId, startMs, endMs) ->
                    if (media.discoursePlaybackIds()?.audioId == audioId) {
                        pendingClip = null
                        parentFragmentManager.setFragmentResult(
                            ClipHistoryDialog.RESULT,
                            bundleOf("audioId" to audioId, "start" to startMs, "end" to endMs)
                        )
                    }
                }
            }
        }
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0 || !hasMore) return
                val last = (recyclerView.layoutManager as? LinearLayoutManager)?.findLastVisibleItemPosition() ?: -1
                if (last >= trackAdapter.itemCount - 3) model.loadNextPage()
            }
        })
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    model.tracks.collect { tracks ->
                        trackAdapter.submitList(tracks)
                        empty.isVisible = tracks.isEmpty()
                    }
                }
                launch { model.hasMoreTracks.collect { hasMore = it } }
                launch { model.isLoading.collect { loading.isVisible = it } }
            }
        }
    }

    private fun play(track: ClipHistoryTrack, clip: ClipHistory) {
        val cached = track.audio
            ?: PlaybackService.instance?.currentMediaWrapper?.discourseAudioSnapshot()?.takeIf { it.id == track.audioId }
        if (cached != null) {
            openClipInPlayer(cached, clip)
            return
        }
        val appContext = context?.applicationContext ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val resolved = withContext(Dispatchers.IO) { resolveAudio(appContext, track) }
            val hostActivity = activity ?: return@launch
            if (resolved == null) {
                UiTools.snacker(hostActivity, R.string.clip_history_play_failed)
            } else {
                openClipInPlayer(resolved, clip)
            }
        }
    }

    private suspend fun resolveAudio(context: android.content.Context, track: ClipHistoryTrack): DiscourseAudio? {
        return try {
            val repository = DiscourseRepository(context)
            track.discourseId?.takeIf { it.isNotBlank() }?.let { discourseId ->
                repository.getDiscourseAudios(discourseId).data.firstOrNull { it.id == track.audioId }
            } ?: repository.getDiscourseAudios(page = 1, search = track.title).data.firstOrNull { it.id == track.audioId }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }

    private fun openClipInPlayer(audio: DiscourseAudio, clip: ClipHistory) {
        val key = "discourse:${audio.id}"
        val hostActivity = activity as? AudioPlayerContainerActivity ?: return
        val service = PlaybackService.instance
        if (service?.currentMediaWrapper?.discoursePlaybackIds()?.audioId == audio.id) {
            pendingExpandKey = null
            pendingClip = null
            hostActivity.expandAudioPlayerForTrack(key)
            parentFragmentManager.setFragmentResult(
                ClipHistoryDialog.RESULT,
                bundleOf("audioId" to audio.id, "start" to clip.startMs, "end" to clip.endMs)
            )
        } else {
            pendingExpandKey = key
            pendingClip = Triple(audio.id, clip.startMs, clip.endMs)
            hostActivity.expandAudioPlayerForTrack(key)
            hostActivity.playDiscourseAudio(audio, startAt = clip.startMs)
            parentFragmentManager.setFragmentResult(
                ClipHistoryDialog.RESULT,
                bundleOf("audioId" to audio.id, "start" to clip.startMs, "end" to clip.endMs)
            )
        }
    }

    override fun onDestroyView() {
        if (::list.isInitialized) list.adapter = null
        adapter = null
        super.onDestroyView()
    }
}

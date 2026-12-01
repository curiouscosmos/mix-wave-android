package org.videolan.vlc.gui.audio

import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.SystemClock
import android.graphics.Bitmap
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ArrayAdapter
import android.widget.AdapterView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import android.widget.PopupMenu
import android.text.format.Formatter
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.ListAdapter
import org.videolan.resources.util.parcelable
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.view.ActionMode
import androidx.core.view.isVisible
import androidx.core.content.ContextCompat
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.cancelAndJoin
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import org.videolan.tools.HttpImageLoader
import org.videolan.tools.Settings
import org.videolan.medialibrary.Tools
import org.videolan.vlc.R
import org.videolan.vlc.discourse.Discourse
import org.videolan.vlc.discourse.discourseMetadataTotals
import org.videolan.vlc.discourse.DiscourseAudio
import org.videolan.vlc.discourse.DiscourseDownloadState
import org.videolan.vlc.discourse.DiscourseDownloadProgress
import org.videolan.vlc.discourse.DiscourseDownloadStore
import org.videolan.vlc.discourse.DiscoursePlaybackStore
import org.videolan.vlc.discourse.playDiscourseAudios
import org.videolan.vlc.discourse.shouldEnqueue
import org.videolan.vlc.discourse.toMediaWrapper
import org.videolan.vlc.discourse.discourseAudioSnapshot
import org.videolan.vlc.gui.BaseFragment
import org.videolan.vlc.gui.MainActivity
import org.videolan.vlc.gui.helpers.UiTools
import org.videolan.vlc.gui.helpers.UiTools.addToPlaylist
import org.videolan.vlc.gui.view.SwipeRefreshLayout
import org.videolan.vlc.util.Analytics
import org.videolan.vlc.viewmodels.DiscourseViewModel
import org.videolan.resources.util.registerReceiverCompat

private const val KEY_DOWNLOAD_ALL_UNLOCKED = "osho_discourse_download_all_unlocked"

class DiscourseFragment : BaseFragment() {
    private val model: DiscourseViewModel by viewModels { DiscourseViewModel.Factory(requireContext()) }
    private lateinit var cardAdapter: DiscourseAdapter
    private lateinit var loadingFooter: LoadingFooter
    private lateinit var grid: RecyclerView
    private lateinit var gridSwipe: SwipeRefreshLayout
    private lateinit var catalogue: View
    private lateinit var catalogueEmpty: TextView
    private lateinit var languageFilter: Spinner
    private lateinit var sortFilter: Spinner
    private lateinit var detail: View
    private lateinit var header: View
    private lateinit var headerAdapter: RecyclerView.Adapter<RecyclerView.ViewHolder>
    private var trackAdapter: TrackAdapter? = null
    private var pendingScrollAudioId: String? = null
    private val detailOnly get() = arguments?.containsKey(DiscourseDetailActivity.ARG_DISCOURSE) == true
    private lateinit var tracks: RecyclerView
    private lateinit var tracksSwipe: SwipeRefreshLayout
    private lateinit var state: View
    private lateinit var progress: ProgressBar
    private lateinit var message: TextView
    private lateinit var retry: Button
    private lateinit var backCallback: OnBackPressedCallback
    private lateinit var downloads: DiscourseDownloadStore
    private lateinit var playbackStore: DiscoursePlaybackStore
    private lateinit var likesUi: DiscourseLikesUi
    private var downloadPollingJob: Job? = null
    private var bulkDownloadJob: Job? = null
    private var trackThumbnailUrl: String? = null
    private var trackThumbnail: Bitmap? = null
    private var downloadAllUnlocked = false
    private val downloadAllUnlock = DownloadAllUnlock()
    private var trackedDiscourseId: String? = null
    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshDownloadIndicators(intent?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L))
        }
    }

    override fun getTitle() = if (detailOnly) "" else getString(R.string.discourse)
    override val analyticsScreenName: String
        get() = if (detailOnly) "Discourse Detail" else "Discourses"

    fun openDiscourse(discourse: Discourse) {
        DiscourseDetailActivity.open(requireContext(), discourse)
    }
    override fun onCreateActionMode(mode: ActionMode, menu: Menu) = false
    override fun onActionItemClicked(mode: ActionMode, item: MenuItem) = false
    override fun onDestroyActionMode(mode: ActionMode) = Unit

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?) =
        inflater.inflate(R.layout.discourse_fragment, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        trackedDiscourseId = savedInstanceState?.getString("tracked_discourse_id")
        likesUi = DiscourseLikesUi(requireContext(), viewLifecycleOwner)
        downloads = DiscourseDownloadStore(requireContext())
        playbackStore = DiscoursePlaybackStore(requireContext())
        pendingScrollAudioId = arguments?.getString(DiscourseDetailActivity.ARG_AUDIO_ID)
        grid = view.findViewById(R.id.discourse_grid)
        gridSwipe = view.findViewById(R.id.discourse_grid_swipe)
        catalogue = view.findViewById(R.id.discourse_catalogue)
        view.findViewById<View>(R.id.discourse_search_bar).setOnClickListener {
            (activity as? MainActivity)?.openSearch(focusInput = true)
        }
        catalogueEmpty = view.findViewById(R.id.discourse_catalogue_empty)
        languageFilter = view.findViewById(R.id.discourse_language_filter)
        sortFilter = view.findViewById(R.id.discourse_sort_filter)
        languageFilter.adapter = ArrayAdapter(requireContext(), R.layout.discourse_catalogue_filter_item, resources.getStringArray(R.array.discourse_languages)).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        sortFilter.adapter = ArrayAdapter(requireContext(), R.layout.discourse_catalogue_filter_item, resources.getStringArray(R.array.discourse_sorts)).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        languageFilter.setSelection(model.languageFilter.ordinal)
        sortFilter.setSelection(model.sortFilter.ordinal)
        val filtersChanged = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, item: View?, position: Int, id: Long) {
                model.setFilters(
                    DiscourseViewModel.LanguageFilter.values()[languageFilter.selectedItemPosition],
                    DiscourseViewModel.SortFilter.values()[sortFilter.selectedItemPosition]
                )
            }
        }
        if (!detailOnly) {
            languageFilter.onItemSelectedListener = filtersChanged
            sortFilter.onItemSelectedListener = filtersChanged
        }
        detail = view.findViewById(R.id.discourse_detail)
        tracks = view.findViewById(R.id.discourse_tracks)
        tracksSwipe = view.findViewById(R.id.discourse_tracks_swipe)
        state = view.findViewById(R.id.discourse_state)
        progress = view.findViewById(R.id.discourse_progress)
        message = view.findViewById(R.id.discourse_message)
        retry = view.findViewById(R.id.discourse_retry)
        grid.layoutManager = LinearLayoutManager(requireContext())
        cardAdapter = DiscourseAdapter(::openDiscourse)
        loadingFooter = LoadingFooter()
        grid.adapter = ConcatAdapter(cardAdapter, loadingFooter)
        tracks.layoutManager = LinearLayoutManager(requireContext())
        detail.setBackgroundResource(R.drawable.discourse_detail_background)
        header = layoutInflater.inflate(R.layout.discourse_detail_header, tracks, false)
        downloadAllUnlocked = Settings.getInstance(requireContext()).getBoolean(KEY_DOWNLOAD_ALL_UNLOCKED, false)
        header.findViewById<Button>(R.id.discourse_download_all).isVisible = downloadAllUnlocked
        header.findViewById<View>(R.id.discourse_detail_image).setOnClickListener {
            if (downloadAllUnlocked) return@setOnClickListener
            if (downloadAllUnlock.tap(SystemClock.elapsedRealtime())) {
                downloadAllUnlocked = true
                Settings.getInstance(requireContext()).edit().putBoolean(KEY_DOWNLOAD_ALL_UNLOCKED, true).apply()
                header.findViewById<Button>(R.id.discourse_download_all).isVisible = true
            }
        }
        tracks.clipToPadding = false
        tracks.itemAnimator = null
        trackAdapter = null
        headerAdapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            init { stateRestorationPolicy = StateRestorationPolicy.PREVENT }
            override fun getItemCount() = 1
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = object : RecyclerView.ViewHolder(header) {}
            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit
        }
        tracks.adapter = ConcatAdapter(headerAdapter)
        gridSwipe.setOnRefreshListener { model.refresh() }
        tracksSwipe.setOnRefreshListener { model.retryDetail() }
        grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy > 0 && !recyclerView.canScrollVertically(1)) model.loadMore()
            }
        })
        header.findViewById<ImageButton>(R.id.discourse_back).setOnClickListener { model.back() }
        view.findViewById<ImageButton>(R.id.discourse_detail_floating_back).apply {
            isVisible = detailOnly
            setOnClickListener { requireActivity().finish() }
        }
        backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() = model.back()
        }
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, backCallback)
        if (detailOnly && model.state.value is DiscourseViewModel.State.Idle) {
            arguments?.parcelable<Discourse>(DiscourseDetailActivity.ARG_DISCOURSE)?.let(model::openDiscourse)
        }
        model.state.observe(viewLifecycleOwner, ::render)
        model.loadingMore.observe(viewLifecycleOwner) { loadingFooter.setLoadingMore(it) }
        viewLifecycleOwner.lifecycleScope.launch {
            playbackStore.initialize()
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                launch {
                    if (detailOnly) return@launch
                    downloads.summaryChanges().collect { changed ->
                        cardAdapter.refreshDownloads(changed)
                    }
                }
                refreshProgress(null)
                playbackStore.changes.collect { refreshProgress(it) }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("tracked_discourse_id", trackedDiscourseId)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        if (!detailOnly) model.load()
        refreshDownloadIndicators()
    }

    override fun onDestroyView() {
        downloadPollingJob?.cancel()
        downloadPollingJob = null
        super.onDestroyView()
    }

    override fun onStart() {
        super.onStart()
        requireContext().registerReceiverCompat(downloadReceiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), true)
    }

    override fun onStop() {
        downloadPollingJob?.cancel()
        downloadPollingJob = null
        requireContext().unregisterReceiver(downloadReceiver)
        super.onStop()
    }

    private fun render(value: DiscourseViewModel.State) {
        gridSwipe.isRefreshing = false
        tracksSwipe.isRefreshing = false
        retry.setOnClickListener(null)
        when (value) {
            DiscourseViewModel.State.Idle, DiscourseViewModel.State.Loading -> showState(null, loading = true)
            DiscourseViewModel.State.Error -> showState(getString(R.string.discourse_load_failed)) { model.load() }
            is DiscourseViewModel.State.Catalogue -> {
                trackedDiscourseId = null
                backCallback.isEnabled = false
                detail.isVisible = false
                catalogue.isVisible = true
                if (value.discourses.isEmpty()) {
                    state.isVisible = false
                    catalogueEmpty.isVisible = true
                    gridSwipe.isVisible = false
                    grid.isVisible = false
                    cardAdapter.update(emptyList())
                } else {
                    state.isVisible = false
                    catalogueEmpty.isVisible = false
                    gridSwipe.isVisible = true
                    grid.isVisible = true
                    cardAdapter.update(value.discourses)
                }
            }
            is DiscourseViewModel.State.Detail -> {
                val discourseTitle = value.discourse.title.trim()
                if (discourseTitle.isNotEmpty() && trackedDiscourseId != value.discourse.id) {
                    trackedDiscourseId = value.discourse.id
                    Analytics.logDiscourseView(requireContext(), discourseTitle)
                }
                (activity as? DiscourseDetailActivity)?.playNotificationTrack(value.tracks, value.error)
                backCallback.isEnabled = !detailOnly
                catalogue.isVisible = false
                grid.isVisible = false
                detail.isVisible = true
                value.tracks?.let { audios ->
                    viewLifecycleOwner.lifecycleScope.launch {
                        withContext(Dispatchers.IO) { playbackStore.register(audios, value.discourse.id) }
                        refreshProgress(null)
                    }
                }
                val image = header.findViewById<ImageView>(R.id.discourse_detail_image)
                header.findViewById<TextView>(R.id.discourse_detail_title).text = value.discourse.title
                val location = discourseCardLocation(value.discourse.location)
                val date = discourseCardDate(value.discourse.date)
                header.findViewById<TextView>(R.id.discourse_detail_location).apply {
                    text = location
                    isVisible = location != null
                }
                header.findViewById<TextView>(R.id.discourse_detail_date).apply {
                    text = date
                    isVisible = date != null
                }
                header.findViewById<View>(R.id.discourse_detail_chips).isVisible = location != null || date != null
                likesUi.bind(header, value.discourse.id, false, value.discourse.title, value.discourse.totalLikes, discourse = value.discourse)
                header.findViewById<TextView>(R.id.discourse_download_count).isVisible = false
                header.findViewById<Button>(R.id.discourse_cancel_downloads).isVisible = false
                header.findViewById<ProgressBar>(R.id.discourse_download_progress).isVisible = false
                loadImage(image, value.discourse.thumbnailUrl)
                loadTrackThumbnail(value.discourse.thumbnailUrl)
                val audios = value.tracks.orEmpty()
                if (value.tracks != null || value.error) headerAdapter.stateRestorationPolicy = RecyclerView.Adapter.StateRestorationPolicy.ALLOW
                header.findViewById<TextView>(R.id.discourse_tracks_heading).text = getString(R.string.discourse_tracks_heading, value.tracks?.size ?: value.discourse.totalTracks)
                header.findViewById<TextView>(R.id.discourse_detail_meta).text = detailMetadata(audios, value.tracks?.size ?: value.discourse.totalTracks)
                header.findViewById<Button>(R.id.discourse_play_all).apply {
                    isEnabled = audios.isNotEmpty()
                    setOnClickListener {
                        model.recordRecentlyPlayed(value.discourse)
                        requireContext().playDiscourseAudios(audios, 0)
                    }
                }
                header.findViewById<Button>(R.id.discourse_download_all).apply {
                    isVisible = downloadAllUnlocked
                    isEnabled = audios.isNotEmpty()
                }
                header.findViewById<Button>(R.id.discourse_remove_all).isVisible = false
                refreshProgress(null)
                when {
                    value.error -> showState(getString(R.string.discourse_tracks_failed)) { model.retryDetail() }
                    value.tracks == null -> showState(null, loading = true)
                    value.tracks.isEmpty() -> showState(getString(R.string.discourse_no_tracks))
                    else -> {
                        state.isVisible = false
                        header.findViewById<Button>(R.id.discourse_download_all).setOnClickListener {
                            runBulkDownloadAction(value.tracks) { audio ->
                                !shouldEnqueue(downloads.state(audio)) || downloads.download(audio)
                            }
                        }
                        header.findViewById<Button>(R.id.discourse_remove_all).setOnClickListener {
                            AlertDialog.Builder(requireContext())
                                .setMessage(R.string.discourse_remove_all_confirm)
                                .setNegativeButton(R.string.cancel, null)
                                .setPositiveButton(R.string.discourse_remove_download) { _, _ ->
                                    runBulkDownloadAction(value.tracks) { downloads.remove(it); true }
                                }.show()
                        }
                        header.findViewById<Button>(R.id.discourse_cancel_downloads).setOnClickListener {
                            runBulkDownloadAction(value.tracks) {
                                if (downloads.state(it) == DiscourseDownloadState.DOWNLOADING) downloads.cancel(it)
                                true
                            }
                        }
                        val concat = tracks.adapter as ConcatAdapter
                        trackAdapter?.let(concat::removeAdapter)
                        trackAdapter = TrackAdapter(value.tracks) { position ->
                            model.recordRecentlyPlayed(value.discourse)
                            requireContext().playDiscourseAudios(value.tracks, position)
                        }
                        concat.addAdapter(trackAdapter!!)
                        refreshDownloadSummary()
                        startDownloadPolling()
                        tracks.post { scrollToAudioIfNeeded() }
                    }
                }
            }
        }
    }

    private fun scrollToAudioIfNeeded() {
        val audioId = pendingScrollAudioId ?: return
        val adapter = trackAdapter ?: return
        pendingScrollAudioId = null
        val index = adapter.indexOfAudio(audioId) ?: return
        val activity = activity as? DiscourseDetailActivity
        if (activity?.requestLinkedClipPlayback() == true) {
            val current = org.videolan.vlc.PlaybackService.instance?.currentMediaWrapper
            if (current?.discourseAudioSnapshot()?.id != audioId) {
                val value = model.state.value as? DiscourseViewModel.State.Detail
                value?.tracks?.let { requireContext().playDiscourseAudios(it, index) }
            }
        }
        // Wait for the ConcatAdapter to lay out the newly attached track list, then scroll.
        // The header is the first item in the ConcatAdapter.
        val position = index + 1
        tracks.postDelayed({
            (tracks.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(position, 0)
        }, 300)
    }

    private fun refreshProgress(change: DiscoursePlaybackStore.Change?) {
        cardAdapter.refreshProgress(change)
        trackAdapter?.refreshProgress(change)
        val value = model.state.value as? DiscourseViewModel.State.Detail ?: return
        if (change != null && value.discourse.id !in change.discourseIds) return
        val percent = playbackStore.discourseProgress(value.discourse.id, value.tracks?.size ?: value.discourse.totalTracks)
        header.findViewById<ProgressBar>(R.id.listening_progress).progress = percent
        updateDetailTitleContentDescription(value, percent)
    }

    private fun refreshDownloadSummary() {
        val value = model.state.value as? DiscourseViewModel.State.Detail ?: return
        val audios = value.tracks ?: return
        val downloaded = audios.count { downloads.cachedState(it) == DiscourseDownloadState.DOWNLOADED }
        val active = audios.count { downloads.cachedState(it) == DiscourseDownloadState.DOWNLOADING }
        val busy = bulkDownloadJob?.isActive == true
        header.findViewById<Button>(R.id.discourse_download_all).apply {
            isVisible = downloadAllUnlocked
            isEnabled = !busy && audios.isNotEmpty() && active == 0 && downloaded < audios.size
        }
        header.findViewById<Button>(R.id.discourse_remove_all).isEnabled = !busy
        header.findViewById<Button>(R.id.discourse_cancel_downloads).isEnabled = !busy
        header.findViewById<Button>(R.id.discourse_remove_all).isVisible = downloaded > 0
        header.findViewById<Button>(R.id.discourse_cancel_downloads).isVisible = active > 0
        header.findViewById<ImageView>(R.id.discourse_detail_download_icon).setColorFilter(
            ContextCompat.getColor(requireContext(), if (downloaded > 0) R.color.red else R.color.grey500)
        )
        header.findViewById<TextView>(R.id.discourse_detail_downloaded_count).apply {
            isVisible = downloaded > 0
            text = downloaded.toString()
        }
        val progress = header.findViewById<ProgressBar>(R.id.discourse_download_progress)
        header.findViewById<TextView>(R.id.discourse_download_count).apply {
            isVisible = audios.isNotEmpty()
            text = getString(R.string.discourse_download_count, downloaded, audios.size)
        }
        bindDownloadProgress(progress, if (audios.isNotEmpty()) {
            DiscourseDownloadProgress((downloaded * 100 / audios.size).coerceAtMost(100),
                when {
                    downloaded == audios.size -> DiscourseDownloadState.DOWNLOADED
                    active > 0 -> DiscourseDownloadState.DOWNLOADING
                    else -> DiscourseDownloadState.MISSING
                })
        } else DiscourseDownloadProgress(null, DiscourseDownloadState.MISSING), active > 0)
        updateDetailTitleContentDescription(value, playbackStore.discourseProgress(value.discourse.id, audios.size))
    }

    private fun updateDetailTitleContentDescription(value: DiscourseViewModel.State.Detail, percent: Int) {
        val downloaded = value.tracks?.count { downloads.cachedState(it) == DiscourseDownloadState.DOWNLOADED } ?: 0
        header.findViewById<TextView>(R.id.discourse_detail_title).contentDescription = listOf(
            value.discourse.title,
            downloaded.takeIf { it > 0 }?.let { getString(R.string.discourse_download_count, it, value.tracks?.size ?: value.discourse.totalTracks) },
            getString(R.string.discourse_listening_percentage, percent)
        ).filterNotNull().joinToString(". ")
    }

    private fun refreshDownloadIndicators(completedDownloadId: Long? = null) {
        if (completedDownloadId != null && completedDownloadId > 0) {
            downloads.invalidateDownload(completedDownloadId)
        } else {
            // Another screen may have started or removed a download while we were stopped.
            downloads.invalidate()
        }
        cardAdapter.refreshDownloads()
        startDownloadPolling()
    }

    private fun runBulkDownloadAction(audios: List<DiscourseAudio>, action: (DiscourseAudio) -> Boolean) {
        if (bulkDownloadJob?.isActive == true) return
        bulkDownloadJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                downloadPollingJob?.cancelAndJoin()
                downloadPollingJob = null
                val success = withContext(Dispatchers.IO) {
                    var success = true
                    audios.forEach {
                        ensureActive()
                        if (!action(it)) success = false
                    }
                    success
                }
                if (!success) Toast.makeText(requireContext(), R.string.discourse_download_failed, Toast.LENGTH_SHORT).show()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                org.videolan.tools.ErrorReporter.error("DiscourseDownloads", "Bulk download action failed", error)
                Toast.makeText(requireContext(), R.string.discourse_download_failed, Toast.LENGTH_SHORT).show()
            } finally {
                bulkDownloadJob = null
                if (isActive && view != null) {
                    trackAdapter?.refreshDownloads()
                    refreshDownloadSummary()
                    refreshDownloadIndicators()
                }
            }
        }
        refreshDownloadSummary()
        trackAdapter?.refreshDownloads()
    }

    /** Populates the download cache off the UI thread and polls only while a download is active. */
    private fun startDownloadPolling() {
        if (bulkDownloadJob?.isActive == true || downloadPollingJob?.isActive == true) return
        downloadPollingJob = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive) {
                val audios = (model.state.value as? DiscourseViewModel.State.Detail)?.tracks.orEmpty()
                if (audios.isEmpty()) break
                val changed = withContext(Dispatchers.IO) { downloads.refresh(audios) }
                if (changed.isNotEmpty()) {
                    trackAdapter?.refreshDownloads(changed)
                    refreshDownloadSummary()
                }
                if (!downloads.hasActiveDownloads()) break
                delay(1000)
            }
        }
    }

    private fun loadTrackThumbnail(url: String?) {
        if (trackThumbnailUrl == url && trackThumbnail != null) return
        trackThumbnailUrl = url
        trackThumbnail = null
        val imageUrl = org.videolan.vlc.discourse.resolveDiscourseUrl(url) ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val bitmap = HttpImageLoader.downloadBitmap(imageUrl)
            if (trackThumbnailUrl == url && bitmap != null) {
                trackThumbnail = bitmap
                trackAdapter?.refreshThumbnails()
            }
        }
    }

    private fun bindDownloadProgress(view: ProgressBar, value: DiscourseDownloadProgress, visible: Boolean = true) {
        val downloading = visible && value.state == DiscourseDownloadState.DOWNLOADING
        view.isVisible = downloading
        view.isIndeterminate = downloading && value.percent == null
        view.progress = if (downloading) value.percent ?: 0 else 0
    }

    private fun showState(text: String?, loading: Boolean = false, action: (() -> Unit)? = null) {
        state.isVisible = true
        progress.isVisible = loading
        message.isVisible = text != null
        message.text = text
        retry.isVisible = action != null
        retry.setOnClickListener { action?.invoke() }
        if (model.state.value !is DiscourseViewModel.State.Detail) {
            grid.isVisible = false
            gridSwipe.isVisible = false
            catalogue.isVisible = false
            detail.isVisible = false
        }
    }

    private fun detailMetadata(audios: List<DiscourseAudio>, count: Int): String {
        val totals = discourseMetadataTotals(audios)
        fun known(text: String, complete: Boolean) = if (complete) text else getString(R.string.discourse_known_total, text)
        return listOfNotNull(
            getString(R.string.discourse_track_count, count),
            totals.durationSeconds?.let { known(Tools.millisToString((it * 1000).toLong()), totals.durationComplete) },
            totals.fileSize?.let { known(Formatter.formatFileSize(requireContext(), it), totals.sizeComplete) }
        ).joinToString(" · ")
    }

    private fun loadImage(image: ImageView, url: String?): Job? {
        image.setImageDrawable(UiTools.getDefaultAudioDrawable(requireContext()))
        val imageUrl = org.videolan.vlc.discourse.resolveDiscourseUrl(url)
        image.tag = imageUrl
        if (imageUrl.isNullOrBlank()) return null
        return viewLifecycleOwner.lifecycleScope.launch {
            val bitmap = HttpImageLoader.downloadBitmap(imageUrl)
            if (image.tag == imageUrl && bitmap != null) image.setImageBitmap(bitmap)
        }
    }

    private inner class DiscourseAdapter(private val click: (Discourse) -> Unit) :
        ListAdapter<CatalogueRow, RecyclerView.ViewHolder>(CatalogueDiff) {
        init { stateRestorationPolicy = StateRestorationPolicy.PREVENT_WHEN_EMPTY }
        private var positions = emptyMap<String, Int>()
        override fun onCurrentListChanged(previousList: MutableList<CatalogueRow>, currentList: MutableList<CatalogueRow>) {
            positions = currentList.mapIndexed { index, row -> row.discourse.id to index }.toMap()
        }
        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            var artworkJob: Job? = null
            val card: View = view.findViewById(R.id.discourse_catalogue_card)
            val heading: View = view.findViewById(R.id.discourse_letter_heading)
            val letter: TextView = view.findViewById(R.id.discourse_letter)
            val image: ImageView = view.findViewById(R.id.discourse_image)
            val title: TextView = view.findViewById(R.id.discourse_title)
            val language: TextView = view.findViewById(R.id.discourse_language)
            val counts: TextView = view.findViewById(R.id.discourse_counts)
            val downloadIcon: ImageView = view.findViewById(R.id.discourse_download_icon)
            val downloadedCount: TextView = view.findViewById(R.id.discourse_downloaded_count)
            val downloaded: ProgressBar = view.findViewById(R.id.discourse_download_progress)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            Holder(layoutInflater.inflate(R.layout.discourse_catalogue_card, parent, false))

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            likesUi.unbind(holder.itemView)
            (holder as Holder).image.tag = null
            holder.artworkJob?.cancel()
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            holder as Holder
            val item = getItem(position).discourse
            val heading = getItem(position).heading
            holder.heading.isVisible = heading != null
            holder.letter.text = heading
            holder.title.text = item.title
            holder.itemView.bindDiscourseCardMetadata(item, getString(R.string.discourse_track_count, item.totalTracks))
            likesUi.bind(holder.itemView, item.id, false, item.title, item.totalLikes, discourse = item)
            bindDiscourseDownloadIndicator(holder, item)
            bindDiscourseDownloadProgress(holder.downloaded, item)
            holder.card.setOnClickListener { click(item) }
            holder.artworkJob?.cancel()
            holder.artworkJob = loadImage(holder.image, item.thumbnailUrl)
            bindProgress(holder, item)
        }

        private fun bindProgress(holder: Holder, item: Discourse) {
            val percent = playbackStore.discourseProgress(item.id, item.totalTracks)
            holder.itemView.findViewById<ProgressBar>(R.id.listening_progress).progress = percent
            val completed = downloads.downloadedCount(item.id)
            holder.card.contentDescription = listOf(item.title, holder.language.text, holder.counts.text,
                discourseCardLocation(item.location), discourseCardDate(item.date),
                completed.takeIf { it > 0 }?.let { getString(R.string.discourse_download_count, it, item.totalTracks) },
                getString(R.string.discourse_listening_percentage, percent)
            ).filterNotNull().filter(CharSequence::isNotBlank).joinToString(". ")
        }
        fun refreshProgress(change: DiscoursePlaybackStore.Change?) {
            if (change == null) notifyItemRangeChanged(0, itemCount, "progress")
            else change.discourseIds.forEach { id -> positions[id]?.let { notifyItemChanged(it, "progress") } }
        }
        fun refreshDownloads() = notifyItemRangeChanged(0, itemCount, "download")
        fun refreshDownloads(changed: Set<String>) {
            changed.forEach { id -> positions[id]?.let { notifyItemChanged(it, "download") } }
        }
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
            if (payloads.isEmpty()) onBindViewHolder(holder, position)
            else if (holder !is Holder) return
            else if ("download" in payloads) {
                val item = getItem(position).discourse
                bindDiscourseDownloadIndicator(holder, item)
                bindDiscourseDownloadProgress(holder.downloaded, item)
                bindProgress(holder, item)
            }
            else bindProgress(holder, getItem(position).discourse)
        }

        fun update(items: List<Discourse>) {
            submitList(catalogueRows(items, model.sortFilter == DiscourseViewModel.SortFilter.DEFAULT))
        }

        private fun bindDiscourseDownloadProgress(view: ProgressBar, item: Discourse) {
            val completed = downloads.downloadedCount(item.id)
            val active = downloads.activeDownloadCount(item.id)
            bindDownloadProgress(view, DiscourseDownloadProgress(
                (completed * 100 / item.totalTracks.coerceAtLeast(1)).coerceAtMost(100),
                when {
                    item.totalTracks > 0 && completed >= item.totalTracks -> DiscourseDownloadState.DOWNLOADED
                    active > 0 -> DiscourseDownloadState.DOWNLOADING
                    else -> DiscourseDownloadState.MISSING
                }
            ), active > 0)
        }

        private fun bindDiscourseDownloadIndicator(holder: Holder, item: Discourse) {
            val completed = downloads.downloadedCount(item.id)
            holder.downloadIcon.setColorFilter(ContextCompat.getColor(requireContext(), if (completed > 0) R.color.green500 else R.color.discourse_card_secondary))
            holder.downloadedCount.isVisible = completed > 0
            holder.downloadedCount.text = completed.toString()
        }
    }

    internal class LoadingFooter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var loading = false
        override fun getItemCount() = if (loading) 1 else 0
        fun setLoadingMore(value: Boolean) {
            if (loading == value) return
            loading = value
            if (value) notifyItemInserted(0) else notifyItemRemoved(0)
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = object : RecyclerView.ViewHolder(
            FrameLayout(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(-1, (56 * resources.displayMetrics.density).toInt())
                addView(ProgressBar(context), FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            }) {}
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit
    }

    private inner class TrackAdapter(
        private val items: List<DiscourseAudio>,
        private val click: (Int) -> Unit
    ) : RecyclerView.Adapter<DiscourseTrackHolder>() {
        private val positions = items.mapIndexed { index, item -> item.id to index }.toMap()
        init { stateRestorationPolicy = StateRestorationPolicy.PREVENT_WHEN_EMPTY }
        fun indexOfAudio(audioId: String) = positions[audioId]
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = DiscourseTrackHolder(
            LayoutInflater.from(parent.context).inflate(R.layout.discourse_track, parent, false).apply {
                clipToOutline = true
            }
        )

        override fun onBindViewHolder(holder: DiscourseTrackHolder, position: Int) {
            val item = items[position]
            holder.number.text = (item.trackNumber ?: position + 1).toString()
            bindTrackImage(holder)
            holder.title.text = item.title
            holder.likes.isVisible = false
            holder.meta.bindTrackStats(TrackCardStats(item.plays.toLong(), item.totalLikes,
                downloads.cachedState(item) == DiscourseDownloadState.DOWNLOADED,
                durationMs = item.durationSeconds.toDurationMs()))
            likesUi.bind(holder.itemView, item.id, true, item.title, item.totalLikes, audioItem = item)
            holder.itemView.contentDescription = "${holder.number.text}. ${item.title}. ${holder.meta.contentDescription}"
            holder.itemView.setOnClickListener { holder.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }?.let(click) }
            holder.itemView.findViewById<View>(R.id.discourse_track_play).visibility = View.INVISIBLE
            val downloadState = downloads.cachedState(item)
            val downloadProgress = downloads.cachedProgress(item)
            bindDownloadAction(holder, item, downloadState, downloadProgress)
            bindProgress(holder, item, downloadState)
            bindDownloadProgress(holder.downloadProgress, downloadProgress)
            holder.download.setOnClickListener {
                val menu = PopupMenu(requireContext(), holder.download)
                val currentState = downloads.state(item)
                menu.menu.add(0, 1, 0, getString(when (currentState) {
                    DiscourseDownloadState.MISSING, DiscourseDownloadState.FAILED -> R.string.download
                    DiscourseDownloadState.DOWNLOADING -> R.string.cancel
                    DiscourseDownloadState.DOWNLOADED -> R.string.discourse_remove_download
                }))
                menu.menu.add(0, 2, 1, getString(if (playbackStore.isPlayed(item.id)) R.string.mark_as_not_played else R.string.mark_as_played))
                menu.menu.add(0, 3, 2, getString(R.string.add_to_playlist))
                menu.setOnMenuItemClickListener { action ->
                    if (action.itemId == 3) {
                        requireActivity().addToPlaylist(listOf(item.toMediaWrapper(requireContext())))
                        return@setOnMenuItemClickListener true
                    }
                    if (action.itemId == 1) {
                        when (downloads.state(item)) {
                            DiscourseDownloadState.MISSING, DiscourseDownloadState.FAILED -> if (!downloads.download(item))
                                Toast.makeText(requireContext(), R.string.discourse_download_failed, Toast.LENGTH_SHORT).show()
                            DiscourseDownloadState.DOWNLOADING -> downloads.cancel(item)
                            DiscourseDownloadState.DOWNLOADED -> downloads.remove(item)
                        }
                        startDownloadPolling()
                    } else {
                        if (playbackStore.isPlayed(item.id)) playbackStore.clearPlayed(item.id) else playbackStore.markPlayed(item.id)
                    }
                    val index = holder.bindingAdapterPosition
                    if (index != RecyclerView.NO_POSITION) notifyItemChanged(index)
                    refreshDownloadSummary()
                    true
                }
                menu.show()
            }
        }

        override fun onBindViewHolder(holder: DiscourseTrackHolder, position: Int, payloads: MutableList<Any>) {
            if (payloads.isEmpty()) onBindViewHolder(holder, position)
            else {
                val item = items[position]
                if ("thumb" in payloads) bindTrackImage(holder)
                val downloadState = downloads.cachedState(item)
                val downloadProgress = downloads.cachedProgress(item)
                bindProgress(holder, item, downloadState)
                bindDownloadProgress(holder.downloadProgress, downloadProgress)
                if ("download" in payloads) bindDownloadAction(holder, item, downloadState, downloadProgress)
            }
        }
        fun refreshDownloads() = notifyItemRangeChanged(0, items.size, "download")
        fun refreshDownloads(changed: Set<String>) {
            changed.forEach { id -> positions[id]?.let { notifyItemChanged(it, "download") } }
        }
        fun refreshThumbnails() = notifyItemRangeChanged(0, items.size, "thumb")
        private fun bindTrackImage(holder: DiscourseTrackHolder) {
            val bitmap = trackThumbnail
            if (bitmap != null) {
                holder.image.setImageBitmap(bitmap)
            } else {
                holder.image.setImageDrawable(UiTools.getDefaultAudioDrawable(requireContext()))
            }
        }
        private fun bindProgress(holder: DiscourseTrackHolder, item: DiscourseAudio, downloadState: DiscourseDownloadState) {
            holder.meta.updateTrackStats { it.copy(played = playbackStore.isPlayed(item.id)) }
            val percent = playbackStore.audioProgress(item.id)
            holder.itemView.findViewById<ProgressBar>(R.id.listening_progress).bindTrackProgress(percent)
            val stateText = if (downloadState == DiscourseDownloadState.DOWNLOADED) R.string.discourse_downloaded else R.string.not_downloaded
            holder.itemView.contentDescription = "${holder.number.text}. ${item.title}. ${holder.meta.contentDescription}. ${getString(stateText)}. ${getString(R.string.discourse_listening_percentage, percent)}"
        }
        private fun bindDownloadAction(
            holder: DiscourseTrackHolder,
            item: DiscourseAudio,
            state: DiscourseDownloadState,
            value: DiscourseDownloadProgress
        ) {
            holder.download.isEnabled = bulkDownloadJob?.isActive != true
            holder.download.contentDescription = getString(R.string.more_actions)
            holder.itemView.setBackgroundResource(if (state == DiscourseDownloadState.DOWNLOADED) R.drawable.discourse_track_card_downloaded else R.drawable.discourse_track_card)
            holder.meta.updateTrackStats {
                it.copy(downloaded = state == DiscourseDownloadState.DOWNLOADED,
                    downloadPercent = if (state == DiscourseDownloadState.DOWNLOADING) value.percent ?: 0 else null)
            }
            holder.likes.apply {
                isVisible = state == DiscourseDownloadState.DOWNLOADING || state == DiscourseDownloadState.FAILED
                text = when {
                    state == DiscourseDownloadState.FAILED -> getString(R.string.discourse_download_failed)
                    value.percent != null -> getString(R.string.discourse_downloading_percent, value.percent)
                    else -> getString(R.string.discourse_downloading)
                }
            }
        }
        fun refreshProgress(change: DiscoursePlaybackStore.Change?) {
            if (change == null) notifyItemRangeChanged(0, items.size, "progress")
            else positions[change.audioId]?.let { notifyItemChanged(it, "progress") }
        }
        override fun getItemCount() = items.size
    }

}

internal fun discourseCatalogueHeading(title: String, previousTitle: String?, enabled: Boolean): String? {
    fun initial(value: String) = value.trimStart().firstOrNull()?.takeIf(Char::isLetter)?.uppercaseChar()?.toString() ?: "#"
    if (!enabled) return null
    val letter = initial(title)
    return letter.takeIf { previousTitle == null || initial(previousTitle) != letter }
}

private class DiscourseTrackHolder(view: View) : RecyclerView.ViewHolder(view) {
    val number: TextView = view.findViewById(R.id.discourse_track_number)
    val image: ImageView = view.findViewById(R.id.discourse_track_image)
    val title: TextView = view.findViewById(R.id.discourse_track_title)
    val meta: TextView = view.findViewById(R.id.discourse_track_meta)
    val likes: TextView = view.findViewById(R.id.discourse_track_likes)
    val download: ImageButton = view.findViewById(R.id.discourse_track_download)
    val downloadProgress: ProgressBar = view.findViewById(R.id.discourse_download_progress)
}

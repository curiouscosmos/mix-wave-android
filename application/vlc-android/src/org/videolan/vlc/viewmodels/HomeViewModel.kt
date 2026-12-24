package org.videolan.vlc.viewmodels

import android.app.Application
import android.content.SharedPreferences
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import java.time.LocalDate
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import org.videolan.resources.util.getPackageInfoCompat
import org.videolan.tools.PLAYBACK_HISTORY
import org.videolan.tools.Settings
import org.videolan.vlc.discourse.*
import org.videolan.vlc.media.ListeningStatsStore
import org.videolan.vlc.media.MAX_RECENT_PLAYED
import org.videolan.vlc.media.MediaUtils
import org.videolan.vlc.media.listeningTime
import org.videolan.vlc.mediadb.models.ListeningDay

internal val NEW_TO_RAJNEESH_DISCOURSE_IDS = listOf(
    "8bc2cd2b-a2bc-4619-b89b-cc22b962b04c",
    "ef097569-1190-478e-9e40-e2225cbfcd71"
)
internal const val NEW_USER_INSTALL_WINDOW_MS = 48L * 60L * 60L * 1000L
internal const val NEW_USER_MAX_RECENT_TRACKS = 2

/** Display snapshots keep mutable medialibrary objects out of diff comparisons. */
data class HomeTrack(val key: String, val title: String?, val subtitle: String?, val artwork: String?, val audio: DiscourseAudio? = null, val playbackTime: Long = 0L) {
    lateinit var media: MediaWrapper
}

class HomeViewModel @JvmOverloads constructor(
    application: Application,
    private val historyLoader: (suspend () -> Pair<List<Discourse>, List<HomeTrack>>)? = null,
    private val discourseLoader: (suspend (Boolean) -> List<Discourse>)? = null,
    private val audioLoader: (suspend (Boolean) -> List<DiscourseAudio>)? = null,
    private val starterLoader: (suspend (Boolean) -> List<Discourse>)? = null,
    private val firstInstallTimeProvider: () -> Long = { appFirstInstallTime(application) },
    private val nowProvider: () -> Long = System::currentTimeMillis
) : AndroidViewModel(application) {
    private val repository = DiscourseRepository(application)
    private val playback = DiscoursePlaybackStore(application)
    private val settings = Settings.getInstance(application)
    val recentDiscourses = MutableLiveData<List<Discourse>>(emptyList())
    val recentTracks = MutableLiveData<List<HomeTrack>>(emptyList())
    val weeklyDiscourses = MutableLiveData<List<Discourse>>(emptyList())
    val weeklyTracks = MutableLiveData<List<DiscourseAudio>>(emptyList())
    val showNewToRajneesh = MutableLiveData(false)
    val starterDiscourses = MutableLiveData<List<Discourse>>(emptyList())
    val showListeningStats = MutableLiveData(false)
    val weekListeningMs = MutableLiveData(0L)
    val refreshing = MutableLiveData(false)
    var scrollState: android.os.Parcelable? = null
    private var historyJob: Job? = null
    private var statsJob: Job? = null
    private var starterJob: Job? = null
    private var listeningStatsJob: Job? = null
    private val preferences = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == PLAYBACK_HISTORY || key == "osho_api_recently_played_audios" || key == "osho_api_recently_played_discourses")
            viewModelScope.launch { refreshHistory() }
    }

    init {
        settings.registerOnSharedPreferenceChangeListener(preferences)
    }

    fun refreshHistory() {
        historyJob?.cancel()
        if (!settings.getBoolean(PLAYBACK_HISTORY, true)) {
            recentDiscourses.value = emptyList()
            recentTracks.value = emptyList()
            updateNewToRajneeshVisibility(0)
            return
        }
        historyJob = viewModelScope.launch {
            val result = historyLoader?.invoke() ?: withContext(Dispatchers.IO) {
                repository.pruneRecentlyPlayed()
                val audios = repository.recentlyPlayedAudios
                playback.register(audios)
                val tracks = audios.map { it.toMediaWrapper(getApplication()) }
                    .distinctBy { it.tag ?: it.uri }
                    .take(MAX_RECENT_PLAYED)
                    .map { media ->
                        HomeTrack(media.discourseAudioSnapshot()?.id ?: media.uri.toString(), media.title,
                            MediaUtils.getDisplaySubtitle(getApplication(), media) ?: media.albumName ?: media.artistName.orEmpty(),
                            media.artworkMrl, media.discourseAudioSnapshot(), media.time).apply { this.media = media }
                    }
                repository.recentlyPlayedDiscourses.take(MAX_RECENT_PLAYED) to tracks
            }
            ensureActive()
            if (recentDiscourses.value != result.first) recentDiscourses.value = result.first
            if (recentTracks.value != result.second) recentTracks.value = result.second
            updateNewToRajneeshVisibility(result.second.size)
        }
    }

    private fun updateNewToRajneeshVisibility(recentTrackCount: Int) {
        val visible = shouldShowNewToRajneesh(recentTrackCount, firstInstallTimeProvider(), nowProvider())
        if (showNewToRajneesh.value != visible) showNewToRajneesh.value = visible
        if (visible) ensureStarterDiscoursesLoaded()
    }

    fun ensureStarterDiscoursesLoaded() {
        if (showNewToRajneesh.value == true && starterDiscourses.value.isNullOrEmpty()) {
            loadStarterDiscourses(false)
        }
    }

    fun loadStarterDiscourses(force: Boolean = false) {
        if (showNewToRajneesh.value != true) return
        if (starterJob?.isActive == true) {
            if (!force) return
            starterJob?.cancel()
        }
        starterJob = viewModelScope.launch {
            try {
                if (starterLoader != null) {
                    val result = starterLoader.invoke(force)
                    if (starterDiscourses.value != result) starterDiscourses.value = result
                } else {
                    repository.getStarterDiscoursesSwr(NEW_TO_RAJNEESH_DISCOURSE_IDS, force)
                        .flowOn(Dispatchers.IO)
                        .collect { result ->
                            if (starterDiscourses.value != result) starterDiscourses.value = result
                        }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                /* Keep any visible starter section when a refresh fails. */
            }
        }
    }

    suspend fun loadStarterTracks(discourseId: String): List<DiscourseAudio> =
        withContext(Dispatchers.IO) { repository.getStarterDiscourseTracks(discourseId) }

    fun ensureWeeklyLoaded() {
        if (weeklyDiscourses.value.isNullOrEmpty() && weeklyTracks.value.isNullOrEmpty()) {
            loadWeekly(false)
        }
    }

    fun loadWeekly(force: Boolean = false) {
        if (statsJob?.isActive == true) return
        val showSpinner = force || (weeklyDiscourses.value.isNullOrEmpty() && weeklyTracks.value.isNullOrEmpty())
        statsJob = viewModelScope.launch {
            if (showSpinner) refreshing.value = true
            try {
                supervisorScope {
                    launch {
                        try {
                            if (discourseLoader != null) {
                                val result = discourseLoader.invoke(force)
                                if (weeklyDiscourses.value != result) weeklyDiscourses.value = result
                            } else {
                                repository.getWeeklyDiscourseStatsSwr(force).flowOn(Dispatchers.IO).collect { result ->
                                    if (weeklyDiscourses.value != result) weeklyDiscourses.value = result
                                }
                            }
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { /* Keep the visible section when a refresh fails. */ }
                    }
                    launch {
                        try {
                            if (audioLoader != null) {
                                val result = audioLoader.invoke(force)
                                if (weeklyTracks.value != result) weeklyTracks.value = result
                            } else {
                                repository.getWeeklyAudioStatsSwr(force).flowOn(Dispatchers.IO).collect { result ->
                                    withContext(Dispatchers.IO) { playback.register(result) }
                                    if (weeklyTracks.value != result) weeklyTracks.value = result
                                }
                            }
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { /* Keep the visible section when a refresh fails. */ }
                    }
                }
            } finally { refreshing.value = false }
        }
    }

    fun refreshListeningStats() {
        listeningStatsJob?.cancel()
        if (!settings.getBoolean(PLAYBACK_HISTORY, true)) {
            showListeningStats.value = false
            weekListeningMs.value = 0L
            return
        }
        listeningStatsJob = viewModelScope.launch {
            val (visible, weekMs) = withContext(Dispatchers.IO) {
                val today = LocalDate.now()
                val days = ListeningStatsStore.getInstance(getApplication())
                    .database.listeningStatsDao().days().first()
                hasListeningActivityBeforeToday(days, today) to listeningTime(days, today).week
            }
            if (showListeningStats.value != visible) showListeningStats.value = visible
            if (weekListeningMs.value != weekMs) weekListeningMs.value = weekMs
        }
    }

    override fun onCleared() {
        settings.unregisterOnSharedPreferenceChangeListener(preferences)
        starterJob?.cancel()
        listeningStatsJob?.cancel()
        super.onCleared()
    }
}

internal fun shouldShowNewToRajneesh(
    recentTrackCount: Int,
    firstInstallTimeMs: Long,
    nowMs: Long = System.currentTimeMillis()
): Boolean {
    if (recentTrackCount < NEW_USER_MAX_RECENT_TRACKS) return true
    return firstInstallTimeMs > 0L && (nowMs - firstInstallTimeMs) < NEW_USER_INSTALL_WINDOW_MS
}

private fun appFirstInstallTime(application: Application): Long =
    runCatching {
        application.packageManager.getPackageInfoCompat(application.packageName, 0).firstInstallTime
    }.getOrDefault(0L)

internal fun hasListeningActivityBeforeToday(days: List<ListeningDay>, today: LocalDate): Boolean {
    val start = today.minusDays(6).toEpochDay()
    val yesterday = today.minusDays(1).toEpochDay()
    return days.any { it.day in start..yesterday && it.durationMs > 0 }
}

package org.videolan.vlc.viewmodels

import android.content.Context
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.videolan.vlc.discourse.Discourse
import org.videolan.vlc.discourse.DiscourseAudio
import org.videolan.vlc.discourse.DiscourseRepository
import org.videolan.vlc.discourse.PageResponse

class DiscourseViewModel(
    private val pageLoader: suspend (Int, Boolean, String?, String?) -> PageResponse<Discourse>,
    initialLanguage: String? = null,
    initialSort: String? = null,
    private val saveFilters: (String?, String?) -> Unit = { _, _ -> },
    private val saveRecentlyPlayed: (Discourse) -> Unit = {},
    private val trackLoader: suspend (String, Boolean) -> List<DiscourseAudio>,
    private val pageStream: ((Int, Boolean, String?, String?) -> Flow<PageResponse<Discourse>>)? = null,
    private val trackStream: ((String, Boolean) -> Flow<List<DiscourseAudio>>)? = null
) : ViewModel() {
    enum class LanguageFilter(val query: String?) { ALL(null), HINDI("hindi"), ENGLISH("english") }
    enum class SortFilter(val query: String?) { DEFAULT(null), MOST_LIKED("most_liked") }

    sealed class State {
        object Idle : State()
        object Loading : State()
        data class Catalogue(val discourses: List<Discourse>) : State()
        data class Detail(val discourse: Discourse, val tracks: List<DiscourseAudio>? = null, val error: Boolean = false) : State()
        object Error : State()
    }

    private val mutableState = MutableLiveData<State>(State.Idle)
    val state: LiveData<State> = mutableState
    private val mutableLoadingMore = MutableLiveData(false)
    val loadingMore: LiveData<Boolean> = mutableLoadingMore
    private var loadJob: Job? = null
    private var cachedCatalogue: State.Catalogue? = null
    private var nextPage = 1
    private var totalPages = 1
    private var forceRefreshPages = false
    var languageFilter = LanguageFilter.values().firstOrNull { it.query == initialLanguage } ?: LanguageFilter.ALL
        private set
    var sortFilter = SortFilter.values().firstOrNull { it.query == initialSort } ?: SortFilter.DEFAULT
        private set

    fun load() = load(refresh = false)

    fun refresh() = load(refresh = true)

    private fun load(refresh: Boolean, reset: Boolean = false) {
        val initialLoad = reset || mutableState.value is State.Idle || mutableState.value is State.Error
        if (!refresh && !initialLoad) return
        if (!refresh && loadJob?.isActive == true) return
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            if (initialLoad) mutableState.value = State.Loading
            var emitted = false
            try {
                val stream = pageStream?.invoke(1, refresh, languageFilter.query, sortFilter.query)
                    ?: flow { emit(pageLoader(1, refresh, languageFilter.query, sortFilter.query)) }
                stream.collect { response ->
                    emitted = true
                    forceRefreshPages = refresh
                    nextPage = 2
                    totalPages = response.meta.totalPages
                    cachedCatalogue = State.Catalogue(response.data)
                    mutableState.value = cachedCatalogue
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (initialLoad && !emitted) mutableState.value = State.Error
            }
        }
    }

    fun loadMore() {
        val catalogue = cachedCatalogue ?: return
        if (nextPage > totalPages || mutableLoadingMore.value == true) return
        loadJob?.cancel()
        val pageToLoad = nextPage
        val baseItems = catalogue.discourses
        loadJob = viewModelScope.launch {
            mutableLoadingMore.value = true
            var incremented = false
            try {
                val stream = pageStream?.invoke(pageToLoad, forceRefreshPages, languageFilter.query, sortFilter.query)
                    ?: flow { emit(pageLoader(pageToLoad, forceRefreshPages, languageFilter.query, sortFilter.query)) }
                stream.collect { response ->
                    if (!incremented) {
                        nextPage = pageToLoad + 1
                        incremented = true
                        mutableLoadingMore.value = false
                    }
                    totalPages = response.meta.totalPages
                    cachedCatalogue = State.Catalogue(baseItems + response.data)
                    mutableState.value = cachedCatalogue
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // Keep the current page visible; reaching the end retries on the next scroll.
            } finally {
                mutableLoadingMore.value = false
            }
        }
    }

    fun setFilters(language: LanguageFilter, sort: SortFilter) {
        if (language == languageFilter && sort == sortFilter) return
        languageFilter = language
        sortFilter = sort
        saveFilters(language.query, sort.query)
        loadJob?.cancel()
        loadJob = null
        cachedCatalogue = null
        load(refresh = pageStream == null, reset = true)
    }

    fun select(discourse: Discourse, forceRefresh: Boolean = false) {
        if (mutableState.value is State.Detail && loadJob?.isActive == true) return
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            mutableState.value = State.Detail(discourse)
            var emitted = false
            try {
                val stream = trackStream?.invoke(discourse.id, forceRefresh)
                    ?: flow { emit(trackLoader(discourse.id, forceRefresh)) }
                stream.collect { tracks ->
                    emitted = true
                    mutableState.value = State.Detail(discourse, tracks)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!emitted) mutableState.value = State.Detail(discourse, error = true)
            }
        }
    }

    fun openDiscourse(discourse: Discourse) {
        loadJob?.cancel()
        loadJob = null
        select(discourse)
    }

    fun retryDetail() = (mutableState.value as? State.Detail)?.discourse?.let { select(it, forceRefresh = true) }

    fun recordRecentlyPlayed(discourse: Discourse) = saveRecentlyPlayed(discourse)

    fun back() {
        val current = mutableState.value as? State.Detail ?: return
        loadJob?.cancel()
        mutableState.value = cachedCatalogue ?: State.Error
    }

    class Factory(context: Context) : ViewModelProvider.Factory {
        private val repository = DiscourseRepository(context.applicationContext)
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            @Suppress("UNCHECKED_CAST")
            return DiscourseViewModel(
                { page, forceRefresh, language, sort ->
                    repository.getDiscourses(page = page, language = language, sort = sort, forceRefresh = forceRefresh)
                },
                repository.catalogueLanguage,
                repository.catalogueSort,
                repository::saveCatalogueFilters,
                repository::recordRecentlyPlayed,
                { id, forceRefresh -> repository.getDiscourseAudios(id, forceRefresh).data },
                pageStream = { page, forceRefresh, language, sort ->
                    repository.getDiscoursesSwr(page = page, language = language, sort = sort, forceRefresh = forceRefresh)
                },
                trackStream = { id, forceRefresh ->
                    repository.getDiscourseAudiosSwr(id, forceRefresh).map { it.data }
                }
            ) as T
        }
    }
}

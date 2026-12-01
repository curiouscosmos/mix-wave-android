package org.videolan.vlc.viewmodels

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import org.videolan.vlc.discourse.Discourse
import org.videolan.vlc.discourse.DiscourseRepository
import org.videolan.vlc.discourse.PageResponse

class SearchViewModel(
    private val pageLoader: suspend (Int, String) -> PageResponse<Discourse>,
    private val pageStream: ((Int, String) -> Flow<PageResponse<Discourse>>)? = null
) : ViewModel() {
    sealed class State {
        object Idle : State()
        object Loading : State()
        data class Results(val query: String, val discourses: List<Discourse>) : State()
        object Empty : State()
        object Error : State()
    }

    private val mutableState = MutableLiveData<State>(State.Idle)
    val state: LiveData<State> = mutableState
    private var loadJob: Job? = null
    private var query = ""
    private var nextPage = 1
    private var totalPages = 0
    private var results = emptyList<Discourse>()

    fun search(value: String) {
        val nextQuery = value.trim()
        if (nextQuery == query && (loadJob?.isActive == true || mutableState.value is State.Results)) return
        loadJob?.cancel()
        query = nextQuery
        results = emptyList()
        nextPage = 1
        totalPages = 0
        if (nextQuery.isEmpty()) {
            mutableState.value = State.Idle
            return
        }
        loadJob = viewModelScope.launch { loadFirstPage(nextQuery) }
    }

    fun loadMore() {
        if (query.isEmpty() || nextPage > totalPages || results.size >= MAX_RESULTS) return
        val pageToLoad = nextPage
        val baseResults = results
        val currentQuery = query
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            var incremented = false
            try {
                val stream = pageStream?.invoke(pageToLoad, currentQuery)
                    ?: flow { emit(pageLoader(pageToLoad, currentQuery)) }
                stream.collect { response ->
                    if (!incremented) {
                        nextPage = pageToLoad + 1
                        incremented = true
                    }
                    totalPages = response.meta.totalPages
                    results = (baseResults + response.data).take(MAX_RESULTS)
                    mutableState.value = State.Results(currentQuery, results)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Keep the current results visible; the next scroll retries this page.
            }
        }
    }

    private suspend fun loadFirstPage(search: String) {
        mutableState.value = State.Loading
        var emitted = false
        try {
            val stream = pageStream?.invoke(1, search)
                ?: flow { emit(pageLoader(1, search)) }
            stream.collect { response ->
                emitted = true
                nextPage = 2
                totalPages = response.meta.totalPages
                results = response.data.take(MAX_RESULTS)
                mutableState.value = if (results.isEmpty()) State.Empty else State.Results(search, results)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            if (!emitted) mutableState.value = State.Error
        }
    }

    class Factory(context: android.content.Context) : ViewModelProvider.Factory {
        private val repository = DiscourseRepository(context.applicationContext)

        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            @Suppress("UNCHECKED_CAST")
            return SearchViewModel(
                pageLoader = { page, query -> repository.getDiscourses(page = page, search = query) },
                pageStream = { page, query -> repository.getDiscoursesSwr(page = page, search = query) }
            ) as T
        }
    }

    private companion object {
        const val MAX_RESULTS = 24
    }
}

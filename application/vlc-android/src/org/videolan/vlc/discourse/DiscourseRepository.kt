package org.videolan.vlc.discourse

import android.content.Context
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import org.videolan.tools.ErrorReporter
import org.videolan.vlc.R
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import org.videolan.tools.Settings
import org.videolan.vlc.media.MAX_RECENT_PLAYED

class DiscourseRepository(
    context: Context,
    private val api: DiscourseApi = DiscourseApiClient.instance
) {
    private val appContext = context.applicationContext
    private val settings = Settings.getInstance(context)
    private val likesStore = DiscourseLikesStore.shared(settings)
    private val favouritesStore = DiscourseFavouritesStore.shared(settings)
    internal val likes get() = likesStore.state

    suspend fun refreshLikes() {
        try {
            val refreshed = likesStore.refresh { api.likes(userId) }
            // Do not let an older GET overwrite a like that is still being acknowledged.
            if (refreshed && likesStore.state.value.pending.isEmpty()) {
                withContext(Dispatchers.IO) {
                    favouritesStore.reconcile(
                        likedDiscourses, likedAudios,
                        recentlyPlayedDiscourses, recentlyPlayedAudios
                    )
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            ErrorReporter.error("DiscourseRepository", "API request failed", error)
        }
    }
    private val statsStore = DiscourseStatsStore(appContext)
    private val recentlyPlayedAdapter get() = sharedDiscourseListAdapter
    private val statsDiscoursesAdapter get() = sharedDiscourseListAdapter
    private val statsAudiosAdapter get() = sharedAudioListAdapter
    private val recentlyPlayedAudiosAdapter get() = sharedAudioListAdapter

    suspend fun apiIndex() = safely<ApiIndex?>(null) { api.index() }

    suspend fun getDiscourses(
        page: Int = 1,
        search: String? = null,
        isAudioCleaned: Boolean? = null,
        language: String? = null,
        sort: String? = null,
        forceRefresh: Boolean = false
    ) = fetch {
        api.discourses(page, search.cleanQuery(), isAudioCleaned, language.cleanQuery(),
            sort.cleanQuery(), cacheControl(forceRefresh)).also {
            if (forceRefresh) likesStore.recordServerCounts(discourses = it.data)
        }
    }

    fun getDiscoursesSwr(
        page: Int = 1,
        search: String? = null,
        isAudioCleaned: Boolean? = null,
        language: String? = null,
        sort: String? = null,
        forceRefresh: Boolean = false
    ): Flow<PageResponse<Discourse>> = swr(
        forceRefresh = forceRefresh,
        cached = {
            api.discourses(page, search.cleanQuery(), isAudioCleaned, language.cleanQuery(),
                sort.cleanQuery(), CACHE_ONLY)
        },
        fresh = {
            api.discourses(page, search.cleanQuery(), isAudioCleaned, language.cleanQuery(),
                sort.cleanQuery(), FORCE_REFRESH).also {
                likesStore.recordServerCounts(discourses = it.data)
            }
        }
    )

    suspend fun getDiscourseCategories(forceRefresh: Boolean = false) = fetch {
        api.discourseCategories(cacheControl(forceRefresh))
    }

    fun getDiscourseCategoriesSwr(forceRefresh: Boolean = false): Flow<DiscourseCategoriesResponse> = swr(
        forceRefresh = forceRefresh,
        cached = { api.discourseCategories(CACHE_ONLY) },
        fresh = { api.discourseCategories(FORCE_REFRESH) }
    )

    suspend fun getDiscoursesByCategory(categoryId: String, page: Int, forceRefresh: Boolean = false) =
        fetch {
            api.discoursesByCategory(categoryId, page, cacheControl(forceRefresh)).also {
                if (forceRefresh) likesStore.recordServerCounts(discourses = it.data)
            }
        }

    fun getDiscoursesByCategorySwr(categoryId: String, page: Int, forceRefresh: Boolean = false): Flow<PageResponse<Discourse>> = swr(
        forceRefresh = forceRefresh,
        cached = { api.discoursesByCategory(categoryId, page, CACHE_ONLY) },
        fresh = {
            api.discoursesByCategory(categoryId, page, FORCE_REFRESH).also {
                likesStore.recordServerCounts(discourses = it.data)
            }
        }
    )

    val catalogueLanguage: String?
        get() = settings.getString(KEY_CATALOGUE_LANGUAGE, null)

    val catalogueSort: String?
        get() = settings.getString(KEY_CATALOGUE_SORT, null)

    fun saveCatalogueFilters(language: String?, sort: String?) = settings.edit()
        .putString(KEY_CATALOGUE_LANGUAGE, language)
        .putString(KEY_CATALOGUE_SORT, sort)
        .apply()

    suspend fun getDiscourseAudios(
        page: Int = 1,
        search: String? = null,
        discourseName: String? = null,
        language: String? = null,
        forceRefresh: Boolean = false
    ) = fetch {
        api.discourseAudios(page, search.cleanQuery(), discourseName.cleanQuery(), language.cleanQuery(), cacheControl(forceRefresh)).also {
            if (forceRefresh) likesStore.recordServerCounts(audios = it.data)
        }
    }

    suspend fun getDiscourseAudios(discourseId: String, forceRefresh: Boolean = false) =
        fetch {
            api.discourseAudios(discourseId, cacheControl(forceRefresh)).also {
                if (forceRefresh) likesStore.recordServerCounts(audios = it.data)
            }
        }

    fun getDiscourseAudiosSwr(discourseId: String, forceRefresh: Boolean = false): Flow<DiscourseAudiosResponse> = swr(
        forceRefresh = forceRefresh,
        cached = { api.discourseAudios(discourseId, CACHE_ONLY) },
        fresh = {
            api.discourseAudios(discourseId, FORCE_REFRESH).also {
                likesStore.recordServerCounts(audios = it.data)
            }
        }
    )

    /**
     * Resolves a discourse from its ID for deep links. The API has no fetch-by-ID route, so the
     * discourse metadata is reconstructed from its track list.
     */
    suspend fun getDiscourseById(discourseId: String): Discourse? = safely(null) {
        val response = api.discourseAudios(discourseId, cacheControl(false))
        val first = response.data.firstOrNull() ?: return@safely null
        val tracksCount = maxOf(response.meta.totalRecords, response.data.size)
        recentlyPlayedDiscourses.firstOrNull { it.id == discourseId }?.copy(totalTracks = tracksCount)
            ?: Discourse(
                id = discourseId,
                title = first.discourseName,
                thumbnailUrl = first.discourseThumbnailUrl,
                isAudioCleaned = false,
                language = first.language,
                slug = null,
                createdAt = first.createdAt,
                updatedAt = first.updatedAt,
                totalTracks = tracksCount
            )
    }

    /**
     * Fetches curated starter discourses by ID using stale-while-revalidate caching. Reconstructs
     * each discourse from its track list and enriches it with server metadata (e.g. location) when
     * available from the catalogue search endpoint.
     */
    fun getStarterDiscoursesSwr(
        ids: List<String>,
        forceRefresh: Boolean = false
    ): Flow<List<Discourse>> = flow {
        val cached = settings.getString(KEY_STARTER_DISCOURSES, null)?.let { json ->
            runCatching { sharedDiscourseListAdapter.fromJson(json).orEmpty() }.getOrDefault(emptyList())
        }.orEmpty()
        val cachedById = cached.associateBy { it.id }
        val orderedCached = ids.mapNotNull { cachedById[it] }
        if (!forceRefresh && orderedCached.isNotEmpty()) emit(orderedCached)
        try {
            val fresh = coroutineScope {
                ids.map { id ->
                    async { resolveStarterDiscourse(id, forceRefresh) }
                }.awaitAll().filterNotNull()
            }
            if (fresh.isNotEmpty()) {
                saveStats(KEY_STARTER_DISCOURSES, sharedDiscourseListAdapter, fresh)
                if (fresh != orderedCached || forceRefresh || orderedCached.isEmpty()) emit(fresh)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            ErrorReporter.error("DiscourseRepository", "API request failed", error)
            if (orderedCached.isNotEmpty() && forceRefresh) emit(orderedCached)
        }
    }

    suspend fun getStarterDiscourseTracks(discourseId: String): List<DiscourseAudio> {
        starterTracksCache[discourseId]?.takeIf { it.isNotEmpty() }?.let { return it }
        return safely(emptyList()) {
            api.discourseAudios(discourseId, cacheControl(false)).data.also { tracks ->
                if (tracks.isNotEmpty()) starterTracksCache[discourseId] = tracks
            }
        }
    }

    private suspend fun resolveStarterDiscourse(discourseId: String, forceRefresh: Boolean): Discourse? {
        val response = try {
            api.discourseAudios(discourseId, cacheControl(forceRefresh))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            ErrorReporter.error("DiscourseRepository", "Starter discourse request failed: $discourseId", error)
            return null
        }
        val tracks = response.data
        val first = tracks.firstOrNull() ?: return null
        starterTracksCache[discourseId] = tracks
        val tracksCount = maxOf(response.meta.totalRecords, tracks.size)
        val enriched = try {
            api.discourses(
                page = 1,
                search = first.discourseName.cleanQuery(),
                cacheControl = cacheControl(forceRefresh)
            ).data.firstOrNull { it.id == discourseId }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        return enriched?.copy(totalTracks = maxOf(enriched.totalTracks, tracksCount))
            ?: recentlyPlayedDiscourses.firstOrNull { it.id == discourseId }?.copy(totalTracks = tracksCount)
            ?: Discourse(
                id = discourseId,
                title = first.discourseName,
                thumbnailUrl = first.discourseThumbnailUrl,
                isAudioCleaned = false,
                language = first.language,
                slug = null,
                createdAt = first.createdAt,
                updatedAt = first.updatedAt,
                totalTracks = tracksCount
            )
    }

    enum class LikeToggleResult { SUCCESS, IGNORED, FAILED }

    suspend fun getWeeklyDiscourseStats(forceRefresh: Boolean = false): List<Discourse> =
        getWeeklyStats(KEY_STATS_DISCOURSES, statsDiscoursesAdapter, forceRefresh) {
            api.discourseStats(cacheControl = cacheControl(forceRefresh)).data.also {
                if (forceRefresh) likesStore.recordServerCounts(discourses = it)
            }
        }

    fun getWeeklyDiscourseStatsSwr(forceRefresh: Boolean = false): Flow<List<Discourse>> =
        getWeeklyStatsSwr(KEY_STATS_DISCOURSES, statsDiscoursesAdapter, forceRefresh) {
            api.discourseStats(cacheControl = FORCE_REFRESH).data.also {
                likesStore.recordServerCounts(discourses = it)
            }
        }

    suspend fun getWeeklyAudioStats(forceRefresh: Boolean = false): List<DiscourseAudio> =
        getWeeklyStats(KEY_STATS_AUDIOS, statsAudiosAdapter, forceRefresh) {
            api.discourseAudioStats(cacheControl = cacheControl(forceRefresh)).data.also {
                if (forceRefresh) likesStore.recordServerCounts(audios = it)
            }
        }

    fun getWeeklyAudioStatsSwr(forceRefresh: Boolean = false): Flow<List<DiscourseAudio>> =
        getWeeklyStatsSwr(KEY_STATS_AUDIOS, statsAudiosAdapter, forceRefresh) {
            api.discourseAudioStats(cacheControl = FORCE_REFRESH).data.also {
                likesStore.recordServerCounts(audios = it)
            }
        }

    suspend fun likeDiscourse(id: String, totalLikes: Int = 0): LikeData? =
        safely(null) {
            when (val result = likesStore.like(id, audio = false, totalLikes = totalLikes) { api.likeDiscourse(id, LikeRequest(userId)).data }) {
                is DiscourseLikesStore.MutationResult.Success -> result.data.also {
                    updateCachedLikeCounts(discourseId = id, discourseCount = it.totalLikes)
                }
                DiscourseLikesStore.MutationResult.Ignored -> null
            }
        }

    suspend fun likeDiscourseAudio(id: String, totalLikes: Int = 0): LikeData? =
        safely(null) {
            when (val result = likesStore.like(id, audio = true, totalLikes = totalLikes) { api.likeDiscourseAudio(id, LikeRequest(userId)).data }) {
                is DiscourseLikesStore.MutationResult.Success -> result.data.also {
                    updateCachedLikeCounts(audioId = id, audioCount = it.totalLikes)
                }
                DiscourseLikesStore.MutationResult.Ignored -> null
            }
        }

    suspend fun unlikeDiscourse(id: String, totalLikes: Int = 0): UnlikeData? =
        safely(null) {
            when (val result = likesStore.unlike(id, audio = false, totalLikes = totalLikes) { api.unlike(userId, discourseId = id).data }) {
                is DiscourseLikesStore.MutationResult.Success -> result.data.also {
                    updateCachedLikeCounts(discourseId = id, discourseCount = it.totalLikes)
                }
                DiscourseLikesStore.MutationResult.Ignored -> null
            }
        }

    suspend fun unlikeDiscourseAudio(id: String, totalLikes: Int = 0): UnlikeData? =
        safely(null) {
            when (val result = likesStore.unlike(id, audio = true, totalLikes = totalLikes) { api.unlike(userId, audioId = id).data }) {
                is DiscourseLikesStore.MutationResult.Success -> result.data.also {
                    updateCachedLikeCounts(audioId = id, audioCount = it.totalLikes)
                }
                DiscourseLikesStore.MutationResult.Ignored -> null
            }
        }

    suspend fun toggleDiscourseLike(id: String, totalLikes: Int = 0, discourse: Discourse? = null): LikeToggleResult =
        withContext(NonCancellable) {
            try {
                if (id in likedDiscourses) {
                    when (val result = likesStore.unlike(id, audio = false, totalLikes = totalLikes) { api.unlike(userId, discourseId = id).data }) {
                        is DiscourseLikesStore.MutationResult.Success -> {
                            updateCachedLikeCounts(discourseId = id, discourseCount = result.data.totalLikes)
                            favouritesStore.removeDiscourse(id)
                            LikeToggleResult.SUCCESS
                        }
                        DiscourseLikesStore.MutationResult.Ignored -> LikeToggleResult.IGNORED
                    }
                } else {
                    when (val result = likesStore.like(id, audio = false, totalLikes = totalLikes) { api.likeDiscourse(id, LikeRequest(userId)).data }) {
                        is DiscourseLikesStore.MutationResult.Success -> {
                            updateCachedLikeCounts(discourseId = id, discourseCount = result.data.totalLikes)
                            if (discourse != null) {
                                favouritesStore.addDiscourse(discourse.copy(totalLikes = result.data.totalLikes))
                            }
                            LikeToggleResult.SUCCESS
                        }
                        DiscourseLikesStore.MutationResult.Ignored -> LikeToggleResult.IGNORED
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                ErrorReporter.error("DiscourseRepository", "API request failed", error)
                LikeToggleResult.FAILED
            }
        }

    suspend fun toggleDiscourseAudioLike(id: String, totalLikes: Int = 0, audio: DiscourseAudio? = null): LikeToggleResult =
        withContext(NonCancellable) {
            try {
                if (id in likedAudios) {
                    when (val result = likesStore.unlike(id, audio = true, totalLikes = totalLikes) { api.unlike(userId, audioId = id).data }) {
                        is DiscourseLikesStore.MutationResult.Success -> {
                            updateCachedLikeCounts(audioId = id, audioCount = result.data.totalLikes)
                            favouritesStore.removeTrack(id)
                            LikeToggleResult.SUCCESS
                        }
                        DiscourseLikesStore.MutationResult.Ignored -> LikeToggleResult.IGNORED
                    }
                } else {
                    when (val result = likesStore.like(id, audio = true, totalLikes = totalLikes) { api.likeDiscourseAudio(id, LikeRequest(userId)).data }) {
                        is DiscourseLikesStore.MutationResult.Success -> {
                            updateCachedLikeCounts(audioId = id, audioCount = result.data.totalLikes)
                            if (audio != null) {
                                favouritesStore.addTrack(audio.copy(totalLikes = result.data.totalLikes))
                            }
                            LikeToggleResult.SUCCESS
                        }
                        DiscourseLikesStore.MutationResult.Ignored -> LikeToggleResult.IGNORED
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                ErrorReporter.error("DiscourseRepository", "API request failed", error)
                LikeToggleResult.FAILED
            }
        }

    private fun updateCachedLikeCounts(
        discourseId: String? = null, discourseCount: Int? = null, audioId: String? = null, audioCount: Int? = null
    ) {
        if (discourseId != null && discourseCount != null) {
            favouritesStore.updateDiscourseCount(discourseId, discourseCount)
            val update: (Discourse) -> Discourse = { if (it.id == discourseId) it.copy(totalLikes = discourseCount) else it }
            updateCachedRecords(KEY_RECENTLY_PLAYED_DISCOURSES, recentlyPlayedAdapter, update)
            updateCachedRecords(KEY_STATS_DISCOURSES, statsDiscoursesAdapter, update)
            updateCachedRecords(KEY_STARTER_DISCOURSES, sharedDiscourseListAdapter, update)
        }
        if (audioId != null && audioCount != null) {
            favouritesStore.updateAudioCount(audioId, audioCount)
            val update: (DiscourseAudio) -> DiscourseAudio = { if (it.id == audioId) it.copy(totalLikes = audioCount) else it }
            updateCachedRecords(KEY_RECENTLY_PLAYED_AUDIOS, recentlyPlayedAudiosAdapter, update)
            updateCachedRecords(KEY_STATS_AUDIOS, statsAudiosAdapter, update)
        }
    }

    private fun <T> updateCachedRecords(key: String, adapter: com.squareup.moshi.JsonAdapter<List<T>>, update: (T) -> T) {
        synchronized(settings) {
            val json = settings.getString(key, null) ?: return
            val records = runCatching { adapter.fromJson(json) }.getOrNull() ?: return
            val updated = records.map(update)
            if (records != updated) settings.edit().putString(key, adapter.toJson(updated)).apply()
        }
    }

    suspend fun recordListeningStats(discourseId: String, audioId: String) = safely(Unit) {
        if (!statsStore.shouldSend(discourseId, audioId)) return@safely
        api.recordStats(StatsRequest(userId, discourseId, audioId))
        statsStore.markSent(discourseId, audioId)
    }

    suspend fun reportOriginalSwitch(audioId: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val response = api.recordOriginalSwitch(audioId, userId)
            response.body()?.close()
            if (!response.isSuccessful) {
                ErrorReporter.error("DiscourseRepository", "Original switch failed: HTTP ${response.code()}")
            }
            response.isSuccessful
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            ErrorReporter.error("DiscourseRepository", "Original switch request failed", error)
            false
        }
    }

    val likedDiscourses: Set<String>
        get() = likesStore.state.value.discourseIds

    val likedAudios: Set<String>
        get() = likesStore.state.value.audioIds

    val recentlyPlayedDiscourses: List<Discourse>
        get() = settings.getString(KEY_RECENTLY_PLAYED_DISCOURSES, null)?.let { json ->
            runCatching { recentlyPlayedAdapter.fromJson(json).orEmpty() }.getOrDefault(emptyList())
        } ?: emptyList()

    fun recordRecentlyPlayed(discourse: Discourse) = synchronized(settings) {
        val recent = recentlyPlayedDiscourses.filterNot { it.id == discourse.id }
        val target = DiscourseLikesStore.Target(discourse.id, false)
        val count = likes.value.counts[target]?.takeIf { target !in likes.value.pending }
        val updated = count?.let { discourse.copy(totalLikes = it) } ?: discourse
        settings.edit()
            .putString(KEY_RECENTLY_PLAYED_DISCOURSES, recentlyPlayedAdapter.toJson((listOf(updated) + recent).take(MAX_RECENT_PLAYED)))
            .apply()
    }

    fun pruneRecentlyPlayed() = synchronized(settings) {
        val discourses = recentlyPlayedDiscourses
        val audios = recentlyPlayedAudios
        val keptDiscourses = discourses.take(MAX_RECENT_PLAYED)
        val keptAudios = audios.take(MAX_RECENT_PLAYED)
        if (keptDiscourses.size == discourses.size && keptAudios.size == audios.size) return@synchronized
        settings.edit().apply {
            if (keptDiscourses.size != discourses.size)
                putString(KEY_RECENTLY_PLAYED_DISCOURSES, recentlyPlayedAdapter.toJson(keptDiscourses))
            if (keptAudios.size != audios.size)
                putString(KEY_RECENTLY_PLAYED_AUDIOS, recentlyPlayedAudiosAdapter.toJson(keptAudios))
        }.apply()
    }

    val recentlyPlayedAudios: List<DiscourseAudio>
        get() = settings.getString(KEY_RECENTLY_PLAYED_AUDIOS, null)?.let { json ->
            runCatching { recentlyPlayedAudiosAdapter.fromJson(json).orEmpty() }.getOrDefault(emptyList())
        } ?: emptyList()

    fun recordRecentlyPlayed(audio: DiscourseAudio) = synchronized(settings) {
        val recent = recentlyPlayedAudios.filterNot { it.id == audio.id }
        val target = DiscourseLikesStore.Target(audio.id, true)
        val count = likes.value.counts[target]?.takeIf { target !in likes.value.pending }
        val updated = count?.let { audio.copy(totalLikes = it) } ?: audio
        settings.edit()
            .putString(KEY_RECENTLY_PLAYED_AUDIOS, recentlyPlayedAudiosAdapter.toJson((listOf(updated) + recent).take(MAX_RECENT_PLAYED)))
            .apply()
    }

    private fun <T> getWeeklyStatsSwr(
        key: String,
        adapter: com.squareup.moshi.JsonAdapter<List<T>>,
        forceRefresh: Boolean,
        request: suspend () -> List<T>
    ): Flow<List<T>> = flow {
        val cached = settings.getString(key, null)?.let { json ->
            runCatching { adapter.fromJson(json).orEmpty() }.getOrDefault(emptyList())
        }.orEmpty()
        if (!forceRefresh && cached.isNotEmpty()) emit(cached)
        try {
            val fresh = request()
            saveStats(key, adapter, fresh)
            if (fresh != cached || forceRefresh || cached.isEmpty()) emit(fresh)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            ErrorReporter.error("DiscourseRepository", "API request failed", error)
            if (cached.isNotEmpty() && forceRefresh) emit(cached)
        }
    }

    private fun <T> swr(
        forceRefresh: Boolean = false,
        cached: suspend () -> T?,
        fresh: suspend () -> T
    ): Flow<T> = flow {
        val stale = if (forceRefresh) null else try {
            cached()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        if (stale != null) emit(stale)
        try {
            val updated = fresh()
            if (updated != stale) emit(updated)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            ErrorReporter.error("DiscourseRepository", "API request failed", error)
            if (stale == null) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(appContext, R.string.discourse_server_error, Toast.LENGTH_LONG).show()
                }
                throw error
            }
        }
    }

    private suspend fun <T> getWeeklyStats(
        key: String,
        adapter: com.squareup.moshi.JsonAdapter<List<T>>,
        forceRefresh: Boolean,
        request: suspend () -> List<T>
    ): List<T> {
        val cached = settings.getString(key, null)?.let { json ->
            runCatching { adapter.fromJson(json).orEmpty() }.getOrDefault(emptyList())
        }.orEmpty()
        val cachedAt = settings.getLong("$key.time", 0L)
        if (!forceRefresh && cachedAt > System.currentTimeMillis() - STATS_CACHE_TTL) return cached
        return try {
            request().also { saveStats(key, adapter, it) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            ErrorReporter.error("DiscourseRepository", "API request failed", error)
            cached
        }
    }

    private fun <T> saveStats(key: String, adapter: com.squareup.moshi.JsonAdapter<List<T>>, value: List<T>) {
        settings.edit()
            .putString(key, adapter.toJson(value))
            .putLong("$key.time", System.currentTimeMillis())
            .apply()
    }

    private val userId: String
        get() = OshoUserIdentity.ensure(appContext)

    private suspend fun <T> fetch(request: suspend () -> T): T = try {
        request()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        ErrorReporter.error("DiscourseRepository", "API request failed", error)
        withContext(Dispatchers.Main) {
            Toast.makeText(appContext, R.string.discourse_server_error, Toast.LENGTH_LONG).show()
        }
        throw error
    }

    private suspend fun <T> safely(fallback: T, request: suspend () -> T): T = try {
        request()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        ErrorReporter.error("DiscourseRepository", "API request failed", error)
        fallback
    }

    private fun String?.cleanQuery() = this?.trim()?.takeIf(String::isNotEmpty)

    private companion object {
        private val sharedMoshi by lazy {
            Moshi.Builder().add(KotlinJsonAdapterFactory()).build()
        }
        private val sharedDiscourseListAdapter by lazy {
            sharedMoshi.adapter<List<Discourse>>(Types.newParameterizedType(List::class.java, Discourse::class.java))
        }
        private val sharedAudioListAdapter by lazy {
            sharedMoshi.adapter<List<DiscourseAudio>>(Types.newParameterizedType(List::class.java, DiscourseAudio::class.java))
        }
        private val starterTracksCache = ConcurrentHashMap<String, List<DiscourseAudio>>()
        const val KEY_RECENTLY_PLAYED_DISCOURSES = "osho_api_recently_played_discourses"
        const val KEY_RECENTLY_PLAYED_AUDIOS = "osho_api_recently_played_audios"
        const val KEY_CATALOGUE_LANGUAGE = "osho_api_catalogue_language"
        const val KEY_CATALOGUE_SORT = "osho_api_catalogue_sort"
        const val KEY_STATS_DISCOURSES = "osho_api_stats_discourses"
        const val KEY_STATS_AUDIOS = "osho_api_stats_audios"
        const val KEY_STARTER_DISCOURSES = "osho_api_starter_discourses"
        const val STATS_CACHE_TTL = 3L * 60L * 60L * 1000L
    }
}

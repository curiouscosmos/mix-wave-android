package org.videolan.vlc.discourse

import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class DiscourseLikesStore(
    private val settings: SharedPreferences,
    private val now: () -> Long = System::currentTimeMillis
) {
    data class Target(val id: String, val audio: Boolean)
    data class State(
        val discourseIds: Set<String>,
        val audioIds: Set<String>,
        val pending: Map<Target, Boolean> = emptyMap(),
        val counts: Map<Target, Int> = emptyMap()
    ) {
        fun liked(target: Target) = target.id in if (target.audio) audioIds else discourseIds
    }

    sealed class MutationResult<out T> {
        data class Success<T>(val data: T) : MutationResult<T>()
        object Ignored : MutationResult<Nothing>()
    }

    private data class CountEntry(val count: Int, val updatedAt: Long)
    private data class RecentMutation(val liked: Boolean, val updatedAt: Long)

    private val mutex = Mutex()
    private val recentMutations = HashMap<Target, RecentMutation>()
    private val persistedCounts = HashMap<Target, CountEntry>()
    private val mutableState = MutableStateFlow(loadInitialState())
    val state = mutableState.asStateFlow()

    suspend fun refresh(request: suspend () -> UserLikesResponse): Boolean = mutex.withLock {
        val currentTime = now()
        val age = currentTime - settings.getLong(FETCHED_AT, 0L)
        if (settings.contains(DISCOURSES) && settings.contains(AUDIOS) && settings.contains(FETCHED_AT) &&
            age >= 0 && age < TTL) return@withLock false
        val response = request()
        val mergedDiscourses = response.discourseIds.toMutableSet()
        val mergedAudios = response.audioIds.toMutableSet()
        synchronized(this) {
            pruneRecentMutations(now())
            recentMutations.forEach { (target, mutation) ->
                val set = if (target.audio) mergedAudios else mergedDiscourses
                if (mutation.liked) set.add(target.id) else set.remove(target.id)
            }
        }
        withContext(Dispatchers.IO + NonCancellable) {
            settings.edit()
                .putStringSet(DISCOURSES, mergedDiscourses)
                .putStringSet(AUDIOS, mergedAudios)
                .putLong(FETCHED_AT, now())
                .commit()
        }
        synchronized(this) { publish() }
        true
    }

    suspend fun like(id: String, audio: Boolean, totalLikes: Int, request: suspend () -> LikeData): MutationResult<LikeData> =
        change(id, audio, true, totalLikes, count = { it.totalLikes }) {
            request().also { check(it.liked) { "Like was not acknowledged" } }
        }

    suspend fun unlike(id: String, audio: Boolean, totalLikes: Int,
                       request: suspend () -> UnlikeData): MutationResult<UnlikeData> =
        change(id, audio, false, totalLikes, count = { it.totalLikes }, request = request)

    fun recordServerCounts(
        discourses: List<Discourse> = emptyList(),
        audios: List<DiscourseAudio> = emptyList()
    ) {
        if (discourses.isEmpty() && audios.isEmpty()) return
        val timestamp = now()
        val updatedSerialized: Set<String>?
        synchronized(this) {
            val current = mutableState.value
            val counts = current.counts.toMutableMap()
            var changedCounts = false
            var changedPersisted = false
            discourses.forEach { item ->
                val target = Target(item.id, false)
                if (target !in current.pending) {
                    val fresh = item.totalLikes.coerceAtLeast(0)
                    if (counts[target] != fresh) {
                        counts[target] = fresh
                        changedCounts = true
                    }
                    if (persistedCounts.remove(target) != null) changedPersisted = true
                }
            }
            audios.forEach { item ->
                val target = Target(item.id, true)
                if (target !in current.pending) {
                    val fresh = item.totalLikes.coerceAtLeast(0)
                    if (counts[target] != fresh) {
                        counts[target] = fresh
                        changedCounts = true
                    }
                    if (persistedCounts.remove(target) != null) changedPersisted = true
                }
            }
            if (changedCounts) mutableState.value = current.copy(counts = counts)
            updatedSerialized = if (changedPersisted) serializePersistedCounts(timestamp) else null
        }
        updatedSerialized?.let { serialized ->
            settings.edit().putStringSet(KEY_COUNTS, serialized).apply()
        }
    }

    private suspend fun <T> change(
        id: String, audio: Boolean, liked: Boolean, totalLikes: Int,
        count: (T) -> Int,
        request: suspend () -> T
    ): MutationResult<T> {
        val target = Target(id, audio)
        val previousCount: Int?
        synchronized(this) {
            val current = mutableState.value
            if (target in current.pending || current.liked(target) == liked) return MutationResult.Ignored
            previousCount = current.counts[target]
            mutableState.value = current.copy(
                discourseIds = if (audio) current.discourseIds else membership(current.discourseIds, id, liked),
                audioIds = if (audio) membership(current.audioIds, id, liked) else current.audioIds,
                pending = current.pending + (target to liked),
                counts = current.counts + (target to ((previousCount ?: totalLikes) + if (liked) 1 else -1).coerceAtLeast(0))
            )
        }
        return withContext(Dispatchers.IO + NonCancellable) {
            try {
                mutex.withLock {
                    val result = request()
                    val serverCount = count(result).coerceAtLeast(0)
                    val timestamp = now()
                    val key = if (audio) AUDIOS else DISCOURSES
                    val serializedCounts = synchronized(this@DiscourseLikesStore) {
                        recentMutations[target] = RecentMutation(liked, timestamp)
                        pruneRecentMutations(timestamp)
                        persistedCounts[target] = CountEntry(serverCount, timestamp)
                        serializePersistedCounts(timestamp)
                    }
                    settings.edit()
                        .putStringSet(key, membership(ids(key), id, liked))
                        .putStringSet(KEY_COUNTS, serializedCounts)
                        .commit()
                    synchronized(this@DiscourseLikesStore) {
                        val current = mutableState.value
                        mutableState.value = current.copy(counts = current.counts + (target to serverCount))
                    }
                    MutationResult.Success(result)
                }
            } catch (error: Exception) {
                synchronized(this@DiscourseLikesStore) {
                    val counts = mutableState.value.counts - target
                    mutableState.value = mutableState.value.copy(
                        counts = if (previousCount == null) counts else counts + (target to previousCount)
                    )
                }
                throw error
            } finally {
                synchronized(this@DiscourseLikesStore) {
                    mutableState.value = mutableState.value.copy(pending = mutableState.value.pending - target)
                    publish()
                }
            }
        }
    }

    private fun loadInitialState(): State {
        val timestamp = now()
        val loadedCounts = HashMap<Target, Int>()
        settings.getStringSet(KEY_COUNTS, emptySet()).orEmpty().forEach { entry ->
            val parts = entry.split(':')
            if (parts.size == 4) {
                val audio = when (parts[0]) {
                    "a" -> true
                    "d" -> false
                    else -> return@forEach
                }
                val id = parts[1]
                val count = parts[2].toIntOrNull() ?: return@forEach
                val updatedAt = parts[3].toLongOrNull() ?: return@forEach
                val age = timestamp - updatedAt
                if (id.isNotEmpty() && count >= 0 && age in 0 until COUNT_TTL) {
                    val target = Target(id, audio)
                    persistedCounts[target] = CountEntry(count, updatedAt)
                    loadedCounts[target] = count
                }
            }
        }
        return State(ids(DISCOURSES), ids(AUDIOS), counts = loadedCounts)
    }

    private fun serializePersistedCounts(timestamp: Long): Set<String> {
        val iterator = persistedCounts.entries.iterator()
        while (iterator.hasNext()) {
            val age = timestamp - iterator.next().value.updatedAt
            if (age < 0 || age >= COUNT_TTL) iterator.remove()
        }
        return persistedCounts.entries.mapTo(HashSet(persistedCounts.size)) { (target, entry) ->
            "${if (target.audio) "a" else "d"}:${target.id}:${entry.count}:${entry.updatedAt}"
        }
    }

    private fun pruneRecentMutations(timestamp: Long) {
        val iterator = recentMutations.entries.iterator()
        while (iterator.hasNext()) {
            val age = timestamp - iterator.next().value.updatedAt
            if (age < 0 || age >= RECENT_MUTATION_WINDOW) iterator.remove()
        }
    }

    private fun ids(key: String) = settings.getStringSet(key, emptySet()).orEmpty().toSet()

    private fun membership(ids: Set<String>, id: String, liked: Boolean) = if (liked) ids + id else ids - id

    private fun publish() {
        val current = mutableState.value
        var discourses = ids(DISCOURSES)
        var audios = ids(AUDIOS)
        current.pending.forEach { (target, liked) ->
            if (target.audio) audios = membership(audios, target.id, liked)
            else discourses = membership(discourses, target.id, liked)
        }
        mutableState.value = current.copy(discourseIds = discourses, audioIds = audios)
    }

    companion object {
        const val DISCOURSES = "osho_api_liked_discourses"
        const val AUDIOS = "osho_api_liked_audios"
        const val FETCHED_AT = "osho_api_likes_fetched_at"
        const val KEY_COUNTS = "osho_api_like_counts"
        const val TTL = 7L * 24 * 60 * 60 * 1000
        const val COUNT_TTL = 24L * 60 * 60 * 1000
        const val RECENT_MUTATION_WINDOW = 5L * 60 * 1000
        private val stores = HashMap<SharedPreferences, DiscourseLikesStore>()
        fun shared(settings: SharedPreferences) = synchronized(stores) {
            stores.getOrPut(settings) { DiscourseLikesStore(settings) }
        }
    }
}

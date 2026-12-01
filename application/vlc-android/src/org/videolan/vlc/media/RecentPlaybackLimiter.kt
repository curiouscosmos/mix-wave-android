package org.videolan.vlc.media

import android.content.SharedPreferences
import org.json.JSONArray

internal const val MAX_RECENT_PLAYED = 16
internal const val KEY_RECENT_TRACK_ORDER = "osho_recent_track_order"

internal fun loadRecentTrackOrder(settings: SharedPreferences): List<String> {
    val raw = settings.getString(KEY_RECENT_TRACK_ORDER, null) ?: return emptyList()
    return runCatching {
        val array = JSONArray(raw)
        List(array.length()) { array.optString(it) }.filter { it.isNotEmpty() }
    }.getOrDefault(emptyList())
}

internal fun recordRecentTrackOrder(
    settings: SharedPreferences,
    key: String,
    limit: Int = MAX_RECENT_PLAYED * 2
) {
    if (key.isEmpty() || limit <= 0) return
    synchronized(settings) {
        val updated = (listOf(key) + loadRecentTrackOrder(settings).filterNot { it == key }).take(limit)
        val array = JSONArray().apply { updated.forEach(::put) }
        settings.edit().putString(KEY_RECENT_TRACK_ORDER, array.toString()).apply()
    }
}

/** Orders discourse and local tracks by actual play recency, falling back to interleaving for unrecorded legacy items. */
internal fun <T> orderRecentTracks(
    discourse: List<T>,
    local: List<T>,
    recentOrder: List<String>,
    limit: Int = MAX_RECENT_PLAYED,
    keyOf: (T) -> String
): List<T> {
    if (limit <= 0) return emptyList()
    val byKey = LinkedHashMap<String, T>(discourse.size + local.size)
    for (item in discourse) byKey.putIfAbsent(keyOf(item), item)
    for (item in local) byKey.putIfAbsent(keyOf(item), item)
    val result = ArrayList<T>(minOf(limit, byKey.size))
    val placed = HashSet<String>()
    for (key in recentOrder) {
        if (result.size >= limit) break
        val item = byKey[key] ?: continue
        if (placed.add(key)) result += item
    }
    if (result.size < limit) {
        val remainingDiscourse = discourse.filter { keyOf(it) !in placed }
        val remainingLocal = local.filter { keyOf(it) !in placed }
        for (item in interleaveRecent(remainingDiscourse, remainingLocal, limit - result.size)) {
            if (placed.add(keyOf(item))) result += item
        }
    }
    return result
}

/** Alternates the newest entries from each source, preserving each source's order. */
internal fun <T> interleaveRecent(
    discourse: List<T>,
    local: List<T>,
    limit: Int = MAX_RECENT_PLAYED
): List<T> {
    if (limit <= 0) return emptyList()
    val result = ArrayList<T>(minOf(limit, discourse.size + local.size))
    var index = 0
    while (result.size < limit && (index < discourse.size || index < local.size)) {
        if (index < discourse.size) result += discourse[index]
        if (result.size < limit && index < local.size) result += local[index]
        index++
    }
    return result
}

/** Splits newest-first history into the entries to keep and the stale entries to remove. */
internal fun <T> splitRecentHistory(items: List<T>, limit: Int = MAX_RECENT_PLAYED): Pair<List<T>, List<T>> =
    items.take(limit.coerceAtLeast(0)) to items.drop(limit.coerceAtLeast(0))

package org.videolan.vlc.discourse

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.videolan.tools.AppScope
import org.videolan.tools.Settings

internal const val KEY_ORIGINAL_AUDIO_IDS = "osho_api_original_audio_ids"
private const val KEY_ORIGINAL_SWITCH_REPORTED_IDS = "osho_api_original_switch_reported_ids"

/**
 * Stores per-track "Original audio" preferences locally and ensures
 * `PUT /switch/{audio_track_id}/{user_id}` is sent at most once per track on turn-on.
 */
class DiscourseOriginalAudioStore private constructor(private val settings: SharedPreferences) {
    private val mutablePreferredIds = MutableStateFlow(readSet(KEY_ORIGINAL_AUDIO_IDS))
    val preferredIds: StateFlow<Set<String>> = mutablePreferredIds.asStateFlow()

    fun isOriginalPreferred(audioId: String): Boolean = audioId in mutablePreferredIds.value

    fun shouldUseOriginal(audio: DiscourseAudio): Boolean =
        audio.hasOriginalAudio && isOriginalPreferred(audio.id)

    fun setOriginalPreferred(audioId: String, enabled: Boolean) {
        if (audioId.isBlank()) return
        synchronized(storeLock) {
            val current = readSet(KEY_ORIGINAL_AUDIO_IDS)
            val updated = if (enabled) current + audioId else current - audioId
            if (updated != current) {
                settings.edit().putStringSet(KEY_ORIGINAL_AUDIO_IDS, updated).apply()
                mutablePreferredIds.value = updated
            }
        }
    }

    fun isSwitchReported(audioId: String): Boolean = synchronized(storeLock) {
        audioId in readSet(KEY_ORIGINAL_SWITCH_REPORTED_IDS)
    }

    internal fun markSwitchReported(audioId: String) {
        if (audioId.isBlank()) return
        synchronized(storeLock) {
            val current = readSet(KEY_ORIGINAL_SWITCH_REPORTED_IDS)
            if (audioId !in current) {
                settings.edit().putStringSet(KEY_ORIGINAL_SWITCH_REPORTED_IDS, current + audioId).apply()
            }
        }
    }

    /** Sends `PUT /switch/{audioId}/{userId}` once per track when Original is turned on. */
    fun reportSwitchOnce(context: Context, audioId: String) {
        if (audioId.isBlank()) return
        val shouldLaunch = synchronized(storeLock) {
            if (audioId in readSet(KEY_ORIGINAL_SWITCH_REPORTED_IDS) || !inFlightReports.add(audioId)) {
                false
            } else {
                true
            }
        }
        if (!shouldLaunch) return
        val appContext = context.applicationContext
        AppScope.launch {
            try {
                if (DiscourseRepository(appContext).reportOriginalSwitch(audioId)) {
                    markSwitchReported(audioId)
                }
            } finally {
                synchronized(storeLock) { inFlightReports.remove(audioId) }
            }
        }
    }

    private fun readSet(key: String): Set<String> =
        settings.getStringSet(key, emptySet()).orEmpty().toSet()

    companion object {
        private val storeLock = Any()
        private val inFlightReports = mutableSetOf<String>()
        @Volatile
        private var sharedInstance: DiscourseOriginalAudioStore? = null

        operator fun invoke(context: Context): DiscourseOriginalAudioStore {
            sharedInstance?.let { return it }
            return synchronized(storeLock) {
                sharedInstance ?: DiscourseOriginalAudioStore(Settings.getInstance(context.applicationContext)).also {
                    sharedInstance = it
                }
            }
        }
    }
}

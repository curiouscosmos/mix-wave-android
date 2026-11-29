package org.videolan.vlc.util

import android.content.Context
import android.os.Bundle
import androidx.annotation.VisibleForTesting
import com.google.firebase.analytics.FirebaseAnalytics

object Analytics {
    private const val MAX_PARAM_LENGTH = 100

    const val EVENT_TRACK_PLAY = "track_play"
    const val EVENT_DISCOURSE_VIEW = "discourse_view"

    const val PARAM_TRACK_NAME = "track_name"
    const val PARAM_DISCOURSE_NAME = "discourse_name"
    const val PARAM_TRACK_SOURCE = "track_source"

    @VisibleForTesting
    var logger: ((String, Map<String, String>) -> Unit)? = null

    fun logScreenView(context: Context, screenName: String, screenClass: String? = null) {
        val params = buildScreenViewParams(screenName, screenClass) ?: return
        logEvent(context, FirebaseAnalytics.Event.SCREEN_VIEW, params)
    }

    fun logTrackPlay(
        context: Context,
        trackName: String,
        discourseName: String? = null,
        isDiscourse: Boolean = false
    ) {
        val params = buildTrackPlayParams(trackName, discourseName, isDiscourse) ?: return
        logEvent(context, EVENT_TRACK_PLAY, params)
    }

    fun logDiscourseView(context: Context, discourseName: String) {
        val params = buildDiscourseViewParams(discourseName) ?: return
        logEvent(context, EVENT_DISCOURSE_VIEW, params)
    }

    @VisibleForTesting
    fun buildScreenViewParams(screenName: String, screenClass: String? = null): Map<String, String>? {
        val normalizedName = normalize(screenName) ?: return null
        return buildMap {
            put(FirebaseAnalytics.Param.SCREEN_NAME, normalizedName)
            normalize(screenClass)?.let { put(FirebaseAnalytics.Param.SCREEN_CLASS, it) }
        }
    }

    @VisibleForTesting
    fun buildTrackPlayParams(
        trackName: String,
        discourseName: String? = null,
        isDiscourse: Boolean = false
    ): Map<String, String>? {
        val normalizedTrack = normalize(trackName) ?: return null
        return buildMap {
            put(PARAM_TRACK_NAME, normalizedTrack)
            put(PARAM_TRACK_SOURCE, if (isDiscourse) "discourse" else "local")
            normalize(discourseName)?.let { put(PARAM_DISCOURSE_NAME, it) }
        }
    }

    @VisibleForTesting
    fun buildDiscourseViewParams(discourseName: String): Map<String, String>? {
        val normalizedDiscourse = normalize(discourseName) ?: return null
        return mapOf(PARAM_DISCOURSE_NAME to normalizedDiscourse)
    }

    private fun logEvent(context: Context, eventName: String, params: Map<String, String>) {
        val overrideLogger = logger
        if (overrideLogger != null) {
            overrideLogger(eventName, params)
            return
        }
        runCatching {
            val bundle = Bundle().apply {
                params.forEach { (key, value) -> putString(key, value) }
            }
            FirebaseAnalytics.getInstance(context.applicationContext).logEvent(eventName, bundle)
        }
    }

    private fun normalize(value: String?): String? =
        value?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_PARAM_LENGTH)
}

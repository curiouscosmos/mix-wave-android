package org.videolan.vlc.util

import android.content.Context
import com.google.firebase.analytics.FirebaseAnalytics
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class AnalyticsTest {

    @After
    fun tearDown() {
        Analytics.logger = null
    }

    @Test
    fun logScreenViewSendsScreenNameAndClass() {
        val events = mutableListOf<Pair<String, Map<String, String>>>()
        Analytics.logger = { name, params -> events.add(name to params) }
        val context = mockk<Context>(relaxed = true)

        Analytics.logScreenView(context, "  Home  ", "HomeFragment")
        Analytics.logScreenView(context, "   ", "BlankFragment")

        assertEquals(1, events.size)
        assertEquals(FirebaseAnalytics.Event.SCREEN_VIEW, events[0].first)
        assertEquals("Home", events[0].second[FirebaseAnalytics.Param.SCREEN_NAME])
        assertEquals("HomeFragment", events[0].second[FirebaseAnalytics.Param.SCREEN_CLASS])
    }

    @Test
    fun logTrackPlaySendsTrackNameAndTruncatesLongValues() {
        val events = mutableListOf<Pair<String, Map<String, String>>>()
        Analytics.logger = { name, params -> events.add(name to params) }
        val context = mockk<Context>(relaxed = true)
        val longName = "a".repeat(150)

        Analytics.logTrackPlay(context, longName, discourseName = "Tantra", isDiscourse = true)
        Analytics.logTrackPlay(context, "   ")

        assertEquals(1, events.size)
        assertEquals(Analytics.EVENT_TRACK_PLAY, events[0].first)
        assertEquals(100, events[0].second[Analytics.PARAM_TRACK_NAME]?.length)
        assertEquals("Tantra", events[0].second[Analytics.PARAM_DISCOURSE_NAME])
        assertEquals("discourse", events[0].second[Analytics.PARAM_TRACK_SOURCE])
    }

    @Test
    fun logDiscourseViewSendsDiscourseNameAndIgnoresBlank() {
        val events = mutableListOf<Pair<String, Map<String, String>>>()
        Analytics.logger = { name, params -> events.add(name to params) }
        val context = mockk<Context>(relaxed = true)

        Analytics.logDiscourseView(context, "  ")
        Analytics.logDiscourseView(context, "  Zen Manifesto  ")

        assertEquals(1, events.size)
        assertEquals(Analytics.EVENT_DISCOURSE_VIEW, events[0].first)
        assertEquals("Zen Manifesto", events[0].second[Analytics.PARAM_DISCOURSE_NAME])
    }
}

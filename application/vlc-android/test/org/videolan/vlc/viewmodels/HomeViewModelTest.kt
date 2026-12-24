package org.videolan.vlc.viewmodels

import androidx.lifecycle.ViewModelStore
import java.time.LocalDate
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.videolan.tools.PLAYBACK_HISTORY
import org.videolan.tools.Settings
import org.videolan.vlc.BaseTest
import org.videolan.vlc.discourse.*
import org.videolan.vlc.mediadb.models.ListeningDay

@org.robolectric.annotation.Config(sdk = [28])
class HomeViewModelTest : BaseTest() {
    private fun discourse(id: String) = Discourse(id, id, null, false, "hindi", null, "", "")
    private fun audio() = DiscourseAudio("audio", "discourse", "Discourse", null, "hindi", "Audio",
        "url", null, null, null, 1, "", "")

    @Test fun listeningStatsSectionNeedsActivityBeforeTodayWithinTheWeek() {
        val today = LocalDate.of(2026, 11, 20)
        assertFalse(hasListeningActivityBeforeToday(emptyList(), today))
        assertFalse(hasListeningActivityBeforeToday(listOf(ListeningDay(today.toEpochDay(), 1_000)), today))
        assertTrue(hasListeningActivityBeforeToday(listOf(ListeningDay(today.minusDays(1).toEpochDay(), 1_000)), today))
        assertTrue(hasListeningActivityBeforeToday(listOf(ListeningDay(today.minusDays(6).toEpochDay(), 1_000)), today))
        assertFalse(hasListeningActivityBeforeToday(listOf(ListeningDay(today.minusDays(7).toEpochDay(), 1_000)), today))
        assertFalse(hasListeningActivityBeforeToday(listOf(ListeningDay(today.minusDays(1).toEpochDay(), 0)), today))
    }

    @Test fun weeklySectionsPublishIndependentlyAndRefreshWaitsForBoth() {
        val slow = CompletableDeferred<List<Discourse>>()
        var discourseRequests = 0
        var audioRequests = 0
        val model = HomeViewModel(application, discourseLoader = {
            discourseRequests++; slow.await()
        }, audioLoader = { audioRequests++; listOf(audio()) })
        val store = ViewModelStore().apply { put("home", model) }
        try {
            model.loadWeekly()
            assertEquals(listOf(audio()), model.weeklyTracks.value)
            assertTrue(model.weeklyDiscourses.value!!.isEmpty())
            assertTrue(model.refreshing.value!!)
            model.loadWeekly()
            model.loadWeekly(true)
            assertEquals(1, discourseRequests)
            assertEquals(1, audioRequests)
            slow.complete(listOf(discourse("ready")))
            assertEquals("ready", model.weeklyDiscourses.value!!.single().id)
            assertFalse(model.refreshing.value!!)
            model.loadWeekly()
            assertEquals(2, discourseRequests)
        } finally { store.clear() }
    }

    @Test fun historyCancelsOldResultsSkipsUnchangedPublicationsAndClearsWhenDisabled() {
        val settings = Settings.getInstance(context)
        settings.edit().putBoolean(PLAYBACK_HISTORY, true).commit()
        val slow = CompletableDeferred<Pair<List<Discourse>, List<HomeTrack>>>()
        var loads = 0
        val model = HomeViewModel(application, historyLoader = {
            loads++
            if (loads == 1) withContext(NonCancellable) { slow.await() }
            else listOf(discourse("latest")) to emptyList()
        })
        val store = ViewModelStore().apply { put("home", model) }
        var publications = 0
        val observer = androidx.lifecycle.Observer<List<Discourse>> { publications++ }
        model.recentDiscourses.observeForever(observer)
        try {
            model.refreshHistory()
            model.refreshHistory()
            slow.complete(listOf(discourse("obsolete")) to emptyList())
            assertEquals("latest", model.recentDiscourses.value!!.single().id)
            val before = publications
            model.refreshHistory()
            assertEquals(before, publications)
            settings.edit().putBoolean(PLAYBACK_HISTORY, false).commit()
            model.refreshHistory()
            assertTrue(model.recentDiscourses.value!!.isEmpty())
            assertTrue(model.recentTracks.value!!.isEmpty())
        } finally {
            model.recentDiscourses.removeObserver(observer)
            store.clear()
            settings.edit().putBoolean(PLAYBACK_HISTORY, true).commit()
        }
    }

    @Test fun failedWeeklySectionDoesNotBlockTheOtherOrEraseVisibleContent() {
        var fail = false
        val model = HomeViewModel(application, discourseLoader = {
            if (fail) throw IllegalStateException("offline")
            listOf(discourse("saved"))
        }, audioLoader = { listOf(audio()) })
        val store = ViewModelStore().apply { put("home", model) }
        try {
            model.loadWeekly()
            fail = true
            model.loadWeekly(true)
            assertEquals("saved", model.weeklyDiscourses.value!!.single().id)
            assertEquals(listOf(audio()), model.weeklyTracks.value)
            assertFalse(model.refreshing.value!!)
        } finally { store.clear() }
    }

    @Test fun newToRajneeshVisibilityFollowsTrackCountOrInstallWindow() {
        val now = 10_000_000_000L
        val tenDaysAgo = now - 10L * 24L * 60L * 60L * 1000L
        val justUnder48hAgo = now - NEW_USER_INSTALL_WINDOW_MS + 60_000L
        val exactly48hAgo = now - NEW_USER_INSTALL_WINDOW_MS

        assertTrue(shouldShowNewToRajneesh(0, tenDaysAgo, now))
        assertTrue(shouldShowNewToRajneesh(1, tenDaysAgo, now))
        assertTrue(shouldShowNewToRajneesh(2, justUnder48hAgo, now))
        assertTrue(shouldShowNewToRajneesh(5, justUnder48hAgo, now))
        assertFalse(shouldShowNewToRajneesh(2, exactly48hAgo, now))
        assertFalse(shouldShowNewToRajneesh(5, tenDaysAgo, now))
        assertFalse(shouldShowNewToRajneesh(2, 0L, now))
    }

    @Test fun homeViewModelLoadsStarterDiscoursesOnlyWhenEligible() {
        val settings = Settings.getInstance(context)
        settings.edit().putBoolean(PLAYBACK_HISTORY, true).commit()
        val now = 10_000_000_000L
        val oldInstall = now - 10L * 24L * 60L * 60L * 1000L
        val track1 = HomeTrack("t1", "Track 1", "Sub", null)
        val track2 = HomeTrack("t2", "Track 2", "Sub", null)

        var ineligibleLoads = 0
        val ineligibleModel = HomeViewModel(
            application,
            historyLoader = { emptyList<Discourse>() to listOf(track1, track2) },
            starterLoader = { ineligibleLoads++; listOf(discourse("starter")) },
            firstInstallTimeProvider = { oldInstall },
            nowProvider = { now }
        )
        val ineligibleStore = ViewModelStore().apply { put("home", ineligibleModel) }
        try {
            ineligibleModel.refreshHistory()
            assertFalse(ineligibleModel.showNewToRajneesh.value!!)
            assertTrue(ineligibleModel.starterDiscourses.value!!.isEmpty())
            assertEquals(0, ineligibleLoads)
        } finally { ineligibleStore.clear() }

        var eligibleLoads = 0
        val expected = listOf(
            discourse(NEW_TO_RAJNEESH_DISCOURSE_IDS[0]),
            discourse(NEW_TO_RAJNEESH_DISCOURSE_IDS[1])
        )
        val eligibleModel = HomeViewModel(
            application,
            historyLoader = { emptyList<Discourse>() to listOf(track1) },
            starterLoader = { eligibleLoads++; expected },
            firstInstallTimeProvider = { oldInstall },
            nowProvider = { now }
        )
        val eligibleStore = ViewModelStore().apply { put("home", eligibleModel) }
        try {
            eligibleModel.refreshHistory()
            assertTrue(eligibleModel.showNewToRajneesh.value!!)
            assertEquals(expected, eligibleModel.starterDiscourses.value)
            assertEquals(1, eligibleLoads)
        } finally { eligibleStore.clear() }
    }
}

package org.videolan.vlc.gui.audio

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.videolan.vlc.mediadb.models.ListeningDay

class ListeningStatsTrendTest {
    private val today = LocalDate.of(2026, 11, 18)

    @Test
    fun weekChartAndHeatmapShowGapsAndLeaveFutureCellsBlank() {
        val trend = listeningStatsTrend(listOf(day(0, 120), day(1, 60), day(3, 60)), today)
        assertEquals(listOf(0L, 0L, 0L, 60L, 0L, 60L, 120L), trend.lastWeek)
        assertEquals(60L, trend.dailyAverage)
        assertEquals(2, trend.streak)
        assertEquals(2, trend.bestStreak)
        assertEquals(3, trend.activeDays)
        assertEquals(listOf(120L, 180L, 240L, 240L, 240L), trend.periodPeaks)
        assertEquals(listOf(0L, 60L, 120L, 0L, 0L, 0L, 0L), trend.calendarWeek)
        assertEquals(60L, trend.yesterday)
        assertEquals(60L, trend.previousWeek)
        assertEquals(0L, trend.previousMonth)
        assertEquals(listOf(0L, 60L, 120L, null, null, null, null), trend.activity.takeLast(7))
    }

    @Test
    fun streakStaysCurrentThroughTodayUntilTheNextDayWithoutListening() {
        val days = listOf(day(1, 60), day(2, 60))
        assertEquals(2, listeningStatsTrend(days, today).streak)
        assertEquals(0, listeningStatsTrend(days, today.plusDays(1)).streak)
        val empty = listeningStatsTrend(emptyList(), today)
        assertEquals(0L, empty.dailyAverage)
        assertEquals(0, empty.bestStreak)
        assertEquals(0, empty.activeDays)
        assertNull(empty.time.busiestDay)
    }

    @Test
    fun bestStreakAndPreviousMonthAreComputedAccurately() {
        val prevMonthDay = LocalDate.of(2026, 10, 10)
        val days = listOf(
            ListeningDay(prevMonthDay.toEpochDay(), 300L),
            ListeningDay(prevMonthDay.plusDays(1).toEpochDay(), 200L),
            ListeningDay(prevMonthDay.plusDays(2).toEpochDay(), 100L),
            ListeningDay(prevMonthDay.plusDays(3).toEpochDay(), 150L),
            day(0, 90L)
        )
        val trend = listeningStatsTrend(days, today)
        assertEquals(1, trend.streak)
        assertEquals(4, trend.bestStreak)
        assertEquals(5, trend.activeDays)
        assertEquals(750L, trend.previousMonth)
    }

    private fun day(ago: Long, duration: Long) = ListeningDay(today.minusDays(ago).toEpochDay(), duration)
}

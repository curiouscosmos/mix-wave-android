package org.videolan.vlc.gui.audio

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import java.text.NumberFormat
import org.videolan.vlc.R

internal class ListeningStatsDashboard(
    private val root: LinearLayout,
    private val duration: (Long) -> String,
    private val chartDuration: (Long) -> String,
    private val onOpenBookmarks: () -> Unit = {},
    private val onOpenClips: () -> Unit = {}
) {
    private val context = root.context
    private val primaryTextColor = context.getColor(R.color.stats_text)
    private val secondary = context.getColor(R.color.stats_secondary)
    private val accent = context.getColor(R.color.stats_accent)
    private val onAccent = context.getColor(R.color.stats_on_accent)
    private val surface = context.getColor(R.color.stats_surface)
    private val border = context.getColor(R.color.stats_border)
    private val tile = context.getColor(R.color.stats_tile)
    private var trend: ListeningStatsTrend? = null
    private var showingHeatmap = false

    private val content = column()
    private val summaryDuration = headline(38).apply { setTextColor(android.graphics.Color.WHITE) }
    private val summarySubtitle = label(13f).apply { setTextColor(0xE6FFFFFF.toInt()) }

    private val periodToday: Pair<TextView, TextView>
    private val periodWeek: Pair<TextView, TextView>
    private val periodMonth: Pair<TextView, TextView>
    private val periodYear: Pair<TextView, TextView>

    private val ring = ListeningStatsRing(context)
    private val heroDuration = headline(36).apply { gravity = Gravity.CENTER }
    private val dialCaption = label(13f).apply { gravity = Gravity.CENTER }

    private val weekTab: TextView
    private val heatmapTab: TextView
    private val weekBars = ListeningStatsChart(context, heatmap = false, chartDuration)
    private val calendar = ListeningStatsChart(context, heatmap = true, chartDuration).apply { isVisible = false }

    private val streakDays: List<TextView>
    private val streak: TextView
    private val bestStreakView: TextView
    private val milestone: TextView
    private val milestoneProgress: ProgressBar
    private val streakCue = label(13f)

    private val heroTracks: TextView
    private val heroDiscourses: TextView
    private val bookmarksTotal: TextView
    private val clipTotal: TextView
    private val downloaded: TextView

    private val busiest: TextView
    private val repeats: TextView
    private val topTrack: Pair<TextView, TextView>
    private val topDiscourse: Pair<TextView, TextView>
    private val legacyNote: TextView

    init {
        root.addView(content)

        // 1. All-Time Sunset Hero Banner
        val banner = FrameLayout(context).apply {
            background = rounded(accent, 22)
            clipToOutline = true
            addView(ListeningStatsSunset(context), FrameLayout.LayoutParams(-1, -1))
            addView(column().apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(20), dp(14), dp(72), dp(14))
                addView(label(15f).apply {
                    setText(R.string.listening_stats_overall)
                    setTextColor(0xE6FFFFFF.toInt())
                })
                addView(summaryDuration, LinearLayout.LayoutParams(-1, dp(52)))
                withTopMargin(summarySubtitle, 2)
            }, FrameLayout.LayoutParams(-1, -1))
        }
        content.withTopMargin(banner, 14, 144)

        // 2. Listening Time Breakdown (2x2 Period Grid: Today, This Week, This Month, This Year)
        val periodRow1 = row()
        content.withTopMargin(periodRow1, 14)
        periodToday = periodTile(periodRow1, 0, R.string.listening_stats_today)
        periodWeek = periodTile(periodRow1, 1, R.string.listening_stats_week)

        val periodRow2 = row()
        content.withTopMargin(periodRow2, 10)
        periodMonth = periodTile(periodRow2, 0, R.string.listening_stats_month)
        periodYear = periodTile(periodRow2, 1, R.string.listening_stats_year)

        // 3. Today's Focus Dial
        val dial = FrameLayout(context).apply {
            addView(ImageView(context).apply {
                setImageResource(R.drawable.discourse_card_wave)
                imageTintList = ColorStateList.valueOf(accent)
                alpha = .42f
                scaleType = ImageView.ScaleType.FIT_XY
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(-1, dp(84), Gravity.BOTTOM))
            addView(ring, FrameLayout.LayoutParams(-1, -1))
            addView(column().apply {
                gravity = Gravity.CENTER
                addView(icon(R.drawable.ic_search_headphones, 34))
                withTopMargin(value(15f).apply {
                    setText(R.string.listening_stats_today)
                    setTextColor(accent)
                    gravity = Gravity.CENTER
                }, 6)
                addView(heroDuration, LinearLayout.LayoutParams(-1, dp(52)))
                withTopMargin(dialCaption, 2)
            }, FrameLayout.LayoutParams(dp(210), -1, Gravity.CENTER))
        }
        content.withTopMargin(dial, 18, (context.resources.configuration.screenWidthDp * .58f).toInt().coerceIn(200, 270))

        // 4. Listening Activity Panel with inline Week / 14-Week Heatmap toggle
        val activityPanel = panel(R.string.stats_activity_heading, R.drawable.ic_sort_number)
        val toggleRow = row().apply {
            background = rounded(tile, 14)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        weekTab = segmentButton(R.string.stats_tab_week) { setCalendarVisible(false) }
        heatmapTab = segmentButton(R.string.stats_tab_heatmap) { setCalendarVisible(true) }
        toggleRow.addView(weekTab, LinearLayout.LayoutParams(0, dp(32), 1f))
        toggleRow.addView(heatmapTab, LinearLayout.LayoutParams(0, dp(32), 1f))
        activityPanel.withTopMargin(toggleRow, 12)
        activityPanel.withTopMargin(weekBars, 10, 160)
        activityPanel.withTopMargin(calendar, 10)
        updateActivityToggle()

        // 5. Listening Streak & Momentum Panel
        val streakPanel = panel(R.string.stats_streak_heading, R.drawable.ic_discourse_calendar)
        val days = row()
        streakPanel.withTopMargin(days, 14)
        streakDays = java.time.DayOfWeek.values().map { day ->
            val cell = column().apply { gravity = Gravity.CENTER }
            days.addView(cell, LinearLayout.LayoutParams(0, -2, 1f))
            val marker = value(18f).apply { gravity = Gravity.CENTER }
            cell.addView(marker, LinearLayout.LayoutParams(dp(29), dp(29)))
            cell.withTopMargin(label(12f).apply {
                gravity = Gravity.CENTER
                text = day.getDisplayName(java.time.format.TextStyle.SHORT, context.resources.configuration.locales[0])
            }, 4)
            marker
        }
        val milestones = row().apply {
            background = rounded(tile, 16)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        streakPanel.withTopMargin(milestones, 14)
        val currentCol = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        val bestCol = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        val nextCol = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        milestones.addView(currentCol, LinearLayout.LayoutParams(0, -2, 1f))
        milestones.addView(View(context).apply { setBackgroundColor(border) }, LinearLayout.LayoutParams(dp(1), dp(34)))
        milestones.addView(bestCol, LinearLayout.LayoutParams(0, -2, 1f))
        milestones.addView(View(context).apply { setBackgroundColor(border) }, LinearLayout.LayoutParams(dp(1), dp(34)))
        milestones.addView(nextCol, LinearLayout.LayoutParams(0, -2, 1f))
        streak = centeredMetric(currentCol, R.string.stats_current_streak, 18f)
        bestStreakView = centeredMetric(bestCol, R.string.stats_best_streak, 18f)
        milestone = centeredMetric(nextCol, R.string.stats_next_milestone, 18f)

        milestoneProgress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(accent)
            progressBackgroundTintList = ColorStateList.valueOf(tile)
        }
        streakPanel.withTopMargin(milestoneProgress, 10, 6)
        streakPanel.withTopMargin(streakCue, 8)

        // 6. Library Grid (Tracks, Discourses, Bookmarks, Clips, Downloads)
        val libraryRow1 = row()
        content.withTopMargin(libraryRow1, 14)
        heroTracks = tileMetric(libraryRow1, 0, R.string.stats_tracks_lifetime, R.drawable.ic_discourse_tracks)
        heroDiscourses = tileMetric(libraryRow1, 1, R.string.stats_discourses_lifetime, R.drawable.ic_player_discourse)

        val libraryRow2 = row()
        content.withTopMargin(libraryRow2, 10)
        bookmarksTotal = tileMetric(libraryRow2, 0, R.string.stats_bookmarks, R.drawable.ic_bookmark_marker, trailingIcon = true, onClick = onOpenBookmarks)
        clipTotal = tileMetric(libraryRow2, 1, R.string.listening_stats_clips, R.drawable.ic_player_clip, trailingIcon = true, onClick = onOpenClips)

        // 7. Personal Records Panel (Deduplicated)
        val records = panel(R.string.stats_highlights, R.drawable.ic_information)
        busiest = detail(records, R.drawable.ic_search_headphones, R.string.listening_stats_busiest_day).first
        repeats = detail(records, R.drawable.ic_repeat, R.string.stats_repeat_listening).first
        downloaded = detail(records, R.drawable.ic_discourse_download, R.string.listening_stats_downloads).first
        topTrack = detail(records, R.drawable.ic_player_play_solid, R.string.listening_stats_clip_track, rank = true)
        topDiscourse = detail(records, R.drawable.ic_discourse_tracks, R.string.listening_stats_clip_discourse, rank = true)
        legacyNote = label(12f).apply {
            setText(R.string.listening_stats_clip_legacy)
            isVisible = false
            records.withTopMargin(this, 6)
        }

        updateOverview()
    }

    fun bindTime(trend: ListeningStatsTrend, busiestText: String, streakText: String, bestStreakText: String) {
        this.trend = trend
        updateOverview()
        weekBars.bind(trend, calendarWeek = true)
        calendar.bind(trend)
        busiest.text = busiestText
        streak.text = streakText
        bestStreakView.text = bestStreakText
        val next = ((trend.streak / 7) + 1) * 7
        milestone.text = context.resources.getQuantityString(R.plurals.stats_streak_days, next, next)
        val progressInCycle = if (next > 0) ((trend.streak.toFloat() / next.toFloat()) * 100f).toInt().coerceIn(0, 100) else 0
        milestoneProgress.progress = progressInCycle
        streakCue.text = when {
            trend.time.today > 0L -> context.getString(R.string.stats_streak_safe)
            trend.streak > 0 -> context.getString(R.string.stats_streak_reminder, streakText)
            else -> context.getString(R.string.stats_streak_start)
        }
        streakDays.forEachIndexed { index, marker ->
            val active = trend.calendarWeek[index] > 0
            marker.text = if (active) "✓" else ""
            marker.setTextColor(onAccent)
            marker.background = rounded(if (active) accent else surface, 20, border)
            marker.contentDescription = context.getString(if (active) R.string.stats_listened_day else R.string.stats_empty_day)
        }
    }

    fun toggleCalendar() = setCalendarVisible(!showingHeatmap)

    private fun setCalendarVisible(visible: Boolean) {
        showingHeatmap = visible
        weekBars.isVisible = !visible
        calendar.isVisible = visible
        updateActivityToggle()
    }

    private fun updateActivityToggle() {
        styleSegment(weekTab, !showingHeatmap)
        styleSegment(heatmapTab, showingHeatmap)
    }

    private fun styleSegment(view: TextView, selected: Boolean) {
        view.background = if (selected) rounded(accent, 11) else null
        view.setTextColor(if (selected) onAccent else secondary)
        view.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
    }

    fun bindLibrary(counts: List<String>, repeatedTracks: Int) {
        heroTracks.text = counts[0]
        heroDiscourses.text = counts[1]
        repeats.text = context.resources.getQuantityString(R.plurals.stats_track_quantity, repeatedTracks, repeatedTracks)
    }

    fun bindBookmarks(count: String) {
        bookmarksTotal.text = count
    }

    fun bindClips(total: String, track: String, trackCount: String?, discourse: String, discourseCount: String?, legacy: Boolean) {
        clipTotal.text = total
        topTrack.first.text = track
        topTrack.second.isVisible = trackCount != null
        topTrack.second.text = trackCount
        topDiscourse.first.text = discourse
        topDiscourse.second.isVisible = discourseCount != null
        topDiscourse.second.text = discourseCount
        legacyNote.isVisible = legacy
    }

    fun bindDownloads(count: String) { downloaded.text = count }

    fun timeError(error: String) {
        heroDuration.text = error
        summaryDuration.text = error
        periodToday.first.text = error
        periodWeek.first.text = error
        periodMonth.first.text = error
        periodYear.first.text = error
        busiest.text = error
    }

    fun libraryError(error: String) {
        heroTracks.text = error
        heroDiscourses.text = error
        repeats.text = error
    }

    fun clipsError(error: String) = bindClips(error, error, null, error, null, false)

    private fun updateOverview() {
        val data = trend ?: return
        val totals = data.time

        summaryDuration.text = chartDuration(totals.overall)
        summaryDuration.contentDescription = duration(totals.overall)
        val activeDaysText = context.resources.getQuantityString(R.plurals.stats_active_days, data.activeDays, data.activeDays)
        summarySubtitle.text = context.getString(R.string.stats_hero_summary, activeDaysText, chartDuration(data.dailyAverage))

        // 2x2 Period Breakdown
        periodToday.first.text = chartDuration(totals.today)
        periodToday.first.contentDescription = duration(totals.today)
        setComparison(periodToday.second, totals.today, data.yesterday, R.string.stats_day_comparison)

        periodWeek.first.text = chartDuration(totals.week)
        periodWeek.first.contentDescription = duration(totals.week)
        setComparison(periodWeek.second, totals.week, data.previousWeek, R.string.stats_week_comparison)

        periodMonth.first.text = chartDuration(totals.month)
        periodMonth.first.contentDescription = duration(totals.month)
        setComparison(periodMonth.second, totals.month, data.previousMonth, R.string.stats_month_comparison)

        periodYear.first.text = chartDuration(totals.year)
        periodYear.first.contentDescription = duration(totals.year)
        periodYear.second.text = context.getString(R.string.stats_daily_avg_inline, chartDuration(data.dailyAverage))

        // Today Focus Dial (relative to daily average, falling back to personal best)
        heroDuration.text = chartDuration(totals.today)
        heroDuration.contentDescription = duration(totals.today)
        val target = data.dailyAverage.takeIf { it > 0L } ?: data.periodPeaks[0]
        ring.fraction = if (target > 0L) (totals.today.toDouble() / target).toFloat().coerceIn(0f, 1f) else 0f
        if (data.dailyAverage > 0L) {
            val pct = NumberFormat.getPercentInstance(context.resources.configuration.locales[0])
                .format((totals.today.toDouble() / data.dailyAverage).coerceAtLeast(0.0))
            dialCaption.text = context.getString(R.string.stats_today_vs_avg, pct)
        } else {
            dialCaption.setText(R.string.listening_stats_today)
        }
    }

    private fun setComparison(view: TextView, current: Long, previous: Long, @StringRes message: Int) {
        if (previous <= 0L) {
            view.setText(R.string.stats_comparison_unavailable)
            return
        }
        val delta = (current - previous).toDouble() / previous
        val percent = NumberFormat.getPercentInstance(context.resources.configuration.locales[0]).format(delta)
        val change = when {
            delta > 0 -> "↑ +$percent"
            delta < 0 -> "↓ $percent"
            else -> percent
        }
        val text = context.getString(message, change)
        val start = text.indexOf(change)
        view.text = SpannableString(text).apply {
            if (start >= 0 && delta != 0.0) {
                val dark = context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
                    android.content.res.Configuration.UI_MODE_NIGHT_YES
                val color = if (delta > 0) {
                    if (dark) 0xFF99E6A5.toInt() else 0xFF186B36.toInt()
                } else {
                    if (dark) 0xFFFF9B9B.toInt() else 0xFFB32635.toInt()
                }
                setSpan(ForegroundColorSpan(color), start, start + change.length, 0)
                setSpan(StyleSpan(Typeface.BOLD), start, start + change.length, 0)
            }
        }
    }

    private fun periodTile(parent: LinearLayout, index: Int, @StringRes title: Int): Pair<TextView, TextView> {
        val card = column().apply {
            background = rounded(surface, 18, border)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        parent.addView(card, weighted(index))
        card.addView(label(13f).apply { setText(title) })
        val amount = value(24f).apply {
            maxLines = 1
            setText(R.string.loading)
            setAutoSizeTextTypeUniformWithConfiguration(14, 24, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }
        card.withTopMargin(amount, 4, 34)
        val sub = label(12f).apply { maxLines = 2 }
        card.withTopMargin(sub, 2)
        return amount to sub
    }

    private fun segmentButton(@StringRes title: Int, onClick: () -> Unit) = TextView(context).apply {
        setText(title)
        textSize = 13f
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun headline(max: Int) = value(max.toFloat()).apply {
        maxLines = 1
        setText(R.string.loading)
        setAutoSizeTextTypeUniformWithConfiguration(14, max, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
    }

    private fun tileMetric(
        parent: LinearLayout,
        index: Int,
        @StringRes title: Int,
        @DrawableRes image: Int,
        trailingIcon: Boolean = false,
        onClick: (() -> Unit)? = null
    ): TextView {
        val tileView = row().apply {
            background = rounded(surface, 18, border)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            if (onClick != null) {
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
        }
        parent.addView(tileView, weighted(index))
        val metric = column()
        val imageView = icon(image, 40).apply {
            background = rounded(tile, 20)
            setPadding(dp(9), dp(9), dp(9), dp(9))
        }
        if (!trailingIcon) tileView.addView(imageView)
        tileView.addView(metric, LinearLayout.LayoutParams(0, -2, 1f).apply {
            if (!trailingIcon) marginStart = dp(9)
        })
        if (trailingIcon) {
            tileView.addView(imageView)
            metric.addView(value(14f).apply { setText(title) })
            return value(28f).apply { metric.withTopMargin(this, 4) }
        }
        return metric(metric, title, 28f)
    }

    private fun panel(
        @StringRes title: Int? = null, @DrawableRes image: Int? = null, wave: Boolean = false, top: Int = 14
    ): LinearLayout {
        val shape = rounded(surface, 19, border).apply {
            orientation = GradientDrawable.Orientation.TL_BR
            colors = intArrayOf(surface, context.getColor(R.color.stats_surface_end))
        }
        return column().apply {
            background = if (wave) LayerDrawable(arrayOf(shape, context.getDrawable(R.drawable.discourse_card_wave)!!.mutate().apply {
                setTint(accent)
                alpha = 105
            })).apply {
                setLayerHeight(1, dp(78))
                setLayerGravity(1, Gravity.BOTTOM or Gravity.FILL_HORIZONTAL)
            } else shape
            setPadding(dp(15), dp(13), dp(15), dp(13))
            clipToOutline = true
            content.withTopMargin(this, top)
            if (title != null) addView(row().apply {
                if (image != null) addView(icon(image, 34).apply {
                    background = rounded(tile, 18)
                    setPadding(dp(6), dp(6), dp(6), dp(6))
                }, LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(9) })
                addView(value(20f).apply {
                    setText(title)
                    ViewCompat.setAccessibilityHeading(this, true)
                }, LinearLayout.LayoutParams(0, -2, 1f))
            })
        }
    }

    private fun metric(parent: LinearLayout, @StringRes title: Int, size: Float, top: Int = 0): TextView =
        value(size).apply {
            parent.withTopMargin(this, top)
            parent.addView(label(13f).apply { setText(title) })
        }

    private fun centeredMetric(parent: LinearLayout, @StringRes title: Int, size: Float): TextView =
        value(size).apply {
            gravity = Gravity.CENTER
            parent.addView(this)
            parent.addView(label(12f).apply {
                gravity = Gravity.CENTER
                setText(title)
            })
        }

    private fun detail(
        parent: LinearLayout, @DrawableRes icon: Int, @StringRes title: Int, rank: Boolean = false
    ): Pair<TextView, TextView> {
        val line = row().apply {
            background = if (rank) rounded(tile, 13) else rounded(surface, 13, border)
            setPadding(dp(8), dp(7), dp(8), dp(7))
            addView(icon(icon, 38).apply {
                background = rounded(if (rank) surface else tile, if (rank) 20 else 12)
                setPadding(dp(9), dp(9), dp(9), dp(9))
            })
        }
        val col = column()
        line.addView(col, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(10) })
        val detail = if (rank) value(15f) else label(14f)
        val heading = (if (rank) label(13f) else value(14f)).apply { setText(title) }
        col.addView(if (rank) detail else heading)
        col.addView(if (rank) heading else detail)
        val badge = value(14f).apply {
            setTextColor(accent)
            background = rounded(surface, 20)
            setPadding(dp(9), dp(3), dp(9), dp(3))
            isVisible = false
        }
        if (rank) line.addView(badge)
        parent.withTopMargin(line, 8)
        return detail to badge
    }

    private fun icon(@DrawableRes id: Int, size: Int) = ImageView(context).apply {
        setImageResource(id)
        imageTintList = ColorStateList.valueOf(accent)
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun value(size: Float) = label(size).apply {
        setTextColor(primaryTextColor)
        setTypeface(typeface, Typeface.BOLD)
    }

    private fun label(size: Float) = TextView(context).apply {
        textSize = size
        setTextColor(secondary)
    }

    private fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density + .5f).toInt()
    private fun weighted(index: Int) = LinearLayout.LayoutParams(0, -2, 1f).apply {
        if (index == 1) marginStart = dp(8)
    }

    private fun rounded(color: Int, radius: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    private fun LinearLayout.withTopMargin(view: View, top: Int, height: Int = -2) {
        addView(view, LinearLayout.LayoutParams(-1, if (height < 0) height else dp(height)).apply { topMargin = dp(top) })
    }
}

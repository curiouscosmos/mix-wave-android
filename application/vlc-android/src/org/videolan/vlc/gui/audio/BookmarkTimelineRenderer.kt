package org.videolan.vlc.gui.audio

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.videolan.medialibrary.Tools
import org.videolan.vlc.R
import org.videolan.vlc.bookmarks.BookmarkStamp

/** Renders tappable timestamp + bookmark markers above the audio seekbar. */
object BookmarkTimelineRenderer {
    private val EMPTY_TAG = Any()

    private data class RenderKey(
        val durationMs: Long,
        val positions: List<Long>,
        val containerWidth: Int,
        val trackLeft: Int,
        val trackWidth: Int
    )

    fun render(
        container: FrameLayout,
        timeline: View,
        durationMs: Long,
        stamps: List<BookmarkStamp>,
        onSeek: (Long) -> Unit,
        onDelete: (Long) -> Unit
    ) {
        if (durationMs <= 0L || stamps.isEmpty()) {
            if (container.childCount > 0) container.removeAllViews()
            container.tag = if (durationMs > 0L) EMPTY_TAG else null
            container.visibility = View.GONE
            return
        }
        val sorted = stamps.sortedBy { it.positionMs }
        val containerWidth = container.width
        if (containerWidth <= 0) {
            container.visibility = View.VISIBLE
            container.post {
                if (container.isAttachedToWindow && container.width > 0) {
                    render(container, timeline, durationMs, stamps, onSeek, onDelete)
                }
            }
            return
        }

        val trackLeft = timeline.paddingLeft
        val trackWidth = (timeline.width - timeline.paddingLeft - timeline.paddingRight)
            .takeIf { it > 0 } ?: containerWidth
        val key = RenderKey(durationMs, sorted.map { it.positionMs }, containerWidth, trackLeft, trackWidth)
        if (container.tag == key && container.childCount == sorted.size && container.visibility == View.VISIBLE) {
            return
        }

        container.tag = key
        container.removeAllViews()
        container.visibility = View.VISIBLE

        val context = container.context
        val tint = themeColor(context, R.attr.player_icon_color, Color.WHITE)
        val density = context.resources.displayMetrics.density
        val iconSize = (20 * density).toInt()
        val horizontalPadding = (4 * density).toInt()
        val labelGap = 4f * density
        val unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        var lastLabelRight = Float.NEGATIVE_INFINITY

        sorted.forEach { stamp ->
            val label = TextView(context).apply {
                text = Tools.millisToString(stamp.positionMs)
                setTextColor(tint)
                textSize = 11f
                gravity = Gravity.CENTER
                includeFontPadding = false
                maxLines = 1
                isSingleLine = true
                ellipsize = null
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            val icon = ImageView(context).apply {
                setImageResource(R.drawable.ic_bookmark_marker)
                imageTintList = ColorStateList.valueOf(tint)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(iconSize, iconSize)
            }
            val marker = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(horizontalPadding, 0, horizontalPadding, 0)
                isClickable = true
                isFocusable = true
                contentDescription = context.getString(
                    R.string.bookmark_default_name,
                    Tools.millisToString(stamp.positionMs)
                )
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.START
                )
                addView(label)
                addView(icon)
                setOnClickListener { onSeek(stamp.positionMs) }
                setOnLongClickListener {
                    onDelete(stamp.positionMs)
                    true
                }
            }

            marker.measure(unspecified, unspecified)
            val markerWidth = marker.measuredWidth
            val fraction = (stamp.positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
            val centerX = trackLeft + fraction * trackWidth
            val x = (centerX - markerWidth / 2f).coerceIn(0f, (containerWidth - markerWidth).coerceAtLeast(0).toFloat())
            marker.translationX = x

            if (x < lastLabelRight + labelGap) {
                label.visibility = View.INVISIBLE
            } else {
                lastLabelRight = x + markerWidth
            }

            container.addView(marker)
        }
    }

    private fun themeColor(context: Context, attr: Int, fallback: Int): Int {
        val value = TypedValue()
        if (!context.theme.resolveAttribute(attr, value, true)) return fallback
        return if (value.resourceId != 0) context.getColor(value.resourceId) else value.data
    }
}

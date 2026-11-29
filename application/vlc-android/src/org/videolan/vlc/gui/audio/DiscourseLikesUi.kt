package org.videolan.vlc.gui.audio

import android.content.Context
import android.graphics.Color
import android.content.res.ColorStateList
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.videolan.vlc.R
import org.videolan.vlc.discourse.Discourse
import org.videolan.vlc.discourse.DiscourseAudio
import org.videolan.vlc.discourse.DiscourseLikesStore
import org.videolan.vlc.discourse.DiscourseRepository
import org.videolan.vlc.discourse.formatDiscourseLikes
import java.util.WeakHashMap

/** One binding path for catalogue cards, home rows and the detail header. */
internal class DiscourseLikesUi(private val context: Context, private val owner: LifecycleOwner) {
    private val repository = DiscourseRepository(context)
    private data class Binding(val target: DiscourseLikesStore.Target, val title: String, val count: Int, val card: Boolean)
    private val bindings = WeakHashMap<TextView, Binding>()

    init {
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                launch {
                    try {
                        repository.refreshLikes()
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        // A failed likes refresh must not block catalogue loading or erase saved likes.
                    }
                }
                repository.likes.collect { state ->
                    bindings.entries.toList().forEach { (view, binding) -> render(view, binding, state) }
                }
            }
        }
    }

    fun bind(root: View, id: String, audio: Boolean, title: String, count: Int = 0,
             discourse: Discourse? = null, audioItem: DiscourseAudio? = null) {
        val view = root.findViewById<TextView>(R.id.discourse_like)
        view.tag = null
        view.compoundDrawableTintList = null
        val binding = Binding(DiscourseLikesStore.Target(id, audio), title, count,
            root.findViewById<View>(R.id.discourse_catalogue_card) != null)
        bindings[view] = binding
        view.isVisible = true
        render(view, binding, repository.likes.value)
        view.setOnClickListener {
            owner.lifecycleScope.launch {
                try {
                    val currentCount = repository.likes.value.counts[binding.target] ?: binding.count
                    val result = if (audio) repository.toggleDiscourseAudioLike(id, currentCount, audioItem)
                    else repository.toggleDiscourseLike(id, currentCount, discourse)
                    if (result == DiscourseRepository.LikeToggleResult.FAILED) {
                        Toast.makeText(context, R.string.discourse_like_failed, Toast.LENGTH_LONG).show()
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    Toast.makeText(context, R.string.discourse_like_failed, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun unbind(root: View) {
        root.findViewById<TextView>(R.id.discourse_like)?.let {
            it.tag = null
            bindings.remove(it)
            it.setOnClickListener(null)
            it.isVisible = false
        }
    }

    private fun render(view: TextView, binding: Binding, state: DiscourseLikesStore.State) {
        val liked = state.liked(binding.target)
        val count = (state.counts[binding.target] ?: binding.count).coerceAtLeast(0)
        val color = when {
            binding.target.audio && !binding.card -> context.getColor(
                if (liked) R.color.track_card_accent else R.color.discourse_track_secondary
            )
            !liked && binding.card -> context.getColor(R.color.discourse_card_heart_outline)
            else -> Color.parseColor(if (liked) "#FF5269" else "#BEA8AA")
        }
        val drawable = DrawableCompat.wrap(
            AppCompatResources.getDrawable(
                context,
                if (liked) R.drawable.ic_header_media_favorite
                else if (binding.card) R.drawable.ic_discourse_heart else R.drawable.ic_header_media_favorite_outline
            )!!.mutate()
        )
        DrawableCompat.setTint(drawable, color)
        view.compoundDrawableTintList = ColorStateList.valueOf(color)
        val sizeDp = when {
            binding.card -> 22
            binding.target.audio && (view.parent as? View)?.findViewById<View>(R.id.discourse_track_image) != null -> 40
            binding.target.audio -> 32
            else -> 24
        }
        val size = (sizeDp * context.resources.displayMetrics.density).toInt()
        if (binding.target.audio && !binding.card) {
            view.compoundDrawableTintList = ColorStateList.valueOf(color)
            val padding = (8 * context.resources.displayMetrics.density).toInt()
            view.setPaddingRelative(padding, 0, padding, 0)
        }
        drawable.setBounds(0, 0, size, size)
        view.setCompoundDrawablesRelative(drawable, null, null, null)
        view.text = if (binding.target.audio && !binding.card) "" else formatDiscourseLikes(count)
        if (binding.target.audio) {
            val root = view.parent as? View
            val meta = root?.findViewById<TextView>(R.id.discourse_track_meta) ?: root?.findViewById<TextView>(R.id.subtitle)
            (meta?.tag as? TrackCardStats)?.let { meta.bindTrackStats(it.copy(likes = count)) }
        }
        view.setTextColor(color)
        view.isSelected = liked
        view.isEnabled = binding.target !in state.pending
        view.contentDescription = context.getString(
            if (liked) R.string.discourse_unlike_description else R.string.discourse_like_description,
            binding.title, count
        )
    }
}

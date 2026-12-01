package org.videolan.vlc.gui.audio

import android.annotation.SuppressLint
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.videolan.tools.HttpImageLoader
import org.videolan.vlc.R
import org.videolan.vlc.discourse.DiscourseCategory
import org.videolan.vlc.discourse.DiscourseRepository
import org.videolan.vlc.discourse.resolveDiscourseUrl
import org.videolan.vlc.gui.ContentActivity
import org.videolan.vlc.gui.helpers.UiTools
import org.videolan.vlc.gui.view.SwipeRefreshLayout

class CategoriesFragment : Fragment(R.layout.categories_fragment) {
    private var allCategories: List<DiscourseCategory> = emptyList()
    private val parallaxImages = ArrayList<Pair<View, ImageView>>()
    private val imageJobs = ArrayList<Job>()
    private var filterJob: Job? = null
    private val entranceInterpolator = DecelerateInterpolator()

    override fun onStart() {
        super.onStart()
        (activity as? ContentActivity)?.setTabLayoutVisibility(false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val swipe = view.findViewById<SwipeRefreshLayout>(R.id.categories_swipe)
        val scroll = view.findViewById<NestedScrollView>(R.id.categories_scroll)
        val list = view.findViewById<LinearLayout>(R.id.categories_list)
        val subtitle = view.findViewById<TextView>(R.id.categories_subtitle)
        val surprise = view.findViewById<View>(R.id.categories_surprise)
        val filter = view.findViewById<EditText>(R.id.categories_filter)
        val status = view.findViewById<TextView>(R.id.categories_status)
        val progress = view.findViewById<View>(R.id.categories_progress)
        val repository = DiscourseRepository(requireContext())
        val scope = viewLifecycleOwner.lifecycleScope
        val maxParallax = 10f * resources.displayMetrics.density

        fun updateParallax() {
            val viewportHeight = scroll.height
            if (viewportHeight <= 0) return
            val scrollY = scroll.scrollY
            val viewportBottom = scrollY + viewportHeight
            val viewportCenter = scrollY + viewportHeight / 2f
            for ((card, image) in parallaxImages) {
                val cardTop = card.top + (card.parent as? View)?.let {
                    if (it !== list) it.top else 0
                }.orZero()
                val cardBottom = cardTop + card.height
                if (cardBottom < scrollY || cardTop > viewportBottom) continue
                val cardCenter = cardTop + card.height / 2f
                val normalized = ((cardCenter - viewportCenter) / viewportHeight).coerceIn(-1f, 1f)
                image.translationY = -normalized * maxParallax
            }
        }

        scroll.setOnScrollChangeListener(NestedScrollView.OnScrollChangeListener { _, _, _, _, _ ->
            updateParallax()
        })

        fun renderCategories(query: String, animate: Boolean) {
            imageJobs.forEach { it.cancel() }
            imageJobs.clear()
            list.removeAllViews()
            parallaxImages.clear()
            val trimmed = query.trim()
            val filtered = if (trimmed.isEmpty()) allCategories
            else allCategories.filter { it.label.contains(trimmed, ignoreCase = true) }

            if (filtered.isEmpty()) {
                status.isVisible = true
                status.text = if (trimmed.isEmpty()) getString(R.string.categories_empty)
                else getString(R.string.categories_no_matches, trimmed)
                return
            }
            status.isVisible = false

            var animIndex = 0
            fun bindCard(card: View, category: DiscourseCategory, showBadge: Boolean = false) {
                card.clipToOutline = true
                card.findViewById<TextView>(R.id.category_label).text = category.label
                card.findViewById<View?>(R.id.category_featured_badge)?.isVisible = showBadge
                val image = card.findViewById<ImageView>(R.id.category_image)
                scope.loadCategoryArtwork(image, category.thumbnailUrl)?.let { imageJobs.add(it) }
                parallaxImages.add(card to image)
                attachPressFeedback(card)
                card.setOnClickListener {
                    CategoryDiscoursesActivity.open(requireContext(), category)
                }
                if (animate && animIndex < 8) {
                    val delay = animIndex * 35L
                    card.alpha = 0f
                    card.translationY = 18f * resources.displayMetrics.density
                    card.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .setStartDelay(delay)
                        .setDuration(260L)
                        .setInterpolator(entranceInterpolator)
                        .start()
                }
                animIndex++
            }

            fun addHeroRow(category: DiscourseCategory, featured: Boolean) {
                val hero = layoutInflater.inflate(R.layout.discourse_category_hero_card, list, false)
                bindCard(hero, category, showBadge = featured)
                list.addView(hero)
            }

            fun addPairRow(pair: List<DiscourseCategory>) {
                val row = LinearLayout(list.context)
                for (category in pair) {
                    val card = layoutInflater.inflate(R.layout.discourse_category_card, row, false)
                    bindCard(card, category)
                    row.addView(card)
                }
                if (row.childCount == 1) {
                    row.addView(Space(row.context), LinearLayout.LayoutParams(
                        row.getChildAt(0).layoutParams as LinearLayout.LayoutParams
                    ))
                }
                list.addView(row, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ))
            }

            if (trimmed.isNotEmpty() || filtered.size <= 2) {
                for (pair in filtered.chunked(2)) addPairRow(pair)
            } else {
                // Daily rotating featured topic at top, followed by bento rhythm (2 pairs + 1 wide banner)
                val featuredIndex = LocalDate.now().dayOfYear % filtered.size
                val featured = filtered[featuredIndex]
                addHeroRow(featured, featured = true)

                val remaining = filtered.filterIndexed { index, _ -> index != featuredIndex }
                var cursor = 0
                while (cursor < remaining.size) {
                    val pairEnd = (cursor + 4).coerceAtMost(remaining.size)
                    for (pair in remaining.subList(cursor, pairEnd).chunked(2)) addPairRow(pair)
                    cursor = pairEnd
                    if (cursor < remaining.size) {
                        addHeroRow(remaining[cursor], featured = false)
                        cursor++
                    }
                }
            }

            list.post { updateParallax() }
        }

        fun loadCategories(fromSwipe: Boolean = false) {
            status.setOnClickListener(null)
            status.isClickable = false
            status.isVisible = false
            if (!fromSwipe) progress.isVisible = allCategories.isEmpty()
            scope.launch {
                var emitted = false
                try {
                    repository.getDiscourseCategoriesSwr(forceRefresh = fromSwipe).collect { response ->
                        val categories = response.data
                        val animate = !fromSwipe && !emitted && allCategories.isEmpty()
                        emitted = true
                        progress.isVisible = false
                        allCategories = categories
                        subtitle.isVisible = categories.isNotEmpty()
                        if (categories.isNotEmpty()) {
                            subtitle.text = resources.getQuantityString(R.plurals.categories_topic_count, categories.size, categories.size)
                        }
                        surprise.isVisible = categories.size > 1
                        renderCategories(filter.text?.toString().orEmpty(), animate = animate)
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    if (allCategories.isEmpty()) {
                        status.text = getString(R.string.load_error_retry, getString(R.string.categories_load_failed), getString(R.string.retry))
                        status.isVisible = true
                        status.setOnClickListener { loadCategories() }
                    }
                } finally {
                    progress.isVisible = false
                    swipe.isRefreshing = false
                }
            }
        }

        surprise.setOnClickListener {
            val pick = allCategories.randomOrNull() ?: return@setOnClickListener
            CategoryDiscoursesActivity.open(requireContext(), pick)
        }

        filter.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (allCategories.isEmpty()) return
                filterJob?.cancel()
                val text = s?.toString().orEmpty()
                filterJob = scope.launch {
                    delay(150L)
                    renderCategories(text, animate = false)
                }
            }
        })

        swipe.setOnRefreshListener { loadCategories(fromSwipe = true) }
        loadCategories()
    }

    override fun onDestroyView() {
        filterJob?.cancel()
        filterJob = null
        imageJobs.forEach { it.cancel() }
        imageJobs.clear()
        parallaxImages.clear()
        super.onDestroyView()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachPressFeedback(card: View) {
        card.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(80L).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
            }
            false
        }
    }

    private fun Int?.orZero() = this ?: 0
}

internal fun CoroutineScope.loadCategoryArtwork(image: ImageView, thumbnail: String?): Job? {
    image.setImageDrawable(UiTools.getDefaultAudioDrawable(image.context))
    val url = resolveDiscourseUrl(thumbnail)
    image.tag = url
    if (url == null) return null
    return launch {
        val bitmap = HttpImageLoader.downloadBitmap(url)
        if (image.tag == url && bitmap != null) {
            image.alpha = 0f
            image.setImageBitmap(bitmap)
            image.animate().alpha(1f).setDuration(220L).start()
        }
    }
}

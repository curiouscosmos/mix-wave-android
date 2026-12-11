package org.videolan.vlc.discourse

import android.content.Context
import android.net.Uri
import org.videolan.medialibrary.MLServiceLocator
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import org.videolan.vlc.media.MediaUtils
import org.videolan.tools.AppScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import org.videolan.libvlc.interfaces.IMedia

private const val DISCOURSE_TAG_PREFIX = "osho_discourse:"
private const val DISCOURSE_TAG_SEPARATOR = "|"
private const val DISCOURSE_WEB_BASE_URL = "https://rajneeshdiscourse.com"
private val playbackAudioAdapter by lazy {
    Moshi.Builder().add(KotlinJsonAdapterFactory()).build().adapter(DiscourseAudio::class.java)
}

data class DiscoursePlaybackIds(val discourseId: String, val audioId: String)

internal fun discourseContinuation(audios: List<DiscourseAudio>, ids: DiscoursePlaybackIds): List<DiscourseAudio> {
    val tracks = audios.filter { it.discourseId == ids.discourseId }.distinctBy { it.id }
    val selected = tracks.indexOfFirst { it.id == ids.audioId }
    return if (selected < 0) emptyList() else tracks.drop(selected + 1)
}

internal fun discourseCheckpointDue(lastCheckpoint: Long, elapsedTime: Long) = elapsedTime - lastCheckpoint >= 30_000L

fun DiscourseAudio.toMediaWrapper(context: Context, startFromBeginning: Boolean = false,
                                  startAt: Long? = null): MediaWrapper = MLServiceLocator.getAbstractMediaWrapper(
    DiscourseDownloadStore(context).playbackUri(this) ?: Uri.EMPTY,
    0L,
    0f,
    durationSeconds?.times(1_000)?.toLong() ?: 0L,
    MediaWrapper.TYPE_AUDIO,
    null,
    title,
    0L,
    0L,
    "Osho",
    "Discourse",
    0L,
    discourseName,
    "Osho",
    0,
    0,
    resolveDiscourseUrl(discourseThumbnailUrl),
    -2,
    -2,
    trackNumber ?: 0,
    0,
    0L,
    0L,
    0L
).apply {
    time = startAt?.coerceAtLeast(0L) ?: DiscoursePlaybackStore(context).position(this@toMediaWrapper.id) ?: 0L
    if (startFromBeginning) {
        time = 0L
        addFlags(MediaWrapper.MEDIA_FROM_START)
    }
    tag = "$DISCOURSE_TAG_PREFIX${this@toMediaWrapper.discourseId}$DISCOURSE_TAG_SEPARATOR${this@toMediaWrapper.id}$DISCOURSE_TAG_SEPARATOR${playbackAudioAdapter.toJson(this@toMediaWrapper)}"
}

fun MediaWrapper.discoursePlaybackIds(): DiscoursePlaybackIds? {
    val value = tag?.removePrefix(DISCOURSE_TAG_PREFIX) ?: return null
    if (value == tag) return null
    val ids = value.split(DISCOURSE_TAG_SEPARATOR, limit = 3)
    return if (ids.size >= 2 && ids.take(2).all(String::isNotBlank)) DiscoursePlaybackIds(ids[0], ids[1]) else null
}

internal fun DiscoursePlaybackIds.webUrl() =
    "$DISCOURSE_WEB_BASE_URL/discourses/$discourseId/tracks/$audioId"

internal fun DiscourseAudio.webUrl() =
    "$DISCOURSE_WEB_BASE_URL/discourses/$discourseId/tracks/$id"

fun MediaWrapper.discourseShareUrl(): String? = discoursePlaybackIds()?.webUrl()

internal fun MediaWrapper.configureDiscourseInput(
    media: IMedia,
    isLocalFile: Boolean = false,
    isLocalProxy: Boolean = false,
    isMetered: Boolean = false
): List<String> {
    if (discoursePlaybackIds() == null) return emptyList()
    val options = mutableListOf<String>()
    // The native MPEG ES reader estimates VBR seek times, drifting away from timed captions.
    options += ":demux=avformat,any"
    if (isLocalProxy) {
        // Local proxy handles remote retries and time-based disk read-ahead, so keep LibVLC's
        // internal prefetch small (512 KiB instead of 16 MiB) to prevent over-buffering.
        options += ":network-caching=1500"
        options += ":prefetch-buffer-size=512"
        options += ":prefetch-read-size=65536"
    } else if (!isLocalFile) {
        options += if (isMetered) ":network-caching=6000" else ":network-caching=4000"
        options += ":http-reconnect"
        options += ":ipv4-timeout=8000"
        options += ":prefetch-buffer-size=4096"
        options += ":prefetch-read-size=65536"
    }
    options.forEach(media::addOption)
    return options
}

private val snapshotCache = androidx.collection.LruCache<String, DiscourseAudio>(32)

/** Full audio snapshot kept in the media tag. Used to seed favourites from the player. */
fun MediaWrapper.discourseAudioSnapshot(): DiscourseAudio? {
    val rawTag = tag ?: return null
    snapshotCache.get(rawTag)?.let { return it }
    val json = rawTag.split(DISCOURSE_TAG_SEPARATOR, limit = 3).getOrNull(2) ?: return null
    return runCatching { playbackAudioAdapter.fromJson(json) }.getOrNull()?.also {
        snapshotCache.put(rawTag, it)
    }
}

internal fun MediaWrapper.updateCaptionSnapshot(audio: DiscourseAudio) {
    val previous = discourseAudioSnapshot() ?: return
    if (previous.id != audio.id) return
    val updated = previous.copy(hasCc = audio.hasCc, ccPath = audio.ccPath)
    tag = "$DISCOURSE_TAG_PREFIX${updated.discourseId}$DISCOURSE_TAG_SEPARATOR${updated.id}$DISCOURSE_TAG_SEPARATOR${playbackAudioAdapter.toJson(updated)}"
}

internal fun MediaWrapper.updateOriginalAudioSnapshot(audio: DiscourseAudio) {
    val previous = discourseAudioSnapshot() ?: return
    if (previous.id != audio.id || previous.audioUrlOriginal == audio.audioUrlOriginal) return
    val updated = previous.copy(audioUrlOriginal = audio.audioUrlOriginal)
    tag = "$DISCOURSE_TAG_PREFIX${updated.discourseId}$DISCOURSE_TAG_SEPARATOR${updated.id}$DISCOURSE_TAG_SEPARATOR${playbackAudioAdapter.toJson(updated)}"
}

/**
 * Saved queues store downloaded tracks as local file URIs, so a rebuilt wrapper gets the file
 * name (the API UUID) as its title. Restore the metadata captured in the discourse tag.
 */
fun MediaWrapper.restoreDiscourseMetadata() {
    val audio = discourseAudioSnapshot() ?: return
    type = MediaWrapper.TYPE_AUDIO
    setTitle(audio.title)
    setDisplayTitle(audio.title)
    setArtist("Osho")
    setArtworkURL(resolveDiscourseUrl(audio.discourseThumbnailUrl))
    audio.durationSeconds?.takeIf { it.isFinite() && it > 0 }?.let { setLength((it * 1000).toLong()) }
}

internal fun MediaWrapper.recordDiscourseRecentlyPlayed(context: Context) {
    val ids = discoursePlaybackIds() ?: return
    val json = tag?.split(DISCOURSE_TAG_SEPARATOR, limit = 3)?.getOrNull(2) ?: return
    val audio = runCatching { playbackAudioAdapter.fromJson(json) }.getOrNull() ?: return
    if (audio.id == ids.audioId && audio.discourseId == ids.discourseId) {
        DiscourseRepository(context).recordRecentlyPlayed(audio)
    }
}

fun Context.playDiscourseAudio(audio: DiscourseAudio, startAt: Long? = null) {
    val context = applicationContext
    AppScope.launch {
        val media = withContext(Dispatchers.IO) {
            DiscoursePlaybackStore(context).register(listOf(audio))
            audio.toMediaWrapper(context, startAt = startAt)
        }
        MediaUtils.openMedia(context, media)
    }
}

fun Context.playDiscourseAudios(audios: List<DiscourseAudio>, position: Int = 0, startFromBeginning: Boolean = false) {
    val context = applicationContext
    AppScope.launch {
        val media = withContext(Dispatchers.IO) {
            DiscoursePlaybackStore(context).register(audios)
            audios.mapIndexed { index, audio -> audio.toMediaWrapper(context, startFromBeginning && index == position) }
        }
        MediaUtils.openList(context, media, position)
    }
}

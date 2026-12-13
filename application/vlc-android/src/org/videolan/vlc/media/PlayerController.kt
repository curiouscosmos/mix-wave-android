package org.videolan.vlc.media

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import android.widget.Toast
import androidx.annotation.MainThread
import androidx.core.net.toUri
import androidx.lifecycle.MutableLiveData
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.actor
import org.videolan.BuildConfig
import org.videolan.libvlc.FactoryManager
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.RendererItem
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.interfaces.IMediaFactory
import org.videolan.libvlc.interfaces.IMediaList
import org.videolan.libvlc.interfaces.IVLCVout
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import org.videolan.resources.VLCInstance
import org.videolan.resources.VLCOptions
import org.videolan.tools.KEY_EQUALIZER_ENABLED
import org.videolan.tools.*
import org.videolan.vlc.*
import org.videolan.vlc.discourse.restoreDiscourseMetadata
import org.videolan.vlc.gui.dialogs.VideoTracksDialog
import org.videolan.vlc.gui.dialogs.adapters.VlcTrack
import org.videolan.vlc.repository.EqualizerRepository
import org.videolan.vlc.repository.SlaveRepository
import kotlin.math.absoluteValue

class PlayerController(val context: Context) : IVLCVout.Callback, MediaPlayer.EventListener, CoroutineScope {
    override val coroutineContext = Dispatchers.Main.immediate + SupervisorJob()

    //    private val exceptionHandler by lazy(LazyThreadSafetyMode.NONE) { CoroutineExceptionHandler { _, _ -> onPlayerError() } }
    private val playerContext by lazy(LazyThreadSafetyMode.NONE) { newSingleThreadContext("vlc-player") }
    private val settings by lazy(LazyThreadSafetyMode.NONE) { Settings.getInstance(context) }
    val progress by lazy(LazyThreadSafetyMode.NONE) { MutableLiveData<Progress>().apply { value = Progress() } }
    val speed by lazy(LazyThreadSafetyMode.NONE) { MutableLiveData<Float>().apply { value = 1.0F } }
    val isBuffering by lazy(LazyThreadSafetyMode.NONE) { MutableLiveData(false) }
    val bufferedPercent by lazy(LazyThreadSafetyMode.NONE) { MutableLiveData(0) }
    private val mediaFactory by lazy(LazyThreadSafetyMode.NONE) { FactoryManager.getFactory(IMediaFactory.factoryId) as IMediaFactory }
    private val slaveRepository by lazy { SlaveRepository.getInstance(context) }

    private var currentEqualizer: MediaPlayer.Equalizer? = null
    private var audioBoostDb: Float = 0f
    @Volatile private var cachedVolume: Int = 100
    @Volatile private var cachedRate: Float = 1.0f
    private var cachedMediaUri: Uri? = null
    private var cachedMediaOptions: List<String> = emptyList()
    private var lastTimeRealtimeMs: Long = 0L
    private var lastBufferingPct: Float = -1f
    private var nativeBuffering: Boolean = false
    private var upstreamWaiting: Boolean = false
    private var clockStalled: Boolean = false
    private var stallDetectJob: Job? = null
    private val isStreamingInput: Boolean
        get() = cachedMediaUri?.scheme in listOf("http", "https")
    var mediaplayer = newMediaPlayer()
        private set
    var switchToVideo = false
    @Volatile private var eventGeneration = 0L
    internal val inputGeneration get() = eventGeneration
    private var outputRestore: Pair<Long, Boolean>? = null
    private var playbackWatchdog: Job? = null
    private var lastPlaybackProgress = 0L
    private var pauseRequestedAt = 0L
    private var recoveringInput = false
    private var reconnectFailed = false
    // Native playback state and the user's intent are separate: play() must survive
    // delayed Paused/Stopped events and player replacements.
    @Volatile private var playRequested = false
    val isPlayRequested: Boolean get() = playRequested
    internal val isPausePending get() = pauseRequestedAt != 0L && !playRequested
    private var sourceFallback: IMedia? = null
    private var sourceFallbackTimeout: Job? = null
    internal var preserveSpeedOnInput = false
        private set
    var seekable = false
    var pausable = false
    var previousMediaStats: IMedia.Stats? = null
        private set
    @Volatile var hasRenderer = false
        private set

    fun getVout(): IVLCVout? = mediaplayer.vlcVout

    fun canDoPassthrough() = mediaplayer.hasMedia() && !mediaplayer.isReleased && mediaplayer.canDoPassthrough()

    fun getMedia(): IMedia? = mediaplayer.media

    private fun refreshBufferingState() {
        val next = playRequested && (nativeBuffering || upstreamWaiting || clockStalled)
        if (isBuffering.value != next) isBuffering.value = next
    }

    private fun cancelClockStallTimer() {
        stallDetectJob?.cancel()
        stallDetectJob = null
    }

    private fun resetClockStallTimer() {
        cancelClockStallTimer()
        if (!playRequested || !isPlaying() || !isStreamingInput) return
        val generation = eventGeneration
        stallDetectJob = launch {
            delay(1_500L)
            if (generation == eventGeneration && playRequested && isPlaying() && isStreamingInput) {
                clockStalled = true
                refreshBufferingState()
            }
        }
    }

    fun setUpstreamWaiting(waiting: Boolean) {
        if (upstreamWaiting == waiting) return
        upstreamWaiting = waiting
        refreshBufferingState()
    }

    fun markSeekBuffering() {
        if (!playRequested || !isStreamingInput) return
        nativeBuffering = true
        refreshBufferingState()
        resetClockStallTimer()
    }

    private fun runOnPlayer(block: (MediaPlayer) -> Unit) {
        val player = mediaplayer
        val generation = eventGeneration
        launch(playerContext) {
            if (generation != eventGeneration || player !== mediaplayer || player.isReleased) return@launch
            try {
                block(player)
            } catch (_: IllegalStateException) {
            }
        }
    }

    fun play() {
        playRequested = true
        if (reconnectFailed) {
            recoverAudioPlayback(paused = false)
            return
        }
        pauseRequestedAt = 0L
        lastPlaybackProgress = SystemClock.elapsedRealtime()
        outputRestore = outputRestore?.let { it.first to false }
        if (!isPlaying() && isStreamingInput) {
            nativeBuffering = true
        }
        refreshBufferingState()
        if (!mediaplayer.isReleased) {
            watchPlayback()
            runOnPlayer { player ->
                if (player.hasMedia()) player.play()
            }
        }
    }

    fun pause(): Boolean {
        val canPauseNow = playRequested || isPlaying() || recoveringInput || isBuffering.value == true
        playRequested = false
        nativeBuffering = false
        clockStalled = false
        cancelClockStallTimer()
        refreshBufferingState()
        outputRestore = outputRestore?.let { it.first to true } ?: (getCurrentTime() to true)
        if (canPauseNow && !mediaplayer.isReleased && (pausable || !isPlaying())) {
            val wasPlaying = isPlaying()
            playbackState = PlaybackStateCompat.STATE_PAUSED
            pauseRequestedAt = SystemClock.elapsedRealtime()
            // Wake/restart watchdog immediately so a stalled HTTP read recovers in ~1.2s, not 30s.
            watchPlayback()
            runOnPlayer { player ->
                if (player.hasMedia()) player.pause()
            }
            if (!wasPlaying) {
                // Still opening/buffering: emit immediate paused event so UI & notification settle.
                onEvent(object : MediaPlayer.Event(MediaPlayer.Event.Paused) {})
            }
            return true
        }
        return false
    }

    fun stop() {
        playRequested = false
        nativeBuffering = false
        upstreamWaiting = false
        clockStalled = false
        cancelClockStallTimer()
        refreshBufferingState()
        bufferedPercent.value = 0
        clearSourceFallback()
        cancelPlaybackWatchdog()
        outputRestore = null
        cachedMediaUri = null
        cachedMediaOptions = emptyList()
        val old = mediaplayer
        eventGeneration++
        old.setEventListener(null)
        mediaplayer = newMediaPlayer()
        // Never call old.stop() synchronously on the Main Thread (blocks on hung HTTP inputs).
        launch(Dispatchers.IO) {
            try {
                if (!old.isReleased) {
                    if (old.hasMedia()) old.stop()
                    old.release()
                }
            } catch (_: Exception) {
            }
        }
        setPlaybackStopped()
    }

    private fun releaseMedia() = mediaplayer.media?.let {
        it.setEventListener(null)
        it.release()
    }

    private var mediaplayerEventListener: MediaPlayerEventListener? = null
    internal suspend fun startPlayback(
        media: IMedia,
        listener: MediaPlayerEventListener,
        time: Long,
        startPaused: Boolean = false,
        mediaUri: Uri? = null,
        mediaOptions: List<String> = emptyList()
    ) {
        clearSourceFallback()
        preserveSpeedOnInput = false
        eventGeneration++
        val generation = eventGeneration
        cancelPlaybackWatchdog()
        recoveringInput = false
        reconnectFailed = false
        lastBufferingPct = -1f
        playRequested = !startPaused
        cachedMediaUri = mediaUri ?: runCatching { media.uri }.getOrNull()
        cachedMediaOptions = mediaOptions
        val isStream = isStreamingInput
        nativeBuffering = !startPaused && isStream
        clockStalled = false
        cancelClockStallTimer()
        refreshBufferingState()
        if (!isStream) bufferedPercent.value = 0
        // Pause after the input starts instead of relying on LibVLC's start-paused option.
        // A restored media keeps that option forever, so an early play() while the input is
        // still opening would be overridden and playback would stay silent.
        outputRestore = if (startPaused) time to true else null
        mediaplayerEventListener = listener
        resetPlaybackState(time, media.duration)
        val targetPlayer = mediaplayer
        targetPlayer.setEventListener(null)
        val eqEnabled = Settings.getInstance(context).getBoolean(KEY_EQUALIZER_ENABLED, false)
        val loadedEq = if (eqEnabled) withContext(Dispatchers.IO) {
            EqualizerRepository.getInstance(context).getCurrentEqualizer(context).getEqualizer()
        } else null
        if (generation != eventGeneration || targetPlayer !== mediaplayer || targetPlayer.isReleased) return
        if (loadedEq != null) currentEqualizer = loadedEq
        withContext(playerContext) {
            if (generation != eventGeneration || targetPlayer !== mediaplayer || targetPlayer.isReleased) return@withContext
            targetPlayer.media = media.apply { if (hasRenderer) parse() }
            if (loadedEq != null || audioBoostDb > 0f) applyEffectiveEqualizer(targetPlayer)
            targetPlayer.setVideoTitleDisplay(MediaPlayer.Position.Disable, 0)
        }
        if (generation != eventGeneration || targetPlayer !== mediaplayer || targetPlayer.isReleased) return
        listenToPlayer()
        if (playRequested) watchPlayback()
        runOnPlayer { player ->
            player.play()
        }
    }

    /** Replace only the input: queue identity, callbacks and the user's playback intent survive. */
    internal suspend fun replaceAudioSource(
        media: IMedia,
        isCurrent: () -> Boolean,
        mediaUri: Uri? = null,
        mediaOptions: List<String> = emptyList()
    ): Boolean {
        val old = mediaplayer
        val generation = eventGeneration
        var replacement: MediaPlayer? = null
        var original: IMedia? = null
        try {
            currentCoroutineContext().ensureActive()
            if (old !== mediaplayer || generation != eventGeneration ||
                !isCurrent() || old.isReleased || hasRenderer || isVideoPlaying() || (!isPlaying() && !isPaused() && !playRequested)) return false
            val time = outputRestore?.first ?: interpolatedTime().coerceAtLeast(0L)
            val paused = outputRestore?.second ?: (!playRequested && (pauseRequestedAt != 0L || isPaused()))
            val volume = cachedVolume
            val rate = cachedRate
            val next = newMediaPlayer()
            replacement = next
            val previousUri = cachedMediaUri
            val previousOptions = cachedMediaOptions
            media.addOption(":no-start-paused")
            media.addOption(":start-time=${time / 1000.0}")
            withContext(playerContext) {
                next.media = media
                if (volume > 0) next.volume = volume
                next.rate = rate
            }
            if (old !== mediaplayer || generation != eventGeneration || !isCurrent()) return false
            original = withContext(Dispatchers.IO) {
                if (!old.isReleased) runCatching { old.media }.getOrNull() else null
            } ?: previousUri?.let { uri ->
                mediaFactory.getFromUri(VLCInstance.getInstance(context), uri).apply {
                    previousOptions.forEach(::addOption)
                }
            }
            clearSourceFallback()
            sourceFallback = original
            original = null
            eventGeneration++
            old.setEventListener(null)
            cancelPlaybackWatchdog()
            recoveringInput = false
            reconnectFailed = false
            cachedMediaUri = mediaUri ?: runCatching { media.uri }.getOrNull()
            cachedMediaOptions = mediaOptions
            mediaplayer = next
            replacement = null
            preserveSpeedOnInput = true
            outputRestore = time to paused
            nativeBuffering = !paused && isStreamingInput
            clockStalled = false
            cancelClockStallTimer()
            refreshBufferingState()
            listenToPlayer()
            // A stalled network input must not block the new local input or user controls.
            launch(Dispatchers.IO) {
                try { old.stop() } finally { old.release() }
            }
            sourceFallbackTimeout = launch {
                delay(15_000)
                if (sourceFallback != null) restoreSourceAfterFailure()
            }
            runOnPlayer { player ->
                try { player.play() } catch (_: IllegalStateException) { launch(Dispatchers.Main.immediate) { restoreSourceAfterFailure() } }
            }
            return true
        } finally {
            original?.release()
            replacement?.let {
                launch(Dispatchers.IO) {
                    try { it.stop() } finally { it.release() }
                }
            }
        }
    }

    private fun clearSourceFallback() {
        sourceFallbackTimeout?.cancel()
        sourceFallbackTimeout = null
        sourceFallback?.release()
        sourceFallback = null
    }

    private fun restoreSourceAfterFailure() {
        val original = sourceFallback ?: return
        sourceFallback = null
        sourceFallbackTimeout?.cancel()
        sourceFallbackTimeout = null
        val restore = outputRestore ?: (getCurrentTime() to (!playRequested && isPaused()))
        eventGeneration++
        val generation = eventGeneration
        val targetPlayer = mediaplayer
        targetPlayer.setEventListener(null)
        outputRestore = restore
        recoveringInput = true
        listenToPlayer()
        ErrorReporter.error("PlayerController", "Offline input failed; restoring the current stream")
        launch(playerContext) {
            try {
                if (generation != eventGeneration || targetPlayer !== mediaplayer || targetPlayer.isReleased) return@launch
                original.addOption(":no-start-paused")
                original.addOption(":start-time=${restore.first / 1000.0}")
                targetPlayer.media = original
                targetPlayer.play()
            } catch (_: IllegalStateException) {
                launch(Dispatchers.Main.immediate) {
                    if (generation == eventGeneration) {
                        reconnectFailed = true
                        isBuffering.value = false
                        onEvent(object : MediaPlayer.Event(MediaPlayer.Event.Paused) {})
                    }
                }
            } finally {
                original.release()
            }
        }
    }

    private fun listenToPlayer() {
        val generation = eventGeneration
        mediaplayer.setEventListener { event -> eventActor.trySend(generation to event) }
    }

    private fun resetPlaybackState(time: Long, duration: Long) {
        seekable = true
        pausable = true
        lastTime = time
        lastTimeRealtimeMs = SystemClock.elapsedRealtime()
        updateProgress(time, duration)
    }

    @MainThread
    fun restart() {
        playRequested = false
        nativeBuffering = false
        upstreamWaiting = false
        clockStalled = false
        cancelClockStallTimer()
        refreshBufferingState()
        bufferedPercent.value = 0
        cancelPlaybackWatchdog()
        outputRestore = null
        cachedMediaUri = null
        cachedMediaOptions = emptyList()
        val mp = mediaplayer
        val volume = cachedVolume
        mediaplayer = newMediaPlayer()
        if (volume > 100) {
            runOnPlayer { it.volume = volume }
        }
        release(mp)
    }

    fun setPosition(position: Float) {
        val newTime = (getLength() * position).toLong().coerceAtLeast(0L)
        outputRestore = outputRestore?.let { newTime to it.second }
        lastTime = newTime
        lastTimeRealtimeMs = SystemClock.elapsedRealtime()
        updateProgress(newTime = newTime)
        if (seekable && !mediaplayer.isReleased) {
            runOnPlayer { player ->
                if (player.hasMedia()) player.position = position
            }
        }
    }

    fun setTime(time: Long, fast: Boolean = false) {
        outputRestore = outputRestore?.let { time to it.second }
        lastTime = time
        lastTimeRealtimeMs = SystemClock.elapsedRealtime()
        updateProgress(newTime = time)
        if (seekable && !mediaplayer.isReleased) {
            runOnPlayer { player ->
                if (player.hasMedia()) player.setTime(time, fast)
            }
        }
    }

    fun isPlaying() = playbackState == PlaybackStateCompat.STATE_PLAYING

    fun isPaused() = playbackState == PlaybackStateCompat.STATE_PAUSED

    fun isVideoPlaying() = !mediaplayer.isReleased && mediaplayer.vlcVout.areViewsAttached()

    fun canSwitchToVideo() = getVideoTracksCount() > 0

    fun getVideoTracksCount() = if (!mediaplayer.isReleased && mediaplayer.hasMedia()) mediaplayer.getVideoTracksCount() else 0

    fun getVideoTracks(): Array<out VlcTrack> = if (!mediaplayer.isReleased && mediaplayer.hasMedia()) mediaplayer.getAllVideoTracks() else emptyArray()

    fun getVideoTrack():String = if (!mediaplayer.isReleased && mediaplayer.hasMedia()) mediaplayer.getSelectedVideoTrack()?.getId() ?: "-1" else "-1"

    fun getCurrentVideoTrack(): VlcTrack? = if (!mediaplayer.isReleased && mediaplayer.hasMedia()) mediaplayer.getSelectedVideoTrack() else null

    fun getAudioTracksCount() = if (!mediaplayer.isReleased && mediaplayer.hasMedia()) mediaplayer.getAudioTracksCount() else 0

    fun getAudioTracks(): Array<out VlcTrack>? = if (!mediaplayer.isReleased && mediaplayer.hasMedia()) mediaplayer.getAllAudioTracks() else emptyArray()

    fun getAudioTrack():String = if (!mediaplayer.isReleased && mediaplayer.hasMedia()) mediaplayer.getSelectedAudioTrack()?.getId() ?: "-1" else "-1"

    fun setVideoTrack(index: String) = !mediaplayer.isReleased && mediaplayer.hasMedia() && mediaplayer.setVideoTrack(index)

    fun setAudioTrack(index: String) = !mediaplayer.isReleased && mediaplayer.hasMedia() && mediaplayer.setAudioTrack(index)

    fun unselectTrackType(trackType: VideoTracksDialog.TrackType) {
        val vlcTrackType = when(trackType) {
            VideoTracksDialog.TrackType.VIDEO -> 1
            VideoTracksDialog.TrackType.AUDIO -> 0
            VideoTracksDialog.TrackType.SPU -> 2
        }
        if (!mediaplayer.isReleased && mediaplayer.hasMedia()) mediaplayer.unselectTrackType(vlcTrackType)
    }

    fun setAudioDigitalOutputEnabled(enabled: Boolean) = !mediaplayer.isReleased && mediaplayer.setAudioDigitalOutputEnabled(enabled)

    fun getAudioDelay() = if (mediaplayer.hasMedia() && !mediaplayer.isReleased) mediaplayer.audioDelay else 0L

    fun getSpuDelay() = if (mediaplayer.hasMedia() && !mediaplayer.isReleased) mediaplayer.spuDelay else 0L

    fun getRate() = if (playbackState != PlaybackStateCompat.STATE_STOPPED) cachedRate else 1.0f

    fun setSpuDelay(delay: Long) = !mediaplayer.isReleased && mediaplayer.hasMedia() && mediaplayer.setSpuDelay(delay)

    fun setVideoTrackEnabled(enabled: Boolean) = mediaplayer.setVideoTrackEnabled(enabled)

    fun addSubtitleTrack(path: String, select: Boolean) = mediaplayer.addSlave(IMedia.Slave.Type.Subtitle, path, select)

    fun addSubtitleTrack(uri: Uri, select: Boolean) = mediaplayer.addSlave(IMedia.Slave.Type.Subtitle, uri, select)

    fun getSpuTracks(): Array<out VlcTrack>? = if (!mediaplayer.isReleased && mediaplayer.hasMedia()) mediaplayer.getAllSpuTracks() else emptyArray()

    fun getSpuTrack() = if (!mediaplayer.isReleased && mediaplayer.hasMedia()) mediaplayer.getSelectedSpuTrack()?.getId() ?: "-1" else "-1"

    fun setSpuTrack(index: String) = !mediaplayer.isReleased && mediaplayer.hasMedia() && mediaplayer.setSpuTrack(index)

    fun getSpuTracksCount() = if (!mediaplayer.isReleased && mediaplayer.hasMedia()) mediaplayer.getSpuTracksCount() else 0

    fun setAudioDelay(delay: Long) = mediaplayer.setAudioDelay(delay)

    fun setEqualizer(equalizer: MediaPlayer.Equalizer?): Boolean {
        currentEqualizer = equalizer
        runOnPlayer { applyEffectiveEqualizer(it) }
        return true
    }

    fun setAudioBoostDb(boostDb: Float): Boolean {
        audioBoostDb = boostDb.coerceIn(0f, 20f)
        runOnPlayer { applyEffectiveEqualizer(it) }
        return true
    }

    private fun applyEffectiveEqualizer(target: MediaPlayer = mediaplayer): Boolean {
        if (target.isReleased) return false
        val base = currentEqualizer
        val boost = audioBoostDb
        if (base == null && boost <= 0f) return target.setEqualizer(null)
        val effective = MediaPlayer.Equalizer.create().apply {
            if (base != null) {
                setPreAmp((base.preAmp + boost).coerceIn(-20f, 20f))
                val bands = MediaPlayer.Equalizer.getBandCount()
                for (i in 0 until bands) setAmp(i, base.getAmp(i))
            } else {
                setPreAmp(boost.coerceIn(-20f, 20f))
            }
        }
        return target.setEqualizer(effective)
    }

    @MainThread
    fun setVideoScale(scale: Float) {
        mediaplayer.scale = scale
    }

    fun setVideoAspectRatio(aspect: String?) {
        mediaplayer.aspectRatio = aspect
    }

    fun setRenderer(renderer: RendererItem?) {
        if (!mediaplayer.isReleased) mediaplayer.setRenderer(renderer)
        hasRenderer = renderer !== null
    }

    fun release(player: MediaPlayer = mediaplayer) {
        if (player === mediaplayer) {
            clearSourceFallback()
            cancelPlaybackWatchdog()
            outputRestore = null
        }
        player.setEventListener(null)
        if (isVideoPlaying()) player.vlcVout.detachViews()
        releaseMedia()
        launch(Dispatchers.IO) {
            if (BuildConfig.DEBUG) { // Warn if player release is blocking
                try {
                    withTimeout(5000) { player.release() }
                } catch (exception: TimeoutCancellationException) {
                    launch { Toast.makeText(context, "media stop has timeouted!", Toast.LENGTH_LONG).show() }
                }
            } else player.release()
        }
        setPlaybackStopped()
    }

    fun setSlaves(media: IMedia, mw: MediaWrapper) = launch {
        if (mediaplayer.isReleased) return@launch
        val slaves = mw.slaves
        slaves?.let { it.forEach { slave -> media.addSlave(slave) } }
        media.release()
        slaveRepository.getSlaves(mw.location).forEach { slave ->
            if (!slaves.contains(slave)) mediaplayer.addSlave(slave.type, slave.uri.toUri(), false)
        }
        slaves?.let { slaveRepository.saveSlaves(mw) }
    }

    private fun newMediaPlayer() : MediaPlayer {
        return MediaPlayer(VLCInstance.getInstance(context)).apply {
            applyEffectiveEqualizer(this)
            setAudioDigitalOutputEnabled(VLCOptions.isAudioDigitalOutputEnabled(settings))
            VLCOptions.getAout(settings)?.let { setAudioOutput(it) }
            setRenderer(PlaybackService.renderer.value)
            this.vlcVout.addCallback(this@PlayerController)
        }
    }

    private fun cancelPlaybackWatchdog() {
        playbackWatchdog?.cancel()
        playbackWatchdog = null
        pauseRequestedAt = 0L
    }

    private fun watchPlayback() {
        playbackWatchdog?.cancel()
        lastPlaybackProgress = SystemClock.elapsedRealtime()
        val player = mediaplayer
        playbackWatchdog = launch {
            while (isActive && player === mediaplayer) {
                val now = SystemClock.elapsedRealtime()
                val paused = pauseRequestedAt != 0L
                val waitMs = if (paused) (1200L - (now - pauseRequestedAt)).coerceAtLeast(100L)
                else (25000L - (now - lastPlaybackProgress)).coerceAtLeast(1000L)
                delay(waitMs)
                val after = SystemClock.elapsedRealtime()
                val stillPaused = pauseRequestedAt != 0L
                val stalled = if (stillPaused) after - pauseRequestedAt >= 1200L
                    else (isPlaying() || recoveringInput || playRequested) && after - lastPlaybackProgress >= 25000L
                if (stalled && !hasRenderer && !isVideoPlaying()) {
                    recoverAudioPlayback(stillPaused)
                    return@launch
                }
            }
        }
    }

    /** A blocked native input can stop processing pause commands without emitting an error. */
    private fun recoverAudioPlayback(paused: Boolean) {
        val old = mediaplayer
        val uri = cachedMediaUri
        val options = cachedMediaOptions
        val restorePaused = paused && !playRequested
        val time = if (seekable) interpolatedTime() else 0L
        val volume = cachedVolume
        val rate = cachedRate
        cancelPlaybackWatchdog()
        eventGeneration++
        val generation = eventGeneration
        old.setEventListener(null)
        val next = newMediaPlayer()
        mediaplayer = next
        outputRestore = time to restorePaused
        recoveringInput = true
        reconnectFailed = false
        nativeBuffering = !restorePaused && uri?.scheme in listOf("http", "https")
        clockStalled = false
        cancelClockStallTimer()
        refreshBufferingState()
        listenToPlayer()
        ErrorReporter.error("PlayerController", "Main audio input stalled; reopening player (pause=$restorePaused)")
        if (restorePaused) onEvent(object : MediaPlayer.Event(MediaPlayer.Event.Paused) {})
        // Build replacement media and tear down the unresponsive native input completely off the Main Thread.
        launch(Dispatchers.IO) {
            val replacementMedia = try {
                if (uri != null) {
                    mediaFactory.getFromUri(VLCInstance.getInstance(context), uri).apply {
                        options.forEach(::addOption)
                    }
                } else if (!old.isReleased) {
                    runCatching { old.media }.getOrNull()
                } else null
            } catch (_: Exception) {
                null
            }
            launch(Dispatchers.IO) {
                try {
                    if (!old.isReleased) old.stop()
                } finally {
                    if (!old.isReleased) old.release()
                }
            }
            if (replacementMedia == null) {
                launch(Dispatchers.Main.immediate) {
                    if (generation == eventGeneration) {
                        reconnectFailed = false
                        isBuffering.value = false
                    }
                }
                return@launch
            }
            withContext(playerContext) {
                try {
                    if (generation != eventGeneration || next !== mediaplayer || next.isReleased) return@withContext
                    replacementMedia.addOption(":no-start-paused")
                    replacementMedia.addOption(":start-time=${time / 1000.0}")
                    next.media = replacementMedia
                    if (volume > 0) next.volume = volume
                    next.rate = rate
                    if (!restorePaused && playRequested) next.play()
                } finally {
                    replacementMedia.release()
                }
            }
            if (!restorePaused) {
                launch(Dispatchers.Main.immediate) {
                    if (generation == eventGeneration && playRequested) watchPlayback()
                }
            }
        }
    }

    override fun onSurfacesCreated(vlcVout: IVLCVout?) {}

    override fun onSurfacesDestroyed(vlcVout: IVLCVout?) {
        switchToVideo = false
    }

    fun getCurrentTime() = progress.value?.time ?: 0L

    /** Lock-free playback clock for captions and clip previews; never blocks the Main Thread on JNI. */
    fun interpolatedTime(): Long {
        val base = lastTime.coerceAtLeast(0L)
        if (!isPlaying() || isBuffering.value == true || lastTimeRealtimeMs == 0L) return base
        val elapsed = (SystemClock.elapsedRealtime() - lastTimeRealtimeMs).coerceIn(0L, 2_000L)
        val estimated = base + (elapsed * cachedRate).toLong()
        val length = getLength()
        return if (length > 0L) estimated.coerceIn(0L, length) else estimated
    }

    fun getLength() = progress.value?.length ?: 0L

    fun setRate(rate: Float, save: Boolean) {
        cachedRate = rate
        speed.postValue(rate)
        if (mediaplayer.isReleased) return
        runOnPlayer { it.rate = rate }
    }

    /**
     * Update current media meta and return true if player needs to be updated
     *
     * @param id of the Meta event received, -1 for none
     * @return true if UI needs to be updated
     */
    internal fun updateCurrentMeta(id: Int, mw: MediaWrapper?): Boolean {
        if (id == IMedia.Meta.Publisher) return false
        mw?.updateMeta(mediaplayer)
        mw?.restoreDiscourseMetadata()
        return id != IMedia.Meta.NowPlaying || mw?.nowPlaying !== null
    }

    /**
     * When changing current media, setPreviousStats is called to store statistics related to the
     * media. SetCurrentStats is called in the case where repeating is set to
     * PlaybackStateCompat.REPEAT_MODE_ONE, and the current media should not be released, as
     * it is still in use.
     */
    fun setCurrentStats() {
        val media = mediaplayer.media ?: return
        previousMediaStats = media.stats
    }

    fun setPreviousStats() {
        val media = mediaplayer.media ?: return
        previousMediaStats = media.stats
        media.release()
    }

    fun updateViewpoint(yaw: Float, pitch: Float, roll: Float, fov: Float, absolute: Boolean) = mediaplayer.updateViewpoint(yaw, pitch, roll, fov, absolute)

    fun navigate(where: Int) = mediaplayer.navigate(where)

    fun getChapters(title: Int): Array<out MediaPlayer.Chapter>? = if (!mediaplayer.isReleased) mediaplayer.getChapters(title) else emptyArray()

    fun getTitles(): Array<out MediaPlayer.Title>? = if (!mediaplayer.isReleased) mediaplayer.titles else emptyArray()

    fun getChapterIdx() = if (!mediaplayer.isReleased) mediaplayer.chapter else -1

    fun setChapterIdx(chapter: Int) {
        if (!mediaplayer.isReleased) mediaplayer.chapter = chapter
    }

    fun getTitleIdx() = if (!mediaplayer.isReleased) mediaplayer.title else -1

    fun setTitleIdx(title: Int) {
        if (!mediaplayer.isReleased)  mediaplayer.title = title
    }

    fun getVolume() = cachedVolume

    fun setVolume(volume: Int): Int {
        cachedVolume = volume
        if (mediaplayer.isReleased) return -1
        runOnPlayer { it.setVolume(volume) }
        return 0
    }

    suspend fun expand(): IMediaList? {
        return mediaplayer.media?.let {
            return withContext(playerContext) {
                mediaplayer.setEventListener(null)
                val items = it.subItems()
                it.release()
                listenToPlayer()
                items
            }
        }
    }

    private var lastTime = 0L
    var lastPosition = 0F
    @OptIn(ObsoleteCoroutinesApi::class)
    private val eventActor = actor<Pair<Long, MediaPlayer.Event>>(capacity = Channel.UNLIMITED, start = CoroutineStart.UNDISPATCHED) {
        for ((generation, event) in channel) {
            if (generation != eventGeneration) continue
            if (sourceFallback != null && (event.type == MediaPlayer.Event.EncounteredError ||
                    event.type == MediaPlayer.Event.EndReached || event.type == MediaPlayer.Event.Stopped)) {
                restoreSourceAfterFailure()
                continue
            }
            // A failed reconnect must retain the track and its position, rather than skip the queue.
            if (event.type == MediaPlayer.Event.EncounteredError && recoveringInput) {
                reconnectFailed = true
                onEvent(object : MediaPlayer.Event(MediaPlayer.Event.Paused) {})
                continue
            }
            if (event.type == MediaPlayer.Event.Stopped) {
                // A native stop must not leave the UI falsely playing. Keep the track and
                // position so play() can resume, and rebuild inputs that were recovering.
                if (BuildConfig.DEBUG) Log.d("PlayerController", "Native stop: state=$playbackState recovering=$recoveringInput playRequested=$playRequested")
                cancelPlaybackWatchdog()
                reconnectFailed = recoveringInput
                if (playbackState != PlaybackStateCompat.STATE_STOPPED)
                    playbackState = PlaybackStateCompat.STATE_PAUSED
            } else if (event.type == MediaPlayer.Event.EndReached || event.type == MediaPlayer.Event.EncounteredError) {
                cancelPlaybackWatchdog()
                outputRestore = null
            }
            when (event.type) {
                MediaPlayer.Event.Playing -> {
                    clearSourceFallback()
                    recoveringInput = false
                    reconnectFailed = false
                    if (lastBufferingPct < 0f || lastBufferingPct >= 100f) nativeBuffering = false
                    clockStalled = false
                    if (!playRequested) {
                        val restoreTime = outputRestore?.first ?: 0L
                        outputRestore = null
                        playbackState = PlaybackStateCompat.STATE_PAUSED
                        nativeBuffering = false
                        cancelClockStallTimer()
                        cancelPlaybackWatchdog()
                        refreshBufferingState()
                        runOnPlayer { player ->
                            if (player.hasMedia()) {
                                if (restoreTime > 0L && (player.time - restoreTime).absoluteValue > 500L) {
                                    player.setTime(restoreTime)
                                }
                                player.pause()
                            }
                        }
                        // Forward Playing to PlaylistManager so newMedia metadata & showAudioPlayer
                        // still initialize on restored paused tracks; pausePending suppresses playback side effects.
                        mediaplayerEventListener?.onEvent(event)
                        continue
                    }
                    playbackState = PlaybackStateCompat.STATE_PLAYING
                    lastTimeRealtimeMs = SystemClock.elapsedRealtime()
                    refreshBufferingState()
                    watchPlayback()
                    resetClockStallTimer()
                    outputRestore?.let { (time, paused) ->
                        outputRestore = null
                        if (time > 0L) {
                            runOnPlayer { player ->
                                if (player.hasMedia() && (player.time - time).absoluteValue > 500L) {
                                    player.setTime(time)
                                }
                            }
                        }
                        if (paused) pause()
                    }
                }
                MediaPlayer.Event.Paused -> {
                    cancelPlaybackWatchdog()
                    cancelClockStallTimer()
                    nativeBuffering = false
                    clockStalled = false
                    refreshBufferingState()
                    playbackState = PlaybackStateCompat.STATE_PAUSED
                }
                MediaPlayer.Event.Buffering -> {
                    val pct = event.buffering
                    if (pct > lastBufferingPct) {
                        lastPlaybackProgress = SystemClock.elapsedRealtime()
                    }
                    lastBufferingPct = pct
                    nativeBuffering = pct < 100f
                    if (pct >= 100f) {
                        clockStalled = false
                        lastTimeRealtimeMs = SystemClock.elapsedRealtime()
                        resetClockStallTimer()
                    }
                    refreshBufferingState()
                }
                MediaPlayer.Event.EncounteredError -> {
                    cancelClockStallTimer()
                    nativeBuffering = false
                    clockStalled = false
                    refreshBufferingState()
                    setPlaybackStopped()
                }
                MediaPlayer.Event.PausableChanged -> pausable = event.pausable
                MediaPlayer.Event.SeekableChanged -> seekable = event.seekable
                MediaPlayer.Event.LengthChanged -> updateProgress(newLength = event.lengthChanged)
                MediaPlayer.Event.TimeChanged -> {
                    val time = event.timeChanged
                    lastTime = time
                    lastTimeRealtimeMs = SystemClock.elapsedRealtime()
                    nativeBuffering = false
                    clockStalled = false
                    refreshBufferingState()
                    resetClockStallTimer()
                    if ((time - (progress.value?.time ?: 0L)).absoluteValue > 950L) {
                        lastPlaybackProgress = lastTimeRealtimeMs
                        updateProgress(newTime = time)
                    }
                }
                MediaPlayer.Event.PositionChanged -> {
                    lastPosition = event.positionChanged

                }
            }
            mediaplayerEventListener?.onEvent(event)
        }
    }

    @JvmOverloads
    fun updateProgress(newTime: Long = progress.value?.time ?: 0L, newLength: Long = progress.value?.length ?: 0L) {
        progress.value = progress.value?.apply { time = newTime; length = newLength }
    }

    override fun onEvent(event: MediaPlayer.Event?) {
        if (event != null) eventActor.trySend(eventGeneration to event)
    }

    private fun setPlaybackStopped() {
        playbackState = PlaybackStateCompat.STATE_STOPPED
        updateProgress(0L, 0L)
        lastTime = 0L
    }

    //    private fun onPlayerError() {
//        launch(UI) {
//            restart()
//            Toast.makeText(context, context.getString(R.string.feedback_player_crashed), Toast.LENGTH_LONG).show()
//        }
//    }
    companion object {
        @Volatile var playbackState = PlaybackStateCompat.STATE_NONE
            private set
    }
}

const val NO_LENGTH_PROGRESS_MAX = 1000
class Progress(var time: Long = 0L, var length: Long = 0L)

internal interface MediaPlayerEventListener {
    suspend fun onEvent(event: MediaPlayer.Event)
}

private fun Array<IMedia.Slave>?.contains(item: IMedia.Slave) : Boolean {
    if (this == null) return false
    for (slave in this) if (slave.uri == item.uri) return true
    return false
}

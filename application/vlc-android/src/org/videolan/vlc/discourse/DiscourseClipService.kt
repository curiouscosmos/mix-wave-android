package org.videolan.vlc.discourse

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.json.JSONObject
import org.videolan.tools.ErrorReporter
import org.videolan.vlc.R
import java.io.File
import java.util.UUID

internal data class ClipExportStatus(val message: Int, val percent: Int? = null, val running: Boolean = true)

/** One persisted export at a time; DownloadManager remains the owner of full-track downloads. */
class DiscourseClipService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var finished = false
    private val preferences by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val wakeLock by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:clip-export")
            .apply { setReferenceCounted(false) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.clip_export_title), NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == CANCEL) {
            job?.cancel()
            if (job == null) finish()
            return START_NOT_STICKY
        }
        val notification = notification(getString(R.string.clip_preparing)).build()
        mutableStatus.value = ClipExportStatus(R.string.clip_preparing)
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(NOTIFICATION, notification)
        if (job == null) {
            finished = false
            job = scope.launch {
                var processing = false
                var video = false
                try {
                    cleanupOutput()
                    val request = JSONObject(preferences.getString(REQUEST, null) ?: return@launch)
                    val audio = audioAdapter.fromJson(request.getString("audio")) ?: error("Missing audio")
                    val range = ClipRange(request.getLong("start"), request.getLong("end"))
                    val options = ClipExportOptions.fromJson(request.optJSONObject("options"))
                    options.exportFolderUri?.let { ClipExportFolder.directory(this@DiscourseClipService, it) }
                    video = options.output == ClipOutput.VIDEO
                    processing = options.processed
                    if (video) {
                        require(!options.visualUri.isNullOrBlank())
                        contentResolver.openAssetFileDescriptor(Uri.parse(options.visualUri), "r")?.use { }
                            ?: error("Selected visual is inaccessible")
                    }
                    require(range.startMs >= 0 && range.endMs - range.startMs >= 1_000)
                    val downloads = DiscourseDownloadStore(this@DiscourseClipService)
                    val useOriginal = options.useOriginal && audio.hasOriginalAudio
                    if (processing) check(downloads.verifiedFile(audio, useOriginal) != null) { "Offline discourse is no longer available" }
                    check(downloads.download(audio, useOriginal)) { "Cannot download source" }
                    var source = downloads.verifiedFile(audio, useOriginal)
                    var lastPercent: Int? = Int.MIN_VALUE
                    while (source == null) {
                        ensureActive()
                        downloads.refresh(listOf(audio), useOriginal)
                        val progress = downloads.progress(audio, useOriginal)
                        check(progress.state != DiscourseDownloadState.FAILED) { "Source download failed" }
                        if (progress.percent != lastPercent) {
                            lastPercent = progress.percent
                            mutableStatus.value = ClipExportStatus(R.string.clip_downloading_source, progress.percent)
                            notifications.notify(NOTIFICATION, notification(getString(R.string.clip_downloading_source), progress.percent).build())
                        }
                        delay(if (progress.percent == null) 2_500L else 1_000L)
                        source = downloads.verifiedFile(audio, useOriginal)
                    }
                    wakeLock.acquire(10 * 60 * 1_000L)
                    val temporary = File(cacheDir, "discourse-clip-export.tmp")
                    val message = if (video) R.string.clip_video_processing else if (processing) R.string.clip_processing else R.string.clip_cutting
                    val onProgress: (Int) -> Unit = { percent ->
                        wakeLock.acquire(10 * 60 * 1_000L)
                        mutableStatus.value = ClipExportStatus(message, percent)
                        notifications.notify(NOTIFICATION, notification(getString(message), percent).build())
                    }
                    val mime = if (video) {
                        val prepared = File(cacheDir, "discourse-clip-audio.tmp")
                        ProcessedClipExporter.export(this@DiscourseClipService, source, range, options, prepared) { onProgress(it / 3) }
                        ClipVideoExporter.export(this@DiscourseClipService, Uri.parse(options.visualUri), prepared, temporary, options.videoRatio) {
                            onProgress(33 + it * 66 / 100)
                        }
                    } else if (processing) ProcessedClipExporter.export(this@DiscourseClipService, source, range, options, temporary, onProgress)
                        else DiscourseClipExporter.export(source, range, temporary, onProgress)
                    ensureActive()
                    val baseName = clipBaseName(audio.title, range)
                    val folderName = clipDiscourseFolderName(audio.discourseName)
                    val directory = options.exportFolderUri?.let {
                        ClipExportFolder.discourseDirectory(ClipExportFolder.directory(this@DiscourseClipService, it), folderName)
                    }
                    val uri = publish(temporary, "$baseName.${clipExtension(mime)}", mime, directory, folderName)
                    val captionsSaved = options.captionPath?.let { exportCaptions(it, range, baseName, directory, folderName) } ?: false
                    val savedMessage = if (options.captionPath != null && !captionsSaved)
                        R.string.clip_saved_no_captions else R.string.clip_saved
                    val open = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    val completed = NotificationCompat.Builder(this@DiscourseClipService, CHANNEL)
                        .setSmallIcon(R.drawable.ic_player_clip).setContentTitle(getString(savedMessage))
                        .setContentText(audio.title).setAutoCancel(true)
                        .setContentIntent(PendingIntent.getActivity(this@DiscourseClipService, 0, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
                        .build()
                    notifications.notify(RESULT_NOTIFICATION, completed)
                    mutableStatus.value = ClipExportStatus(savedMessage, running = false)
                    mutableResults.tryEmit(savedMessage)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    reportFailure(error, processing, video)
                } catch (error: LinkageError) {
                    reportFailure(error, processing, video)
                } finally {
                    if (wakeLock.isHeld) wakeLock.release()
                    cleanupOutput()
                    File(cacheDir, "discourse-clip-export.tmp").delete()
                    File(cacheDir, "discourse-clip-audio.tmp").delete()
                    File(cacheDir, "discourse-clip-captions.tmp").delete()
                    finish()
                }
            }
        }
        return START_STICKY
    }

    private fun reportFailure(error: Throwable, processing: Boolean, video: Boolean) {
        ErrorReporter.error("DiscourseClip", "Clip export failed", error)
        val message = if (error is ClipExportFolderUnavailable) R.string.clip_export_folder_unavailable else if (video) R.string.clip_visual_failed else if (processing) {
            if (error is UnsupportedClipFormat) R.string.clip_processing_unsupported else R.string.clip_processing_failed
        } else if (error is UnsupportedClipFormat) R.string.clip_unsupported else R.string.clip_failed
        mutableStatus.value = ClipExportStatus(message, running = false)
        mutableResults.tryEmit(message)
        notifications.notify(RESULT_NOTIFICATION, NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_player_clip).setContentTitle(getString(message))
            .setContentText(getString(R.string.clip_retry)).setAutoCancel(true).build())
    }

    private fun notification(message: String, percent: Int? = null): NotificationCompat.Builder {
        val cancel = PendingIntent.getService(this, 0, Intent(this, DiscourseClipService::class.java).setAction(CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_player_clip)
            .setContentTitle(getString(R.string.clip_export_title)).setContentText(message)
            .setOngoing(true).setOnlyAlertOnce(true).setProgress(100, percent ?: 0, percent == null)
            .addAction(0, getString(android.R.string.cancel), cancel)
    }

    private fun clipBaseName(title: String, range: ClipRange): String {
        val safeTitle = title.replace(Regex("[\\p{Cntrl}/\\\\:*?\"<>|]"), "_").take(80).ifBlank { "Discourse" }
        return "${safeTitle}_${clipTimestamp(range.startMs).replace(':', '-')}-${clipTimestamp(range.endMs).replace(':', '-')}_${UUID.randomUUID().toString().take(8)}"
    }

    private fun clipExtension(mime: String) = if (mime == "video/mp4") "mp4" else if (mime == "audio/mpeg") "mp3" else "m4a"

    private suspend fun exportCaptions(path: String, range: ClipRange, baseName: String, directory: DocumentFile?, folderName: String): Boolean {
        val cues = try {
            DiscourseCaptions(this).load(path)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        }
        val trimmed = clipCaptions(cues, range)
        if (trimmed.isEmpty()) return false
        val captionTemp = File(cacheDir, "discourse-clip-captions.tmp")
        return try {
            captionTemp.writeText(formatSrt(trimmed), Charsets.UTF_8)
            publish(captionTemp, "$baseName.srt", "application/x-subrip", directory, folderName)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        } finally {
            captionTemp.delete()
        }
    }

    private suspend fun publish(source: File, name: String, mime: String, directory: DocumentFile?, folderName: String): Uri {
        val uri: Uri
        if (directory != null) {
            val document = directory.createFile(mime, name) ?: throw ClipExportFolderUnavailable()
            uri = document.uri
            if (!preferences.edit().putString(OUTPUT_URI, uri.toString()).commit()) {
                document.delete()
                error("Cannot persist output")
            }
            contentResolver.openOutputStream(uri, "w")?.use { output ->
                source.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        kotlin.coroutines.coroutineContext.ensureActive()
                        val size = input.read(buffer)
                        if (size < 0) break
                        output.write(buffer, 0, size)
                    }
                }
            } ?: throw ClipExportFolderUnavailable()
        } else if (Build.VERSION.SDK_INT >= 29) {
            uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Rajneesh Discourse/$folderName")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }) ?: error("Cannot create clip")
            if (!preferences.edit().putString(OUTPUT_URI, uri.toString()).commit()) {
                contentResolver.delete(uri, null, null)
                error("Cannot persist output")
            }
            contentResolver.openOutputStream(uri)?.use { output ->
                source.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        kotlin.coroutines.coroutineContext.ensureActive()
                        val size = input.read(buffer)
                        if (size < 0) break
                        output.write(buffer, 0, size)
                    }
                }
            } ?: error("Cannot write clip")
            check(contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
        } else {
            val directory = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Rajneesh Discourse/$folderName")
            check(directory.isDirectory || directory.mkdirs())
            val file = File(directory, name)
            val partial = File(directory, "$name.partial")
            check(preferences.edit().putString(OUTPUT_FILE, partial.path).commit()) { "Cannot persist output" }
            source.inputStream().use { input -> partial.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    kotlin.coroutines.coroutineContext.ensureActive()
                    val size = input.read(buffer)
                    if (size < 0) break
                    output.write(buffer, 0, size)
                }
            } }
            check(partial.renameTo(file))
            android.media.MediaScannerConnection.scanFile(this, arrayOf(file.path), arrayOf(mime), null)
            uri = FileProvider.getUriForFile(this, "$packageName.provider", file)
        }
        check(preferences.edit().remove(OUTPUT_URI).remove(OUTPUT_FILE).commit()) { "Cannot finalize output" }
        return uri
    }

    private fun cleanupOutput() {
        preferences.getString(OUTPUT_URI, null)?.let { runCatching {
            val uri = Uri.parse(it)
            if (android.provider.DocumentsContract.isDocumentUri(this, uri))
                android.provider.DocumentsContract.deleteDocument(contentResolver, uri)
            else contentResolver.delete(uri, null, null)
        } }
        preferences.getString(OUTPUT_FILE, null)?.let { File(it).delete() }
        preferences.edit().remove(OUTPUT_URI).remove(OUTPUT_FILE).commit()
    }

    private fun finish() = synchronized(Companion) {
        if (!finished) {
            finished = true
            if (mutableStatus.value?.running == true) mutableStatus.value = null
            preferences.edit().remove(REQUEST).commit()
            job = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        job?.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val PREFS = "discourse_clip_export"
        private const val REQUEST = "request"
        private const val OUTPUT_URI = "output_uri"
        private const val OUTPUT_FILE = "output_file"
        private const val CHANNEL = "discourse_clips"
        private const val NOTIFICATION = 1041
        private const val RESULT_NOTIFICATION = 1042
        private const val CANCEL = "cancel_clip_export"
        internal val audioAdapter by lazy { Moshi.Builder().add(KotlinJsonAdapterFactory()).build().adapter(DiscourseAudio::class.java) }
        private val mutableStatus = MutableStateFlow<ClipExportStatus?>(null)
        internal val status = mutableStatus.asStateFlow()
        private val mutableResults = MutableSharedFlow<Int>(extraBufferCapacity = 1)
        internal val results = mutableResults.asSharedFlow()

        internal fun cancel(context: Context) {
            context.startService(Intent(context, DiscourseClipService::class.java).setAction(CANCEL))
        }

        /** Returns false if another export is already active. */
        @Synchronized
        internal fun start(context: Context, audio: DiscourseAudio, range: ClipRange, options: ClipExportOptions = ClipExportOptions()): Boolean {
            val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (preferences.contains(REQUEST)) {
                // Also wakes a persisted request after an interrupted process restart.
                ContextCompat.startForegroundService(context, Intent(context, DiscourseClipService::class.java))
                return false
            }
            check(preferences.edit().putString(REQUEST, JSONObject().apply {
                put("audio", audioAdapter.toJson(audio)); put("start", range.startMs); put("end", range.endMs)
                put("options", options.toJson())
            }.toString()).commit())
            try {
                mutableStatus.value = ClipExportStatus(R.string.clip_preparing)
                ContextCompat.startForegroundService(context, Intent(context, DiscourseClipService::class.java))
            } catch (error: Exception) {
                mutableStatus.value = null
                preferences.edit().remove(REQUEST).commit()
                throw error
            }
            return true
        }
    }
}

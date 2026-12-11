package org.videolan.vlc.discourse

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.videolan.tools.ErrorReporter
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.util.BitSet
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext

internal data class HttpByteRange(val start: Long, val end: Long) {
    val length: Long get() = end - start + 1L
}

internal fun parseHttpRange(rangeHeader: String?, contentLength: Long): HttpByteRange? {
    if (contentLength <= 0L) return null
    val raw = rangeHeader?.trim() ?: return null
    if (!raw.startsWith("bytes=", ignoreCase = true)) return null
    val spec = raw.substring(6).substringBefore(',').trim()
    val dash = spec.indexOf('-')
    if (dash < 0) return null
    val startPart = spec.substring(0, dash).trim()
    val endPart = spec.substring(dash + 1).trim()
    return if (startPart.isEmpty()) {
        val suffix = endPart.toLongOrNull()?.takeIf { it > 0L } ?: return null
        val start = (contentLength - suffix).coerceAtLeast(0L)
        HttpByteRange(start, contentLength - 1L)
    } else {
        val start = startPart.toLongOrNull()?.takeIf { it >= 0L && it < contentLength } ?: return null
        val end = if (endPart.isEmpty()) contentLength - 1L
        else endPart.toLongOrNull()?.coerceAtMost(contentLength - 1L) ?: return null
        if (end < start) null else HttpByteRange(start, end)
    }
}

internal fun parseContentRangeTotal(header: String?): Long? {
    val value = header?.trim() ?: return null
    val slash = value.lastIndexOf('/')
    if (slash < 0) return null
    val totalStr = value.substring(slash + 1).trim()
    if (totalStr == "*") return null
    return totalStr.toLongOrNull()?.takeIf { it > 0L }
}

internal fun contiguousBufferedBytes(chunks: BitSet, fromByte: Long, contentLength: Long, chunkSize: Int): Long {
    if (contentLength <= 0L || chunkSize <= 0) return 0L
    val clampedFrom = fromByte.coerceIn(0L, contentLength)
    val startChunk = (clampedFrom / chunkSize).toInt()
    val totalChunks = ((contentLength + chunkSize - 1L) / chunkSize).toInt()
    var idx = startChunk
    while (idx < totalChunks && chunks.get(idx)) idx++
    if (idx == startChunk) return clampedFrom
    return (idx.toLong() * chunkSize).coerceAtMost(contentLength)
}

internal fun contiguousBufferedPercent(chunks: BitSet, fromByte: Long, contentLength: Long, chunkSize: Int): Int {
    if (contentLength <= 0L) return 0
    val endByte = contiguousBufferedBytes(chunks, fromByte, contentLength, chunkSize)
    return ((endByte * 100L) / contentLength).toInt().coerceIn(0, 100)
}

private const val READ_AHEAD_PLAYING_SECONDS = 300L
private const val READ_AHEAD_PAUSED_SECONDS = 120L
private const val MIN_READ_AHEAD_BYTES = 512L * 1024
private const val MAX_READ_AHEAD_BYTES = 8L * 1024 * 1024
private const val DEFAULT_FALLBACK_READ_AHEAD_PLAYING_BYTES = 2L * 1024 * 1024
private const val DEFAULT_FALLBACK_READ_AHEAD_PAUSED_BYTES = 1L * 1024 * 1024

internal fun computeReadAheadBytes(contentLength: Long, durationMs: Long, playing: Boolean): Long {
    val fallback = if (playing) DEFAULT_FALLBACK_READ_AHEAD_PLAYING_BYTES else DEFAULT_FALLBACK_READ_AHEAD_PAUSED_BYTES
    if (contentLength <= 0L || durationMs < 1_000L) return fallback
    val targetSeconds = if (playing) READ_AHEAD_PLAYING_SECONDS else READ_AHEAD_PAUSED_SECONDS
    val durationSeconds = durationMs / 1_000.0
    val desired = ((targetSeconds / durationSeconds) * contentLength).toLong()
    return desired.coerceIn(MIN_READ_AHEAD_BYTES, MAX_READ_AHEAD_BYTES)
}

/**
 * In-process localhost HTTP range proxy with chunked LRU disk caching and proactive read-ahead.
 * Keeps LibVLC reading from 127.0.0.1 while OkHttp handles slow/flaky networks with retries and
 * buffers minutes of discourse audio ahead on disk (separate from permanent offline downloads).
 */
class DiscourseStreamCache internal constructor(
    private val cacheDir: File,
    private val maxCacheBytes: Long = DEFAULT_MAX_CACHE_BYTES,
    private val chunkSize: Int = DEFAULT_CHUNK_SIZE,
    private val client: OkHttpClient = defaultStreamHttpClient()
) : Closeable {

    constructor(context: Context) : this(
        cacheDir = File(context.applicationContext.cacheDir, CACHE_DIR_NAME)
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionToken = UUID.randomUUID().toString().replace("-", "")
    private val urlByHash = ConcurrentHashMap<String, String>()
    private val entries = ConcurrentHashMap<String, CacheEntry>()
    private val serverLock = Any()
    private val prefetchLock = Any()
    private val evictionLock = Any()

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var port: Int = -1
    @Volatile private var closed = false
    private var executor: ExecutorService? = null

    @Volatile private var activeHash: String? = null
    @Volatile private var activeByteOffset: Long = 0L
    @Volatile private var activeDurationMs: Long = 0L
    @Volatile private var hasPlaybackClock: Boolean = false
    @Volatile private var activePlaying: Boolean = true
    private var prefetchHash: String? = null
    private var prefetchJob: Job? = null
    private var lastEvictionCheckMs: Long = 0L
    private var bytesWrittenSinceEviction: Long = 0L
    private val waitingClients = AtomicInteger(0)

    private val mutableBufferedPercent = MutableStateFlow(0)
    val bufferedPercent: StateFlow<Int> = mutableBufferedPercent.asStateFlow()

    private val mutableWaitingForNetwork = MutableStateFlow(false)
    val isWaitingForNetwork: StateFlow<Boolean> = mutableWaitingForNetwork.asStateFlow()

    val isLocalProxyRunning: Boolean
        get() = !closed && port > 0 && serverSocket?.isClosed == false

    fun isProxyUri(uri: Uri?): Boolean =
        uri != null && uri.scheme == "http" && uri.host == LOOPBACK_HOST && uri.port == port &&
            uri.path?.startsWith("/stream/$sessionToken/") == true

    /**
     * Returns a localhost proxy URI for [remoteUrl], starting the proxy lazily on first use.
     * Returns null if the proxy cannot be started (caller should fall back to [remoteUrl]).
     */
    fun proxyUri(remoteUrl: String, durationMs: Long = 0L): Uri? {
        if (closed || !remoteUrl.startsWith("http", ignoreCase = true)) return null
        val boundPort = ensureServerStarted() ?: return null
        val hash = sha256Hex(remoteUrl)
        urlByHash[hash] = remoteUrl
        activeHash = hash
        activeByteOffset = 0L
        activeDurationMs = durationMs.coerceAtLeast(0L)
        hasPlaybackClock = false
        activePlaying = true
        waitingClients.set(0)
        mutableWaitingForNetwork.value = false
        val entry = getOrCreateEntry(hash, remoteUrl)
        mutableBufferedPercent.value = entry.bufferedPercentFrom(0L)
        scheduleReadAhead(entry)
        return Uri.parse("http://$LOOPBACK_HOST:$boundPort/stream/$sessionToken/$hash")
    }

    /** Updates read-ahead aggressiveness (5 min while playing, 2 min while paused). */
    fun setPlaybackActive(playing: Boolean) {
        activePlaying = playing
        val hash = activeHash ?: return
        val entry = entries[hash] ?: return
        scheduleReadAhead(entry)
    }

    /**
     * Anchors read-ahead and buffered-percent reporting to the real playback position so
     * demuxer probes or LibVLC's socket reads can never push caching ahead of the playhead.
     */
    fun updatePlaybackProgress(timeMs: Long, lengthMs: Long) {
        if (closed || lengthMs <= 0L) return
        val hash = activeHash ?: return
        val entry = entries[hash] ?: return
        activeDurationMs = lengthMs
        hasPlaybackClock = true
        val total = entry.contentLength
        if (total <= 0L) return
        val fraction = (timeMs.toDouble() / lengthMs.toDouble()).coerceIn(0.0, 1.0)
        val bytePos = (fraction * total).toLong().coerceIn(0L, total)
        activeByteOffset = bytePos
        mutableBufferedPercent.value = entry.bufferedPercentFrom(bytePos)
        scheduleReadAhead(entry)
    }

    /** Returns true if the chunk containing [timeMs] is already cached locally on disk. */
    fun isPositionCached(timeMs: Long, lengthMs: Long): Boolean {
        if (closed || lengthMs <= 0L) return false
        val hash = activeHash ?: return false
        val entry = entries[hash] ?: return false
        val total = entry.contentLength
        if (total <= 0L) return false
        val fraction = (timeMs.toDouble() / lengthMs.toDouble()).coerceIn(0.0, 1.0)
        val bytePos = (fraction * total).toLong().coerceIn(0L, (total - 1L).coerceAtLeast(0L))
        return entry.hasChunk((bytePos / chunkSize).toInt())
    }

    /** Stops background read-ahead (e.g., when switching to a local file or stopping playback). */
    fun clearActiveStream() {
        activeHash = null
        activeByteOffset = 0L
        activeDurationMs = 0L
        hasPlaybackClock = false
        waitingClients.set(0)
        mutableWaitingForNetwork.value = false
        synchronized(prefetchLock) {
            prefetchJob?.cancel()
            prefetchJob = null
            prefetchHash = null
        }
        mutableBufferedPercent.value = 0
    }

    private fun ensureServerStarted(): Int? {
        if (closed) return null
        if (port > 0 && serverSocket?.isClosed == false) return port
        return synchronized(serverLock) {
            if (closed) return@synchronized null
            if (port > 0 && serverSocket?.isClosed == false) return@synchronized port
            try {
                cacheDir.mkdirs()
                val socket = ServerSocket(0, 16, InetAddress.getByName(LOOPBACK_HOST))
                val pool = Executors.newCachedThreadPool { runnable ->
                    Thread(runnable, "discourse-stream-proxy").apply { isDaemon = true }
                }
                serverSocket = socket
                port = socket.localPort
                executor = pool
                pool.execute { acceptLoop(socket, pool) }
                port
            } catch (error: Exception) {
                ErrorReporter.error(TAG, "Failed to start local stream proxy", error)
                null
            }
        }
    }

    private fun acceptLoop(socket: ServerSocket, pool: ExecutorService) {
        while (!closed && !socket.isClosed) {
            try {
                val clientSocket = socket.accept()
                pool.execute { handleClient(clientSocket) }
            } catch (_: SocketException) {
                break
            } catch (error: Exception) {
                if (!closed) ErrorReporter.error(TAG, "Stream proxy accept error", error)
            }
        }
    }

    private fun handleClient(clientSocket: Socket) {
        clientSocket.use { socket ->
            socket.tcpNoDelay = true
            socket.soTimeout = 30_000
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore('?')
            var rangeHeader: String? = null
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0 && line.substring(0, colon).trim().equals("Range", ignoreCase = true)) {
                    rangeHeader = line.substring(colon + 1).trim()
                }
            }
            if (method != "GET" && method != "HEAD") {
                writeSimpleResponse(output, "405 Method Not Allowed")
                return
            }
            val expectedPrefix = "/stream/$sessionToken/"
            if (!path.startsWith(expectedPrefix)) {
                writeSimpleResponse(output, "403 Forbidden")
                return
            }
            val hash = path.removePrefix(expectedPrefix).trim()
            val url = urlByHash[hash]
            if (url == null) {
                writeSimpleResponse(output, "404 Not Found")
                return
            }
            val entry = getOrCreateEntry(hash, url)
            val metaOk = runBlocking { ensureMetadata(entry) }
            if (!metaOk || entry.contentLength <= 0L) {
                writeSimpleResponse(output, "502 Bad Gateway")
                return
            }
            val total = entry.contentLength
            val requestedRange = if (rangeHeader != null) {
                parseHttpRange(rangeHeader, total) ?: run {
                    writeSimpleResponse(output, "416 Range Not Satisfiable", listOf("Content-Range: bytes */$total"))
                    return
                }
            } else null
            val range = requestedRange ?: HttpByteRange(0L, total - 1L)
            val status = if (requestedRange != null) "206 Partial Content" else "200 OK"
            val headers = buildString {
                append("HTTP/1.1 ").append(status).append("\r\n")
                append("Content-Type: ").append(entry.contentType).append("\r\n")
                append("Accept-Ranges: bytes\r\n")
                append("Content-Length: ").append(range.length).append("\r\n")
                if (requestedRange != null) {
                    append("Content-Range: bytes ").append(range.start).append('-').append(range.end).append('/').append(total).append("\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            output.write(headers.toByteArray(Charsets.US_ASCII))
            output.flush()
            if (method == "HEAD") return

            val isSmallProbe = requestedRange != null && range.length <= chunkSize && range.start > 0L
            if (activeHash == hash && !isSmallProbe && !hasPlaybackClock) {
                activeByteOffset = range.start
                mutableBufferedPercent.value = entry.bufferedPercentFrom(range.start)
                scheduleReadAhead(entry)
            }

            val buffer = ByteArray(STREAM_COPY_BUFFER_BYTES)
            var pos = range.start
            while (!closed && pos <= range.end) {
                val chunkIndex = (pos / chunkSize).toInt()
                val needsNetwork = activeHash == hash && !isSmallProbe && !entry.hasChunk(chunkIndex)
                val cached = if (needsNetwork) {
                    waitingClients.incrementAndGet()
                    mutableWaitingForNetwork.value = true
                    try {
                        runBlocking { ensureChunk(entry, chunkIndex) }
                    } finally {
                        if (waitingClients.decrementAndGet() <= 0) {
                            waitingClients.set(0)
                            mutableWaitingForNetwork.value = false
                        }
                    }
                } else {
                    runBlocking { ensureChunk(entry, chunkIndex) }
                }
                if (!cached) return
                val offsetInChunk = (pos % chunkSize).toInt()
                val maxInChunk = (chunkSize - offsetInChunk).toLong()
                val remaining = range.end - pos + 1L
                val toSend = minOf(maxInChunk, remaining, buffer.size.toLong()).toInt()
                val read = entry.readBytes(pos, buffer, toSend)
                if (read <= 0) return
                try {
                    output.write(buffer, 0, read)
                    output.flush()
                } catch (_: IOException) {
                    // Client (LibVLC) closed the socket due to seek, pause, or track switch.
                    return
                }
                pos += read
                if (activeHash == hash && !isSmallProbe) {
                    if (!hasPlaybackClock) activeByteOffset = pos
                    mutableBufferedPercent.value = entry.bufferedPercentFrom(activeByteOffset)
                    if (offsetInChunk + read >= chunkSize) scheduleReadAhead(entry)
                }
            }
        }
    }

    private fun scheduleReadAhead(entry: CacheEntry) {
        if (closed) return
        val hash = entry.hash
        if (activeHash != hash) return
        synchronized(prefetchLock) {
            if (prefetchJob?.isActive == true && prefetchHash == hash) return
            prefetchJob?.cancel()
            prefetchHash = hash
            val job = scope.launch {
                try {
                    if (!ensureMetadata(entry) || entry.contentLength <= 0L) return@launch
                    if (activeHash == hash) {
                        mutableBufferedPercent.value = entry.bufferedPercentFrom(activeByteOffset)
                    }
                    val totalChunks = ((entry.contentLength + chunkSize - 1L) / chunkSize).toInt()
                    while (isActive && !closed && activeHash == hash) {
                        val currentByte = activeByteOffset.coerceIn(0L, entry.contentLength)
                        val aheadBytes = computeReadAheadBytes(entry.contentLength, activeDurationMs, activePlaying)
                        val startChunk = (currentByte / chunkSize).toInt()
                        val endChunk = (((currentByte + aheadBytes).coerceAtMost(entry.contentLength) + chunkSize - 1L) / chunkSize)
                            .toInt().coerceAtMost(totalChunks)
                        val nextMissing = (startChunk until endChunk).firstOrNull { !entry.hasChunk(it) }
                        if (nextMissing == null) {
                            mutableBufferedPercent.value = entry.bufferedPercentFrom(currentByte)
                            return@launch
                        }
                        val fetched = ensureChunk(entry, nextMissing)
                        if (activeHash == hash) {
                            mutableBufferedPercent.value = entry.bufferedPercentFrom(activeByteOffset)
                        }
                        if (!fetched) {
                            delay(1_500L)
                        }
                    }
                } finally {
                    synchronized(prefetchLock) {
                        if (prefetchHash == hash && prefetchJob === coroutineContext[Job]) {
                            prefetchJob = null
                            prefetchHash = null
                        }
                    }
                }
            }
            prefetchJob = job
        }
    }

    private suspend fun ensureMetadata(entry: CacheEntry): Boolean {
        if (entry.contentLength > 0L) return true
        val (deferred, owner) = entry.acquireMetadataFetch()
        if (!owner) return deferred.await()
        val ok = try {
            fetchMetadataAndFirstChunk(entry)
        } catch (error: Exception) {
            ErrorReporter.error(TAG, "Metadata fetch failed for ${entry.url}", error)
            false
        }
        entry.completeMetadataFetch(ok)
        return ok
    }

    private suspend fun fetchMetadataAndFirstChunk(entry: CacheEntry): Boolean {
        var lastError: IOException? = null
        repeat(MAX_RETRIES) { attempt ->
            coroutineContext.ensureActive()
            if (closed) return false
            try {
                val request = Request.Builder()
                    .url(entry.url)
                    .header("Range", "bytes=0-${chunkSize - 1}")
                    .build()
                client.newCall(request).execute().use { response ->
                    val contentType = response.header("Content-Type")?.substringBefore(';')?.trim()
                        ?.takeIf(String::isNotBlank) ?: "audio/mpeg"
                    val etag = response.header("ETag")
                    if (response.code == 206) {
                        val total = parseContentRangeTotal(response.header("Content-Range"))
                            ?: return false
                        val bytes = response.body?.bytes() ?: return false
                        val expectedChunk0 = minOf(chunkSize.toLong(), total).toInt()
                        entry.initializeMetadata(total, contentType, etag)
                        if (bytes.size == expectedChunk0) {
                            entry.writeChunk(0, bytes)
                            scheduleEviction(bytes.size.toLong())
                        }
                        return true
                    } else if (response.isSuccessful) {
                        val total = response.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0L }
                            ?: return false
                        entry.initializeMetadata(total, contentType, etag)
                        val bodyStream = response.body?.byteStream()
                        if (bodyStream != null) {
                            val expectedChunk0 = minOf(chunkSize.toLong(), total).toInt()
                            val chunk0 = readExactUpTo(bodyStream, expectedChunk0)
                            if (chunk0.size == expectedChunk0) {
                                entry.writeChunk(0, chunk0)
                                scheduleEviction(chunk0.size.toLong())
                            }
                        }
                        return true
                    } else if (response.code in 400..499) {
                        return false
                    }
                }
            } catch (error: IOException) {
                lastError = error
            }
            if (activeHash != entry.hash) return false
            delay(retryDelayMs(attempt))
        }
        lastError?.let { ErrorReporter.error(TAG, "Metadata retries exhausted for ${entry.url}", it) }
        return false
    }

    private suspend fun ensureChunk(entry: CacheEntry, chunkIndex: Int): Boolean {
        if (entry.hasChunk(chunkIndex)) return true
        if (!ensureMetadata(entry) || entry.contentLength <= 0L) return false
        val (deferred, owner) = entry.acquireChunkFetch(chunkIndex)
        if (!owner) return deferred.await()
        val ok = try {
            fetchChunkFromUpstream(entry, chunkIndex)
        } catch (error: Exception) {
            if (error !is kotlinx.coroutines.CancellationException) {
                ErrorReporter.error(TAG, "Chunk $chunkIndex fetch failed for ${entry.url}", error)
            }
            false
        }
        entry.completeChunkFetch(chunkIndex, ok)
        return ok
    }

    private suspend fun fetchChunkFromUpstream(entry: CacheEntry, chunkIndex: Int): Boolean {
        val start = chunkIndex.toLong() * chunkSize
        if (start >= entry.contentLength) return false
        val end = minOf(start + chunkSize - 1L, entry.contentLength - 1L)
        val expectedLength = (end - start + 1L).toInt()
        repeat(MAX_RETRIES) { attempt ->
            coroutineContext.ensureActive()
            if (closed) return false
            try {
                val request = Request.Builder()
                    .url(entry.url)
                    .header("Range", "bytes=$start-$end")
                    .build()
                client.newCall(request).execute().use { response ->
                    if (response.code == 206 || (response.isSuccessful && start == 0L)) {
                        val stream = response.body?.byteStream() ?: return false
                        val data = readExactUpTo(stream, expectedLength)
                        if (data.size == expectedLength) {
                            entry.writeChunk(chunkIndex, data)
                            scheduleEviction(data.size.toLong())
                            return true
                        }
                    } else if (response.code in 400..499) {
                        return false
                    }
                }
            } catch (_: IOException) {
                // Retry with backoff
            }
            if (activeHash != entry.hash) return false
            delay(retryDelayMs(attempt))
        }
        return false
    }

    private fun readExactUpTo(stream: java.io.InputStream, expected: Int): ByteArray {
        val buffer = ByteArray(expected)
        var offset = 0
        while (offset < expected) {
            val read = stream.read(buffer, offset, expected - offset)
            if (read <= 0) break
            offset += read
        }
        return if (offset == expected) buffer else buffer.copyOf(offset)
    }

    private fun getOrCreateEntry(hash: String, url: String): CacheEntry =
        entries.computeIfAbsent(hash) {
            cacheDir.mkdirs()
            CacheEntry(hash, url, File(cacheDir, "$hash.part"), File(cacheDir, "$hash.meta"), chunkSize).also {
                it.loadFromDisk()
            }
        }

    private fun scheduleEviction(bytesWritten: Long = 0L) {
        val shouldRun = synchronized(evictionLock) {
            bytesWrittenSinceEviction += bytesWritten
            val now = System.currentTimeMillis()
            if (bytesWrittenSinceEviction >= EVICTION_BYTES_THRESHOLD ||
                now - lastEvictionCheckMs >= EVICTION_INTERVAL_MS
            ) {
                bytesWrittenSinceEviction = 0L
                lastEvictionCheckMs = now
                true
            } else false
        }
        if (shouldRun) scope.launch { evictIfNeeded() }
    }

    @Synchronized
    internal fun evictIfNeeded() {
        val files = cacheDir.listFiles() ?: return
        val partFiles = files.filter { it.isFile && it.name.endsWith(".part") }
        val fileSizes = partFiles.associateWith { file ->
            val hash = file.name.removeSuffix(".part")
            entries[hash]?.estimatedCachedBytes()?.takeIf { it > 0L } ?: file.length()
        }
        var totalSize = fileSizes.values.sum()
        if (totalSize <= maxCacheBytes) return
        val currentActive = activeHash
        val candidates = partFiles
            .map { file ->
                val hash = file.name.removeSuffix(".part")
                val meta = File(cacheDir, "$hash.meta")
                val accessed = entries[hash]?.lastAccessedMs ?: meta.lastModified().coerceAtLeast(file.lastModified())
                Triple(hash, file, accessed)
            }
            .filter { (hash, _, _) -> hash != currentActive }
            .sortedBy { (_, _, accessed) -> accessed }
        for ((hash, partFile, _) in candidates) {
            if (totalSize <= maxCacheBytes) break
            val size = fileSizes[partFile] ?: partFile.length()
            entries.remove(hash)?.close()
            partFile.delete()
            File(cacheDir, "$hash.meta").delete()
            totalSize -= size
        }
    }

    private fun writeSimpleResponse(output: BufferedOutputStream, status: String, extraHeaders: List<String> = emptyList()) {
        try {
            val text = buildString {
                append("HTTP/1.1 ").append(status).append("\r\n")
                extraHeaders.forEach { append(it).append("\r\n") }
                append("Content-Length: 0\r\nConnection: close\r\n\r\n")
            }
            output.write(text.toByteArray(Charsets.US_ASCII))
            output.flush()
        } catch (_: IOException) {
        }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > 8192) return null
        }
        return sb.toString()
    }

    override fun close() {
        closed = true
        waitingClients.set(0)
        mutableWaitingForNetwork.value = false
        synchronized(prefetchLock) {
            prefetchJob?.cancel()
            prefetchJob = null
            prefetchHash = null
        }
        scope.cancel()
        entries.values.forEach(CacheEntry::close)
        entries.clear()
        synchronized(serverLock) {
            runCatching { serverSocket?.close() }
            serverSocket = null
            port = -1
            executor?.shutdownNow()
            executor = null
        }
    }

    private class CacheEntry(
        val hash: String,
        val url: String,
        private val partFile: File,
        private val metaFile: File,
        private val chunkSize: Int
    ) {
        private val ioLock = Any()
        private val fetchLock = Any()
        private val chunks = BitSet()
        private var raf: RandomAccessFile? = null
        private var metadataFetch: CompletableDeferred<Boolean>? = null
        private val chunkFetches = HashMap<Int, CompletableDeferred<Boolean>>()

        @Volatile var contentLength: Long = -1L
            private set
        @Volatile var contentType: String = "audio/mpeg"
            private set
        @Volatile var etag: String? = null
            private set
        @Volatile var lastAccessedMs: Long = System.currentTimeMillis()
            private set

        fun loadFromDisk() = synchronized(ioLock) {
            if (!metaFile.isFile || !partFile.isFile) return@synchronized
            runCatching {
                val json = JSONObject(metaFile.readText())
                if (json.optString("url") != url) return@synchronized
                val length = json.optLong("contentLength", -1L)
                if (length <= 0L) return@synchronized
                contentLength = length
                contentType = json.optString("contentType", "audio/mpeg")
                etag = json.optString("etag").takeIf(String::isNotBlank)
                lastAccessedMs = json.optLong("lastAccessedMs", System.currentTimeMillis())
                val hex = json.optString("chunksHex", "")
                if (hex.isNotEmpty()) {
                    val bytes = hexToBytes(hex)
                    chunks.clear()
                    chunks.or(BitSet.valueOf(bytes))
                }
            }
        }

        fun initializeMetadata(length: Long, type: String, tag: String?) = synchronized(ioLock) {
            if (contentLength != length || (tag != null && etag != null && tag != etag)) {
                chunks.clear()
                closeRafLocked()
                if (partFile.exists()) partFile.delete()
            }
            contentLength = length
            contentType = type
            etag = tag
            lastAccessedMs = System.currentTimeMillis()
            persistMetaLocked()
        }

        fun hasChunk(index: Int): Boolean = synchronized(ioLock) { chunks.get(index) }

        fun estimatedCachedBytes(): Long = synchronized(ioLock) {
            val cached = chunks.cardinality().toLong() * chunkSize
            if (contentLength > 0L) cached.coerceAtMost(contentLength) else cached
        }

        fun bufferedPercentFrom(byteOffset: Long): Int = synchronized(ioLock) {
            contiguousBufferedPercent(chunks, byteOffset, contentLength, chunkSize)
        }

        fun writeChunk(index: Int, data: ByteArray) = synchronized(ioLock) {
            val file = ensureRafLocked()
            file.seek(index.toLong() * chunkSize)
            file.write(data)
            chunks.set(index)
            lastAccessedMs = System.currentTimeMillis()
            persistMetaLocked()
        }

        fun readBytes(offset: Long, dest: ByteArray, length: Int): Int = synchronized(ioLock) {
            if (!partFile.isFile) return@synchronized -1
            lastAccessedMs = System.currentTimeMillis()
            val file = ensureRafLocked()
            file.seek(offset)
            file.read(dest, 0, length)
        }

        fun close() = synchronized(ioLock) {
            closeRafLocked()
        }

        private fun ensureRafLocked(): RandomAccessFile {
            raf?.let { return it }
            partFile.parentFile?.mkdirs()
            return RandomAccessFile(partFile, "rw").also { raf = it }
        }

        private fun closeRafLocked() {
            runCatching { raf?.close() }
            raf = null
        }

        fun acquireMetadataFetch(): Pair<CompletableDeferred<Boolean>, Boolean> = synchronized(fetchLock) {
            metadataFetch?.let { return@synchronized it to false }
            val created = CompletableDeferred<Boolean>()
            metadataFetch = created
            created to true
        }

        fun completeMetadataFetch(ok: Boolean) {
            val deferred = synchronized(fetchLock) {
                metadataFetch.also { metadataFetch = null }
            }
            deferred?.complete(ok)
        }

        fun acquireChunkFetch(index: Int): Pair<CompletableDeferred<Boolean>, Boolean> = synchronized(fetchLock) {
            chunkFetches[index]?.let { return@synchronized it to false }
            val created = CompletableDeferred<Boolean>()
            chunkFetches[index] = created
            created to true
        }

        fun completeChunkFetch(index: Int, ok: Boolean) {
            val deferred = synchronized(fetchLock) { chunkFetches.remove(index) }
            deferred?.complete(ok)
        }

        private fun persistMetaLocked() {
            runCatching {
                val json = JSONObject().apply {
                    put("url", url)
                    put("contentLength", contentLength)
                    put("contentType", contentType)
                    etag?.let { put("etag", it) }
                    put("lastAccessedMs", lastAccessedMs)
                    put("chunksHex", bytesToHex(chunks.toByteArray()))
                }
                val tmp = File(metaFile.parentFile, "${metaFile.name}.tmp")
                tmp.writeText(json.toString())
                if (!tmp.renameTo(metaFile)) {
                    metaFile.writeText(json.toString())
                    tmp.delete()
                }
            }
        }
    }

    companion object {
        private const val TAG = "DiscourseStreamCache"
        private const val CACHE_DIR_NAME = "discourse-stream-cache"
        private const val LOOPBACK_HOST = "127.0.0.1"
        internal const val DEFAULT_CHUNK_SIZE = 256 * 1024
        internal const val DEFAULT_MAX_CACHE_BYTES = 150L * 1024 * 1024
        private const val STREAM_COPY_BUFFER_BYTES = 64 * 1024
        private const val EVICTION_BYTES_THRESHOLD = 2L * 1024 * 1024
        private const val EVICTION_INTERVAL_MS = 15_000L
        private const val MAX_RETRIES = 3

        private fun retryDelayMs(attempt: Int): Long = when (attempt) {
            0 -> 400L
            1 -> 1_000L
            else -> 2_000L
        }

        private fun defaultStreamHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .build()

        private fun sha256Hex(value: String): String =
            bytesToHex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)))

        private fun bytesToHex(bytes: ByteArray): String {
            val hex = CharArray(bytes.size * 2)
            val chars = "0123456789abcdef"
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                hex[i * 2] = chars[v ushr 4]
                hex[i * 2 + 1] = chars[v and 0x0F]
            }
            return String(hex)
        }

        private fun hexToBytes(hex: String): ByteArray {
            val len = hex.length / 2
            val out = ByteArray(len)
            for (i in 0 until len) {
                val hi = Character.digit(hex[i * 2], 16)
                val lo = Character.digit(hex[i * 2 + 1], 16)
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }
    }
}

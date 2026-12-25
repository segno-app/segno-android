package io.github.segno_app.android.cache

import io.github.segno_app.core.cache.*
import io.github.segno_app.core.connectivity.ConnectivityRecovery
import io.github.segno_app.core.playback.*
import io.github.segno_app.core.segno.MediaRequests
import io.github.segno_app.core.segno.RetryAfter
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient

/**
 * Full-speed complete-file downloads into the one cache, independently of the player's read rate (BF-1).
 *
 * CA-2: free space is checked before each download (the 1 GiB reserve, silent oldest-first eviction; the read-ahead
 * window may use the reserve). Every download is Segno's `/download`, which always
 * has an exact `Content-Length` and a strong `ETag`: space is reserved up front and an interrupted download resumes from
 * its partial file with `Range` + `If-Range`. Each copy records the song's `contentHash`; an original is verified
 * against it (SHA-256) before it is published.
 */
class Prefetcher(
    private val client: OkHttpClient,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    /**
     * One download. [addedAt] dates a new record in wall-clock ms (null: now, as for the read-ahead). It makes room
     * strictly oldest first; [protect] are the songs of its own add or window, which it never evicts.
     */
    data class Request(
        val songId: String,
        val format: StreamFormat,
        val song: SongFormat = SongFormat(),
        val meta: TrackMeta? = null,
        val addedAt: Long? = null,
        val protect: Set<String> = emptySet(),
        val window: Boolean = true,
    ) {
        val key get() = TrackKey(songId, format)
    }
    /** [retryInMs]: the server asked to come back that much later (`202 preparing` + `Retry-After`). */
    data class Result(val stored: Boolean = false, val noRoomBytes: Long = 0, internal val retryInMs: Long? = null) {
        val budgetReached get() = noRoomBytes > 0
    }
    private val fetchLock = kotlinx.coroutines.sync.Mutex()
    private var cacheDirectory: java.io.File? = null
    private val unavailable: MutableSet<TrackKey> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private data class Retry(val attempt: Int, val atMs: Long)
    private val retries = mutableMapOf<TrackKey, Retry>()
    /** Songs not requested for want of known server features or an index hash, until [indexChanged]. */
    private val notDownloadable: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private var window: Set<String>? = null

    /** Song IDs still wanted by the rolling window or an add; departed songs stop retrying. */
    @Synchronized fun updateWindow(songIds: Collection<String>) {
        val songs = songIds.toSet()
        window = songs
        retries.keys.retainAll { it.songId in songs }
    }

    /** Retries restart on any network change (a real switch: BAT-6b; any one clears the schedule). */
    @Synchronized fun networkChanged() {
        retries.clear()
    }

    /** The server said it doesn't have this song (404): the download counts as done, not pending (DL-1). */
    fun unavailable(songId: String) = unavailable.any { it.songId == songId }

    /**
     * The last attempt sent nothing (the server's features not known, no `contentHash` in the index),
     * so the song is not pending until the index or the server's features change ([indexChanged]); it streams meanwhile.
     */
    fun notDownloadable(songId: String) = songId in notDownloadable

    /** A library sync caught up (new hashes, verified features): the songs [notDownloadable] skipped are asked again. */
    fun indexChanged() = notDownloadable.clear()

    /** Bound the service's housekeeping sleep ([idleMs] at most) by the earliest pending deadline. */
    @Synchronized fun retryDelayMs(idleMs: Long = 1000): Long = retries.values.minOfOrNull { it.atMs - nowMs() }
        ?.coerceIn(1, idleMs) ?: idleMs

    /**
     * ADR-015 §2, §3: a download from Segno's `/download` with [media]'s URL and headers, in the format this
     * server can serve (Opus only when it lists it; no fallback request). Nothing is requested while the server's
     * features are unknown or without a `contentHash` in the index (S2): the song streams instead and is not
     * marked unavailable.
     */
    suspend fun fetchResult(cache: TrackCache, wanted: Request, media: MediaRequests): Result =
        fetchLock.withLock { withContext(Dispatchers.IO) {
        val features = media.features()
            ?: return@withContext Result().also { notDownloadable += wanted.songId }
        val request = wanted.copy(format = features.streamFormat(wanted.format))
        val key = request.key
        synchronized(this@Prefetcher) {
            if (cacheDirectory != cache.directory) { unavailable.clear(); retries.clear(); notDownloadable.clear(); cacheDirectory = cache.directory }
        }
        // Never downloaded again or downgraded: only an Opus copy may be replaced by the original.
        val cached = cache.kind(key.songId)
        if (cached == StreamFormat.RAW || cached == key.format) {
            synchronized(this@Prefetcher) { retries.remove(key) }
            return@withContext Result(stored = true)
        }
        if (isUnavailable(key)) return@withContext Result()
        synchronized(this@Prefetcher) {
            if (window?.contains(key.songId) == false || nowMs() < (retries[key]?.atMs ?: Long.MIN_VALUE)) return@withContext Result()
        }
        val indexHash = try { media.contentHash(key.songId) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            ?: return@withContext Result().also { notDownloadable += key.songId }
        notDownloadable -= key.songId
        val result = download(cache, request, media, indexHash)
        synchronized(this@Prefetcher) {
            // No room is checked again before the next attempt (cheap, no request), so it isn't a retry.
            if (result.stored || isUnavailable(key) || result.budgetReached) retries.remove(key)
            else if (window?.contains(key.songId) != false) {
                val previous = retries[key]?.attempt
                val attempt = result.retryInMs?.let { previous ?: 0 } ?: (previous?.plus(1) ?: 0).coerceAtMost(5)
                retries[key] = Retry(attempt, nowMs() + (result.retryInMs ?: ConnectivityRecovery.retryDelayMs(attempt)))
            }
        }
        result
    } }

    private fun isUnavailable(key: TrackKey) = key in unavailable || key.copy(format = StreamFormat.RAW) in unavailable

    private sealed interface Outcome {
        data object Stored : Outcome
        data object Failed : Outcome
        data class Later(val ms: Long?) : Outcome
        data class NoRoom(val bytes: Long) : Outcome
    }

    /** Any storage or transport error is a pending failure; only cancellation escapes. */
    private suspend fun download(cache: TrackCache, request: Request, media: MediaRequests, indexHash: String): Result {
        val outcome = try {
            // begin() throws on cache-file creation failures (missing directory, full disk).
            val writer = cache.begin(request.key) ?: return Result()
            try { transfer(cache, request, writer, media, indexHash) } finally { writer.close() }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { Outcome.Failed }
        return when (outcome) {
            Outcome.Stored -> Result(stored = true)
            Outcome.Failed -> Result()
            is Outcome.Later -> Result(retryInMs = outcome.ms)
            is Outcome.NoRoom -> Result(noRoomBytes = outcome.bytes.coerceAtLeast(1))
        }
    }

    /** Admitted for [writer] in the shared cache, so another Prefetcher's admission counts these bytes as spent. */
    private fun room(cache: TrackCache, request: Request, writer: TrackCache.Write, bytes: Long) =
        cache.makeRoom(bytes, request.protect + request.songId, request.window, request.songId, writer)

    private suspend fun transfer(cache: TrackCache, request: Request, writer: TrackCache.Write, media: MediaRequests,
        indexHash: String): Outcome = coroutineScope {
        val key = request.key
        val resumeFrom = writer.resumeFrom
        val expected = (request.song.estimate(key.format) - resumeFrom).coerceAtLeast(0)
        if (!room(cache, request, writer, expected)) return@coroutineScope Outcome.NoRoom(expected)
        val remote = media.download(key.songId, key.format)
        val builder = okhttp3.Request.Builder().url(remote.url).apply { remote.headers.forEach { (name, value) -> header(name, value) } }
        val savedEtag = writer.identity?.takeIf { resumeFrom > 0 && it.isNotEmpty() }
        if (resumeFrom > 0) {
            builder.header("Range", "bytes=$resumeFrom-")
            // §6.4: a file that is no longer the one we started answers 200 (the whole file) instead of 206.
            savedEtag?.takeIf { !it.startsWith("W/") }?.let { builder.header("If-Range", it) }
        }
        val call = client.newCall(builder.build())
        // Blocking OkHttp reads ignore coroutine cancellation; cancelling the call unblocks them at once.
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { call.cancel() } }
        try {
            call.execute().use { response ->
                // §6.4: `202 preparing` comes back at `Retry-After`; its JSON body is never read or stored.
                if (response.code == 202) return@coroutineScope Outcome.Later(RetryAfter.delayMs(response.header("Retry-After"), MAX_PREPARING_WAIT_MS))
                // ADR-015 §9: a revoked token ends the session; it says nothing about the song.
                if (response.code == 401) { media.unauthorized(); return@coroutineScope Outcome.Failed }
                if (response.code == 404) { unavailable += key; return@coroutineScope Outcome.Failed }
                if (response.code == 416) { writer.restart(); return@coroutineScope Outcome.Failed }
                if (!response.isSuccessful) return@coroutineScope Outcome.Failed
                val body = response.body ?: return@coroutineScope Outcome.Failed
                val contentType = body.contentType()?.toString()
                val etag = response.header("ETag")
                // What arrived is what Segno says: `original` (also for an Opus request) is the original.
                val original = key.format == StreamFormat.RAW || response.header("Segno-Transcode-State") == "original"
                // An original whose strong `ETag` is not the index's hash is another file than the index
                // knows (replaced on the server, the feed not read yet): nothing is read, and the sync is asked for a run.
                val strongEtag = etag?.takeIf { !it.startsWith("W/") }?.trim('"')
                if (original && strongEtag != null && strongEtag != indexHash) {
                    writer.restart(); media.indexStale(); return@coroutineScope Outcome.Failed
                }
                val resumedTotal = resumedTotal(response, resumeFrom)
                if (response.code == 206 && (resumedTotal == null || savedEtag != null && etag != savedEtag)) {
                    // A range we didn't ask for, or of another file: start again from zero next time.
                    writer.restart(); return@coroutineScope Outcome.Failed
                }
                // A 200 to a range request is the whole file again.
                if (resumedTotal == null && writer.written > 0) writer.restart()
                writer.identity = etag?.replace('\t', ' ')?.replace('\n', ' ')
                val length = resumedTotal ?: body.contentLength().takeIf { it >= 0 } ?: return@coroutineScope Outcome.Failed
                val incoming = length - writer.written
                if (incoming > expected && !room(cache, request, writer, incoming)) return@coroutineScope Outcome.NoRoom(incoming)
                if (!writer.reserve(length)) return@coroutineScope Outcome.NoRoom(incoming)
                // ADR-015 §3: the SHA-256 runs while the bytes are written; a resumed file is hashed whole before the commit.
                val digest = if (original && writer.written == 0L) java.security.MessageDigest.getInstance("SHA-256") else null
                var sinceCheckpoint = 0L
                body.byteStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        // More than announced: not the file, and no room was reserved for it.
                        if (writer.written + count > length) { writer.restart(); return@coroutineScope Outcome.Failed }
                        writer.output.write(buffer, 0, count)
                        digest?.update(buffer, 0, count)
                        io.github.segno_app.android.diag.BatteryLog.count(io.github.segno_app.android.diag.BatteryIds.PREFETCH_BYTES, count.toLong())
                        sinceCheckpoint += count
                        if (sinceCheckpoint >= CHECKPOINT_BYTES) { writer.checkpoint(); sinceCheckpoint = 0 }
                    }
                }
                ensureActive()
                if (writer.written != length) return@coroutineScope Outcome.Failed
                val hash = if (original) {
                    // §6.4 "A completed download is verified by the client": the original's SHA-256 is its `ETag`.
                    val sha = digest?.digest()?.joinToString("") { "%02x".format(it) } ?: writer.sha256()
                    val wantedHash = strongEtag ?: indexHash
                    if (sha != wantedHash) { writer.restart(); return@coroutineScope Outcome.Failed }
                    sha
                } else indexHash // a transcode's `ETag` is a transcode key: the copy is of the index's file
                // ADR-015 §3 "Commit check": the feed may have replaced the file during the download.
                val now = try { media.contentHash(key.songId) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                if (now != hash) { writer.restart(); return@coroutineScope Outcome.Failed }
                if (writer.commit(contentType, request.song, request.meta, request.addedAt,
                        kind = if (original) StreamFormat.RAW else StreamFormat.OPUS_128, contentHash = hash)) {
                    io.github.segno_app.android.diag.BatteryLog.count(io.github.segno_app.android.diag.BatteryIds.PREFETCH_FILES); Outcome.Stored
                } else Outcome.Failed
            }
        } finally { watcher.cancel() }
    }

    /** The total length when the server continued our range exactly (from [resumeFrom]); null otherwise. */
    private fun resumedTotal(response: okhttp3.Response, resumeFrom: Long): Long? {
        if (resumeFrom <= 0 || response.code != 206) return null
        val range = Regex("bytes (\\d+)-(\\d+)/(\\d+)").find(response.header("Content-Range").orEmpty()) ?: return null
        val (start, _, total) = range.destructured
        return total.toLong().takeIf { start.toLong() == resumeFrom }
    }

    private companion object {
        const val CHECKPOINT_BYTES = 4L * 1024 * 1024
        /** A `202 preparing` never waits longer than this before the next try. */
        const val MAX_PREPARING_WAIT_MS = 60_000L
    }
}

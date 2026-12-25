package io.github.segno_app.android.cache

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.*
import io.github.segno_app.core.playback.*
import io.github.segno_app.core.segno.MediaRequests
import io.github.segno_app.core.segno.RetryAfter

/**
 * Streams a track for the player. It never writes the cache: the Prefetcher owns every cache write (BF-1) and
 * downloads the current track at full speed instead of at the player's read-ahead pace.
 *
 * ADR-015 §1: a remote stream is Segno's `/songs/{id}/stream` with the credential-free URL of [media]; the bearer
 * goes only into the OkHttp request (`setDefaultRequestProperties`, read at each open), never into a `DataSpec`, the URI
 * or an error.
 */
@UnstableApi
class TrackByteSource(
    private val stream: TrackSource,
    private val media: MediaRequests,
    /** The source to open, decided at open time on the loader thread (the occurrence's `offsetMs`). */
    private val atOpen: () -> TrackSource = { stream },
    /** Called with the [atOpen] source once it opened (the offset is pinned by an open that worked). */
    private val onOpened: (TrackSource) -> Unit = {},
    /** Waits before a `503` retry (tests may shorten it). */
    private val sleep: (Long) -> Unit = Thread::sleep,
) : BaseDataSource(true) {
    /**
     * Per occurrence. ADR-015 §2: [requestedOffsetMs] > 0 asks the uncached Opus stream to start there
     * (`offsetMs`; support is `features.transcode`, which already chose Opus, so nothing is asked at open). The first open
     * that succeeds pins it for every later open (retries, reopens), so each open of this occurrence reads the same
     * stream; an open that failed pins nothing. The item's own [source] keeps offset 0; only the opened stream carries it.
     */
    class Factory(
        source: TrackSource,
        private val media: MediaRequests,
        private val requestedOffsetMs: Long = 0,
    ) : DataSource.Factory {
        val source: TrackSource = source
        @Volatile private var offsetMs: Long? = if (requestedOffsetMs > 0) null else 0

        /** Where the opened stream starts in the song, in ms: 0 until an open pinned the offset. */
        val startOffsetMs: Long get() = if (source.isOpusStream()) offsetMs ?: 0 else 0
        val startOffsetUs: Long get() = startOffsetMs * 1_000

        /** MP-2c: an offset was asked for and no open has pinned it yet, so the stream may still start there. */
        val mayStartAtOffset: Boolean get() = source.isOpusStream() && offsetMs == null

        /** The source the next open asks for. */
        internal fun opening(): TrackSource {
            val current = source
            if (current !is TrackSource.Remote || !current.isOpusStream()) return current
            val ms = offsetMs ?: requestedOffsetMs
            return if (ms > 0) current.copy(offsetMs = ms) else current
        }

        /** [source] opened: the first open that succeeded pins its offset. */
        internal fun opened(source: TrackSource) {
            if (source !is TrackSource.Remote || !source.isOpusStream()) return
            synchronized(this) { if (offsetMs == null) offsetMs = source.offsetMs }
        }

        override fun createDataSource(): DataSource = TrackByteSource(source, media, ::opening, ::opened)
    }
    private var upstream: DataSource? = null
    private var remaining = C.LENGTH_UNSET.toLong()
    private var opened = false
    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val source = atOpen()
        try {
            when (source) {
                is TrackSource.CachedFile -> {
                    // Opening a file (also the gapless pre-load of the next one) is not "played" (CA-2).
                    upstream = FileDataSource()
                    remaining = upstream!!.open(dataSpec.withUri(Uri.fromFile(java.io.File(source.path))))
                }
                is TrackSource.Remote -> {
                    io.github.segno_app.android.diag.BatteryLog.count(io.github.segno_app.android.diag.BatteryIds.STREAM_OPENS)
                    if (dataSpec.position > 0) io.github.segno_app.android.diag.BatteryLog.event(io.github.segno_app.android.diag.BatteryIds.EV_STREAM_REOPEN, dataSpec.position / 1024)
                    remaining = openRemote(source, dataSpec)
                }
            }
            opened = true; transferStarted(dataSpec)
            onOpened(source)
            if (source is TrackSource.Remote && dataSpec.position > 0 && (upstream as? HttpDataSource)?.responseCode == 200)
                io.github.segno_app.android.diag.BatteryLog.count(io.github.segno_app.android.diag.BatteryIds.STREAM_SKIP_BYTES, dataSpec.position)
            return remaining
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    /**
     * §6.3: a `503` with `Retry-After` (a transcode still being produced, every slot busy, a file being rescanned) waits
     * that long, at most [RetryAfter.STREAM_CAP_MS], and asks again; after that Exo's own retry policy takes over. A `401`
     * ends the session ([MediaRequests.unauthorized]). Any other status is a plain failure (no Opus → original fallback).
     */
    private fun openRemote(source: TrackSource.Remote, dataSpec: DataSpec): Long {
        var waits = 0
        while (true) {
            // Read at each open: the headers of the session current now.
            val request = media.stream(source)
            val http = androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(io.github.segno_app.android.net.HttpClientFactory.client)
                .setDefaultRequestProperties(request.headers).createDataSource()
            upstream = http
            try {
                return http.open(dataSpec.withUri(Uri.parse(request.url)))
            } catch (error: HttpDataSource.InvalidResponseCodeException) {
                try { http.close() } catch (_: Exception) {}
                upstream = null
                if (error.responseCode == 401) { media.unauthorized(); throw error }
                val delay = if (error.responseCode == 503) RetryAfter.delayMs(error.headerFields.entries
                    .firstOrNull { it.key.equals("Retry-After", true) }?.value?.firstOrNull()) else null
                if (delay == null || waits >= MAX_WAITS) throw error
                waits++
                try { sleep(delay) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt(); throw java.io.InterruptedIOException("Stream open cancelled")
                }
            }
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val count = upstream!!.read(buffer, offset, length)
        if (count > 0) {
            if (remaining != C.LENGTH_UNSET.toLong()) remaining -= count
            bytesTransferred(count)
        }
        return count
    }
    override fun getUri(): Uri? = null // Upstream locations never escape into diagnostics.
    override fun close() {
        try { upstream?.close() } finally {
            upstream = null
            if (opened) { opened = false; transferEnded() }
        }
    }

    private companion object {
        /** `503` waits inside one open; then the error goes to Exo's retry policy. */
        const val MAX_WAITS = 2
    }
}

private fun TrackSource.isOpusStream() = this is TrackSource.Remote && format == StreamFormat.OPUS_128

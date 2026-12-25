package io.github.segno_app.core.connectivity

import io.github.segno_app.core.cache.CacheFormatPolicy
import io.github.segno_app.core.cache.TrackCache
import io.github.segno_app.core.cache.songFormat
import io.github.segno_app.core.playback.*

/**
 * CA-2 "What plays", at engine hand-off. No disk or URL work: memory lookups only. A complete original plays first
 * on any network; an Opus copy plays unless the original can stream (Wi-Fi, server reachable), and anything else
 * streams in the format the cache would keep (network only, CA-3 §4).
 */
class CachedSourceResolver(
    private val cache: () -> TrackCache?,
    private val network: () -> NetworkState,
    private val serverReachable: () -> Boolean = { true },
    /** ADR-015 §2: the stream format this server can serve for the network's choice (Opus only when listed). */
    private val servable: (StreamFormat) -> StreamFormat = { it },
    /**
     * One line each time Opus is chosen, with the inputs that chose
     * it (network flags, reachability, the cached kind; never a host or a song). Null: nothing (release builds).
     */
    private val log: ((String) -> Unit)? = null,
) : SourceResolver {
    override fun resolve(entry: QueueEntry): TrackSource {
        if (entry.source is TrackSource.CachedFile) return entry.source
        val cache = cache()
        val network = network()
        val song = entry.songFormat()
        val cached = cache?.kind(entry.songId)
        val reachable = serverReachable()
        val source = when (val play = CacheFormatPolicy.play(cached, network, reachable, song)) {
            // Leased at hand-off so nothing can delete the file before the engine opens it.
            is CacheFormatPolicy.Play.Cached -> cache?.acquire(entry.songId, play.kind)?.let { TrackSource.CachedFile(it.path) }
                ?: TrackSource.Remote(entry.songId, servable(CacheFormatPolicy.fetchFormat(network, song)))
            is CacheFormatPolicy.Play.Stream -> TrackSource.Remote(entry.songId, servable(play.format))
        }
        if (log != null && source.transcodeFormat != null) log.invoke(opusLine(source, cached, network, reachable))
        return source
    }

    companion object {
        /** The diagnostics line for an Opus choice: what plays and the inputs that chose it. */
        fun opusLine(source: TrackSource, cached: StreamFormat?, network: NetworkState, reachable: Boolean): String =
            "opus " + (if (source is TrackSource.CachedFile) "cached" else "stream") +
                " cachedKind=" + (cached?.name ?: "none") + " available=${network.available}" +
                " unmetered=${network.unmetered} cellular=${network.cellular} reachable=$reachable"
    }
}

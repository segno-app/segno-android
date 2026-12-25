package io.github.segno_app.android.session

import io.github.segno_app.core.playback.StreamFormat
import io.github.segno_app.core.playback.TrackSource
import io.github.segno_app.core.segno.MediaFeatures
import io.github.segno_app.core.segno.MediaRequest
import io.github.segno_app.core.segno.MediaRequests

/**
 * ADR-015 §1: the media seam for one signed-in [session] (set by `SegnoApp`). Every call reads the session at that
 * moment: [current] is null once it is no longer the connected one, and then nothing is requested.
 */
class SessionMedia(
    private val session: Session,
    private val current: () -> Boolean,
    /** `idx_songs.contentHash` of a song in this account's index (IO). */
    private val indexHash: suspend (songId: String) -> String?,
    /** A Segno `401`: [SessionRepository.segnoUnauthorized] for this session (does not block). */
    private val onUnauthorized: (java.util.UUID) -> Unit,
    /** The index lags the server: a library sync run (does not block). */
    private val onIndexStale: () -> Unit = {},
) : MediaRequests {
    private fun live(): Session = session.takeIf { current() } ?: throw java.io.IOException("No active session")

    override fun stream(source: TrackSource.Remote): MediaRequest = live().segno.let {
        MediaRequest(it.streamUrl(source.songId, source.format, source.offsetMs), it.mediaHeaders())
    }

    override fun download(songId: String, format: StreamFormat): MediaRequest = live().segno.let {
        MediaRequest(it.downloadUrl(songId, format), it.mediaHeaders())
    }

    override fun features(): MediaFeatures? = session.takeIf { current() }?.knownFeatures

    /** Null (nothing is stored) once the session is not the connected one: its store may already be another account's. */
    override fun contentHash(songId: String): String? =
        if (!current()) null else kotlinx.coroutines.runBlocking { indexHash(songId) }

    override fun unauthorized() = onUnauthorized(session.token)

    override fun indexStale() { if (current()) onIndexStale() }
}

/** No session: every request fails, nothing is known. */
object NoMedia : MediaRequests {
    override fun stream(source: TrackSource.Remote): MediaRequest = throw java.io.IOException("No active session")
    override fun download(songId: String, format: StreamFormat): MediaRequest = throw java.io.IOException("No active session")
    override fun features(): MediaFeatures? = null
    override fun contentHash(songId: String): String? = null
    override fun unauthorized() = Unit
}

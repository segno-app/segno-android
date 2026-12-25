package io.github.segno_app.android.playback

import io.github.segno_app.android.artwork.CoverArt
import io.github.segno_app.android.artwork.CoverGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Size selection for the cover bytes in the session metadata. The request asks for the
 * large class, the same copy as the Now Playing sleeve (one key, one file, see `CoverArtKeyer`); the bytes are then held
 * to [SIZE] px and [CurrentArtworkData.MAX_BYTES] for the hosts (notification, lock screen, Android Auto). A server may
 * ignore `size` and return the original: it is shrunk locally too, so a large original never leaves the session without a cover.
 * A shrunk result is kept once in the store's 1024 slot (`CoverStore.SESSION`) and read
 * before any fetch, so each cover is re-encoded once, not on every track change, repeat or restart.
 */
object SessionCover {
    const val SIZE = CoverGuard.SESSION_MAX_EDGE
    /** Longest edges tried, in order, when the fetched bytes exceed [CurrentArtworkData.MAX_BYTES]. */
    val SHRINK_EDGES = listOf(SIZE, 768, 512, 384, 256)

    fun art(coverArtId: String) = CoverArt(coverArtId, io.github.segno_app.core.segno.CoverClass.LARGE)

    /**
     * [fetch] returns the (server-sized) bytes; [shrink] re-encodes them to at most `edge` px or returns null; [edgeOf]
     * reads the longest edge. [stored] is the store's [SIZE] slot (read first, no fetch); [keep] writes a re-encoded
     * result there. Both do their own IO.
     */
    suspend fun select(
        coverArtId: String,
        fetch: suspend (CoverArt) -> ByteArray,
        edgeOf: (ByteArray) -> Int? = CoverGuard::longestEdge,
        shrink: (ByteArray, Int) -> ByteArray? = CoverGuard::shrinkJpeg,
        stored: suspend () -> ByteArray? = { null },
        keep: suspend (ByteArray) -> Unit = {},
    ): ByteArray? {
        val bytes = stored() ?: fetch(art(coverArtId))
        // Decode and re-encode off the caller's thread: the player loads covers from Main (shrinking 3000 px
        // originals there skipped 50-100 frames per track change).
        val fitted = withContext(Dispatchers.Default) { CoverGuard.fit(bytes, SIZE, CurrentArtworkData.MAX_BYTES, shrink, edgeOf, SHRINK_EDGES) }
        if (fitted != null && fitted !== bytes) keep(fitted)
        return fitted
    }
}

package io.github.segno_app.android.artwork

import android.content.Context
import io.github.segno_app.android.session.Session
import io.github.segno_app.core.cache.CoverStore
import io.github.segno_app.core.segno.CoverClass
import java.io.File

/**
 * OF-1c1: the kept-cover store's [CoverStore.Source]: the picture cache's copy (same key as [CoverArtFetcher]), else
 * one request for the cover. Only verified images come back; errors are null (no URL is ever logged).
 */
class KeptCoverSource(context: Context, private val session: () -> Session) : CoverStore.Source {
    private val pictures = File(context.cacheDir, "artwork")

    override fun cached(id: String, size: Int): ByteArray? = runCatching {
        CoverArtKeyer.pictureFile(pictures, session().accountKey, CoverArt(id, CoverClass.forEdge(size)), session().knownFeatures?.coverVersion)
            .takeIf { it.isFile }?.readBytes()?.takeIf(CoverGuard::isImage)
    }.getOrNull()

    /** Cancellable: a cancelled pass (Wi-Fi lost, the transfer job stopped, sign-out) cancels the request itself. */
    override suspend fun fetch(id: String, size: Int): ByteArray? = runCatching {
        // §6.5: the cover by its coverId, the token in the header only; at the server's size ([segnoCover]).
        segnoCover(session(), null, CoverArt(id, CoverClass.forEdge(size))).takeIf(CoverGuard::isImage)
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()

    override fun storedAs(size: Int): Int = coverStoredAs(session(), size)

    /** §6.5: the renderer version the store writes its copies under. */
    override fun version(): String? = runCatching { session().knownFeatures?.coverVersion }.getOrNull()
}

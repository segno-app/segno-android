package io.github.segno_app.android.ui.library

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.segno_app.android.session.Session
import io.github.segno_app.android.session.SessionRepository
import io.github.segno_app.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class RatingState(val overrides: Map<String, Int> = emptyMap(), val busy: Boolean = false, val failed: Boolean = false, val failedId: String? = null)

/**
 * Session-scoped optimistic ratings shared by album rows and the player. [writeRating] is the Segno write
 * (`IndexWrites.rateAlbum`, which also lays the value into the index); one write per item in flight.
 */
class LibraryActions internal constructor(
    private val current: () -> Boolean,
    private val unauthorized: suspend () -> Unit,
    private val writeRating: suspend (String, Int) -> Unit,
    /** Connect §2.10: after Segno confirmed [id]'s rating (live ratings and screens read it again). */
    private val onConfirmed: (String, Int) -> Unit = { _, _ -> },
) : ViewModel() {
    constructor(session: Session, sessions: SessionRepository, writeRating: suspend (String, Int) -> Unit,
        onConfirmed: (String, Int) -> Unit = { _, _ -> }) : this(
        { sessions.isCurrent(session.token) }, { sessions.segnoUnauthorized(session.token) }, writeRating, onConfirmed)
    private val mutable = MutableStateFlow(RatingState())
    val ratings = mutable.asStateFlow()
    private var activeId: String? = null
    private var desired = 0
    fun rate(id: String, value: Int) {
        if (!current() || (activeId != null && activeId != id)) return
        desired = value.coerceIn(0, 5)
        if (activeId == id) {
            mutable.value = mutable.value.copy(overrides = mutable.value.overrides + (id to desired))
            return
        }
        activeId = id
        var confirmed = mutable.value.overrides
        mutable.value = RatingState(confirmed + (id to desired), busy = true)
        viewModelScope.launch {
            try {
                do {
                    val sending = desired
                    writeRating(id, sending)
                    ensureActive()
                    if (!current()) return@launch
                    confirmed = confirmed + (id to sending)
                } while (sending != desired)
                // Segno confirmed it (and the write laid it into the index): the override goes, so a later change from
                // another device (index, live push) shows again instead of this value (it never dropped before).
                mutable.value = mutable.value.copy(overrides = mutable.value.overrides - id, busy = false)
                onConfirmed(id, desired)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (!current()) return@launch
                mutable.value = RatingState(confirmed, failed = true, failedId = id)
                if ((e as? io.github.segno_app.core.segno.SegnoError.Problem)?.unauthorized == true) unauthorized()
            }
            finally { activeId = null }
        }
    }

}

internal val LocalLibraryActions = staticCompositionLocalOf<LibraryActions?> { null }
internal val LocalLibrarySession = staticCompositionLocalOf<Session?> { null }
internal val LocalOpenPlaylist = staticCompositionLocalOf<(String) -> Unit> { {} }
internal val LocalOpenAlbum = staticCompositionLocalOf<(String) -> Unit> { {} }
/** Opens the artist page of a playing track, given its album and song IDs (FX-5 item 4). */
internal val LocalOpenTrackArtist = staticCompositionLocalOf<(albumId: String, songId: String) -> Unit> { { _, _ -> } }
/** PF-10a: opens an artist page by id (Now Playing's per-artist taps; the player collapses first). */
internal val LocalOpenArtist = staticCompositionLocalOf<(artistId: String) -> Unit> { {} }
/** The playing track's Segno `credit` (§4.5), from its album in the index; empty when unknown. */
internal val LocalTrackCredit = staticCompositionLocalOf<suspend (albumId: String, songId: String) -> List<io.github.segno_app.core.model.CreditPiece>> { { _, _ -> emptyList() } }

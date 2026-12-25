package io.github.segno_app.android.ui.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.segno_app.android.session.Session
import io.github.segno_app.android.session.SessionRepository
import io.github.segno_app.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import io.github.segno_app.android.ui.common.retryWhenBack

data class LibraryState(
    val artists: List<Artist> = emptyList(), val artist: ArtistPage? = null,
    val results: SearchResults = SearchResults(), val query: String = "",
    val loading: Boolean = false, val failed: Boolean = false, val offline: Boolean = false,
    /** The shown search results came from this phone (offline: the phone's catalogue, see the shell). */
    val fromPhone: Boolean = false,
    val projection: ArtistProjection = ArtistProjection(),
    val pending: Boolean = false,
    /** Artists tab: [artists] in the index's name order with its letter sections. */
    val index: io.github.segno_app.core.library.ArtistIndex? = null,
    /** Live answers so far (OF-1c-b's way back waits for the next one). */
    val answers: Int = 0,
)

// Search shows at most this many of each kind; a section that reaches its limit shows no "more" affordance.
private const val ARTIST_LIMIT = 16
private const val ALBUM_LIMIT = 24
private const val SONG_LIMIT = 40

/**
 * The Artists tab, the artist page and Search. ADR-014 §4: Artists and the artist page read the library index
 * (redrawn after every sync write); the artist page's order comes from `GET /artists/{id}?include=albums`, stored in the
 * index and asked again when the index's generation moved; Search asks Segno (`GET /search`).
 */
class LibraryViewModel(private val session: Session, private val sessions: SessionRepository,
    private val index: io.github.segno_app.core.segno.IndexReader,
    private val requestSync: () -> Unit = {},
    recovered: Flow<Unit> = emptyFlow(),
    private val isOnline: () -> Boolean = { true }) : ViewModel() {
    private val mutable = MutableStateFlow(LibraryState())
    val state = mutable.asStateFlow()
    private var job: Job? = null
    private var artistsJob: Job? = null
    private var lastRequest: (() -> Unit)? = null
    /** The Artists flow's last read had a completed index (see [artists]). */
    private var artistsCurrent = false
    init { viewModelScope.retryWhenBack(recovered, { mutable.value.failed }, { lastRequest?.invoke() }) }

    /** The Artists tab: album artists in the index's name order with its letter sections; again while shown asks for a sync. */
    fun artists() {
        // With a completed index the reload counts as an answer (a `304` sync re-emits nothing).
        if (artistsJob?.isActive == true) {
            requestSync()
            if (artistsCurrent) mutable.value = mutable.value.copy(answers = mutable.value.answers + 1)
            return
        }
        artistsJob = viewModelScope.launch {
            // The list and its letter runs come from one read, so a section never points past the list.
            combine(index.gate, index.artistList()) { gate, list -> gate to list }
                .collect { (gate, list) ->
                    artistsCurrent = gate.complete
                    mutable.value = mutable.value.copy(artists = list.artists, index = io.github.segno_app.core.library.ArtistIndex.ordered(list.artists, list.runs),
                        loading = gate.loading, failed = gate.failed, answers = mutable.value.answers + if (gate.complete) 1 else 0)
                }
        }
    }

    /**
     * The artist page from the index. Online, an order never stored (or stored for an older generation) is asked first,
     * so the page does not jump from the fallback order to the server's; a failed ask keeps the fallback.
     */
    fun artist(id: String) {
        lastRequest = { artist(id) }
        job?.cancel()
        job = viewModelScope.launch {
            mutable.value = mutable.value.copy(loading = true, failed = false, offline = false)
            if (isOnline() && sessions.isCurrent(session.token) && index.needsArtistOrder(id)) {
                try {
                    val answer = session.segno.artist(id)
                    index.generation()?.let { index.storeArtistOrder(answer, it) }
                } catch (e: CancellationException) { throw e }
                catch (e: io.github.segno_app.core.segno.SegnoError.Problem) { if (e.status == 401) sessions.segnoUnauthorized(session.token) }
                catch (_: Exception) { /* The index's own order stands in. */ }
            }
            combine(index.gate, index.artist(id)) { gate, page -> gate to page }.collect { (gate, page) ->
                val projection = page?.let { p -> withContext(Dispatchers.Default) {
                    ArtistProjection.ordered(p.albums.filter { it.id !in p.appearsOn }, p.albums.filter { it.id in p.appearsOn })
                } }
                mutable.value = mutable.value.copy(artist = page?.let { ArtistPage(it.artist, it.albums) },
                    projection = projection ?: ArtistProjection(), loading = page == null && gate.loading,
                    failed = page == null && !gate.loading, answers = mutable.value.answers + if (gate.complete) 1 else 0)
            }
        }
    }

    /**
     * OF-1c-c: offline the shell searches the phone's catalogue itself; the model only keeps the query (no request, no
     * fallback), so the way back can ask the server for it.
     */
    fun hold(query: String) {
        lastRequest = { search(query) }
        job?.cancel()
        mutable.value = mutable.value.copy(query = query, pending = false, failed = false, offline = false, loading = false)
    }

    /** §5.6: matching and ranking are Segno's; nothing is searched on the phone while online. */
    fun search(query: String) {
        lastRequest = { search(query) }
        job?.cancel()
        mutable.value = mutable.value.copy(query = query, pending = query.isNotBlank(), failed = false, offline = false, loading = false,
            fromPhone = false, results = if (query.isBlank()) SearchResults() else mutable.value.results)
        // A blank query is answered at once (nothing to ask): it counts as a live answer, so the way back ends.
        if (query.isBlank()) { mutable.value = mutable.value.copy(answers = mutable.value.answers + 1); return }
        job = viewModelScope.launch {
            try {
                delay(250)
                if (!isOnline()) {
                    mutable.value = mutable.value.copy(loading = false, pending = false, failed = true, offline = true)
                    return@launch
                }
                coroutineScope {
                    val indicator = launch { delay(300); mutable.value = mutable.value.copy(loading = true) }
                    val results = session.segno.search(query, artistLimit = ARTIST_LIMIT, albumLimit = ALBUM_LIMIT, songLimit = SONG_LIMIT)
                    indicator.cancel()
                    if (sessions.isCurrent(session.token)) mutable.value = mutable.value.copy(results = results, loading = false,
                        failed = false, pending = false, answers = mutable.value.answers + 1)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: io.github.segno_app.core.segno.SegnoError.Problem) {
                if (e.status == 401) sessions.segnoUnauthorized(session.token)
                mutable.value = mutable.value.copy(loading = false, failed = true, pending = false)
            }
            catch (_: Exception) { mutable.value = mutable.value.copy(loading = false, failed = true, pending = false, offline = !isOnline()) }
        }
    }
}

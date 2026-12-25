package io.github.segno_app.android.ui.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.segno_app.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/**
 * Albums, Playlists and playlist detail. From the library index: [loading] until the first snapshot has
 * completed, and a list is always whole. Best New too (BP-LIST-02): an index sort like the others.
 */
data class CollectionState(val albums: List<Album> = emptyList(), val playlists: List<Playlist> = emptyList(),
    val playlist: PlaylistPage? = null, val loading: Boolean = true, val failed: Boolean = false,
    /** Albums tab: the sections of [albums] for the current sort (empty below 60 albums). */
    val sections: List<io.github.segno_app.core.library.LibrarySection> = emptyList(),
    /** The kind [sections] were cut by, so their headings match them while a new sort's list is still coming. */
    val sectionKind: io.github.segno_app.core.library.AlbumSectionKind? = null,
    /** Whole fresh server answers so far (OF-1c-b's way back waits for the next one). */
    val answers: Int = 0,
    /** AA-4c: a playlist page's header covers from the phone (stored covers only); null: its songs' covers (online). */
    val headerCovers: List<String>? = null)

class CollectionViewModel(
    private val index: io.github.segno_app.core.segno.IndexReader,
    private val requestSync: () -> Unit,
    private val computation: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    private val mutable = MutableStateFlow(CollectionState())
    val state = mutable.asStateFlow()
    private var job: Job? = null
    /** What the running [job] follows ("albums/<sort>/<sections>", "playlists", "playlist/<id>"). */
    private var route: String? = null
    /** The running [job]'s last read had a completed index (its list is current; see [reloaded]). */
    private var current = false

    /**
     * ADR-014 §4: the Albums tab in [sort], read from the index and redrawn after every sync write (Best New
     * too: a rating moves an album in or out). Title sections are the index's letter runs (§5.4); the other sorts keep
     * their date sections. A revisit or sort change costs no request; [refresh] (pull-to-refresh, retry) asks for a sync.
     */
    fun albums(sort: AlbumSort, refresh: Boolean = false) {
        if (refresh) requestSync()
        val sections = sort.sections
        val indexSort = sort.type?.let(::indexSort) ?: io.github.segno_app.core.segno.IndexSort.HIGHLIGHTS
        val next = "albums/$indexSort/$sections"
        if (route == next && job?.isActive == true) { if (refresh) reloaded(); return }
        job?.cancel()
        current = false
        if (route != next) mutable.value = CollectionState(answers = mutable.value.answers)
        route = next
        job = viewModelScope.launch {
            // The list and its letter runs come from one read, so a section never points past the list.
            combine(index.gate, index.albumList(indexSort)) { gate, list -> gate to list }
                .collectLatest { (gate, list) ->
                    val split = withContext(computation) { io.github.segno_app.core.library.AlbumSectioner.sections(sections, list.albums, list.runs) }
                    publish(CollectionState(albums = list.albums, sections = split, sectionKind = sections), gate)
                }
        }
    }

    /**
     * Leaving the Albums tab stops following the index (no re-read of the list on every write while hidden).
     * The route stays, so the next visit follows it again without a loading flash.
     */
    fun pause() { job?.cancel() }

    /** The Playlists tab; called again while shown (pull-to-refresh, retry), it asks for a sync. */
    fun playlists() = follow("playlists") { combine(index.gate, index.playlists()) { gate, list -> gate to CollectionState(playlists = list) } }

    /** A playlist page; called again while shown (pull-to-refresh, an edit), it asks for a sync. */
    fun playlist(id: String) = follow("playlist/$id") {
        combine(index.gate, index.playlist(id)) { gate, page -> gate to CollectionState(playlist = page, failed = page == null && gate.complete) }
    }

    private fun follow(next: String, states: () -> kotlinx.coroutines.flow.Flow<Pair<io.github.segno_app.core.segno.IndexGate, CollectionState>>) {
        if (route == next && job?.isActive == true) { requestSync(); reloaded(); return }
        job?.cancel()
        current = false
        route = next
        job = viewModelScope.launch { states().collect { (gate, state) -> publish(state, gate) } }
    }

    /**
     * A reload of a list that is following a completed index counts as an answer. Its sync may be a
     * `304` and write nothing, so the flow would never emit again and the way back from the phone would never end.
     */
    private fun reloaded() {
        if (current) mutable.value = mutable.value.copy(answers = mutable.value.answers + 1)
    }

    private fun publish(state: CollectionState, gate: io.github.segno_app.core.segno.IndexGate) {
        current = gate.complete
        mutable.value = state.copy(loading = gate.loading, failed = state.failed || gate.failed,
            answers = mutable.value.answers + if (gate.complete) 1 else 0)
    }

    companion object {
        fun indexSort(type: AlbumListType): io.github.segno_app.core.segno.IndexSort = when (type) {
            AlbumListType.ALPHABETICAL -> io.github.segno_app.core.segno.IndexSort.NAME
            AlbumListType.NEWEST -> io.github.segno_app.core.segno.IndexSort.ADDED
            AlbumListType.RECENT_RELEASES -> io.github.segno_app.core.segno.IndexSort.RELEASED
            AlbumListType.RECENTLY_PLAYED -> io.github.segno_app.core.segno.IndexSort.RECENT
        }
    }
}

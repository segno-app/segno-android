package io.github.segno_app.android.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.segno_app.core.model.*
import io.github.segno_app.core.segno.AlbumResumeItem
import io.github.segno_app.android.ui.common.retryWhenBack
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class HomeState(
    /** New in Library (the index's newest added albums). */
    val albums: List<Album> = emptyList(),
    /**
     * BP-CONN-28: every album started as an album, the last start first, from the index. An album with an open point is
     * [AlbumProgress.UNFINISHED] (its [Album.resume] draws the pie). The playing one leaves the big cover and the wall ([homeTop]).
     */
    val recentlyPlayed: List<Album> = emptyList(),
    /** Segno's album now playing (§7.9.3 `nowPlayingAlbumId`, [io.github.segno_app.core.connect.LiveState.playingAlbumId]). */
    val playingAlbumId: String? = null,
    /** Best New (BP-LIST-02): the index's albums rated 4 or 5 in Segno's `releaseKey` order, hidden when empty. */
    val bestNew: List<Album> = emptyList(),
    /** N-1: the last played albums (plays), only for the Artists tab's "Recently played" faces. */
    val played: List<Album> = emptyList(),
    /** BP-CONN-28: the index's open album points, the last moved first; not shown on Home, the album page resumes from it. */
    val continueListening: List<AlbumResumeItem> = emptyList(),
    val playlists: List<Playlist> = emptyList(),
    val loading: Boolean = true,
    val failed: Boolean = false,
    /** PF-9b: the index has completed a snapshot, so an empty [continueListening] really is empty. */
    val resumeKnown: Boolean = false,
    /** Live shelf answers so far (OF-1c-c: Home's way back from the phone waits for the next one). */
    val answers: Int = 0,
)

/**
 * ADR-014 §4: Home's shelves from the library index, redrawn after every sync write; [HomeState.loading] stays
 * true until the first snapshot has completed. A refresh asks for a sync. BP-CONN-28: Recently Played and Continue
 * Listening are index reads too, and so is Best New (BP-LIST-02).
 */
class HomeViewModel internal constructor(
    recovered: Flow<Unit> = emptyFlow(),
    liveShelves: Flow<HomeState>,
    private val requestSync: () -> Unit = {},
    /** Segno's album now playing (§7.9.3 `nowPlayingAlbumId`, [io.github.segno_app.core.connect.LiveState.playingAlbumId]). */
    playingAlbum: Flow<String?> = flowOf(null),
) : ViewModel() {
    constructor(index: io.github.segno_app.core.segno.IndexReader, requestSync: () -> Unit, recovered: Flow<Unit> = emptyFlow(),
        playingAlbum: Flow<String?> = flowOf(null)) : this(
        recovered = recovered,
        liveShelves = combine(index.gate, index.home(recentLimit = HomeLayout.RECENT_LIMIT, bestNewLimit = HomeLayout.HIGHLIGHT_LIMIT)) { gate, home ->
            HomeState(albums = home.recentlyAdded, recentlyPlayed = home.recentlyPlayed, bestNew = home.bestNew,
                played = home.played, continueListening = home.continueListening, playlists = home.playlists,
                loading = gate.loading, failed = gate.failed, resumeKnown = gate.complete)
        },
        requestSync = requestSync,
        playingAlbum = playingAlbum,
    )

    private val mutable = MutableStateFlow(HomeState())
    val state = mutable.asStateFlow()
    /** The index shelves' last read had a completed index (see [refresh]). */
    private var shelvesCurrent = false

    init {
        // The index's shelves; they show also when the session needs a login (the index is on the phone).
        viewModelScope.launch {
            combine(liveShelves, playingAlbum.distinctUntilChanged()) { live, playing -> live.copy(playingAlbumId = playing) }
                .collect { live ->
                    shelvesCurrent = !live.loading && !live.failed
                    mutable.update { live.copy(answers = it.answers + if (shelvesCurrent) 1 else 0) }
                }
        }
        viewModelScope.retryWhenBack(recovered, { mutable.value.failed }, ::refresh)
    }

    fun refresh() {
        requestSync()
        // With a completed index the reload counts as an answer (a `304` sync re-emits nothing).
        if (shelvesCurrent) mutable.update { it.copy(answers = it.answers + 1) }
    }
}

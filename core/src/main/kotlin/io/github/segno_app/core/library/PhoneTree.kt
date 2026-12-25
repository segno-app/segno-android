package io.github.segno_app.core.library

import io.github.segno_app.core.connectivity.Reachability
import io.github.segno_app.core.model.AlbumListPage
import io.github.segno_app.core.model.AlbumListType
import io.github.segno_app.core.model.AlbumPage
import io.github.segno_app.core.model.ArtistPage
import io.github.segno_app.core.model.Playlist
import io.github.segno_app.core.model.PlaylistPage
import io.github.segno_app.core.model.LibraryError
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * ADR-014 §5: the car's browse tree from the phone ([OfflineCatalogue], the phone's offline views' own
 * queries over the index and `cache_tracks`). Only what's on the phone ([onPhone]: the cached song ids): albums with a
 * visible track here, their album artists, the playlists the phone shows offline ([OfflineCatalogue.playlistShown]); an
 * album or playlist lists (and so queues) only its songs on the phone. No server bookmarks offline, so Home leaves
 * Continue Listening out. One instance per car request; the shelf is read once, on first use. AA-6 [completeOnly]:
 * "Complete albums only" as on the phone ([OfflineCatalogue.Shelf.completeOnly]): partial albums leave the lists, the
 * artists and their pages, and Search finds their songs here as tracks only. Playlists follow the phone's rule for the
 * setting; a playlist's and a partial album's own page still open by id (no error screen while driving), as on
 * the phone. Playback (taps, voice) uses an instance without it, so a track or a voice match still plays.
 */
class PhoneTreeSource(
    private val catalogue: OfflineCatalogue,
    private val onPhone: Set<String>,
    /** Song id to its last play on the phone (wall clock), for Recently Played. */
    private val playedAt: Map<String, Long> = emptyMap(),
    private val completeOnly: Boolean = false,
) : TreeSource {
    private val lock = Mutex()
    private var shelf: OfflineCatalogue.Shelf? = null
    private suspend fun shelf() = lock.withLock {
        shelf ?: catalogue.shelf(onPhone, playedAt).let { if (completeOnly) it.completeOnly() else it }.also { shelf = it }
    }

    override suspend fun complete() = catalogue.complete()

    override suspend fun getAlbumList2(size: Int, offset: Int, type: AlbumListType): AlbumListPage {
        val shelf = shelf()
        val all = if (type == AlbumListType.RECENTLY_PLAYED) shelf.recentlyPlayed(Int.MAX_VALUE) else shelf.ordered(type)
        return AlbumListPage(all.drop(offset.coerceAtLeast(0)).take(size.coerceAtLeast(0)))
    }

    override suspend fun getArtist(id: String): ArtistPage = catalogue.artist(id, shelf())?.first ?: throw LibraryError.NotFound()

    override suspend fun getAlbum(id: String): AlbumPage = catalogue.album(id, onPhone)?.first
        ?.let { page -> page.copy(songs = page.songs.filter { it.id in onPhone }) } ?: throw LibraryError.NotFound()

    @Volatile private var counts: Map<String, OfflineCatalogue.Count> = emptyMap()

    /** The phone's offline playlists (by [completeOnly]), with their songs on the phone counted for [playlistSongs]. */
    override suspend fun getPlaylists() = catalogue.playlists(onPhone, completeOnly).let { (lists, counts) ->
        this.counts = counts
        lists
    }

    override val continueListening get() = false

    /** The phone's offline Playlists rule: "n of N songs" while some are not on the phone, else "N songs". */
    override fun playlistSongs(playlist: Playlist): String? = counts[playlist.id]
        ?.let { if (it.partial) "${it.label} songs" else songsLine(it.total) } ?: super.playlistSongs(playlist)

    override suspend fun getPlaylist(id: String): PlaylistPage = catalogue.playlist(id, onPhone)?.first
        ?.let { page -> page.copy(songs = page.songs.filter { it.id in onPhone }) } ?: throw LibraryError.NotFound()

    override suspend fun search3(query: String, artistCount: Int, albumCount: Int, songCount: Int) =
        catalogue.search(query, shelf(), onPhone, artistCount, albumCount, songCount)
}

/**
 * Where the car's requests are served from. Browsing asks the server nothing (it reads the index, or the
 * phone's music while the server can't be reached, [browsePhone]).: "Play music" asks the server only for the Liked
 * station, each call within [LIVE_TIMEOUT_MS]; the album chain and its phone fallback are gone.
 */
object CarFallback {
    /**
     * How long a car request waits for one server call (the Liked station's `next`). Below the client's 30 s call
     * timeout, so a dead zone never keeps the car waiting longer than before.
     */
    const val LIVE_TIMEOUT_MS = 8_000L

    /**
     * The car browses the phone's music whenever the server can't be reached (offline, automatic or chosen, or
     * unreachable), as the deleted per-request fallback ended up doing, and the index otherwise. Browsing asks the server
     * nothing, so this is read from the reachability state, not from a failed call.
     */
    fun browsePhone(state: Reachability.State) = !state.reachable
}

/** AA-5: when the car reloads its lists. */
object CarReloads {
    /** Source switches reach the car at most once per this; the last one in a window follows when it ends. */
    const val SWITCH_GAP_MS = 10_000L

    /**
     * The first value at once, then at most one per [gapMs]: values inside a window collapse into one that follows when
     * the window ends (so the final state still arrives).
     */
    fun <T> Flow<T>.atMostEvery(gapMs: Long): Flow<T> = channelFlow {
        val pending = Channel<T>(Channel.CONFLATED)
        launch { collect { pending.send(it) }; pending.close() }
        for (value in pending) { send(value); delay(gapMs) }
    }

    /**
     * The car's Queues tab reloads when the phone's queue list ([snapshots]) or the current queue changes.
     * [current] (the queue id the player holds, whether it plays here) is read on each of [ticks] (the player's state) and
     * each new list; only a change of either reloads, the first value is the subscribe's own load.
     */
    fun queuesChanged(snapshots: Flow<Any?>, ticks: Flow<Any?>, current: () -> Any?): Flow<Unit> =
        combine(snapshots, ticks) { list, _ -> list to current() }.distinctUntilChanged().drop(1).map { }

    /**
     * What of the car's phone lists the on-phone track set alone can change: the albums with a track here,
     * each with whether it is complete ("Only complete albums" keeps those). A track more or less of an album that stays
     * partial changes nothing here, so it reloads nothing. The same for the playlists (`playlist/<id>`): those
     * shown, each with whether "Only complete albums" shows it too ([OfflineCatalogue.playlistPlaces]).
     */
    suspend fun phoneLists(catalogue: OfflineCatalogue, onPhone: Set<String>): Map<String, Boolean> =
        catalogue.shelf(onPhone).counts.mapValues { it.value.complete } +
            catalogue.playlistPlaces(onPhone).mapKeys { "playlist/${it.key}" }
}

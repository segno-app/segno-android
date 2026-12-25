package io.github.segno_app.android.ui.offline

import androidx.compose.runtime.*
import io.github.segno_app.android.ui.library.CollectionState
import io.github.segno_app.android.ui.library.LibraryState
import io.github.segno_app.core.library.AlbumSectionKind
import io.github.segno_app.core.library.AlbumSectioner
import io.github.segno_app.core.library.ArtistIndex
import io.github.segno_app.core.library.OfflineCatalogue
import io.github.segno_app.core.library.toLibrarySections
import io.github.segno_app.core.model.AlbumListType
import io.github.segno_app.core.model.ArtistProjection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

/**
 * The shell's views from the phone, read from the library index and the music cache ([cached]: the
 * song ids on the phone). [reload] runs while the views show the phone and after each pass over a change to the cache or
 * the index ([io.github.segno_app.android.SegnoApp.phoneRuns]); the last result stays for the way back. Pages are read on demand ([album], [artist],
 * [playlist]). All reads off the main thread.
 */
@Stable
class PhoneLibrary(private val catalogue: OfflineCatalogue, private val cached: () -> List<io.github.segno_app.core.cache.CachedTrack>) {
    var onPhone by mutableStateOf<OnPhone?>(null)
        private set
    private var shelf by mutableStateOf<OfflineCatalogue.Shelf?>(null)
    var artists by mutableStateOf<LibraryState?>(null)
        private set
    var playlists by mutableStateOf<CollectionState?>(null)
        private set
    /** Home from the phone (OF-1c-c): the shelves on the catalogue, completed per view ([home]). */
    var homeShelves by mutableStateOf<io.github.segno_app.android.ui.home.HomeState?>(null)
        private set
    /** Bumped by each [reload]: open pages read themselves again. */
    var revision by mutableIntStateOf(0)
        private set

    /**
     * [completeOnly]: "Only complete albums", the partial albums leave every list here ([OfflineCatalogue.Shelf.completeOnly]);
     * The playlists follow it too ([OfflineCatalogue.playlistShown]).
     */
    suspend fun reload(completeOnly: Boolean = false) {
        val records = withContext(Dispatchers.Default) { cached() }
        val songs = records.mapTo(HashSet()) { it.songId }
        val played = records.mapNotNull { r -> r.lastPlayedAt?.let { r.songId to it } }.toMap()
        val newShelf = catalogue.shelf(songs, played).let { if (completeOnly) it.completeOnly() else it }
        val (lists, listCounts) = catalogue.playlists(songs, completeOnly)
        // The index's name order and letter runs (§5.4), as the live Artists tab.
        val lettered = catalogue.letteredArtists(newShelf)
        val artistList = lettered.map { it.item }
        val index = ArtistIndex.ordered(artistList, lettered.map { it.letter }.toLibrarySections())
        val counts = newShelf.counts.mapKeys { "album/${it.key}" } + listCounts.mapKeys { "playlist/${it.key}" }
        shelf = newShelf
        artists = LibraryState(artists = artistList, index = index)
        playlists = CollectionState(playlists = lists, loading = false)
        val bestNew = catalogue.highlights(newShelf, io.github.segno_app.android.ui.home.HomeLayout.HIGHLIGHT_LIMIT)
        homeShelves = withContext(Dispatchers.Default) {
            io.github.segno_app.android.ui.home.HomeState(albums = newShelf.ordered(AlbumListType.NEWEST).take(HOME_SHELF),
                recentlyPlayed = newShelf.recentlyPlayed(io.github.segno_app.android.ui.home.HomeLayout.RECENT_LIMIT), bestNew = bestNew,
                playlists = lists, loading = false, resumeKnown = true)
        }
        onPhone = OnPhone(songs, counts)
        revision++
    }

    /**
     * The Albums tab from the phone in [type]'s order (null: Best New's, from the index), with [sections] as the live tab
     * computes them.
     */
    suspend fun albums(type: AlbumListType?, sections: AlbumSectionKind): CollectionState? {
        val current = shelf ?: return null
        return withContext(Dispatchers.Default) {
            val ordered = if (type == null) catalogue.highlights(current) else current.ordered(type)
            // The Title sections are the index's letter runs (§5.4), as online.
            val split = AlbumSectioner.sections(sections, ordered, current.lettered().map { it.letter }.toLibrarySections())
            CollectionState(albums = ordered, loading = false, sections = split, sectionKind = sections)
        }
    }

    /** An album page from the phone; with nothing of it here, the "Not saved offline" block (failed, no page). */
    suspend fun album(id: String): io.github.segno_app.android.ui.album.AlbumState {
        val songs = onPhone?.songs ?: return io.github.segno_app.android.ui.album.AlbumState(loading = true)
        val found = catalogue.album(id, songs)
        return io.github.segno_app.android.ui.album.AlbumState(found?.first, loading = false, failed = found == null)
    }

    /**
     * Home from the phone, the same layout: the shelves on the catalogue (New in Library, Recently Played from the phone's
     * play dates, Best New's saved albums, the offline playlists). The playing album leaves the wall as online.
     */
    fun home(live: io.github.segno_app.android.ui.home.HomeState): io.github.segno_app.android.ui.home.HomeState? {
        val shelves = homeShelves ?: return null
        if (onPhone == null) return null
        return shelves.copy(playingAlbumId = live.playingAlbumId)
    }

    /** Search offline: the catalogue's FTS, only what's on the phone. */
    suspend fun search(query: String): io.github.segno_app.core.model.SearchResults {
        val current = shelf ?: return io.github.segno_app.core.model.SearchResults()
        val songs = onPhone?.songs ?: return io.github.segno_app.core.model.SearchResults()
        return catalogue.search(query, current, songs)
    }

    /**
     * An album page from the phone for an action (menus, Search, Go to artist offline); null when nothing of it is here.
     * A tap before the phone's first read waits for it (the action is not lost), at most [FIRST_READ_MS].
     */
    suspend fun albumPage(id: String): io.github.segno_app.core.model.AlbumPage? = firstRead()?.songs?.let { catalogue.album(id, it)?.first }
    suspend fun artistPage(id: String): io.github.segno_app.core.model.ArtistPage? { firstRead(); return shelf?.let { catalogue.artist(id, it)?.first } }
    suspend fun playlistPage(id: String): io.github.segno_app.core.model.PlaylistPage? = firstRead()?.songs?.let { catalogue.playlist(id, it)?.first }

    /** What's on the phone, once read ([reload] sets the shelf first, then this). */
    suspend fun firstRead(): OnPhone? = onPhone ?: kotlinx.coroutines.withTimeoutOrNull(FIRST_READ_MS) {
        snapshotFlow { onPhone }.filterNotNull().first()
    }

    suspend fun artist(id: String): LibraryState {
        val current = shelf ?: return LibraryState(loading = true)
        val found = catalogue.artist(id, current) ?: return LibraryState(failed = true, offline = true)
        val projection = ArtistProjection.ordered(found.first.albums, found.second)
        return LibraryState(artist = found.first, projection = projection)
    }

    suspend fun playlist(id: String): CollectionState {
        val songs = onPhone?.songs ?: return CollectionState(loading = true)
        val found = catalogue.playlist(id, songs) ?: return CollectionState(loading = false, failed = true)
        // The stored-cover checks stat files: off Main.
        val covers = withContext(Dispatchers.IO) { catalogue.headerCovers(found.first) }
        return CollectionState(playlist = found.first, loading = false, headerCovers = covers)
    }
}

private const val HOME_SHELF = 24
/** How long an action waits for the phone's first read (a catalogue read: well under a second on a phone). */
internal const val FIRST_READ_MS = 5_000L

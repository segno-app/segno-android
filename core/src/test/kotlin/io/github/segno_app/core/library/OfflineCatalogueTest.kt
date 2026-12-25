package io.github.segno_app.core.library

import io.github.segno_app.core.library.OfflineIndex.Companion.hide
import io.github.segno_app.core.library.OfflineIndex.Companion.songOf
import io.github.segno_app.core.segno.ArtistAlbum
import io.github.segno_app.core.segno.ArtistAlbums
import io.github.segno_app.core.segno.FakeSegnoFeed
import io.github.segno_app.core.segno.IndexReader
import io.github.segno_app.core.model.Album
import io.github.segno_app.core.model.AlbumListType
import io.github.segno_app.core.model.Artist
import io.github.segno_app.core.model.SearchResults
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant

/**
 * ADR-014 §5: the offline views read the Segno index plus `cache_tracks`. An album is on the
 * phone when one of its visible songs is cached; `Count(onPhone, total)` counts index `songs` rows (visible songs only,
 * never the album's display `songCount`), `known` is always true; hidden songs count nowhere. Library: [OfflineIndex].
 */
class OfflineCatalogueTest {
    @get:Rule val tmp = TemporaryFolder()
    /** The Artists tab's list without its letters ([OfflineCatalogue.letteredArtists]). */
    private suspend fun OfflineCatalogue.artists(shelf: OfflineCatalogue.Shelf): List<Artist> = letteredArtists(shelf).map { it.item }
    private lateinit var index: OfflineIndex

    @After fun close() { if (::index.isInitialized) index.close() }

    private suspend fun standard(): OfflineIndex = OfflineIndex(tmp.root).also { index = it }.standard()
    private suspend fun shelf(completeOnly: Boolean = false) = index.catalogue().shelf(index.onPhone(), index.playedAt())
        .let { if (completeOnly) it.completeOnly() else it }

    @Test(timeout = 30_000) fun anAlbumIsOnThePhoneWhenOneOfItsSongsIsCached() = runBlocking {
        standard()
        // A cached file whose song is not in the index (deleted, slice 3 evicts it) is never counted or offered.
        index.cache("so_gone" to 99L)
        val shelf = shelf()
        assertEquals(setOf("al_1", "al_2", "al_3"), shelf.albums.map { it.id }.toSet())
        assertEquals(setOf("al_1", "al_2", "al_3"), shelf.ids)
        assertEquals(OfflineCatalogue.Count(3, 4), shelf.counts["al_1"])
        assertEquals("3 of 4", shelf.counts.getValue("al_1").label)
        assertTrue(shelf.counts.getValue("al_1").partial)
        assertEquals(OfflineCatalogue.Count(1, 1), shelf.counts["al_2"])
        assertTrue(shelf.counts.getValue("al_2").complete)
        assertEquals(OfflineCatalogue.Count(1, 2), shelf.counts["al_3"])
        assertNull("nothing of al_4 is here", shelf.counts["al_4"])
    }

    /** Test plan 2b-2: a hidden cached song is not counted; complete with every visible song here; partial when one returns. */
    @Test(timeout = 30_000) fun aHiddenSongNeverCountsAndAnUnhiddenOneCountsAgain() = runBlocking {
        standard()
        // so_13 (not here) and so_14 (cached) are hidden. The album upsert is not re-sent: the totals count index songs rows.
        index.change(hide("so_13"), hide("so_14"))
        val catalogue = index.catalogue()
        var shelf = shelf()
        assertEquals("only the visible songs, the cached hidden one left out", OfflineCatalogue.Count(2, 2), shelf.counts["al_1"])
        assertTrue(shelf.counts.getValue("al_1").complete)
        assertEquals(setOf("al_1", "al_2"), shelf.completeOnly().ids)
        val (page, count) = catalogue.album("al_1", index.onPhone())!!
        assertEquals(listOf("so_11", "so_12"), page.songs.map { it.id })
        assertEquals(OfflineCatalogue.Count(2, 2), count)

        // so_13 is shown again (not cached): the album is partial again.
        index.change(songOf("so_13", "al_1", 3, "Light Three", listOf("ar_n")))
        shelf = shelf()
        assertEquals(OfflineCatalogue.Count(2, 3), shelf.counts["al_1"])
        assertFalse("al_1" in shelf.completeOnly().ids)
        assertEquals(listOf("so_11", "so_12", "so_13"), catalogue.album("al_1", index.onPhone())!!.first.songs.map { it.id })

        // so_14 comes back, its file still cached: it counts again.
        index.change(songOf("so_14", "al_1", 4, "Light Four", listOf("ar_n")))
        assertEquals(OfflineCatalogue.Count(3, 4), shelf().counts["al_1"])
    }

    @Test(timeout = 30_000) fun anAlbumWhoseOnlyCachedSongIsHiddenIsNotOnThePhone() = runBlocking {
        standard()
        index.change(hide("so_21"))
        assertFalse("al_2" in shelf().ids)
        assertNull(index.catalogue().album("al_2", index.onPhone()))
    }

    /** "Only complete albums": only al_2 has every visible song here; artists and Search follow. */
    @Test(timeout = 30_000) fun completeOnlyKeepsAlbumsWithEveryVisibleSongHere() = runBlocking {
        standard()
        val catalogue = index.catalogue()
        val full = shelf()
        val complete = full.completeOnly()
        assertEquals(listOf("al_2"), complete.albums.map { it.id })
        assertEquals(setOf("ar_n"), complete.artistIds)
        assertEquals(listOf("ar_n"), catalogue.artists(complete).map { it.id })
        assertEquals(1, catalogue.artists(complete).single().albumCount)
        assertEquals(emptyList<String>(), catalogue.search("zed", complete, index.onPhone()).artists.map { it.id })
        assertEquals(listOf("ar_z"), catalogue.search("zed", full, index.onPhone()).artists.map { it.id })
        assertEquals(emptyList<String>(), catalogue.search("bright", complete, index.onPhone()).albums.map { it.id })
        // Every song of al_1 here: complete too.
        index.cache("so_13" to null)
        assertEquals(setOf("al_1", "al_2"), shelf(completeOnly = true).ids)
    }

    @Test(timeout = 30_000) fun theAlbumPageListsEveryVisibleSongInDiscAndTrackOrder() = runBlocking {
        standard()
        val catalogue = index.catalogue()
        val (page, count) = catalogue.album("al_1", index.onPhone())!!
        assertEquals("Bright", page.album.name)
        assertEquals(listOf("so_11", "so_12", "so_13", "so_14"), page.songs.map { it.id })
        assertEquals(OfflineCatalogue.Count(3, 4), count)
        assertNull(catalogue.album("al_4", index.onPhone()))
        assertNull(catalogue.album("nope", index.onPhone()))
    }

    /** Artists from `album_artists` and `song_artists` of the songs on the phone. */
    @Test(timeout = 30_000) fun artistsComeFromTheAlbumAndSongArtistsOfTheSongsHere() = runBlocking {
        standard()
        val catalogue = index.catalogue()
        val shelf = shelf()
        assertEquals(setOf("ar_n", "ar_z", "ar_g"), shelf.artistIds)
        // The Artists tab: album artists of the albums here, each with its number of albums here.
        assertEquals(mapOf("ar_n" to 2, "ar_z" to 1), catalogue.artists(shelf).associate { it.id to it.albumCount })
        assertEquals("Nova", catalogue.artists(shelf).first { it.id == "ar_n" }.name)
        val (nova, novaAppears) = catalogue.artist("ar_n", shelf)!!
        assertEquals(setOf("al_1", "al_2"), nova.albums.map { it.id }.toSet())
        assertEquals(listOf("al_3"), novaAppears.map { it.id })
        // Guest is only on so_32 (cached): no own album, appears on al_3.
        val (guest, guestAppears) = catalogue.artist("ar_g", shelf)!!
        assertEquals("Guest", guest.artist.name)
        assertEquals(emptyList<String>(), guest.albums.map { it.id })
        assertEquals(listOf("al_3"), guestAppears.map { it.id })
        // so_32 hidden: Guest and Zed have nothing here any more.
        index.change(hide("so_32"))
        val after = shelf()
        assertEquals(setOf("ar_n"), after.artistIds)
        assertNull(catalogue.artist("ar_g", after))
        assertNull(catalogue.artist("ar_z", after))
    }

    /**
     * ADR-014 §4: offline, an artist's albums follow the stored server order (`idx_artist_albums`,
     * chronological) first, then the index's name order, as online; without a stored order, name order alone.
     */
    @Test(timeout = 30_000) fun theStoredArtistOrderWinsOffline() = runBlocking {
        standard()
        val catalogue = index.catalogue()
        assertEquals("never opened online: name order (Arc A01, Bright B01)", listOf("al_2", "al_1"),
            catalogue.artist("ar_n", shelf())!!.first.albums.map { it.id })
        // The server's order puts Bright first; al_gone is not here; Arc has no stored position and follows by name.
        IndexReader(index.store).storeArtistOrder(ArtistAlbums(Artist("ar_n", "Nova"), listOf(
            ArtistAlbum(Album("al_gone", "Gone"), appearsOn = false), ArtistAlbum(Album("al_1", "Bright"), appearsOn = false),
            ArtistAlbum(Album("al_3", "Cold"), appearsOn = true))), "g_1")
        val (page, appears) = catalogue.artist("ar_n", shelf())!!
        assertEquals("stored first, then by name", listOf("al_1", "al_2"), page.albums.map { it.id })
        assertEquals(listOf("al_3"), appears.map { it.id })
        IndexReader(index.store).storeArtistOrder(ArtistAlbums(Artist("ar_n", "Nova"), listOf(
            ArtistAlbum(Album("al_2", "Arc"), appearsOn = false), ArtistAlbum(Album("al_1", "Bright"), appearsOn = false))), "g_2")
        assertEquals(listOf("al_2", "al_1"), catalogue.artist("ar_n", shelf())!!.first.albums.map { it.id })
    }

    /**
     * The tiles carry the release types and the compilation flag, so offline rows show "EP" and the
     * Artists tab's Recently played skips a compilation.
     */
    @Test(timeout = 30_000) fun tilesCarryReleaseTypesAndTheCompilationFlag() = runBlocking {
        index = OfflineIndex(tmp.root)
        index.snapshot(FakeSegnoFeed.artist("ar_1", "One", sortKey = "O"), FakeSegnoFeed.artist("ar_2", "Two", sortKey = "T"),
            FakeSegnoFeed.album("al_e", "Short", listOf("ar_1"), sortKey = "S", releaseTypes = """["ep"]"""),
            FakeSegnoFeed.album("al_c", "Mixed", listOf("ar_2"), sortKey = "M", compilation = true, releaseTypes = """["album","compilation"]"""),
            songOf("so_e", "al_e", 1, "Short Song", listOf("ar_1")), songOf("so_c", "al_c", 1, "Mixed Song", listOf("ar_2")))
        index.cache("so_e" to 10L, "so_c" to 20L)
        val albums = shelf().albums.associateBy { it.id }
        assertEquals(listOf("ep"), albums.getValue("al_e").releaseTypes)
        assertEquals("EP", ReleaseTypeLabel.of(albums.getValue("al_e").releaseTypes))
        assertEquals(false, albums.getValue("al_e").isCompilation)
        assertEquals(true, albums.getValue("al_c").isCompilation)
        assertEquals(listOf("album", "compilation"), albums.getValue("al_c").releaseTypes)
        val recent = shelf().recentlyPlayed(10)
        assertEquals("latest first", listOf("al_c", "al_e"), recent.map { it.id })
        assertEquals("the compilation's artist is skipped", listOf("ar_1"), recentArtists(recent, emptyList()).map { it.id })
    }

    /**
     * BP-LIST-02: Best New offline is the phone's albums in the index's Best New order (rated 4 or 5, by Segno's
     * `releaseKey`); al_4 is rated but not here, al_2 here but rated 3. Each album is the shelf's own tile.
     */
    @Test(timeout = 30_000) fun bestNewOfflineIsTheSavedAlbumsInTheIndexsOrder() = runBlocking {
        standard()
        index.change(FakeSegnoFeed.album("al_1", "Bright", listOf("ar_n"), sortKey = "B01", rating = 4, releaseKey = "20"),
            FakeSegnoFeed.album("al_2", "Arc", listOf("ar_n"), sortKey = "A01", rating = 3, releaseKey = "00"),
            FakeSegnoFeed.album("al_3", "Cold", listOf("ar_z"), sortKey = "C01", rating = 5, releaseKey = "10"),
            FakeSegnoFeed.album("al_4", "Dust", listOf("ar_z"), sortKey = "D01", rating = 5, releaseKey = "05"))
        val shelf = shelf()
        val best = index.catalogue().highlights(shelf)
        assertEquals(listOf("al_3", "al_1"), best.map { it.id })
        assertEquals(shelf.albums.filter { it.id in setOf("al_1", "al_3") }.toSet(), best.toSet())
        assertEquals("Home's limit", listOf("al_3"), index.catalogue().highlights(shelf, 1).map { it.id })
    }

    /** Offline Recently Played from `cache_tracks.lastPlayedAt`; a hidden song's play counts nowhere. */
    @Test(timeout = 30_000) fun recentlyPlayedUsesThePhonesPlayDates() = runBlocking {
        standard()
        var shelf = shelf()
        assertEquals(mapOf("al_1" to 30L, "al_3" to 20L), shelf.played)
        assertEquals(listOf("al_1", "al_3"), shelf.recentlyPlayed(10).map { it.id })
        val ordered = shelf.ordered(AlbumListType.RECENTLY_PLAYED)
        assertEquals(listOf("al_1", "al_3"), ordered.map { it.id })
        assertEquals(listOf(Instant.ofEpochMilli(30).toString(), Instant.ofEpochMilli(20).toString()), ordered.map { it.played })
        index.change(hide("so_14"))
        shelf = shelf()
        assertEquals(mapOf("al_1" to 10L, "al_3" to 20L), shelf.played)
        assertEquals(listOf("al_3", "al_1"), shelf.recentlyPlayed(10).map { it.id })
    }

    /** Offline search over the index, only what is on the phone; a hidden song is not found. */
    @Test(timeout = 30_000) fun searchFindsOnlyWhatIsOnThePhone() = runBlocking {
        standard()
        val catalogue = index.catalogue()
        val here = index.onPhone()
        val shelf = shelf()
        assertEquals(setOf("so_11", "so_12", "so_14"), catalogue.search("light", shelf, here).songs.map { it.id }.toSet())
        assertEquals(listOf("al_1"), catalogue.search("bri", shelf, here).albums.map { it.id })
        val dust = catalogue.search("dust", shelf, here)
        assertTrue(dust.albums.isEmpty() && dust.songs.isEmpty())
        assertEquals(listOf("ar_g"), catalogue.search("guest", shelf, here).artists.map { it.id })
        assertEquals(listOf("ar_z"), catalogue.search("zed", shelf, here).artists.map { it.id })
        assertEquals(SearchResults(), catalogue.search("  ", shelf, here))
        index.change(hide("so_14"))
        val after = shelf()
        assertEquals(emptyList<String>(), catalogue.search("four", after, index.onPhone()).songs.map { it.id })
    }

    /** The car's phone lists change when an album turns complete or partial, not for a file the index lacks. */
    @Test(timeout = 30_000) fun thePhoneListsFollowTheIndexAndTheCache() = runBlocking {
        standard()
        suspend fun lists() = CarReloads.phoneLists(index.catalogue(), index.onPhone())
        val base = lists()
        assertEquals(false, base["al_1"])
        assertEquals(true, base["al_2"])
        index.cache("so_gone" to null)
        assertEquals("a file the index has no song for changes nothing", base, lists())
        index.change(hide("so_13"))
        assertEquals("hiding the missing song completes al_1", true, lists()["al_1"])
    }
}

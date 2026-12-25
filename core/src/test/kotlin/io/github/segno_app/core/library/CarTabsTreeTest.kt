package io.github.segno_app.core.library

import io.github.segno_app.core.model.Station
import io.github.segno_app.core.queues.QueueRow
import io.github.segno_app.core.queues.RowTap
import io.github.segno_app.core.queues.StripCover
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Auto's four tabs are Home, DJs, Playlists, Queues. Home is the shelves (no DJ rows any
 * more); DJs lists one playable row per station in the server's order ("<Name> DJ", "<n> albums", `station/{id}`);
 * Queues lists the phone's Queues list rows, playable only where the phone's row opens the queue. Albums and Artists are
 * no tabs, their ids still answer. Synthetic data only.
 */
class CarTabsTreeTest {
    private class Live(private val base: TreeSource, private val readStations: suspend () -> List<Station> = { emptyList() },
        private val readQueues: suspend () -> List<QueueRow> = { emptyList() }) : TreeSource by base {
        override suspend fun stations(): List<Station> = readStations()
        override suspend fun queues(): List<QueueRow> = readQueues()
    }
    private val four = listOf(
        Station("unlistened", "Unrated", "Albums without a rating", "sparkle", 300),
        Station("liked", "Liked", "Albums rated 3 to 5 stars", "heart", 1),
        Station("calm", "Calm", "Synthetic", "leaf", 400),
        Station("energy", "Energy", "Synthetic", "bolt", 100),
    )
    private fun cover(album: String, resume: Boolean = false) = StripCover(album, "cover-$album", played = false, resume = resume)
    private val rows = listOf(
        QueueRow("quiet", "Quiet Album", "17 songs · Playing on this phone", listOf(cover("q")), current = true, dimmed = false, tap = RowTap.NOTHING),
        QueueRow("copper", "Copper", "Playing on Mac · 31 songs", listOf(cover("c")), current = false, dimmed = false, tap = RowTap.NOTHING),
        QueueRow("velvet", "Velvet", "48 songs · Mac · 2 hours ago", listOf(cover("v1"), cover("v2", resume = true)), current = false,
            dimmed = false, tap = RowTap.OPEN),
    )
    private fun children(source: TreeSource, id: String) = runBlocking { LibraryTree(source).children(id, 0, 50)!! }

    @Test fun theRootHasHomeDjsPlaylistsAndQueues() {
        val tabs = children(MemoryTreeSource.synthetic(), LibraryTree.ROOT)
        assertEquals(listOf("home", "djs", "playlists", "queues"), tabs.map { it.id })
        assertEquals(listOf("Home", "DJs", "Playlists", "Queues"), tabs.map { it.title })
        assertTrue("browsable folders", tabs.all { it.browsable && !it.playable && it.kind == LibraryNode.Kind.FOLDER })
    }

    @Test fun homeIsTheShelvesWithoutDjRows() {
        val home = children(Live(MemoryTreeSource.synthetic(), { four }), LibraryTree.HOME)
        assertEquals(children(MemoryTreeSource.synthetic(), LibraryTree.HOME).map { it.id }, home.map { it.id })
        assertTrue(home.none { it.id.startsWith("station/") })
    }

    @Test fun theDjsTabListsTheStationsInServerOrder() {
        val djs = children(Live(MemoryTreeSource.synthetic(), { four }), LibraryTree.DJS)
        assertEquals(listOf("station/unlistened", "station/liked", "station/calm", "station/energy"), djs.map { it.id })
        assertEquals(listOf("Unrated DJ", "Liked DJ", "Calm DJ", "Energy DJ"), djs.map { it.title })
        assertEquals(listOf("300 albums", "1 album", "400 albums", "100 albums"), djs.map { it.subtitle })
        assertTrue("playable rows", djs.all { it.playable && !it.browsable && it.kind == LibraryNode.Kind.STATION })
    }

    @Test fun theDjsTabIsEmptyWithoutStationsOrWhenTheReadFails() {
        // The phone tree (offline) and a server without `autodj` hand over none.
        assertTrue(children(MemoryTreeSource.synthetic(), LibraryTree.DJS).isEmpty())
        assertTrue(children(Live(MemoryTreeSource.synthetic(), { throw java.io.IOException("synthetic") }), LibraryTree.DJS).isEmpty())
    }

    @Test fun theQueuesTabIsTheQueuesListAndPlaysOnlyWhatThePhoneOffers() {
        val queues = children(Live(MemoryTreeSource.synthetic(), readQueues = { rows }), LibraryTree.QUEUES)
        assertEquals(listOf("queue/quiet", "queue/copper", "queue/velvet"), queues.map { it.id })
        assertEquals(listOf("Quiet Album", "Copper", "Velvet"), queues.map { it.title })
        assertEquals("Playing on Mac · 31 songs", queues[1].subtitle)
        assertEquals("the cover it resumes in", "cover-v2", queues[2].artworkId)
        assertEquals("the current queue and one another device plays are not playable", listOf(false, false, true), queues.map { it.playable })
        assertTrue(queues.all { !it.browsable && it.kind == LibraryNode.Kind.QUEUE })
        assertEquals("velvet", LibraryTree.queueOf(queues[2].id))
        assertNull(LibraryTree.queueOf("queue/"))
        assertFalse("not a tree item the player resolves", LibraryTree.isTreeId("queue/velvet"))
    }

    @Test fun theQueuesTabIsEmptyWithoutRowsOrWhenTheReadFails() {
        assertTrue(children(MemoryTreeSource.synthetic(), LibraryTree.QUEUES).isEmpty())
        assertTrue(children(Live(MemoryTreeSource.synthetic(), readQueues = { throw java.io.IOException("synthetic") }), LibraryTree.QUEUES).isEmpty())
    }

    /** The former Albums and Artists tabs (and their A–Z buckets) are unknown ids now. */
    @Test fun theFormerAlbumsAndArtistsTabsAreGone() = runBlocking {
        val tree = LibraryTree(MemoryTreeSource.synthetic())
        for (id in listOf("albums", "artists", "albums/b/A", "artists/b/A/0")) {
            assertEquals(id, null, tree.item(id))
            assertEquals(id, null, tree.children(id, 0, 50))
        }
    }

    @Test fun stationsAreOfferedOnlyOnlineWithKnownFeatures() {
        // The gate the live tree and Home's DJs button share.
        assertTrue(io.github.segno_app.core.sync.PlayMusic.stationsOffered(known = true, reachable = true))
        assertTrue(!io.github.segno_app.core.sync.PlayMusic.stationsOffered(known = true, reachable = false))
        assertTrue(!io.github.segno_app.core.sync.PlayMusic.stationsOffered(known = false, reachable = true))
    }
}

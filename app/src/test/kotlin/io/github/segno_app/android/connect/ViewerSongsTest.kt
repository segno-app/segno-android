package io.github.segno_app.android.connect

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A follow view resolved while the first snapshot fills the index gets its songs after the sync. */
class ViewerSongsTest {
    private val ids = listOf("so_1", "so_2", "so_3")
    private val current = { "q1" to 4L }
    private var reads = 0
    private var index: Map<String, String> = emptyMap()

    private suspend fun ViewerSongs<String, String>.resolve(queue: Pair<String, Long> = current()) =
        resolve(queue.first, queue.second, ids, current, read = { reads++; index.filterKeys(it::contains) },
            item = { "song:$it" }) { i, id -> "missing:$i:$id" }

    @Test fun placeholdersFirstThenTheSyncedIndexResolvesThem() = runTest {
        val songs = ViewerSongs<String, String>()
        assertTrue(songs.stale("q1", 4))
        songs.resolve()
        assertEquals(listOf("missing:0:so_1", "missing:1:so_2", "missing:2:so_3"), songs.items)
        assertFalse("the same version is not read again on a state change", songs.stale("q1", 4))
        assertTrue("a sync run reads the missing songs again", songs.stale("q1", 4, indexChanged = true))

        index = mapOf("so_1" to "A", "so_2" to "B", "so_3" to "C")
        songs.resolve()
        assertEquals(listOf("song:A", "song:B", "song:C"), songs.items)
        assertFalse("nothing missing: later syncs read nothing", songs.stale("q1", 4, indexChanged = true))
        assertEquals(2, reads)
        assertTrue(songs.stale("q1", 5))
    }

    @Test fun aReadForAnOlderVersionIsDropped() = runTest {
        val songs = ViewerSongs<String, String>()
        songs.resolve("q1" to 3L)
        assertFalse(songs.shows("q1", 3))
        assertTrue(songs.items.isEmpty())
    }
}

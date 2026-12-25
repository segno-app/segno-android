package io.github.segno_app.android.ui.library

import androidx.lifecycle.ViewModelStore
import io.github.segno_app.android.session.*
import io.github.segno_app.core.model.*
import io.github.segno_app.core.testing.SyntheticLibrary
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryRegressionTest {
    private suspend fun awaitCondition(condition: () -> Boolean) = withTimeout(5000) {
        while (!condition()) delay(10)
    }
    @Test(timeout = 15000) fun searchQueuesCanonicalAlbumAtSelectedIndexAndSingletonOnlyWithoutAlbum() = runBlocking {
        // The synthetic albums as the index reads them.
        val client = object {
            fun getAlbum(id: String): AlbumPage = SyntheticLibrary.albums.find { it.id == id }?.let { album ->
                AlbumPage(Album(album.id, album.name), album.tracks.map { Song(it.id, it.title, albumId = album.id) })
            } ?: throw LibraryError.NotFound()
        }
        run {
            javaClass.getResource("/artist/swift-search-playback.tsv")!!.readText().lineSequence().filter { it.isNotBlank() }.forEach { line ->
                val (selected, index, ids) = line.split('\t')
                val queue = resolveSearchPlayback(Song(selected, "Selected", albumId = "album-1")) { client.getAlbum(it) }
                assertEquals(ids.split(','), queue.songs.map { it.id })
                assertEquals(index.toInt(), queue.startIndex)
            }
            for (id in listOf(null, "")) {
                val song = Song("single", "Single", albumId = id)
                assertEquals(listOf(song), resolveSearchPlayback(song) { client.getAlbum(it) }.songs)
            }
            try { resolveSearchPlayback(Song("bad", "Bad", albumId = "missing")) { client.getAlbum(it) }; fail("No singleton fallback on album failure") }
            catch (_: LibraryError.NotFound) { }
        }
    }
}

package io.github.segno_app.android.cache

import io.github.segno_app.core.testing.memoryTrackCache
import io.github.segno_app.core.cache.CacheRules
import io.github.segno_app.core.cache.SongFormat
import io.github.segno_app.core.cache.TrackCache
import io.github.segno_app.core.cache.TrackKey
import io.github.segno_app.core.testing.FakeFreeSpace
import io.github.segno_app.core.playback.StreamFormat
import io.github.segno_app.core.playback.TrackSource
import io.github.segno_app.core.testing.FakeSegnoServer
import io.github.segno_app.core.testing.OggFixture
import io.github.segno_app.core.testing.SyntheticLibrary
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Level
import java.util.logging.Logger

@OptIn(ExperimentalCoroutinesApi::class)
class PrefetcherTest {
    /** One download of [key] through [Prefetcher.fetchResult]; true when it was stored. */
    private suspend fun Prefetcher.fetch(cache: TrackCache, key: TrackKey, media: io.github.segno_app.core.segno.MediaRequests, bulk: Boolean = false): Boolean =
        fetchResult(cache, Prefetcher.Request(key.songId, key.format, window = !bulk), media).stored
    @get:Rule val temporary = TemporaryFolder()
    private val first = TrackKey("track-1", StreamFormat.RAW)
    private fun audio(cache: TrackCache) = cache.directory.listFiles()!!.filter { it.isFile && (it.name.endsWith(".orig") || it.name.endsWith(".opus") || it.name.contains(".part")) }
    private val second = TrackKey("track-2", StreamFormat.RAW)

    private class Downloads(val server: FakeSegnoServer, nowMs: () -> Long) {
        val attempts = CopyOnWriteArrayList<Pair<Long, String>>()
        /** The media seam (pointing at the fake's stream endpoint, see [io.github.segno_app.core.testing.UrlMedia]); every attempt logged. */
        val urls = io.github.segno_app.core.testing.UrlMedia.of(server, asked = { attempts += nowMs() to it.songId })
        init { Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = Level.OFF }
    }

    @Test fun offlineDownloadsStayPendingRetryOnScheduleInQueueOrderAndCompleteAfterRecovery() = runTest {
        FakeSegnoServer().use { server ->
            val cache = memoryTrackCache(temporary.newFolder())
            val prefetcher = Prefetcher(OkHttpClient()) { testScheduler.currentTime }
            val downloads = Downloads(server) { testScheduler.currentTime }
            val order = listOf(first, second)
            prefetcher.updateWindow(order.map { it.songId })
            suspend fun cycle() = order.forEach { prefetcher.fetch(cache, it, downloads.urls, false) }
            server.goOffline()
            cycle()
            val expected = mutableListOf(0L to first.songId, 0L to second.songId)
            for (seconds in listOf(1L, 2, 4, 8, 16, 30, 30, 30)) {
                advanceTimeBy(seconds * 1000 - 1)
                cycle()
                assertEquals("A pending download retried before its deadline", expected, downloads.attempts)
                assertEquals(1L, prefetcher.retryDelayMs())
                advanceTimeBy(1)
                cycle()
                expected += testScheduler.currentTime to first.songId
                expected += testScheduler.currentTime to second.songId
                assertEquals(expected, downloads.attempts)
                assertNull(cache.find(first)); assertNull(cache.find(second))
                assertTrue(audio(cache).isEmpty())
            }
            server.goOnline()
            advanceTimeBy(30_000)
            cycle()
            for (key in order) {
                val track = SyntheticLibrary.albums.flatMap { it.tracks }.first { it.id == key.songId }
                assertArrayEquals(track.bytes("raw"), cache.find(key)!!.readBytes())
            }
            val completedCount = downloads.attempts.size
            advanceTimeBy(60_000)
            cycle()
            assertEquals("Completed downloads were fetched again", completedCount, downloads.attempts.size)
        }
    }

    @Test fun networkCallbackRetriesImmediatelyAndResetsBackoff() = runTest {
        FakeSegnoServer().use { server ->
            val cache = memoryTrackCache(temporary.newFolder())
            val prefetcher = Prefetcher(OkHttpClient()) { testScheduler.currentTime }
            val downloads = Downloads(server) { testScheduler.currentTime }
            prefetcher.updateWindow(listOf(first).map { it.songId })
            suspend fun fetch() = prefetcher.fetch(cache, first, downloads.urls, false)
            server.goOffline()
            fetch()
            advanceTimeBy(1000); fetch()
            advanceTimeBy(2000); fetch()
            advanceTimeBy(125)
            prefetcher.networkChanged()
            assertFalse(fetch())
            assertEquals(listOf(0L, 1000L, 3000L, 3125L), downloads.attempts.map { it.first })
            advanceTimeBy(999); fetch()
            assertEquals(4, downloads.attempts.size)
            advanceTimeBy(1); fetch()
            assertEquals(4125L, downloads.attempts.last().first)
            server.goOnline()
            prefetcher.networkChanged()
            assertTrue(fetch())
            assertNotNull(cache.find(first))
        }
    }

    /** As PlaybackService wires it, only a real network switch clears the read-ahead backoff. */
    @Test fun signalOnlyCapabilityChangesKeepTheBackoffAndASwitchClearsIt() = runTest {
        FakeSegnoServer().use { server ->
            val cache = memoryTrackCache(temporary.newFolder())
            val prefetcher = Prefetcher(OkHttpClient()) { testScheduler.currentTime }
            val downloads = Downloads(server) { testScheduler.currentTime }
            val wifi = io.github.segno_app.core.connectivity.NetworkState()
            val switch = io.github.segno_app.android.net.NetworkSwitch("100/[1]", wifi)
            fun deliver(identity: String) { if (switch.update(identity, wifi)) prefetcher.networkChanged() }
            prefetcher.updateWindow(listOf(first).map { it.songId })
            suspend fun fetch() = prefetcher.fetch(cache, first, downloads.urls, false)
            server.goOffline()
            fetch(); advanceTimeBy(1000); fetch(); advanceTimeBy(2000); fetch() // next retry at 7000
            advanceTimeBy(100)
            repeat(10) { deliver("100/[1]"); fetch(); advanceTimeBy(100) } // signal updates
            assertEquals("No retry before its backoff", 3, downloads.attempts.size)
            deliver("200/[0]")
            fetch()
            assertEquals(4, downloads.attempts.size)
        }
    }

    @Test fun leavingWindowCancelsPendingRetryAndReentryStartsFresh() = runTest {
        FakeSegnoServer().use { server ->
            val cache = memoryTrackCache(temporary.newFolder())
            val prefetcher = Prefetcher(OkHttpClient()) { testScheduler.currentTime }
            val downloads = Downloads(server) { testScheduler.currentTime }
            prefetcher.updateWindow(listOf(first, second).map { it.songId })
            server.goOffline()
            prefetcher.fetch(cache, first, downloads.urls, false)
            prefetcher.fetch(cache, second, downloads.urls, false)
            prefetcher.updateWindow(listOf(second).map { it.songId })
            advanceTimeBy(60_000)
            assertFalse(prefetcher.fetch(cache, first, downloads.urls, false))
            prefetcher.fetch(cache, second, downloads.urls, false)
            prefetcher.networkChanged()
            assertFalse(prefetcher.fetch(cache, first, downloads.urls, false))
            assertEquals(listOf(first.songId, second.songId, second.songId), downloads.attempts.map { it.second })
            prefetcher.updateWindow(listOf(first, second).map { it.songId })
            server.goOnline()
            assertTrue(prefetcher.fetch(cache, first, downloads.urls, false))
            assertNotNull(cache.find(first))
        }
    }

    @Test fun onlyNotFoundIsUnavailableAndNetworkCallbackDoesNotRetryIt() = runTest {
        FakeSegnoServer().use { server ->
            val cache = memoryTrackCache(temporary.newFolder())
            val prefetcher = Prefetcher(OkHttpClient()) { testScheduler.currentTime }
            val downloads = Downloads(server) { testScheduler.currentTime }
            val missing = TrackKey("missing", StreamFormat.RAW)
            prefetcher.updateWindow(listOf(missing, first).map { it.songId })
            assertFalse(prefetcher.fetch(cache, missing, downloads.urls, false))
            server.goOffline() // a failed answer (here 503) is still pending in the prefetcher.
            assertFalse(prefetcher.fetch(cache, first, downloads.urls, false))
            advanceTimeBy(1000)
            assertFalse(prefetcher.fetch(cache, first, downloads.urls, false))
            server.goOnline()
            prefetcher.networkChanged()
            assertFalse(prefetcher.fetch(cache, missing, downloads.urls, false))
            assertTrue(prefetcher.fetch(cache, first, downloads.urls, false))
            assertEquals(listOf(missing.songId, first.songId, first.songId, first.songId), downloads.attempts.map { it.second })
            assertNull(cache.find(missing))
        }
    }

    @Test fun cacheFileCreationFailureIsAPendingRetryNotACrash() = runTest {
        FakeSegnoServer().use { server ->
            val directory = java.io.File(temporary.root, "tracks")
            val cache = memoryTrackCache(directory)
            val prefetcher = Prefetcher(OkHttpClient()) { testScheduler.currentTime }
            val downloads = Downloads(server) { testScheduler.currentTime }
            prefetcher.updateWindow(listOf(first.songId))
            directory.deleteRecursively(); directory.writeText("storage unavailable")
            assertFalse(prefetcher.fetch(cache, first, downloads.urls, false))
            advanceTimeBy(400)
            assertEquals("The failed download is no longer pending", 600L, prefetcher.retryDelayMs())
            assertFalse(prefetcher.fetch(cache, first, downloads.urls, false)) // Before its deadline.
            directory.delete() // Storage comes back; begin() recreates the directory.
            advanceTimeBy(600)
            assertTrue(prefetcher.fetch(cache, first, downloads.urls, false))
            assertArrayEquals(SyntheticLibrary.albums.first().tracks.first().bytes("raw"), cache.find(first)!!.readBytes())
        }
    }

    @Test fun freeSpaceIsCheckedBeforeEachDownloadWithoutARequest() = runTest {
        // §6.4: a download always has a length.
        for (mode in listOf(FakeSegnoServer.StreamMode.CONTENT_LENGTH)) FakeSegnoServer(streamMode = mode).use { server ->
            val folder = temporary.newFolder()
            val space = FakeFreeSpace(folder, 64L shl 30)
            val cache = memoryTrackCache(folder, space)
            val prefetcher = Prefetcher(OkHttpClient()) { testScheduler.currentTime }
            val downloads = Downloads(server) { testScheduler.currentTime }
            prefetcher.updateWindow(listOf(first.songId))
            space.setFree(io.github.segno_app.core.cache.CachePolicy.DEFAULT.keepFreeBytes)
            val background = Prefetcher.Request(first.songId, StreamFormat.RAW, SongFormat("flac", 900, 2), window = false)
            repeat(3) {
                assertTrue(prefetcher.fetchResult(cache, background, downloads.urls).budgetReached)
                advanceTimeBy(30_000)
            }
            assertEquals("A full disk must not cost requests", 0, downloads.attempts.size)
            assertTrue(audio(cache).isEmpty())
            // The read-ahead window may use the reserve, down to Android's own line.
            assertTrue(prefetcher.fetchResult(cache, background.copy(window = true), downloads.urls).stored)
            assertEquals(1, downloads.attempts.size)
        }
    }

    /**
     * Two downloaders (read-ahead and the offline downloader each have their own Prefetcher) whose
     * responses are held until both admissions ran must not both spend the same free space: the second is refused, the
     * phone stays above the line, and no kept set is evicted afterwards.
     */
    @Test fun twoDownloadersNeverSpendTheSameFreeSpace() = kotlinx.coroutines.runBlocking {
        FakeSegnoServer().use { server ->
            val folder = temporary.newFolder()
            val space = FakeFreeSpace(folder, 64L shl 30)
            val cache = memoryTrackCache(folder, space)
            val line = io.github.segno_app.core.cache.CachePolicy.DEFAULT.keepFreeBytes
            val tracks = SyntheticLibrary.albums.flatMap { it.tracks }
            val sizes = listOf(first, second).map { key -> tracks.first { it.id == key.songId }.bytes("raw").size.toLong() }
            listOf(first, second).forEachIndexed { i, key ->
                cache.renew(io.github.segno_app.core.cache.KeptItem("album/$i", listOf(io.github.segno_app.core.cache.KeptTrack(key.songId)), "Album $i"))
            }
            // Room above the line for either download, not for both.
            space.setFree(line + sizes.max())
            val arrived = java.util.concurrent.CountDownLatch(2)
            server.beforeRequest = { url ->
                if (url.encodedPath.endsWith("/stream.view") || url.encodedPath.endsWith("/stream")) {
                    arrived.countDown(); arrived.await(3, java.util.concurrent.TimeUnit.SECONDS)
                }
            }
            val downloads = Downloads(server) { 0L }
            val results = listOf(first, second).mapIndexed { i, key ->
                val prefetcher = Prefetcher(OkHttpClient()) { 0L }.apply { updateWindow(listOf(key.songId)) }
                async(kotlinx.coroutines.Dispatchers.IO) {
                    prefetcher.fetchResult(cache, Prefetcher.Request(key.songId, StreamFormat.RAW, SongFormat("flac", 900, 2, sizes[i]),
                        protect = setOf(key.songId), window = false), downloads.urls)
                }
            }.map { it.await() }
            assertEquals("one stored, the other refused for room", 1, results.count { it.stored })
            assertEquals(1, results.count { it.budgetReached })
            assertTrue("the phone stays above the line", space.freeBytes() >= line)
            cache.housekeep()
            assertTrue("no kept set evicted", cache.isAdded("album/0") && cache.isAdded("album/1"))
        }
    }

    /** The window writes a kept set's own song only above the line; with no room it streams and nothing is requested. */
    @Test fun theWindowDoesNotWriteAKeptSetsSongBelowTheLine() = runTest {
        FakeSegnoServer().use { server ->
            val folder = temporary.newFolder()
            val space = FakeFreeSpace(folder, 64L shl 30)
            val cache = memoryTrackCache(folder, space)
            val prefetcher = Prefetcher(OkHttpClient()) { testScheduler.currentTime }
            val downloads = Downloads(server) { testScheduler.currentTime }
            prefetcher.updateWindow(listOf(first.songId))
            cache.renew(io.github.segno_app.core.cache.KeptItem("album/a", listOf(io.github.segno_app.core.cache.KeptTrack(first.songId)), "A"))
            space.setFree(io.github.segno_app.core.cache.CachePolicy.DEFAULT.keepFreeBytes)
            val window = Prefetcher.Request(first.songId, StreamFormat.RAW, SongFormat("flac", 900, 2), window = true)
            val result = prefetcher.fetchResult(cache, window, downloads.urls)
            assertFalse(result.stored)
            assertEquals("no request for a write that cannot happen", 0, downloads.attempts.size)
            assertTrue(audio(cache).isEmpty())
        }
    }

    @Test fun originalsReserveTheirLengthAndResumeFromThePartialFileWithRange() = runTest {
        FakeSegnoServer().use { server ->
            val folder = temporary.newFolder()
            val space = FakeFreeSpace(folder, 64L shl 30)
            val cache = memoryTrackCache(folder, space)
            val prefetcher = Prefetcher(OkHttpClient()) { testScheduler.currentTime }
            val downloads = Downloads(server) { testScheduler.currentTime }
            val bytes = SyntheticLibrary.albums.first().tracks.first().bytes("raw")
            // An interrupted download left 10 000 confirmed bytes.
            cache.begin(first)!!.use { it.output.write(bytes, 0, 10_000); it.checkpoint() }
            assertTrue(prefetcher.fetch(cache, first, downloads.urls))
            assertEquals(listOf(FakeSegnoServer.StreamRequest("track-1", "raw", "bytes=10000-")), server.streamRequests)
            assertArrayEquals(bytes, cache.find(first)!!.readBytes())
            assertEquals(listOf(bytes.size.toLong()), space.allocations)
            assertEquals("audio/flac", cache.record("track-1")!!.contentType)
        }
    }

    @Test fun aServerIgnoringTheRangeStartsAgainFromZero() = runTest {
        FakeSegnoServer().use { server ->
            server.ignoreRange = true
            val cache = memoryTrackCache(temporary.newFolder())
            val prefetcher = Prefetcher(OkHttpClient()) { testScheduler.currentTime }
            val downloads = Downloads(server) { testScheduler.currentTime }
            val bytes = SyntheticLibrary.albums.first().tracks.first().bytes("raw")
            cache.begin(first)!!.use { it.output.write(ByteArray(10_000)); it.checkpoint() }
            assertTrue(prefetcher.fetch(cache, first, downloads.urls))
            assertArrayEquals(bytes, cache.find(first)!!.readBytes())
        }
    }

    @Test fun failedRenameIsPendingAndNeverReportedAsStored() = runTest {
        FakeSegnoServer().use { server ->
            val cache = memoryTrackCache(temporary.newFolder())
            val prefetcher = Prefetcher(OkHttpClient()) { testScheduler.currentTime }
            val downloads = Downloads(server) { testScheduler.currentTime }
            val obstruction = java.io.File(cache.directory, first.fileName).apply { mkdir(); resolve("block").writeText("x") }
            assertFalse(prefetcher.fetch(cache, first, downloads.urls, false))
            assertNull(cache.find(first))
            assertEquals(1000L, prefetcher.retryDelayMs())
            assertEquals("BAT-1b: a pending retry bounds the slow idle poll", 1000L, prefetcher.retryDelayMs(30_000))
            obstruction.deleteRecursively()
            advanceTimeBy(1000)
            assertTrue(prefetcher.fetch(cache, first, downloads.urls, false))
            assertEquals("nothing pending: the idle poll", 30_000L, prefetcher.retryDelayMs(30_000))
        }
    }

    @Test fun cancellingAStalledDownloadCancelsTheRequestAndReleasesTheWriter() = kotlinx.coroutines.runBlocking {
        FakeSegnoServer().use { server ->
            val cache = memoryTrackCache(temporary.newFolder())
            val prefetcher = Prefetcher(OkHttpClient())
            val downloads = Downloads(server) { 0 }
            val requested = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            server.beforeStream = { requested.countDown(); release.await(20, java.util.concurrent.TimeUnit.SECONDS) }
            try {
                val job = launch(kotlinx.coroutines.Dispatchers.IO) { prefetcher.fetch(cache, first, downloads.urls, false) }
                assertTrue(requested.await(10, java.util.concurrent.TimeUnit.SECONDS))
                val started = System.nanoTime()
                job.cancel()
                kotlinx.coroutines.withTimeout(5_000) { job.join() }
                assertTrue("Cancellation waited for the stalled response", System.nanoTime() - started < 2_000_000_000L)
                assertTrue(audio(cache).isEmpty())
                cache.begin(first)!!.close() // The writer slot was released.
            } finally { release.countDown() }
        }
    }
}

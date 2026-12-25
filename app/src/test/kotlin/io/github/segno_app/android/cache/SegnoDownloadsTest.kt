package io.github.segno_app.android.cache

import io.github.segno_app.core.cache.TrackCache
import io.github.segno_app.core.cache.TrackKey
import io.github.segno_app.core.playback.StreamFormat
import io.github.segno_app.core.playback.TrackSource
import io.github.segno_app.core.segno.DeviceInfo
import io.github.segno_app.core.segno.MediaFeatures
import io.github.segno_app.core.segno.MediaRequest
import io.github.segno_app.core.segno.MediaRequests
import io.github.segno_app.core.segno.SegnoClient
import io.github.segno_app.core.testing.FakeSegnoServer
import io.github.segno_app.core.testing.SyntheticLibrary
import io.github.segno_app.core.testing.memoryTrackCache
import java.security.MessageDigest
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * ADR-015 §2 "Downloads are exact", §3 "contentHash", §9 `401`:
 * [Prefetcher] downloads from Segno's `/download` (§6.4) with the bearer in the header, against the fake Segno's media half
 * ([io.github.segno_app.core.testing.FakeSegnoMedia]). Synthetic library only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SegnoDownloadsTest {
    init { Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = Level.OFF }
    @get:Rule val temporary = TemporaryFolder()
    private val http = OkHttpClient()
    private val device = DeviceInfo(id = "0d3c6a2e-1b4f-4c2a-9e7d-5f8a1b2c3d4e")
    private val everything = MediaFeatures(mapOf("transcode" to 1, "downloads" to 1, "plays" to 1, "covers" to 1), listOf("opus"))

    private fun track(id: String) = SyntheticLibrary.albums.flatMap { it.tracks }.first { it.id == id }
    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun audio(cache: TrackCache) = cache.directory.listFiles()!!.filter { it.isFile &&
        (it.name.endsWith(".orig") || it.name.endsWith(".opus") || it.name.contains(".part")) }

    private fun signIn(server: FakeSegnoServer): String = runBlocking {
        SegnoClient(server.baseUrl, null, http).login("synthetic", "synthetic-password", device).token
    }

    /** The seam as `SegnoApp` sets it: the current session's client, features and the index's hash. */
    private class Media(server: FakeSegnoServer, token: String) : MediaRequests {
        val client = SegnoClient(server.baseUrl, token, OkHttpClient())
        @Volatile var known: MediaFeatures? = null
        @Volatile var hashes: (String) -> String? = { id -> server.segnoMedia.contentHash(SyntheticLibrary.albums.flatMap { it.tracks }.first { it.id == id }) }
        @Volatile var unauthorizedCalls = 0
        override fun stream(source: TrackSource.Remote) = MediaRequest(client.streamUrl(source.songId, source.format, source.offsetMs), client.mediaHeaders())
        override fun download(songId: String, format: StreamFormat) = MediaRequest(client.downloadUrl(songId, format), client.mediaHeaders())
        override fun features() = known
        override fun contentHash(songId: String) = hashes(songId)
        override fun unauthorized() { unauthorizedCalls++ }
        @Volatile var indexStaleCalls = 0
        override fun indexStale() { indexStaleCalls++ }
    }

    private fun media(server: FakeSegnoServer, token: String = signIn(server)) = Media(server, token).apply { known = everything }

    @Test(timeout = 20_000) fun anOriginalDownloadCarriesTheBearerOnlyInTheHeaderAndRecordsItsContentHash() = runTest {
        FakeSegnoServer().use { server ->
            val cache = memoryTrackCache(temporary.newFolder())
            val media = media(server)
            val result = Prefetcher(http) { testScheduler.currentTime }.fetchResult(cache, Prefetcher.Request("track-1", StreamFormat.RAW), media)
            assertTrue(result.stored)
            val record = cache.record("track-1")!!
            assertEquals(StreamFormat.RAW, record.kind)
            assertEquals(sha256(track("track-1").bytes("raw")), record.contentHash)
            assertArrayEquals(track("track-1").bytes("raw"), cache.find(TrackKey("track-1", StreamFormat.RAW))!!.readBytes())
            val request = server.segnoMedia.requests.single()
            assertEquals(listOf("download", "original"), listOf(request.kind, request.format))
            assertTrue("the bearer went in the header", request.authorization)
            assertNull("downloads never carry an offset", request.offsetMs)
            assertFalse("no token in the URL", request.url.contains(media.client.mediaHeaders()["Authorization"]!!.removePrefix("Bearer ")))
        }
    }

    @Test(timeout = 20_000) fun anOpusCopyRecordsTheIndexsHash() = runTest {
        FakeSegnoServer().use { server ->
            server.segnoMedia.prepareOpusDownloads = false
            val cache = memoryTrackCache(temporary.newFolder())
            val media = media(server).apply { hashes = { "c0ffee".repeat(10) + "abcd" } }
            assertTrue(Prefetcher(http) { testScheduler.currentTime }.fetchResult(cache, Prefetcher.Request("track-1", StreamFormat.OPUS_128), media).stored)
            val record = cache.record("track-1")!!
            assertEquals(StreamFormat.OPUS_128, record.kind)
            assertEquals("a transcode ETag cannot be checked: the index's hash is the copy's", "c0ffee".repeat(10) + "abcd", record.contentHash)
            val request = server.segnoMedia.requests.single()
            assertEquals(listOf("opus", "128000"), listOf(request.format, request.maxBitrate))
        }
    }

    /** §6.4: `202 preparing` is a retry at `Retry-After`, through the retry map; its JSON body never lands in the cache. */
    @Test(timeout = 20_000) fun a202IsRetriedAtItsRetryAfterAndItsBodyIsNeverStored() = runTest {
        FakeSegnoServer().use { server ->
            server.segnoMedia.retryAfterSeconds = 3                  // not the retry map's own first step (1 s)
            val cache = memoryTrackCache(temporary.newFolder())
            val media = media(server)
            val prefetcher = Prefetcher(http) { testScheduler.currentTime }
            val request = Prefetcher.Request("track-1", StreamFormat.OPUS_128)
            assertFalse(prefetcher.fetchResult(cache, request, media).stored)
            assertNull(cache.record("track-1"))
            assertTrue("nothing of the 202 body is kept", audio(cache).all { it.length() == 0L || !it.readText().contains("preparing") })
            assertTrue(audio(cache).none { it.name.endsWith(".opus") })
            assertFalse("preparing is not unavailable", prefetcher.unavailable("track-1"))
            assertEquals(3_000L, prefetcher.retryDelayMs(idleMs = 60_000))
            advanceTimeBy(2_999)
            prefetcher.fetchResult(cache, request, media)
            assertEquals("not before Retry-After", 1, server.segnoMedia.requests.size)
            advanceTimeBy(1)
            assertTrue(prefetcher.fetchResult(cache, request, media).stored)
            assertEquals(2, server.segnoMedia.requests.size)
            assertArrayEquals(track("track-1").bytes("opus"), cache.find(TrackKey("track-1", StreamFormat.OPUS_128))!!.readBytes())
        }
    }

    /** §6.4: an interrupted original resumes with `Range` and `If-Range: "<contentHash>"` and is verified whole. */
    @Test(timeout = 20_000) fun aResumedOriginalSendsRangeAndIfRangeAndIsVerified() = runTest {
        FakeSegnoServer().use { server ->
            server.segnoMedia.cutOnce += "track-1"
            val cache = memoryTrackCache(temporary.newFolder())
            val media = media(server)
            val prefetcher = Prefetcher(http) { testScheduler.currentTime }
            val request = Prefetcher.Request("track-1", StreamFormat.RAW)
            assertFalse("cut in the middle", prefetcher.fetchResult(cache, request, media).stored)
            prefetcher.networkChanged()
            assertTrue(prefetcher.fetchResult(cache, request, media).stored)
            val (first, resumed) = server.segnoMedia.requests.toList()
            assertNull(first.range)
            val hash = sha256(track("track-1").bytes("raw"))
            assertTrue("a resume from the partial file: ${resumed.range}", resumed.range?.matches(Regex("bytes=[1-9]\\d*-")) == true)
            assertEquals("\"$hash\"", resumed.ifRange)
            assertEquals(hash, cache.record("track-1")!!.contentHash)
            assertArrayEquals(track("track-1").bytes("raw"), cache.find(TrackKey("track-1", StreamFormat.RAW))!!.readBytes())
        }
    }

    /** §6.4 "A completed download is verified by the client": a SHA-256 that is not the `ETag` discards the file. */
    @Test(timeout = 20_000) fun aCompletedOriginalWhoseSha256DiffersFromItsEtagIsDiscarded() = runTest {
        FakeSegnoServer().use { server ->
            server.segnoMedia.corruptOnce += "track-1"
            val cache = memoryTrackCache(temporary.newFolder())
            val media = media(server)
            val prefetcher = Prefetcher(http) { testScheduler.currentTime }
            val request = Prefetcher.Request("track-1", StreamFormat.RAW)
            assertFalse(prefetcher.fetchResult(cache, request, media).stored)
            assertNull(cache.record("track-1"))
            assertTrue("the file goes, also its partial file: ${audio(cache)}", audio(cache).isEmpty())
            assertFalse(prefetcher.unavailable("track-1"))
            prefetcher.networkChanged()
            assertTrue("the next prefetch tries again", prefetcher.fetchResult(cache, request, media).stored)
            assertEquals("from zero", null, server.segnoMedia.requests.last().range)
        }
    }

    /** The bad bytes sit in the part written before the resume; the whole-file hash before the commit finds them. */
    @Test(timeout = 20_000) fun aResumedDownloadWithBadBytesBeforeTheResumeIsDiscarded() = runTest {
        FakeSegnoServer().use { server ->
            server.segnoMedia.corruptOnce += "track-1"
            server.segnoMedia.cutOnce += "track-1"
            val cache = memoryTrackCache(temporary.newFolder())
            val media = media(server)
            val prefetcher = Prefetcher(http) { testScheduler.currentTime }
            val request = Prefetcher.Request("track-1", StreamFormat.RAW)
            assertFalse(prefetcher.fetchResult(cache, request, media).stored)
            prefetcher.networkChanged()
            assertFalse(prefetcher.fetchResult(cache, request, media).stored)
            assertTrue("it was a resume", server.segnoMedia.requests.last().range != null)
            assertNull(cache.record("track-1"))
            assertTrue("discarded: ${audio(cache)}", audio(cache).isEmpty())
        }
    }

    /** `Segno-Transcode-State: original` on an Opus request is the original: stored as RAW and verified. */
    @Test(timeout = 20_000) fun anOpusRequestAnsweredWithTheOriginalIsStoredAsRawAndVerified() = runTest {
        FakeSegnoServer().use { server ->
            server.segnoMedia.opusOriginals = setOf("track-1", "track-2")
            server.segnoMedia.corruptOnce += "track-2"
            val cache = memoryTrackCache(temporary.newFolder())
            val media = media(server)
            val prefetcher = Prefetcher(http) { testScheduler.currentTime }
            assertTrue(prefetcher.fetchResult(cache, Prefetcher.Request("track-1", StreamFormat.OPUS_128), media).stored)
            val record = cache.record("track-1")!!
            assertEquals(StreamFormat.RAW, record.kind)
            assertTrue(record.file.endsWith(".orig"))
            assertEquals(sha256(track("track-1").bytes("opus")), record.contentHash)
            assertFalse("a damaged pass-through is caught like any original",
                prefetcher.fetchResult(cache, Prefetcher.Request("track-2", StreamFormat.OPUS_128), media).stored)
            assertNull(cache.record("track-2"))
        }
    }

    /** A song without a hash in the index (or without an index row) is not downloaded; it streams. */
    @Test(timeout = 20_000) fun aSongWithoutAHashInTheIndexIsNotRequested() = runTest {
        FakeSegnoServer().use { server ->
            val cache = memoryTrackCache(temporary.newFolder())
            val media = media(server).apply { hashes = { null } }
            val prefetcher = Prefetcher(http) { testScheduler.currentTime }
            assertFalse(prefetcher.fetchResult(cache, Prefetcher.Request("track-1", StreamFormat.RAW), media).stored)
            assertFalse(prefetcher.fetchResult(cache, Prefetcher.Request("track-2", StreamFormat.OPUS_128), media).stored)
            assertTrue(server.segnoMedia.requests.isEmpty())
            assertFalse(prefetcher.unavailable("track-1"))
            assertTrue(audio(cache).isEmpty())
        }
    }

    /** While the server's features are unknown nothing is requested, and no song is marked "not on the server". */
    @Test(timeout = 20_000) fun withUnknownFeaturesNothingIsRequestedAndNoSongIsUnavailable() = runTest {
        FakeSegnoServer().use { server ->
            val cache = memoryTrackCache(temporary.newFolder())
            val media = media(server).apply { known = null }
            val prefetcher = Prefetcher(http) { testScheduler.currentTime }
            for (format in listOf(StreamFormat.RAW, StreamFormat.OPUS_128)) {
                assertFalse(prefetcher.fetchResult(cache, Prefetcher.Request("track-1", format), media).stored)
            }
            assertTrue("no /download request", server.segnoMedia.requests.isEmpty())
            assertFalse(prefetcher.unavailable("track-1"))
            assertTrue(prefetcher.notDownloadable("track-1"))
        }
    }

    /** ADR-015 §3 "Commit check": the feed replaced the file during the download; the copy of the old file is discarded. */
    @Test(timeout = 20_000) fun aCommitWhoseHashIsNoLongerTheIndexsIsDiscarded() = runTest {
        FakeSegnoServer().use { server ->
            val cache = memoryTrackCache(temporary.newFolder())
            val media = media(server)
            var index: String? = sha256(track("track-1").bytes("raw"))
            media.hashes = { index }
            server.beforeEndpoint = { if (it.endsWith("/download")) index = "f".repeat(64) }   // the sync applied a replace meanwhile
            assertFalse(Prefetcher(http) { testScheduler.currentTime }.fetchResult(cache, Prefetcher.Request("track-1", StreamFormat.RAW), media).stored)
            assertEquals(1, server.segnoMedia.requests.size)
            assertNull(cache.record("track-1"))
            assertTrue(audio(cache).none { it.name.endsWith(".orig") })
        }
    }

    /** ADR-015 §9: a Segno `401` on a download ends the session; it is no "not on the server". */
    @Test(timeout = 20_000) fun a401OnADownloadEndsTheSessionAndMarksNothingUnavailable() = runTest {
        FakeSegnoServer().use { server ->
            val cache = memoryTrackCache(temporary.newFolder())
            val media = media(server, token = "synthetic-revoked-token")
            val prefetcher = Prefetcher(http) { testScheduler.currentTime }
            assertFalse(prefetcher.fetchResult(cache, Prefetcher.Request("track-1", StreamFormat.RAW), media).stored)
            assertEquals(1, media.unauthorizedCalls)
            assertFalse(prefetcher.unavailable("track-1"))
            assertTrue(audio(cache).isEmpty())
        }
    }

    /** ADR-015 §2: no Opus → original fallback: a `404` on `format=opus` from a server that lists `transcode` is a plain failure. */
    @Test(timeout = 20_000) fun anOpus404IsAPlainFailureWithoutASecondRequest() = runTest {
        FakeSegnoServer().use { server ->
            server.segnoMedia.missingOpus = setOf("track-1")
            val cache = memoryTrackCache(temporary.newFolder())
            val prefetcher = Prefetcher(http) { testScheduler.currentTime }
            assertFalse(prefetcher.fetchResult(cache, Prefetcher.Request("track-1", StreamFormat.OPUS_128), media(server)).stored)
            assertEquals(listOf("opus"), server.segnoMedia.requests.map { it.format })
            assertNull(cache.record("track-1"))
        }
    }

    /**
     * The server's original is another file than the index knows (replaced, the feed not read
     * yet): its `ETag` is checked before the body, so nothing is downloaded, and the library sync is asked for a run.
     */
    @Test(timeout = 20_000) fun anOriginalWhoseEtagIsNotTheIndexHashIsNotDownloadedAndAsksForASync() = runTest {
        FakeSegnoServer().use { server ->
            val cache = memoryTrackCache(temporary.newFolder())
            val media = media(server).apply { hashes = { "f".repeat(64) } }   // the index still has the old file's hash
            val prefetcher = Prefetcher(http) { testScheduler.currentTime }
            assertFalse(prefetcher.fetchResult(cache, Prefetcher.Request("track-1", StreamFormat.RAW), media).stored)
            assertEquals(1, server.segnoMedia.requests.size)
            assertEquals("the sync is asked once", 1, media.indexStaleCalls)
            assertNull(cache.record("track-1"))
            assertTrue("no body bytes kept: ${audio(cache)}", audio(cache).all { it.length() == 0L })
            assertFalse(prefetcher.unavailable("track-1"))
        }
    }

    /** The file was replaced between two attempts: `If-Range` with the old `ETag` gets `200`, from zero. */
    @Test(timeout = 20_000) fun aResumeAfterTheFileWasReplacedGets200AndStoresTheNewFile() = runTest {
        FakeSegnoServer().use { server ->
            server.segnoMedia.cutOnce += "track-1"
            val cache = memoryTrackCache(temporary.newFolder())
            val media = media(server)
            val prefetcher = Prefetcher(http) { testScheduler.currentTime }
            val request = Prefetcher.Request("track-1", StreamFormat.RAW)
            assertFalse("cut in the middle", prefetcher.fetchResult(cache, request, media).stored)
            val replaced = track("track-2").bytes("raw")
            server.segnoMedia.originalOverrides = mapOf("track-1" to (replaced to "audio/flac"))
            media.hashes = { sha256(replaced) }                      // the feed brought the new hash
            prefetcher.networkChanged()
            assertTrue(prefetcher.fetchResult(cache, request, media).stored)
            val resumed = server.segnoMedia.requests.last()
            assertNotNull("it asked a resume", resumed.range)
            assertEquals("\"${sha256(track("track-1").bytes("raw"))}\"", resumed.ifRange)
            assertEquals(sha256(replaced), cache.record("track-1")!!.contentHash)
            assertArrayEquals(replaced, cache.find(TrackKey("track-1", StreamFormat.RAW))!!.readBytes())
        }
    }

    /** A `206` that carries another `ETag` than the partial file's is another file: discarded, then from zero. */
    @Test(timeout = 20_000) fun a206WithAnotherEtagRestartsFromZero() = runTest {
        FakeSegnoServer().use { server ->
            server.segnoMedia.cutOnce += "track-1"
            val cache = memoryTrackCache(temporary.newFolder())
            val media = media(server)
            val prefetcher = Prefetcher(http) { testScheduler.currentTime }
            val request = Prefetcher.Request("track-1", StreamFormat.RAW)
            assertFalse("cut in the middle", prefetcher.fetchResult(cache, request, media).stored)
            // The partial file remembers a weak tag: no If-Range goes out, so the server answers 206 with its own ETag.
            cache.begin(request.key)!!.use { assertTrue(it.resumeFrom > 0); it.identity = "W/\"synthetic-other\"" }
            prefetcher.networkChanged()
            assertFalse(prefetcher.fetchResult(cache, request, media).stored)
            val resumed = server.segnoMedia.requests.last()
            assertNotNull(resumed.range); assertNull(resumed.ifRange)
            assertTrue("the partial file went: ${audio(cache)}", audio(cache).all { it.length() == 0L })
            prefetcher.networkChanged()
            assertTrue(prefetcher.fetchResult(cache, request, media).stored)
            assertNull("from zero", server.segnoMedia.requests.last().range)
            assertArrayEquals(track("track-1").bytes("raw"), cache.find(TrackKey("track-1", StreamFormat.RAW))!!.readBytes())
        }
    }
}

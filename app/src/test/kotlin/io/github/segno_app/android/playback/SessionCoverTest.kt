package io.github.segno_app.android.playback

import io.github.segno_app.android.artwork.CoverArtKeyer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SessionCoverTest {
    private val max = CurrentArtworkData.MAX_BYTES

    /** The session cover is the large class, the same copy as the Now Playing sleeve. */
    @Test fun requestsTheLargeClassAndSharesTheSleevesKey() {
        val art = SessionCover.art("c1")
        assertEquals(io.github.segno_app.core.segno.CoverClass.LARGE, art.sizeClass)
        assertEquals(CoverArtKeyer.key("s", io.github.segno_app.android.artwork.CoverArt("c1", io.github.segno_app.core.segno.CoverClass.LARGE)), CoverArtKeyer.key("s", art))
        assertEquals("art:s:c1:1440", CoverArtKeyer.key("s", art))
    }

    /** The <= 1024 copy kept in the store's 1024 slot answers without a fetch or a re-encode. */
    @Test fun theStoredSessionCopyAnswersWithoutFetchOrShrink() = runBlocking {
        val stored = ByteArray(200)
        val out = SessionCover.select("c1", { fail("no fetch"); ByteArray(0) }, { 1024 }, { _, _ -> fail("no shrink"); null },
            stored = { stored }, keep = { fail("nothing new to keep") })
        assertSame(stored, out)
    }

    /** A cover that had to be shrunk is kept once, so a repeat, going back or a restart does not shrink it again. */
    @Test fun aShrunkCoverIsKeptOnceInTheSessionSlot() = runBlocking {
        val kept = mutableListOf<ByteArray>()
        val out = SessionCover.select("c1", { ByteArray(400) }, { 1440 }, { _, edge -> assertEquals(1024, edge); ByteArray(100) },
            stored = { null }, keep = { kept += it })
        assertEquals(100, out!!.size)
        assertEquals(listOf(out), kept)
        assertEquals(io.github.segno_app.core.cache.CoverStore.SESSION, SessionCover.SIZE)
    }

    /** A cover already within the limits is the large copy itself (stored under 1440): nothing to keep twice. */
    @Test fun aCoverUsedAsFetchedIsNotKeptAgain() = runBlocking {
        SessionCover.select("c1", { ByteArray(10) }, { 900 }, { _, _ -> fail("no shrink"); null }, stored = { null }, keep = { fail("not kept") })
        Unit
    }

    /** An oversized stored copy (an old server's 1024 JPEG above the byte cap) is shrunk and replaced, never forwarded. */
    @Test fun anOversizedStoredCopyIsShrunkAndReplaced() = runBlocking {
        val kept = mutableListOf<Int>()
        val out = SessionCover.select("c1", { fail("no fetch"); ByteArray(0) }, { 1024 }, { _, _ -> ByteArray(50) },
            stored = { ByteArray(max + 1) }, keep = { kept += it.size })
        assertEquals(50, out!!.size); assertEquals(listOf(50), kept)
    }

    @Test fun smallCoversAreUsedAsFetched() = runBlocking {
        var asked: Int? = null
        val out = SessionCover.select("c1", { asked = it.size; ByteArray(10) }, { 300 }, { _, _ -> fail("no shrink"); null })
        assertEquals(10, out!!.size); assertEquals(1440, asked)
    }

    @Test fun largeOriginalsAreShrunkInSteps_neverDropped() = runBlocking {
        val edges = mutableListOf<Int>()
        val out = SessionCover.select("c1", { ByteArray(max + 1) }, { 3000 }, shrink = { _, edge -> edges += edge; ByteArray(if (edge <= 256) 100 else max + 5) })
        assertEquals(100, out!!.size)
        assertEquals(listOf(1024, 768, 512, 384, 256), edges)
    }

    /** The player calls this from Main; decoding and re-encoding must happen elsewhere. */
    @Test fun decodesAndShrinksOffTheCallersThread() = runBlocking {
        val caller = Thread.currentThread()
        val threads = mutableSetOf<Thread>()
        SessionCover.select("c1", { ByteArray(max + 1) }, { threads += Thread.currentThread(); 3000 }, shrink = { _, _ -> threads += Thread.currentThread(); ByteArray(10) })
        assertEquals(1, threads.size)
        assertNotSame(caller, threads.single())
    }

    @Test fun fullResolutionAtTheByteCapIsKept() = runBlocking {
        val bytes = ByteArray(max)
        assertSame(bytes, SessionCover.select("c1", { bytes }, { 1024 }, shrink = { _, _ -> fail("no shrink"); null }))
    }

    @Test fun overCapArtworkFallsBackTo768Before512() = runBlocking {
        val edges = mutableListOf<Int>()
        val out = SessionCover.select("c1", { ByteArray(max + 1) }, { 1024 }, shrink = { _, edge ->
            edges += edge
            ByteArray(if (edge == 768) max else max + 1)
        })
        assertEquals(max, out!!.size)
        assertEquals(listOf(1024, 768), edges)
    }

    @Test fun onlyAnUnshrinkableCoverYieldsNull() = runBlocking {
        assertNull(SessionCover.select("c1", { ByteArray(max + 1) }, { 3000 }, shrink = { _, _ -> null }))
    }

    @Test fun smallBytesWithHugePixelDimensionsAreStillShrunk() = runBlocking {
        // A 3000 x 3000 flat-colour PNG is only a few KiB but must not reach a host at that size.
        var shrunkTo: Int? = null
        val out = SessionCover.select("c1", { ByteArray(4000) }, { 3000 }, shrink = { _, edge -> shrunkTo = edge; ByteArray(50) })
        assertEquals(50, out!!.size); assertEquals(1024, shrunkTo)
    }

    @Test fun undecodableBytesAreNotForwarded() = runBlocking {
        assertNull(SessionCover.select("c1", { ByteArray(10) }, { null }, shrink = { _, _ -> ByteArray(5) }))
    }
}

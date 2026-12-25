package io.github.segno_app.android.playback

import io.github.segno_app.core.playback.*
import io.github.segno_app.android.session.SessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A sign-out or a session swap empties the phone's own player and sends nothing to Segno.
 * [resetLocally] takes only the [PlaybackController] (no session player, no Connect), so it cannot send `new`.
 */
class SessionResetTest {
    @Test fun aSessionResetEmptiesTheLocalPlayerOnly() {
        val engine = FakeAudioEngine()
        val controller = PlaybackController(engine, sourceResolver = SourceResolver { TrackSource.Remote(it.songId, StreamFormat.OPUS_128) })
        controller.replaceQueue(listOf(QueueEntry("a", durationMs = 200_000), QueueEntry("b", durationMs = 200_000)), startAt = 0)
        controller.play()
        resetLocally(controller)
        assertTrue("the queue is empty", controller.queue.isEmpty())
        assertEquals("nothing is loaded", null, controller.state.value.currentOccurrence)
        assertEquals(null, engine.current)
        assertTrue("the engine was stopped", engine.stopCalls > 0)
    }

    private fun session(account: String = "acc") = io.github.segno_app.android.session.Session("http://synthetic.invalid", "synthetic",
        io.github.segno_app.core.segno.SegnoClient("http://synthetic.invalid", null, okhttp3.OkHttpClient()), account)

    @Test fun aSwapThroughConnectingResetsAndEndsTheOldSession() {
        // A → Connecting → B. Connecting changes nothing (A stays the last session), and B then ends A (its
        // lease released through A's client) and resets the local player, so A's audio does not play on under B.
        val a = session(); val b = session()
        assertNull(sessionChange(a, SessionState.Connecting))
        val swap = sessionChange(a, SessionState.Connected(b, true))!!
        assertSame(a, swap.ended); assertTrue(swap.reset); assertSame(b, swap.next)
    }

    @Test fun otherSessionChangesKeepTheirMeaning() {
        val a = session()
        assertNull("the same session again (a failed connect falls back to it)", sessionChange(a, SessionState.Connected(a, true)))
        sessionChange(null, SessionState.Connected(a, false))!!.let { assertNull(it.ended); assertFalse("a first session resets nothing", it.reset); assertSame(a, it.next) }
        sessionChange(a, SessionState.SignedOut)!!.let { assertSame(a, it.ended); assertFalse(it.reset); assertNull(it.next) }
        sessionChange(a, SessionState.NeedsLogin(a))!!.let { assertSame(a, it.ended); assertFalse(it.reset); assertNull(it.next) }
        assertNull(sessionChange(null, SessionState.Connecting))
    }
}

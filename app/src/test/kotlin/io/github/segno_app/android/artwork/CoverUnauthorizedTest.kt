package io.github.segno_app.android.artwork

import io.github.segno_app.android.session.FakeSegnoHttp
import io.github.segno_app.android.session.SessionMedia
import io.github.segno_app.android.session.SessionState
import io.github.segno_app.android.session.testSessions
import io.github.segno_app.core.segno.SegnoError
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A Segno `401` on a cover ends the session (ADR-015 §9), through the session's own media seam,
 * as `SegnoApp.sessionMedia` wires it. Synthetic values only.
 */
class CoverUnauthorizedTest {
    @Test fun aCover401EndsTheSession() = runBlocking {
        val segno = FakeSegnoHttp().apply { serverMedia = """"features": { "covers": 1 }""" }
        val sessions = testSessions(segno = segno)
        assertNull(sessions.login("https://music.example.org", "synthetic", "synthetic-password"))
        val session = (sessions.state.value as SessionState.Connected).session
        val media = SessionMedia(session,
            current = { (sessions.state.value as? SessionState.Connected)?.session?.token == session.token },
            indexHash = { null },
            onUnauthorized = { token -> runBlocking { sessions.segnoUnauthorized(token) } })
        segno.unauthorized = true // the token was revoked
        val error = assertThrows(SegnoError.Problem::class.java) { runBlocking { segnoCover(session, media, CoverArt("cv_1", io.github.segno_app.core.segno.CoverClass.MEDIUM)) } }
        assertTrue(error.unauthorized)
        assertTrue(sessions.state.value is SessionState.NeedsLogin)
    }
}

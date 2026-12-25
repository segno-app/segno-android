package io.github.segno_app.android.session

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The index hash is read only while the seam's session is the connected one. Synthetic values. */
class SessionMediaTest {
    @Test fun noContentHashOnceTheSessionIsNotTheConnectedOne() = runBlocking {
        val sessions = testSessions()
        assertNull(sessions.login("https://music.example.org", "synthetic", "synthetic-password"))
        val session = (sessions.state.value as SessionState.Connected).session
        var reads = 0
        val media = SessionMedia(session,
            current = { (sessions.state.value as? SessionState.Connected)?.session?.token == session.token },
            indexHash = { reads++; "synthetic-hash" }, onUnauthorized = {})
        assertEquals("synthetic-hash", media.contentHash("s_1"))
        sessions.segnoUnauthorized(session.token)
        assertNull(media.contentHash("s_1"))
        assertEquals("the old account's store is not opened", 1, reads)
    }
}

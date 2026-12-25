package io.github.segno_app.android.artwork

import io.github.segno_app.android.session.FakeSegnoHttp
import io.github.segno_app.android.session.SessionState
import io.github.segno_app.android.session.testSessions
import io.github.segno_app.core.segno.CoverClass
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * ADR-015 §6: the cover fetch that the picture cache, the player's metadata and
 * [ArtworkContentProvider] go through ([segnoCover]) asks for the size the server offers (`GET /server` `covers.sizes`),
 * `size=original` when it offers none. The sizes are saved
 * with the sign-in like the other media features (`CredentialStoreReadTest`). Synthetic values only.
 */
class CoverRenditionFetchTest {
    private fun signedIn(serverMedia: String) = runBlocking {
        val segno = FakeSegnoHttp().apply { this.serverMedia = serverMedia }
        val sessions = testSessions(segno = segno)
        assertNull(sessions.login("https://music.example.org", "synthetic", "synthetic-password"))
        segno to (sessions.state.value as SessionState.Connected).session
    }

    @Test fun theFetchAsksTheServersSizeForTheWantedOne() = runBlocking {
        val (segno, session) = signedIn(""""features": { "covers": 1 }, "covers": { "sizes": [64, 1440], "formats": ["image/jpeg"] }""")
        assertEquals(listOf(64, 1440), session.knownFeatures!!.coverSizes)
        segnoCover(session, null, CoverArt("cv_1", CoverClass.MEDIUM))
        segnoCover(session, null, CoverArt("cv_1", CoverClass.SMALL))
        assertEquals(listOf("/covers/cv_1?size=1440", "/covers/cv_1?size=1440"), segno.coverRequests)
    }

    /** Without a size of its own, a class gets the next size up: small 288, medium 472, large 1440. */
    @Test fun theClassesAskForTheNextSizeUp() = runBlocking {
        val (segno, session) = signedIn(""""features": { "covers": 1 }, "covers": { "sizes": [64, 128, 288, 472, 1024, 1440], "formats": ["image/jpeg", "image/webp"] }""")
        CoverClass.entries.forEach { segnoCover(session, null, CoverArt("cv_1", it)) }
        assertEquals(listOf("/covers/cv_1?size=288", "/covers/cv_1?size=472", "/covers/cv_1?size=1440"), segno.coverRequests)
    }

    /** Segno's sizes (192/472/1440): each class asks for its own size. */
    @Test fun theClassesAskSegnoForTheirOwnSize() = runBlocking {
        val (segno, session) = signedIn(""""features": { "covers": 1 }, "covers": { "sizes": [192, 472, 1440], "formats": ["image/webp"] }""")
        CoverClass.entries.forEach { segnoCover(session, null, CoverArt("cv_1", it)) }
        assertEquals(listOf("/covers/cv_1?size=192", "/covers/cv_1?size=472", "/covers/cv_1?size=1440"), segno.coverRequests)
    }

    @Test fun noRenditionsFetchTheOriginal() = runBlocking {
        val (segno, session) = signedIn(""""features": { "covers": 1 }, "covers": { "sizes": [], "formats": ["image/jpeg"] }""")
        segnoCover(session, null, CoverArt("cv_1", CoverClass.MEDIUM))
        assertEquals(listOf("/covers/cv_1?size=original"), segno.coverRequests)
    }
}

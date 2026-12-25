package io.github.segno_app.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.session.Session
import io.github.segno_app.android.session.SessionState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Spec §12.1 "Another account" and OF-1e on a real Segno with per-user ratings: two accounts of one Segno on one phone
 * never see each other's ratings. Needs two throwaway accounts made for the run (never the shared QA-Segno account):
 * the first through `run_instrumentation.py --qa --qa-file <file>`, the second as
 * `--arg secondUser=… --arg secondPassword=…`. Without them the test is skipped. It only rates an album; it never
 * plays or creates a queue.
 */
@RunWith(AndroidJUnit4::class)
class TwoAccountsQaDeviceTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as SegnoApp

    private fun signIn(url: String, user: String, password: String, which: String): Session {
        val error = runBlocking { app.sessions.signOut(); app.sessions.login(url, user, password) }
        // LoginError carries a field and a plain message, never the address, the name or the password.
        check(error == null) { "$which account could not sign in: ${error?.field} ${error?.message}" }
        val deadline = android.os.SystemClock.elapsedRealtime() + 30_000
        while (app.sessions.state.value !is SessionState.Connected) {
            check(android.os.SystemClock.elapsedRealtime() < deadline) { "session did not connect" }
            Thread.sleep(50)
        }
        return (app.sessions.state.value as SessionState.Connected).session
    }

    private fun rating(session: Session, albumId: String): Int =
        runBlocking { app.libraryStore(session.accountKey).use(null) { it.index().albumRating(albumId) } } ?: 0

    @Test(timeout = 600_000) fun ratingsStayWithTheirAccount() {
        val first = SegnoQa.login()
        val args = InstrumentationRegistry.getArguments()
        val secondUser = args.getString("secondUser")
        val secondPassword = args.getString("secondPassword")
        assumeTrue("two throwaway accounts not passed", first != null && secondUser != null && secondPassword != null)
        try {
            val a = signIn(first!!.url, first.user, first.password, "first")
            SegnoQa.awaitIndex(app, a)
            val album = runBlocking { app.libraryStore(a.accountKey).use(emptyList()) { it.index().albumsByName() } }.first().id
            assertEquals(4, runBlocking { app.indexWrites(a).rateAlbum(album, 4) })

            val b = signIn(first.url, secondUser!!, secondPassword!!, "second")
            assertNotEquals("each account has its own key", a.accountKey, b.accountKey)
            SegnoQa.awaitIndex(app, b)
            assertFalse("the other account's live ratings are gone", app.liveRatings.containsKey(album))
            assertEquals("the second account does not see the first one's rating", 0, rating(b, album))
            assertEquals(2, runBlocking { app.indexWrites(b).rateAlbum(album, 2) })

            val again = signIn(first.url, first.user, first.password, "first")
            SegnoQa.awaitIndex(app, again)
            assertEquals("the first account's rating is its own", 4, rating(again, album))
        } finally {
            runBlocking { app.sessions.signOut() }
        }
    }
}

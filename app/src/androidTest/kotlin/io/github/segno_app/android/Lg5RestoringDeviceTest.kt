package io.github.segno_app.android

import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import io.github.segno_app.android.session.FakeSegnoHttp
import io.github.segno_app.android.session.SignInStorage
import io.github.segno_app.android.session.StoredSignIn
import io.github.segno_app.android.session.SessionRepository
import io.github.segno_app.android.session.SessionState
import io.github.segno_app.android.session.testSessions
import io.github.segno_app.android.session.testSignIn
import io.github.segno_app.android.ui.login.SessionRoot
import io.github.segno_app.android.ui.theme.SegnoTheme
import io.github.segno_app.core.testing.FakeSegnoServer
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/**
 * LG-5: no sign-in screen flashes on a cold start. The cold-start window (the app composes before restore() has
 * read the saved sign-in) is held open with a store whose read waits for the test; the real [SessionRoot] is composed
 * over its own repository (in-memory synthetic login, on-device fake server), so app.sessions and the saved login stay
 * untouched. With a saved session the sign-in screen never composes before Home.
 */
class Lg5RestoringDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private class HeldStore(private val saved: StoredSignIn?) : SignInStorage {
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        override suspend fun read(): StoredSignIn? { reading.complete(Unit); release.await(); return saved }
        override suspend fun write(value: StoredSignIn) = Unit
        override suspend fun clear() = Unit
    }

    private fun has(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** Composes [SessionRoot] over a repository on [store], starts its restore and waits until the read is held. */
    private fun start(store: HeldStore, scope: CoroutineScope, segno: FakeSegnoHttp = FakeSegnoHttp()): SessionRepository {
        val repository = testSessions(store, segno)
        compose.runOnIdle { compose.activity.setContent { SegnoTheme { SessionRoot(repository) } } }
        scope.launch { repository.restore() }
        runBlocking { store.reading.await() }
        compose.waitForIdle()
        return repository
    }

    @Test(timeout = 90_000) fun aSavedSessionNeverShowsTheSignInScreenBeforeHome() {
        Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = Level.OFF
        val scope = CoroutineScope(Dispatchers.IO)
        try {
            FakeSegnoServer().use { server ->
                val store = HeldStore(testSignIn(server.baseUrl))
                val repository = start(store, scope)
                // The cold-start window: the plain background, neither the login page nor the shell.
                repeat(10) {
                    assertFalse("sign-in screen during Restoring", has("loginScreen"))
                    assertFalse("shell during Restoring", has("home"))
                    Thread.sleep(30)
                }
                assertSame(SessionState.Restoring, repository.state.value)
                store.release.complete(Unit)
                val deadline = System.nanoTime() + 30_000_000_000L
                while (!has("home")) {
                    assertFalse("sign-in screen before Home", has("loginScreen"))
                    assertTrue("Home within 30 s", System.nanoTime() < deadline)
                    Thread.sleep(16)
                }
                assertFalse(has("loginScreen"))
                assertTrue(repository.state.value is SessionState.Connected)
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 60_000) fun noSavedSessionShowsTheSignInScreenOnceRestoreEnds() {
        val scope = CoroutineScope(Dispatchers.IO)
        try {
            val store = HeldStore(null)
            val repository = start(store, scope, FakeSegnoHttp().apply { onServer = { fail("nothing to verify") } })
            assertFalse("sign-in screen during Restoring", has("loginScreen"))
            assertSame(SessionState.Restoring, repository.state.value)
            store.release.complete(Unit)
            compose.waitUntil(15_000) { has("server") }
            assertSame(SessionState.SignedOut, repository.state.value)
        } finally { scope.cancel() }
    }
}

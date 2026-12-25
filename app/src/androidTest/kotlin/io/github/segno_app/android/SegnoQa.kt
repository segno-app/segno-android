package io.github.segno_app.android

import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.session.Session
import io.github.segno_app.android.session.SessionRepository
import io.github.segno_app.android.session.SessionState
import io.github.segno_app.core.segno.LibrarySync
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue

/**
 * ADR-015 §10: the QA-Segno test account for the real-server device tests. The values are
 * read at run time only: `tools/common/run_instrumentation.py --qa` passes `segno.qa.url`, `.user` and
 * `.password` from `~/.segno-dev.properties` as base64 instrumentation arguments. Nothing is built into an APK, and no
 * value is ever printed, logged or put in an assertion message.
 */
internal object SegnoQa {
    class Login(val url: String, val user: String, val password: String)

    private fun argument(name: String): String? = InstrumentationRegistry.getArguments().getString(name)?.let {
        String(android.util.Base64.decode(it, android.util.Base64.NO_WRAP), Charsets.UTF_8)
    }?.takeIf { it.isNotBlank() }

    /** The run's QA-Segno login, or null when the runner passed none. */
    fun login(): Login? {
        val url = argument("segnoQaUrl") ?: return null
        val user = argument("segnoQaUser") ?: return null
        val password = argument("segnoQaPassword") ?: return null
        return Login(url, user, password)
    }

    /**
     * Signs [sessions] in to QA-Segno (after a sign-out) through code (the harness: [login] then `connect`), and waits
     * for the session. Skips (assumption) when the run has no login or QA-Segno cannot be reached; a skip is not a pass.
     */
    fun signIn(sessions: SessionRepository, timeoutMs: Long = 30_000): Session {
        val login = login()
        assumeTrue("QA-Segno login not passed (run with run_instrumentation.py --qa)", login != null)
        val error = runBlocking { sessions.signOut(); sessions.login(login!!.url, login.user, login.password) }
        assumeTrue("QA-Segno not reachable from this emulator", error == null)
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        while (sessions.state.value !is SessionState.Connected) {
            check(android.os.SystemClock.elapsedRealtime() < deadline) { "QA-Segno session did not connect" }
            Thread.sleep(50)
        }
        return (sessions.state.value as SessionState.Connected).session
    }

    /**
     * Waits until the session's library index completed a snapshot (ADR-014 S8) and this session's sync caught up once.
     * The index's `complete` alone is not enough: a `library.db` kept from an earlier run says complete, and when QA-Segno
     * was reseeded (a new feed epoch) the first run gets `410`/`reset` and reloads the whole index (§5.1). A run that
     * fails (e.g. a reset inside the new snapshot) is triggered again, at most every 5 s, until [timeoutMs]. A session that
     * leaves Connected (a `401`: NeedsLogin) fails at once; a timeout names the last run's error type.
     */
    fun awaitIndex(app: SegnoApp, session: Session, timeoutMs: Long = 180_000) {
        val source = io.github.segno_app.core.library.IndexTreeSource(app.libraryStore(session.accountKey))
        val now = { android.os.SystemClock.elapsedRealtime() }
        val deadline = now() + timeoutMs
        var triggered = now()
        while (true) {
            val sync = app.librarySync.current.value
            val status = sync?.status?.value
            if (sync != null && sync.completedRuns.value > 0 && status is LibrarySync.Status.Idle && runBlocking { source.complete() }) return
            val state = app.sessions.state.value
            check(state is SessionState.Connected) { "QA-Segno session ended while indexing (${state.javaClass.simpleName})" }
            if (status is LibrarySync.Status.Failed && now() - triggered >= 5_000) { app.librarySync.trigger(); triggered = now() }
            check(now() < deadline) {
                "QA-Segno index did not complete" + ((status as? LibrarySync.Status.Failed)?.let { " (${it.error.javaClass.simpleName})" } ?: "")
            }
            Thread.sleep(250)
        }
    }
}

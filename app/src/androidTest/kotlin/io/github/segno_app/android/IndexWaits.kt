package io.github.segno_app.android

import io.github.segno_app.core.library.LibraryStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

// What the device tests wait for, since the offline views read the Segno index (ADR-014 §5): a completed snapshot of
// the fake server's library, synced after sign-in.

/** [store]'s index has completed a snapshot and holds album [id]. */
internal fun indexHasAlbum(store: LibraryStore?, id: String): Boolean =
    runBlocking { store?.use(false) { it.index().complete() == true && it.index().album(id) != null } == true }

/** The signed-in account's index has completed a snapshot and holds album [id]. */
internal fun indexHasAlbum(app: SegnoApp, id: String): Boolean = indexHasAlbum(app.library, id)

/** The signed-in account's index has completed a snapshot and holds playlist [id]. */
internal fun indexHasPlaylist(app: SegnoApp, id: String): Boolean =
    runBlocking { app.library?.use(false) { it.index().complete() == true && it.index().playlist(id) != null } == true }

/** [store]'s index has completed a snapshot once. */
internal fun indexComplete(store: LibraryStore?): Boolean = runBlocking { store?.use(false) { it.index().complete() == true } == true }

/**
 * The fake server stops answering, and the app knows it: browsing asks the server nothing (the car reads
 * the index, or the phone's music while the server can't be reached), so pings tell reachability. OF-2 counts failures
 * only while the app is attended, so the app is brought to the front for it (as a driver's playing the app is attended);
 * the verdict stays once it goes back.
 */
internal fun serverDown(app: SegnoApp, server: io.github.segno_app.core.testing.FakeSegnoServer, timeoutMs: Long = 60_000) {
    server.goOffline()
    if (!app.reachability.state.value.reachable) return
    androidx.test.core.app.ActivityScenario.launch(MainActivity::class.java).use { serverReachable(app, false, timeoutMs) }
}

/** The fake server answers again, and the app knows it. */
internal fun serverUp(app: SegnoApp, server: io.github.segno_app.core.testing.FakeSegnoServer, timeoutMs: Long = 60_000) {
    server.goOnline()
    serverReachable(app, true, timeoutMs)
}

private fun serverReachable(app: SegnoApp, reachable: Boolean, timeoutMs: Long) {
    val session = (app.sessions.state.value as io.github.segno_app.android.session.SessionState.Connected).session
    val end = System.nanoTime() + timeoutMs * 1_000_000
    while (app.reachability.state.value.reachable != reachable) {
        check(System.nanoTime() < end) { "the server is still ${if (reachable) "unreachable" else "reachable"}" }
        pingServer(app, session)
        Thread.sleep(200)
    }
}

/** ADR-014 §5: the car's tree is empty until the first snapshot completes; tests that browse wait for it. */
internal fun awaitIndex(app: SegnoApp, timeoutMs: Long = 30_000) {
    val end = System.nanoTime() + timeoutMs * 1_000_000
    while (!indexComplete(app.library)) {
        check(System.nanoTime() < end) { "the index did not complete a snapshot" }
        Thread.sleep(100)
    }
}

/**
 * One request whose outcome reaches the reachability state:
 * Segno's `/health` answer counts through the shared client's interceptor; no answer is a counted failure.
 */
internal fun pingServer(app: SegnoApp, session: io.github.segno_app.android.session.Session) {
    val answered = runBlocking { runCatching { session.segno.reachable() }.getOrDefault(false) }
    if (!answered) app.reachability.failed()
}

/** Album [id] as the index has it (waits up to 20 s for the synced row). */
internal fun indexAlbum(app: SegnoApp, session: io.github.segno_app.android.session.Session, id: String): io.github.segno_app.core.model.AlbumPage = runBlocking {
    val index = io.github.segno_app.core.segno.IndexReader(app.libraryStore(session.accountKey))
    kotlinx.coroutines.withTimeout(20_000) { index.album(id).first { it != null }!! }
}

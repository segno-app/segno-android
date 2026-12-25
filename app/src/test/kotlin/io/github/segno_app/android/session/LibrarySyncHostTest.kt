package io.github.segno_app.android.session

import io.github.segno_app.core.library.LibraryStore
import io.github.segno_app.core.segno.LibrarySync
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * ADR-014 §2: only a verified session syncs. An unverified restore (before `GET /server` answered, or
 * offline) creates no sync and sends no library request; triggers then are dropped. Synthetic values only.
 */
class LibrarySyncHostTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val segno = FakeSegnoHttp()
    private val stores = CopyOnWriteArrayList<LibraryStore>()
    private val created = CopyOnWriteArrayList<Session>()

    @After fun stop() {
        scope.cancel()
        stores.forEach { it.close() }
    }

    /**
     * App unit tests have no JVM SQLite driver: the store fails to open ([open] throws), so a run ends Failed (enough to see
     * it ran, and where its failure goes).
     */
    private fun host(
        repository: SessionRepository,
        hostScope: CoroutineScope = scope,
        foreground: kotlinx.coroutines.flow.Flow<Boolean> = kotlinx.coroutines.flow.flowOf(false),
        open: () -> Nothing = { error("no SQLite driver in app unit tests") },
    ) = LibrarySyncHost(repository.state, hostScope, foreground, onUnauthorized = repository::segnoUnauthorized,
        reverify = repository::reverify) { session ->
        created += session
        val store = LibraryStore(File(tmp.root, "${session.accountKey}/library.db"), { open() })
        stores += store
        LibrarySync(session.segno, store, pageSize = 500)
    }

    private fun libraryRequests() = segno.paths.filter { "/api/v1/library" in it || "/api/v1/albums" in it || "/api/v1/letters" in it }

    @Test(timeout = 10_000) fun anUnverifiedRestoreCreatesNoSyncAndSendsNothingUntilTheServerAnswers() = runBlocking {
        val serverGate = CountDownLatch(1)
        segno.onServer = { serverGate.await(5, TimeUnit.SECONDS) }
        val repository = testSessions(MemorySignIn(testSignIn("https://segno.invalid")), segno)
        val host = host(repository)
        host.start()
        val restore = launch(Dispatchers.Default) { repository.restore() }
        withTimeout(5_000) { repository.state.first { it is SessionState.Connected && !it.verified } }
        host.trigger()
        delay(200)
        assertNull("no sync for an unverified session", host.current.value)
        assertTrue(created.isEmpty())
        assertEquals(emptyList<String>(), libraryRequests())

        serverGate.countDown()
        val verified = withTimeout(5_000) { repository.state.first { it is SessionState.Connected && it.verified } } as SessionState.Connected
        val sync = withTimeout(5_000) { host.current.first { it != null } }!!
        assertSame(verified.session, created.single())
        withTimeout(5_000) { sync.status.first { it is LibrarySync.Status.Failed } } // the "verified" trigger ran it
        restore.join()
    }

    @Test(timeout = 10_000) fun anOfflineRestoreStaysWithoutSync() = runBlocking {
        segno.onServer = { throw java.io.IOException("synthetic: no route") }
        val repository = testSessions(MemorySignIn(testSignIn("https://segno.invalid")), segno)
        val host = host(repository)
        host.start()
        repository.restore()
        assertTrue((repository.state.value as SessionState.Connected).verified.not())
        host.trigger()
        delay(200)
        assertNull(host.current.value)
        assertEquals(emptyList<String>(), libraryRequests())
    }

    @Test(timeout = 10_000) fun aSignInStartsTheSyncAndASignOutEndsIt() = runBlocking {
        val repository = testSessions(MemorySignIn(), segno)
        val host = host(repository)
        host.start()
        assertNull(repository.login("https://segno.invalid", "synthetic", "synthetic-password"))
        val sync = withTimeout(5_000) { host.current.first { it != null } }!!
        assertEquals(1, created.size)
        withTimeout(5_000) { sync.status.first { it is LibrarySync.Status.Failed } }
        repository.signOut()
        withTimeout(5_000) { host.current.first { it == null } }
        Unit
    }
    /** A failed run shows in [LibrarySyncHost.failed] (the screens' failed state); signed out it is false. */
    @Test(timeout = 10_000) fun aFailedRunIsPublishedAsFailed() = runBlocking {
        val repository = testSessions(MemorySignIn(), segno)
        val host = host(repository)
        host.start()
        assertTrue(!host.failed.first())
        assertNull(repository.login("https://segno.invalid", "synthetic", "synthetic-password"))
        withTimeout(5_000) { host.failed.first { it } }
        repository.signOut()
        withTimeout(5_000) { host.failed.first { !it } }
        Unit
    }

    /** The worker does not run on the host's (main) thread: a run ends while that thread is busy. */
    @Test(timeout = 10_000) fun theSyncRunsOffTheHostsThread() = runBlocking {
        val main = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "main-stand-in") }
        val mainScope = CoroutineScope(SupervisorJob() + main.asCoroutineDispatcher())
        val mainBusy = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val repository = testSessions(MemorySignIn(), segno)
            val host = host(repository, mainScope, open = { mainBusy.await(5, TimeUnit.SECONDS); error("synthetic: no SQLite driver") })
            host.start()
            assertNull(repository.login("https://segno.invalid", "synthetic", "synthetic-password"))
            val sync = withTimeout(5_000) { host.current.first { it != null } }!!
            main.execute { mainBusy.countDown(); release.await(5, TimeUnit.SECONDS) }
            withTimeout(3_000) { sync.status.first { it is LibrarySync.Status.Failed } }
        } finally {
            release.countDown()
            mainScope.cancel()
            main.shutdown()
        }
        Unit
    }

    /** A Segno `401 unauthorized` from the sync ends the session (NeedsLogin) and drops the sync. */
    @Test(timeout = 10_000) fun aSegno401FromTheSyncNeedsTheLoginAgain() = runBlocking {
        val repository = testSessions(MemorySignIn(), segno)
        // Stands in for the feed's 401 (LibrarySyncTest covers the feed side): the run fails with it before any request.
        val host = host(repository, open = { throw io.github.segno_app.core.segno.SegnoError.Problem(401, "unauthorized") })
        host.start()
        assertNull(repository.login("https://segno.invalid", "synthetic", "synthetic-password"))
        withTimeout(5_000) { repository.state.first { it is SessionState.NeedsLogin } }
        withTimeout(5_000) { host.current.first { it == null } }
        Unit
    }

    /** An offline restore asks `GET /server` again on network back; once verified, the sync starts. */
    @Test(timeout = 10_000) fun anOfflineRestoreVerifiesOnNetworkBackAndThenSyncs() = runBlocking {
        segno.onServer = { throw java.io.IOException("synthetic: no route") }
        val repository = testSessions(MemorySignIn(testSignIn("https://segno.invalid")), segno)
        val host = host(repository)
        host.start()
        repository.restore()
        assertTrue((repository.state.value as SessionState.Connected).verified.not())
        segno.onServer = {}
        host.trigger() // network back
        withTimeout(5_000) { repository.state.first { it is SessionState.Connected && it.verified } }
        val sync = withTimeout(5_000) { host.current.first { it != null } }!!
        assertEquals(1, created.size)
        withTimeout(5_000) { sync.status.first { it is LibrarySync.Status.Failed } }
        assertEquals(2, segno.paths.count { it == "/api/v1/server" })
    }

    /** The same when the app comes to the front. */
    @Test(timeout = 10_000) fun anOfflineRestoreVerifiesWhenTheAppComesToTheFront() = runBlocking {
        segno.onServer = { throw java.io.IOException("synthetic: no route") }
        val repository = testSessions(MemorySignIn(testSignIn("https://segno.invalid")), segno)
        val front = kotlinx.coroutines.flow.MutableStateFlow(false)
        val host = host(repository, foreground = front)
        host.start()
        repository.restore()
        delay(100)
        assertNull(host.current.value)
        segno.onServer = {}
        front.value = true
        withTimeout(5_000) { repository.state.first { it is SessionState.Connected && it.verified } }
        withTimeout(5_000) { host.current.first { it != null } }
        assertEquals(1, created.size)
    }

    /** ADR-014 §2: each time the app comes to the front a verified session's sync runs once; staying in front adds no run. */
    @Test(timeout = 10_000) fun eachStartInFrontRunsTheSyncOnce() = runBlocking {
        val repository = testSessions(MemorySignIn(), segno)
        val front = kotlinx.coroutines.flow.MutableStateFlow(false)
        val opens = java.util.concurrent.atomic.AtomicInteger()
        val host = host(repository, foreground = front, open = { opens.incrementAndGet(); error("no SQLite driver in app unit tests") })
        host.start()
        assertNull(repository.login("https://segno.invalid", "synthetic", "synthetic-password"))
        val sync = withTimeout(5_000) { host.current.first { it != null } }!!
        withTimeout(5_000) { sync.status.first { it is LibrarySync.Status.Failed } }
        repeat(2) {
            val before = opens.get()
            front.value = true
            withTimeout(5_000) { while (opens.get() == before) delay(10) }
            delay(300)
            assertEquals("one run per start", before + 1, opens.get())
            front.value = false
            delay(100)
        }
    }
}

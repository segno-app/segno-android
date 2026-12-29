package io.github.segno_app.android.session

import io.github.segno_app.core.segno.DeviceInfo
import io.github.segno_app.core.segno.SegnoAccount
import java.net.InetAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sign-in, restore and sign-out through SegnoClient against a fake Segno (MockWebServer, §3.1, §3.6). Synthetic values only. */
class SessionRepositoryTest {
    init { Logger.getLogger(MockWebServer::class.java.name).level = Level.OFF }

    private val serverId = "6f0c2c8e-6c4b-4d0e-9b8a-2d1f3a9c7e11"
    private val otherServerId = "7a1d3b9f-0c4e-4d2a-8b6f-1e2d3c4b5a69"
    private val token = "synthetic-device-token_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
    private val password = "synthetic-password-9"
    private val device = DeviceInfo(id = "0d3c6a2e-1b4f-4c2a-9e7d-5f8a1b2c3d4e")
    /** §3.1: the device Segno signed in to (its id, not the one sent). */
    private val answeredDeviceId = "d_synthetic_42"
    private val http = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()

    /** A fake Segno: answers by path; [currentServerId] is what `/server` reports, [unauthorized] makes every authenticated call 401. */
    private inner class FakeSegno : Dispatcher() {
        @Volatile var currentServerId = serverId
        @Volatile var unauthorized = false
        @Volatile var badLogin = false
        /** `/auth/login` answers `429 rate_limited` with this `Retry-After` (seconds; null: none). */
        @Volatile var rateLimited: Long? = null
        @Volatile var rateLimitedWithoutRetryAfter = false
        /** `/auth/login` refuses the device id as another account's (BP-AUTH-08). */
        @Volatile var deviceOfAnotherAccount = false
        /** The `user.id` the login answers. */
        @Volatile var userId = "u_1"
        @Volatile var logoutStatus = 204
        /** SG-3a: the `features` and blocks `/server` answers (default: no media features, as before 3a). */
        @Volatile var serverMedia = """"features": { "queues": 1, "leases": 1, "autodj": 4 }"""
        @Volatile var healthApiVersions: List<Int>? = listOf(2)
        @Volatile var serverApiVersions: List<Int> = listOf(2)
        /** When set, `/auth/login` waits for it (a sign-in held open). */
        @Volatile var holdLogin: CountDownLatch? = null
        val loginReached = CountDownLatch(1)
        val requests = ConcurrentLinkedQueue<RecordedRequest>()

        override fun dispatch(request: RecordedRequest): MockResponse {
            requests += request
            val path = request.path.orEmpty()
            if (path.endsWith("/api/v1/auth/login")) {
                loginReached.countDown()
                holdLogin?.await(5, TimeUnit.SECONDS)
                if (rateLimitedWithoutRetryAfter) return problem(429, "rate_limited")
                rateLimited?.let { return problem(429, "rate_limited").setHeader("Retry-After", it.toString()) }
                if (deviceOfAnotherAccount) return MockResponse().setResponseCode(400).setHeader("Content-Type", "application/problem+json")
                    .setBody("""{"type":"urn:segno:problem:invalid_request","status":400,"code":"invalid_request",""" +
                        """"errors":[{"field":"device.id","reason":"already used by another account"}]}""")
                return if (badLogin) problem(401, "unauthorized") else json(loginJson(userId))
            }
            if (path.endsWith("/api/v1/health")) {
                val vers = healthApiVersions?.joinToString(",", prefix = """, "apiVersions": [""", postfix = "]").orEmpty()
                return json("""{ "status": "ok", "serverTime": "2026-11-08T10:15:30.123Z"$vers }""")
            }
            if (unauthorized || request.getHeader("Authorization") != "Bearer $token") return problem(401, "unauthorized")
            return when {
                path.endsWith("/api/v1/server") -> json(serverJson(currentServerId))
                path.endsWith("/api/v1/auth/logout") -> MockResponse().setResponseCode(logoutStatus)
                else -> problem(404, "not_found")
            }
        }
        fun paths() = requests.map { it.path.orEmpty().substringAfter("/api/v1") }
    }

    private val segno = FakeSegno()
    private val web = MockWebServer().apply { dispatcher = segno; start(InetAddress.getByName("127.0.0.1"), 0) }
    private val serverUrl = web.url("/").toString().trimEnd('/')

    @After fun stop() { web.shutdown() }

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    private fun problem(status: Int, code: String) = MockResponse().setResponseCode(status)
        .setHeader("Content-Type", "application/problem+json")
        .setBody("""{"type":"urn:segno:problem:$code","title":"Synthetic","status":$status,"code":"$code"}""")
    private fun loginJson(userId: String) = """
        { "token": "$token", "user": { "id": "$userId", "name": "alice", "isAdmin": true },
          "device": { "id": "$answeredDeviceId", "name": "Synthetic phone", "platform": "android",
                      "createdAt": "2026-11-08T10:15:30.123Z", "lastSeenAt": "2026-11-08T10:15:30.123Z" },
          "server": { "id": "$serverId", "name": "Living room" } }
    """.trimIndent()
    private fun serverJson(id: String) = """{ "id": "$id", "name": "Living room", "software": { "name": "segno", "version": "0.1.0" },
        "apiVersions": [${segno.serverApiVersions.joinToString(",")}], ${segno.serverMedia}, "unknownBlock": { "x": 1 } }"""

    private class Store(var saved: StoredSignIn? = null) : SignInStorage {
        var writes = 0
        var afterMutation: suspend () -> Unit = {}
        override suspend fun read() = saved
        override suspend fun write(value: StoredSignIn) = withContext(Dispatchers.IO) { saved = value; writes++; afterMutation() }
        override suspend fun clear() = withContext(Dispatchers.IO) { saved = null; afterMutation() }
    }

    private fun stored(url: String = serverUrl, id: String = serverId) = StoredSignIn(url, token, id, "u_1", "alice")

    private fun repository(
        store: SignInStorage,
        onVerifiedSignIn: suspend (Session) -> Unit = {}, beforeSignOut: suspend () -> Unit = {},
    ) = SessionRepository(store, { device }, { http }, onVerifiedSignIn, beforeSignOut)

    // Sign-in (§3.1)

    @Test(timeout = 10_000) fun loginStoresTokenAndIdsAndNeverThePassword() = runBlocking {
        val store = Store()
        val repository = repository(store)
        assertNull(repository.login(serverUrl, "alice", password))
        val saved = store.saved!!
        assertEquals(serverUrl, saved.serverUrl)
        assertEquals(token, saved.token)
        assertEquals(serverId, saved.serverId)
        assertEquals("u_1", saved.userId)
        assertEquals("alice", saved.username)
        assertEquals("the answer's device id, not the one sent", answeredDeviceId, saved.deviceId)
        listOf(saved.serverUrl, saved.token, saved.serverId, saved.userId, saved.username).forEach { assertFalse(it.contains(password)) }
        assertTrue("StoredSignIn has no password field",
            StoredSignIn::class.java.declaredFields.none { it.name.contains("password", ignoreCase = true) })
        val connected = repository.state.value as SessionState.Connected
        assertTrue(connected.verified)
        assertEquals(serverId, connected.session.server!!.id)
        assertEquals(4, connected.session.server!!.features["autodj"])
        assertEquals(serverUrl, connected.session.segno.serverUrl)
    }

    @Test(timeout = 10_000) fun loginSendsTheDeviceAndThePasswordOnlyInTheBody() = runBlocking {
        assertNull(repository(Store()).login(serverUrl, "alice", password))
        val login = segno.requests.first { it.path!!.endsWith("/auth/login") }
        val body = JSONObject(login.body.readUtf8())
        assertEquals("alice", body.getString("username"))
        assertEquals(password, body.getString("password"))
        assertEquals(device.id, body.getJSONObject("device").getString("id"))
        segno.requests.forEach { assertFalse("no credential in a URL", it.requestUrl.toString().contains(password) || it.requestUrl.toString().contains(token)) }
    }

    @Test(timeout = 10_000) fun wrongCredentialsAreAPasswordErrorAndStoreNothing() = runBlocking {
        segno.badLogin = true
        val store = Store()
        val repository = repository(store)
        val error = repository.login(serverUrl, "alice", "wrong")!!
        assertEquals(LoginField.Password, error.field)
        assertEquals("Username or password is wrong.", error.message)
        assertNull(store.saved)
        assertSame(SessionState.SignedOut, repository.state.value)
    }

    /** §3.1, BP-AUTH-03: too many failed sign-ins from this address; the wait is rounded up to whole minutes. */
    @Test(timeout = 10_000) fun aRateLimitedSignInSaysHowLongToWait() = runBlocking {
        val store = Store()
        val repository = repository(store)
        segno.rateLimited = 600
        assertEquals(LoginError(LoginField.Password, "Too many failed sign-ins. Try again in 10 minutes."), repository.login(serverUrl, "alice", password))
        segno.rateLimited = 30
        assertEquals("Too many failed sign-ins. Try again in a minute.", repository.login(serverUrl, "alice", password)!!.message)
        segno.rateLimited = null
        segno.rateLimitedWithoutRetryAfter = true
        assertEquals("Too many failed sign-ins. Wait a few minutes, then try again.", repository.login(serverUrl, "alice", password)!!.message)
        assertNull(store.saved)
        assertSame(SessionState.SignedOut, repository.state.value)
    }

    @Test(timeout = 10_000) fun aDeviceIdOfAnotherAccountIsExplained() = runBlocking {
        val store = Store()
        segno.deviceOfAnotherAccount = true
        assertEquals(LoginError(LoginField.Username, LoginMessages.DEVICE_OF_ANOTHER_ACCOUNT),
            repository(store).login(serverUrl, "alice", password))
        assertNull(store.saved)
    }

    /** §3.1: the device id is chosen by the typed address and user and the stored sign-in, and recorded after success. */
    @Test(timeout = 10_000) fun theDeviceIdFollowsTheAccount() = runBlocking {
        val before = stored()
        val store = Store(before)
        val asked = mutableListOf<SessionRepository.DeviceRequest>()
        val recorded = mutableListOf<SessionRepository.DeviceRecord>()
        val repository = SessionRepository(store, { asked += it; device }, { http },
            recordDevice = { recorded += it })
        assertNull(repository.login(serverUrl, " bob ", password))
        assertEquals("bob", asked.single().username)
        assertSame(before, asked.single().signedIn)
        val record = recorded.single()
        assertEquals("the id that was sent", device.id, record.id)
        assertEquals(listOf("bob", "alice"), record.usernames)
        assertEquals("u_1", record.userId)
        segno.badLogin = true
        repository.login(serverUrl, "carol", password)
        assertEquals("a failed sign-in records nothing", 1, recorded.size)
    }

    /** An account signed in before ids were per account keeps its id: the stored one is recorded at start and sign-out. */
    @Test(timeout = 10_000) fun theStoredDeviceIdIsRecordedAtStartAndSignOut() = runBlocking {
        val store = Store(StoredSignIn(serverUrl, token, serverId, "u_1", "alice", deviceId = device.id))
        val recorded = mutableListOf<SessionRepository.DeviceRecord>()
        val repository = SessionRepository(store, { device }, { http }, recordDevice = { recorded += it })
        repository.restore()
        assertEquals(listOf(device.id), recorded.map { it.id })
        repository.signOut()
        assertEquals(listOf(device.id, device.id), recorded.map { it.id })
        assertEquals(listOf("alice"), recorded.last().usernames)
    }

    /** Another account on the same phone: its session ends first (the app clears the player), then the new one is published. */
    @Test(timeout = 10_000) fun anotherAccountPassesSignedOutTheSameAccountNever() = runBlocking {
        val repository = repository(Store())
        assertNull(repository.login(serverUrl, "alice", password))
        val seen = java.util.concurrent.CopyOnWriteArrayList<SessionState>()
        val watch = launch(Dispatchers.Unconfined) { repository.state.collect { seen += it } }
        assertNull(repository.login(serverUrl, "alice", password))
        assertFalse("the same account keeps its queue", seen.any { it === SessionState.SignedOut })
        segno.userId = "u_2"
        assertNull(repository.login(serverUrl, "bob", password))
        watch.cancelAndJoin()
        assertTrue(seen.any { it === SessionState.SignedOut })
        assertEquals(SegnoAccount.key(serverId, "u_2"), (repository.state.value as SessionState.Connected).session.accountKey)
    }

    @Test(timeout = 10_000) fun anUnreachableServerKeepsTodaysWording() = runBlocking {
        web.shutdown()
        val error = repository(Store()).login(serverUrl, "alice", password)!!
        assertEquals(LoginField.Server, error.field)
        assertEquals(LoginMessages.UNREACHABLE, error.message)
    }

    // Account key (server.id + user.id)

    @Test(timeout = 10_000) fun theAccountKeyIsServerIdPlusUserIdNotTheAddress() = runBlocking {
        val store = Store()
        val repository = repository(store)
        assertNull(repository.storedAccountKey())
        store.saved = stored(url = "https://lan.example:8443")
        val lan = repository.storedAccountKey()
        assertEquals(SegnoAccount.key(serverId, "u_1"), lan)
        store.saved = stored(url = "https://vpn.example")
        assertEquals("LAN and VPN addresses are one account", lan, repository.storedAccountKey())
        store.saved = StoredSignIn("https://lan.example:8443", token, serverId, "u_2", "bob")
        assertTrue(lan != repository.storedAccountKey())
        store.saved = null
        assertNull(repository(Store()).storedAccountKey())
        assertNull(repository.login(serverUrl, "alice", password))
        assertEquals(SegnoAccount.key(serverId, "u_1"), (repository.state.value as SessionState.Connected).session.accountKey)
    }

    // Restore (§3.6)

    @Test(timeout = 10_000) fun restoreWithTheSameServerIdIsVerified() = runBlocking {
        val store = Store(stored())
        val repository = repository(store)
        repository.restore()
        val connected = repository.state.value as SessionState.Connected
        assertTrue(connected.verified)
        assertEquals(serverId, connected.session.server!!.id)
        assertTrue(segno.paths().contains("/server"))
        assertFalse("restore never logs in again", segno.paths().contains("/auth/login"))
        assertNotNull(store.saved)
    }

    @Test(timeout = 10_000) fun restoreWithADifferentServerIdSignsOutLocally() = runBlocking {
        segno.currentServerId = otherServerId
        val store = Store(stored())
        val repository = repository(store)
        repository.restore()
        assertSame(SessionState.SignedOut, repository.state.value)
        assertNull("the other server's sign-in is not reused", store.saved)
        assertFalse(segno.paths().contains("/auth/logout"))
    }

    @Test(timeout = 10_000) fun restoreOn401NeedsLogin() = runBlocking {
        segno.unauthorized = true
        val store = Store(stored())
        val repository = repository(store)
        repository.restore()
        assertTrue(repository.state.value is SessionState.NeedsLogin)
    }

    @Test(timeout = 10_000) fun restoreWhileUnreachableStaysOffline() = runBlocking {
        web.shutdown()
        val store = Store(stored())
        val repository = repository(store)
        repository.restore()
        val connected = repository.state.value as SessionState.Connected
        assertFalse(connected.verified)
        assertNull(connected.session.server)
        assertNotNull("the sign-in is kept", store.saved)
    }

    /** LG-5: until restore() has read the saved sign-in, the state is Restoring, never SignedOut. */
    @Test(timeout = 10_000) fun restoreGoesFromRestoringToConnected() = runBlocking {
        val store = object : SignInStorage {
            val reading = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            override suspend fun read(): StoredSignIn { reading.complete(Unit); release.await(); return stored() }
            override suspend fun write(value: StoredSignIn) = Unit
            override suspend fun clear() = Unit
        }
        val repository = repository(store)
        assertSame(SessionState.Restoring, repository.state.value)
        val restore = launch(Dispatchers.Default) { repository.restore() }
        store.reading.await()
        assertSame(SessionState.Restoring, repository.state.value)
        store.release.complete(Unit)
        withTimeout(5_000) { repository.state.first { it is SessionState.Connected && it.verified } }
        restore.join()
    }

    @Test(timeout = 10_000) fun restoreWithoutASavedSignInOrAnUnreadableStoreEndsSignedOut() = runBlocking {
        val empty = repository(Store())
        empty.restore()
        assertSame(SessionState.SignedOut, empty.state.value)
        val failing = repository(object : SignInStorage {
            override suspend fun read(): StoredSignIn = throw IllegalStateException("synthetic read failure")
            override suspend fun write(value: StoredSignIn) = Unit
            override suspend fun clear() = Unit
        })
        failing.restore()
        assertSame(SessionState.SignedOut, failing.state.value)
        assertTrue(segno.requests.isEmpty())
    }

    @Test(timeout = 10_000) fun aCancelledRestoreEndsSignedOut() = runBlocking {
        val reading = CompletableDeferred<Unit>()
        val repository = repository(object : SignInStorage {
            override suspend fun read(): StoredSignIn { reading.complete(Unit); CompletableDeferred<Unit>().await(); return stored() }
            override suspend fun write(value: StoredSignIn) = Unit
            override suspend fun clear() = Unit
        })
        val restore = launch { repository.restore() }
        reading.await()
        restore.cancelAndJoin()
        assertSame(SessionState.SignedOut, repository.state.value)
    }

    // Sign out (§3.1)

    @Test(timeout = 10_000) fun signOutCallsLogoutThenClears() = runBlocking {
        val store = Store()
        val repository = repository(store)
        assertNull(repository.login(serverUrl, "alice", password))
        repository.signOut()
        val logout = segno.requests.single { it.path!!.endsWith("/auth/logout") }
        assertEquals("POST", logout.method)
        assertEquals("Bearer $token", logout.getHeader("Authorization"))
        assertNull(store.saved)
        assertSame(SessionState.SignedOut, repository.state.value)
    }

    @Test(timeout = 10_000) fun aFailedLogoutStillSignsOut() = runBlocking {
        val store = Store()
        val repository = repository(store)
        assertNull(repository.login(serverUrl, "alice", password))
        segno.logoutStatus = 500
        repository.signOut()
        assertNull(store.saved)
        assertSame(SessionState.SignedOut, repository.state.value)
    }

    @Test(timeout = 10_000) fun signOutWinsAgainstAPendingSignIn() = runBlocking {
        val store = Store()
        val hold = CountDownLatch(1)
        segno.holdLogin = hold
        val repository = repository(store)
        val login = launch(Dispatchers.Default) { repository.login(serverUrl, "alice", password) }
        withContext(Dispatchers.IO) { segno.loginReached.await(5, TimeUnit.SECONDS) }
        repository.signOut()
        hold.countDown()
        login.join()
        assertSame(SessionState.SignedOut, repository.state.value)
        assertNull(store.saved)
    }

    // OF-1e hooks keep their rules

    @Test(timeout = 10_000) fun onlyAVerifiedSignInRunsTheAccountStoragePassBeforePublishing() = runBlocking {
        val store = Store()
        val order = mutableListOf<Boolean>()
        lateinit var repository: SessionRepository
        repository = repository(store, onVerifiedSignIn = {
            order += repository.state.value !is SessionState.Connected && store.saved != null
        })
        segno.badLogin = true
        assertNotNull(repository.login(serverUrl, "alice", password))
        assertEquals(emptyList<Boolean>(), order)
        segno.badLogin = false
        assertNull(repository.login(serverUrl, "alice", password))
        assertEquals(listOf(true), order)
        repository.signOut()
        assertEquals(1, order.size)
    }

    @Test(timeout = 10_000) fun aFailingPassDoesNotFailTheSignIn() = runBlocking {
        val repository = repository(Store(), onVerifiedSignIn = { error("disk") })
        assertNull(repository.login(serverUrl, "alice", password))
        assertTrue(repository.state.value is SessionState.Connected)
    }

    @Test(timeout = 10_000) fun beforeSignOutRunsWhileTheTokenStillWorks() = runBlocking {
        val store = Store()
        var savedDuringHook: StoredSignIn? = null
        val repository = repository(store, beforeSignOut = { savedDuringHook = store.saved })
        assertNull(repository.login(serverUrl, "alice", password))
        repository.signOut()
        assertEquals(token, savedDuringHook?.token)
    }

    // SG-3a (ADR-015 §2): the saved session knows its media features.

    private val opusMedia = """"features": { "queues": 1, "transcode": 1, "downloads": 1, "plays": 1, "covers": 1 },
        "transcode": { "formats": ["opus"], "opusBitrates": [64000, 96000, 128000, 160000, 192000] }"""
    private val savedOpus = io.github.segno_app.core.segno.MediaFeatures(mapOf("transcode" to 1, "downloads" to 1), listOf("opus"))

    @Test(timeout = 10_000) fun aSignInSavesTheVerifiedFeaturesAndNoSecretWithThem() = runBlocking {
        segno.serverMedia = opusMedia
        val store = Store()
        val repository = repository(store)
        assertNull(repository.login(serverUrl, "alice", password))
        val media = store.saved!!.media!!
        assertEquals(mapOf("queues" to 1, "transcode" to 1, "downloads" to 1, "plays" to 1, "covers" to 1), media.features)
        assertEquals(listOf("opus"), media.transcodeFormats)
        assertFalse(media.toString().contains(token))
        val session = (repository.state.value as SessionState.Connected).session
        assertEquals(media, session.knownFeatures)
        assertTrue(session.knownFeatures!!.opus)
    }

    /** A cold-start resume on a metered network opens its stream before `GET /server` answers: the saved features decide. */
    @Test(timeout = 10_000) fun aRestoredUnverifiedSessionOffersItsSavedFeatures() = runBlocking {
        web.shutdown()
        val store = Store(StoredSignIn(serverUrl, token, serverId, "u_1", "alice", savedOpus))
        val repository = repository(store)
        repository.restore()
        val connected = repository.state.value as SessionState.Connected
        assertFalse(connected.verified)
        assertNull("Session.server keeps its meaning (ADR-014)", connected.session.server)
        assertEquals(savedOpus, connected.session.knownFeatures)
        assertTrue(connected.session.knownFeatures!!.opus)
    }

    @Test(timeout = 10_000) fun aSessionSavedBefore3aKnowsNothingUntilTheServerAnswers() = runBlocking {
        web.shutdown()
        val repository = repository(Store(stored()))
        repository.restore()
        assertNull((repository.state.value as SessionState.Connected).session.knownFeatures)
    }

    /** The verification's answer replaces the saved features, in the session and in the store. */
    @Test(timeout = 10_000) fun theVerificationReplacesTheSavedFeatures() = runBlocking {
        segno.serverMedia = """"features": { "queues": 1, "downloads": 1 }"""     // the transcoder went away
        val store = Store(StoredSignIn(serverUrl, token, serverId, "u_1", "alice", savedOpus))
        val repository = repository(store)
        repository.restore()
        val connected = repository.state.value as SessionState.Connected
        assertTrue(connected.verified)
        assertFalse(connected.session.knownFeatures!!.opus)
        assertEquals(mapOf("queues" to 1, "downloads" to 1), store.saved!!.media!!.features)
        assertEquals(emptyList<String>(), store.saved!!.media!!.transcodeFormats)
        assertEquals("the sign-in itself is kept", token, store.saved!!.token)
    }

    @Test(timeout = 10_000) fun loginRejectsServerTooOldBeforeSendingCredentials() = runBlocking {
        segno.healthApiVersions = listOf(1)
        segno.serverApiVersions = listOf(1)
        val store = Store()
        val repository = repository(store)
        val error = repository.login(serverUrl, "alice", password)
        assertEquals(LoginError(LoginField.Server, LoginMessages.TOO_OLD), error)
        assertFalse("incompatible v1 server must never receive credentials", segno.paths().contains("/auth/login"))
        assertNull(store.saved)
    }

    @Test(timeout = 10_000) fun loginRejectsAppTooOldBeforeSendingCredentials() = runBlocking {
        segno.healthApiVersions = listOf(3)
        segno.serverApiVersions = listOf(3)
        val store = Store()
        val repository = repository(store)
        val error = repository.login(serverUrl, "alice", password)
        assertEquals(LoginError(LoginField.Server, LoginMessages.APP_TOO_OLD), error)
        assertFalse("incompatible v3 server must never receive credentials", segno.paths().contains("/auth/login"))
        assertNull(store.saved)
    }

    @Test(timeout = 10_000) fun loginRejectsIncompatibleServerInfoAndRevokesToken() = runBlocking {
        segno.healthApiVersions = null
        segno.serverApiVersions = listOf(1)
        val store = Store()
        val repository = repository(store)
        val error = repository.login(serverUrl, "alice", password)
        assertEquals(LoginError(LoginField.Server, LoginMessages.TOO_OLD), error)
        assertTrue("token minted before /server check is revoked", segno.paths().contains("/auth/logout"))
        assertNull(store.saved)
    }

    @Test(timeout = 10_000) fun restoreSurfacesIncompatibleVersionAndRecoversOnReverify() = runBlocking {
        segno.serverApiVersions = listOf(1)
        val repository = repository(Store(stored()))
        repository.restore()
        val bad = repository.state.value as? SessionState.IncompatibleVersion
        assertNotNull("restore on v1 server must surface IncompatibleVersion", bad)
        assertEquals(LoginMessages.TOO_OLD, bad!!.message)

        // Once server upgrades to v2, reverify() brings the session back online.
        segno.serverApiVersions = listOf(2)
        repository.reverify()
        val connected = repository.state.value as? SessionState.Connected
        assertNotNull("reverify should recover after server upgrade", connected)
        assertTrue(connected!!.verified)
    }
}

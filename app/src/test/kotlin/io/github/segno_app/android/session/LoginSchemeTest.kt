package io.github.segno_app.android.session

import io.github.segno_app.core.net.ServerAnswer
import io.github.segno_app.core.model.LibraryError
import java.net.ConnectException
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LG-1: how sign-in and the server check use the probe (its own policy is covered by core ServerProbeTest). SG-1: the
 * sign-in goes to a fake Segno ([FakeSegnoHttp]).
 */
class LoginSchemeTest {
    private class Store : SignInStorage {
        var saved: StoredSignIn? = null
        var failWrites = false
        override suspend fun read() = saved
        override suspend fun write(value: StoredSignIn) { if (failWrites) throw java.io.IOException("synthetic"); saved = value }
        override suspend fun clear() { saved = null }
    }

    private val resolved = mutableListOf<String>()
    private val recorded = mutableListOf<String>()
    private fun repository(
        store: Store, segno: FakeSegnoHttp = FakeSegnoHttp(), resolve: suspend (String) -> ServerAnswer = { error("no probe expected") },
    ) = SessionRepository(store, { FakeSegnoHttp.DEVICE }, { segno.client },
        probeServer = { input -> resolved += input; resolve(input) }, recordServer = { recorded += it })

    private val certificateFailure = SSLHandshakeException("synthetic").apply {
        initCause(java.security.cert.CertificateException(java.security.cert.CertPathValidatorException("no trust anchor")))
    }

    @Test fun signInAuthenticatesExactlyTheGivenUrlAndNeverProbes() = runBlocking {
        val store = Store()
        val repository = repository(store)
        assertNull(repository.login("http://home.example.net:4533", "synthetic", "synthetic-password"))
        assertEquals("http://home.example.net:4533", store.saved?.serverUrl)
        // Without a scheme, sign-in itself never picks http: the screen resolves and shows the scheme first.
        assertNull(repository.login("home.example.net", "synthetic", "synthetic-password"))
        assertEquals("https://home.example.net", store.saved?.serverUrl)
        assertEquals(emptyList<String>(), resolved)
        assertEquals(listOf("http://home.example.net:4533", "https://home.example.net"), recorded)
    }

    @Test fun onConnectedRunsAfterSavingAndBeforePublishing() = runBlocking {
        val store = Store()
        val repository = repository(store)
        // Observed inside the callback, asserted outside (the repository does not let a callback failure escape).
        val seenStates = mutableListOf<SessionState>()
        val seenSaved = mutableListOf<String?>()
        assertNull(repository.login("https://music.example.org", "synthetic", "synthetic-password") {
            seenStates += repository.state.value
            seenSaved += store.saved?.serverUrl
        })
        assertEquals(1, seenStates.size)
        assertTrue("not published yet: ${seenStates.single()}", seenStates.single() !is SessionState.Connected)
        assertEquals("already saved", listOf<String?>("https://music.example.org"), seenSaved)
        assertTrue(repository.state.value is SessionState.Connected)
    }

    /**
     * an http server that upgrades to https on the same host is stored, recorded and used as its https
     * address, so the device token never goes over cleartext.
     */
    @Test fun sameHostHttpsUpgradeIsStoredAsHttps() = runBlocking {
        val segno = FakeSegnoHttp()
        val bearerSchemes = java.util.Collections.synchronizedList(mutableListOf<String>())
        val upgrading = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            if (request.header("Authorization") != null) bearerSchemes += request.url.scheme
            chain.proceed(request.newBuilder().url(request.url.newBuilder().scheme("https").build()).build())
        }.apply { segno.client.interceptors.forEach { addInterceptor(it) } }.build()
        val store = Store()
        val repository = SessionRepository(store, { FakeSegnoHttp.DEVICE }, { upgrading }, recordServer = { recorded += it })
        assertNull(repository.login("http://home.example.net:4533", "synthetic", "synthetic-password"))
        assertEquals("https://home.example.net:4533", store.saved?.serverUrl)
        assertEquals(listOf("https://home.example.net:4533"), recorded)
        assertEquals("https://home.example.net:4533", (repository.state.value as SessionState.Connected).session.segno.serverUrl)
        assertEquals(listOf("https"), bearerSchemes)
    }

    @Test fun credentialFreeServerUrlDropsUserInfoQueryAndFragment() {
        assertEquals(null, credentialFreeServerUrl("https://synthetic-user:synthetic-pass@home.example.net"))
        assertEquals("https://home.example.net/x", credentialFreeServerUrl("https://home.example.net/x?u=a#f"))
    }

    @Test fun onConnectedNeverRunsForFailedOrSupersededSignIns() = runBlocking {
        var calls = 0
        val count = { calls++; Unit }
        // Unauthorized.
        val rejected = repository(Store(), segno = FakeSegnoHttp().apply { rejectLogin = true })
        assertNotNull(rejected.login("https://music.example.org", "synthetic", "wrong", count))
        // The credential store fails.
        val failing = repository(Store().apply { failWrites = true })
        assertNotNull(failing.login("https://music.example.org", "synthetic", "synthetic-password", count))
        assertTrue(failing.state.value is SessionState.SignedOut)
        // Superseded: signed out while the server was still answering.
        val verifying = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val superseded = repository(Store(), segno = FakeSegnoHttp().apply {
            onLogin = { verifying.complete(Unit); runBlocking { finish.await() } }
        })
        val pending = launch { assertNull(superseded.login("https://music.example.org", "synthetic", "synthetic-password", count)) }
        verifying.await()
        superseded.signOut()
        finish.complete(Unit)
        pending.join()
        assertSame(SessionState.SignedOut, superseded.state.value)
        assertEquals(0, calls)
        assertEquals(emptyList<String>(), recorded)
    }

    @Test fun resolveServerMapsTheAnswer() = runBlocking {
        fun failed(message: String) = ServerCheck.Failed(LoginError(LoginField.Server, message))
        assertEquals(ServerCheck.Found("https://music.example.org"),
            repository(Store(), resolve = { ServerAnswer("https://$it", true) }).resolveServer("music.example.org"))
        assertEquals("a typed scheme is used as it is, without a probe", ServerCheck.Found("http://music.example.org"),
            repository(Store()).resolveServer(" http://music.example.org "))
        assertEquals(failed(LoginMessages.UNTRUSTED),
            repository(Store(), resolve = { throw LibraryError.Network(certificateFailure) }).resolveServer("music.example.org"))
        assertEquals(failed(LoginMessages.NO_SECURE_CONNECTION),
            repository(Store(), resolve = { throw LibraryError.Network(SSLHandshakeException("Received fatal alert: protocol_version")) })
                .resolveServer("music.example.org"))
        assertEquals(failed(LoginMessages.UNTRUSTED),
            repository(Store(), resolve = { throw LibraryError.Network(javax.net.ssl.SSLPeerUnverifiedException("host")) })
                .resolveServer("music.example.org"))
        assertEquals(failed(LoginMessages.UNREACHABLE),
            repository(Store(), resolve = { throw LibraryError.Network(ConnectException("synthetic")) }).resolveServer("music.example.org"))
        assertEquals(failed(LoginMessages.NOT_AN_ADDRESS),
            repository(Store(), resolve = { throw LibraryError.InvalidConfiguration("synthetic") }).resolveServer(" "))
        // An unusable address never reaches the probe or the plain-http notice.
        for (bad in listOf("http://", "http://synthetic-user:synthetic-pass@home.example.net", "synthetic-user:synthetic-pass@home.example.net", "http://home.example.net:99999"))
            assertEquals(bad, failed(LoginMessages.NOT_AN_ADDRESS), repository(Store()).resolveServer(bad))
    }

    /** Sign-in reports only certificate problems as "not trusted". */
    @Test fun signInMapsOnlyCertificateProblemsToUntrusted() = runBlocking {
        suspend fun message(failure: java.io.IOException) =
            repository(Store(), segno = FakeSegnoHttp().apply { onLogin = { throw failure } })
                .login("https://music.example.org", "synthetic", "synthetic-password")
        assertEquals(LoginError(LoginField.Server, LoginMessages.UNTRUSTED), message(certificateFailure))
        assertEquals(LoginError(LoginField.Server, LoginMessages.NO_SECURE_CONNECTION), message(SSLHandshakeException("Received fatal alert: handshake_failure")))
        assertEquals(LoginError(LoginField.Server, LoginMessages.NO_SECURE_CONNECTION), message(javax.net.ssl.SSLProtocolException("synthetic")))
        assertEquals(LoginError(LoginField.Server, LoginMessages.UNREACHABLE), message(ConnectException("synthetic")))
    }


}

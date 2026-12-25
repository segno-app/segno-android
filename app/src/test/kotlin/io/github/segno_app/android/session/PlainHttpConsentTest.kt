package io.github.segno_app.android.session

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** LG-3 (spec §12.1): the stored "Sign in anyway" agreements. */
class PlainHttpConsentTest {
    @get:Rule val folder = TemporaryFolder()
    private val scopes = mutableListOf<CoroutineScope>()

    @After fun cleanUp() { scopes.forEach { it.cancel() } }

    /** A consent over the settings file; a new call after the first scope ends is a restart. */
    private fun open(): PlainHttpConsent {
        scopes.forEach { it.cancel() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
        val store = PreferenceDataStoreFactory.create(scope = scope) { java.io.File(folder.root, "settings.preferences_pb") }
        return PlainHttpConsent(store, scope)
    }

    @Test fun keyIsHostAndPortOfPlainHttpOnly() {
        assertEquals("home.example.net:4533", PlainHttpConsent.key(" http://home.example.net:4533/music "))
        assertEquals("home.example.net:80", PlainHttpConsent.key("http://HOME.example.net./"))
        assertNull(PlainHttpConsent.key("https://home.example.net"))
        assertNull(PlainHttpConsent.key("home.example.net"))
        assertNull(PlainHttpConsent.key("http://user:pw@home.example.net"))
    }

    @Test fun agreeContainsForgetAndSurviveARestart() = runBlocking {
        val consent = open()
        assertFalse(consent.contains("http://home.example.net:4533"))
        consent.agree("http://home.example.net:4533")
        consent.agree("https://secure.example.net") // ignored
        assertTrue(consent.contains("http://HOME.example.net:4533/"))
        assertTrue("after a restart", open().contains("http://home.example.net:4533"))
        val again = open()
        again.forget("http://home.example.net:4533")
        assertFalse(again.contains("http://home.example.net:4533"))
        assertFalse("after a restart", open().contains("http://home.example.net:4533"))
    }

    @Test fun forgettingAnHttpsRecentRevokesEveryPortOfItsHost() = runBlocking {
        val consent = open()
        consent.agree("http://home.example.net:8080")
        consent.agree("http://home.example.net:4533")
        consent.agree("http://other.example.net:8080")
        consent.forget("https://home.example.net")
        assertFalse(consent.contains("http://home.example.net:8080"))
        assertFalse(consent.contains("http://home.example.net:4533"))
        assertTrue(consent.contains("http://other.example.net:8080"))
    }

    @Test fun aSuccessfulHttpSignInIsRecordedAndAnHttpsOneForgets() = runBlocking {
        val agreed = mutableListOf<Pair<String, Boolean>>()
        val segno = FakeSegnoHttp()
        val repository = SessionRepository(MemorySignIn(), { FakeSegnoHttp.DEVICE }, { segno.client }, recordPlainHttp = { url, plain -> agreed += url to plain })
        segno.rejectLogin = true
        repository.login("http://wrong.example.net:4533", "synthetic", "synthetic-password")
        segno.rejectLogin = false
        assertNull(repository.login("https://secure.example.net", "synthetic", "synthetic-password"))
        assertNull(repository.login("http://home.example.net:4533", "synthetic", "synthetic-password"))
        assertEquals(listOf("https://secure.example.net" to false, "http://home.example.net:4533" to true), agreed)
    }
}

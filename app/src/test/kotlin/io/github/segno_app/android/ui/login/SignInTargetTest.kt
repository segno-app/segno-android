package io.github.segno_app.android.ui.login

import io.github.segno_app.android.session.LoginError
import io.github.segno_app.android.session.LoginField
import io.github.segno_app.android.session.LoginMessages
import io.github.segno_app.android.session.ServerCheck
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** Spec §12.1: where Sign in authenticates, and LG-3: never a plain-http address the user has not agreed to. */
class SignInTargetTest {
    private fun resolvesTo(url: String): suspend (String) -> ServerCheck = { ServerCheck.Found(url) }

    @Test fun theResolvedHttpsAddressIsUsedWithoutAsking() = runBlocking {
        assertEquals(SignInTarget.Url("https://home.example.net"),
            signInTarget("home.example.net", resolvesTo("https://home.example.net")) { error("https never asks") })
    }

    @Test fun aFailedCheckRefusesWithItsMessage() = runBlocking {
        val failure = LoginError(LoginField.Server, LoginMessages.UNTRUSTED)
        assertEquals(SignInTarget.Refused(failure), signInTarget("home.example.net", { ServerCheck.Failed(failure) }) { true })
    }

    @Test fun plainHttpNeedsConsentUntilTheUserAgreed() = runBlocking {
        val http = resolvesTo("http://home.example.net:4533")
        assertEquals(SignInTarget.NeedsConsent("http://home.example.net:4533"), signInTarget("home.example.net:4533", http) { false })
        val confirmed = setOf("http://home.example.net:4533")
        assertEquals(SignInTarget.Url("http://home.example.net:4533"), signInTarget("home.example.net:4533", http) { it in confirmed })
    }
}

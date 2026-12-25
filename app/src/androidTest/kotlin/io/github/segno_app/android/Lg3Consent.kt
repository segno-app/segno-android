package io.github.segno_app.android

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking

/**
 * LG-3: device tests that are not about the no-encryption notice sign in through the screen to an http fake server the
 * user has already agreed to ("Sign in anyway" in an earlier sign-in). [address] is a URL or a scheme-less address
 * that resolves to http.
 */
internal fun agreePlainHttp(address: String) = runBlocking {
    val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as SegnoApp
    app.plainHttpConsent.agree(if ("://" in address) address else "http://$address")
}

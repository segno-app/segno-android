package io.github.segno_app.android.ui.login

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnencryptedHintTest {
    @Test fun httpAddressesShowTheHint() {
        assertTrue(io.github.segno_app.android.session.PlainHttpConsent.isPlainHttp("http://music.example:4533"))
        assertTrue(io.github.segno_app.android.session.PlainHttpConsent.isPlainHttp("  HTTP://100.64.0.1:4533"))
    }

    @Test fun httpsAndIncompleteAddressesDoNot() {
        assertFalse(io.github.segno_app.android.session.PlainHttpConsent.isPlainHttp("https://music.example"))
        assertFalse(io.github.segno_app.android.session.PlainHttpConsent.isPlainHttp(""))
        assertFalse(io.github.segno_app.android.session.PlainHttpConsent.isPlainHttp("music.example"))
    }
}

package io.github.segno_app.android.ui.login

import io.github.segno_app.android.session.LoginError
import io.github.segno_app.android.session.PlainHttpConsent
import io.github.segno_app.android.session.ServerCheck

/** Where Sign in authenticates (spec §12.1), or why it does not. */
internal sealed interface SignInTarget {
    data class Url(val url: String) : SignInTarget
    data class Refused(val error: LoginError) : SignInTarget
    /** LG-3: [url] is plain http and the user has not agreed to it: nothing is sent, the screen shows the notice. */
    data class NeedsConsent(val url: String) : SignInTarget
}

/**
 * The URL Sign in authenticates against: [resolve] keeps a typed scheme and otherwise picks https, or http when https
 * cannot connect. LG-3: never a plain-http address the user has not agreed to ([consented]).
 */
internal suspend fun signInTarget(
    input: String,
    resolve: suspend (String) -> ServerCheck,
    consented: suspend (String) -> Boolean,
): SignInTarget {
    val target = when (val result = resolve(input)) {
        is ServerCheck.Found -> SignInTarget.Url(result.url)
        is ServerCheck.Failed -> SignInTarget.Refused(result.error)
    }
    return if (target is SignInTarget.Url && PlainHttpConsent.isPlainHttp(target.url) && !consented(target.url))
        SignInTarget.NeedsConsent(target.url) else target
}

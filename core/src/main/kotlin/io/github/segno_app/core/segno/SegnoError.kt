package io.github.segno_app.core.segno

import java.io.IOException

/** Messages never interpolate URLs, tokens, response bodies or transport exception text. */
sealed class SegnoError(message: String) : Exception(message) {
    /**
     * An HTTP error answer (§2.3). [code] is the problem `code`; a `401` is always `unauthorized`, also without a
     * problem body. Any other status without a problem body has a null [code] (shown as a generic server error).
     * `title`/`detail` are not kept (logs only, never UI).: [current] is the `current` member of a `409
     * version_conflict` / `412` (§2.3, §2.8), the whole resource as the server has it now; null otherwise.
     * [retryAfterSeconds] is the `Retry-After` of a `429 rate_limited` (§3.1, BP-AUTH-03); null otherwise or when absent.
     */
    class Problem(val status: Int, val code: String?, val current: kotlinx.serialization.json.JsonObject? = null,
        val retryAfterSeconds: Long? = null,
        /** §2.3: the `field` of each entry of the problem's `errors` (an `invalid_request` names what it refused). */
        val fields: List<String> = emptyList()) :
        SegnoError(if (code == null) "The server answered $status." else "The server answered $status $code.") {
        val unauthorized: Boolean get() = code == UNAUTHORIZED
    }
    /** No answer: DNS, connect, TLS, timeout. */
    class Network(val exception: IOException) : SegnoError("Could not reach the server.")
    /** A 2xx answer that does not decode. */
    class Decoding : SegnoError("The server returned an invalid response.")

    companion object {
        const val UNAUTHORIZED = "unauthorized"
        /** §5.1: `410`, the feed cursor is older than the oldest remembered deletion. */
        const val CURSOR_EXPIRED = "cursor_expired"
        /** §2.3: `409` (and `412`, read the same): `If-Match` did not match; `current` is the resource now. */
        const val VERSION_CONFLICT = "version_conflict"
        /** §3.1, BP-AUTH-03: `429`, too many failed sign-ins from this address; `Retry-After` says how long to wait. */
        const val RATE_LIMITED = "rate_limited"
    }
}

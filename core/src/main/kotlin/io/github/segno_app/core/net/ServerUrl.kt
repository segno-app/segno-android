package io.github.segno_app.core.net

import io.github.segno_app.core.model.LibraryError
import java.net.IDN
import java.net.URI
import java.net.URISyntaxException

/**
 * The server address as the user typed it, normalised to `scheme://authority[/path]` (no trailing slash): what sign-in,
 * the stored session and the plain-http agreements compare. The same rules as the Mac's (cases in `ServerUrlTest`).
 */
object ServerUrl {
    fun normalizeServerURL(value: String): String {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) throw LibraryError.InvalidConfiguration("Enter a server URL.")
        val candidate = if ("://" in trimmed) trimmed else "https://$trimmed"
        // Foundation accepts an empty authority here; endpoint construction rejects it later.
        if (candidate.lowercase() in listOf("http://", "https://")) return candidate.lowercase()
        val uri = try {
            val parsed = URI(candidate.replace(" ", "%20"))
            if (parsed.host == null && parsed.rawAuthority != null) {
                val authority = parsed.rawAuthority
                val host = authority.substringAfterLast('@').substringBefore(':')
                val asciiHost = IDN.toASCII(host)
                val hostStart = authority.lastIndexOf('@') + 1
                val asciiAuthority = authority.replaceRange(hostStart, hostStart + host.length, asciiHost)
                URI("${parsed.scheme}://$asciiAuthority${parsed.rawPath.orEmpty()}" +
                    (parsed.rawQuery?.let { "?$it" } ?: "") +
                    (parsed.rawFragment?.let { "#$it" } ?: ""))
            } else parsed
        } catch (_: URISyntaxException) {
            throw LibraryError.InvalidConfiguration("Enter a valid HTTP or HTTPS server URL.")
        } catch (_: IllegalArgumentException) {
            throw LibraryError.InvalidConfiguration("Enter a valid HTTP or HTTPS server URL.")
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme !in listOf("http", "https") || uri.host == null) {
            throw LibraryError.InvalidConfiguration("Enter a valid HTTP or HTTPS server URL.")
        }
        if (uri.rawQuery != null || uri.rawFragment != null) {
            throw LibraryError.InvalidConfiguration("The server URL cannot contain a query or fragment.")
        }
        val path = uri.path.orEmpty()
        // URLComponents mutates its decoded path only when removing trailing slashes.
        val normalizedPath = if (path.length > 1 && path.endsWith('/')) {
            URI(null, null, path.trimEnd('/').ifEmpty { "/" }, null).toASCIIString()
        } else uri.rawPath.orEmpty()
        return "$scheme://${uri.rawAuthority}$normalizedPath"
    }
}

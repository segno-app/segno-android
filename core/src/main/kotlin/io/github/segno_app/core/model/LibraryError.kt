package io.github.segno_app.core.model

import java.io.IOException

/**
 * What the sign-in check and the library trees throw. Messages never interpolate request URLs, response bodies, or
 * transport exception text.
 */
sealed class LibraryError(message: String) : Exception(message) {
    class InvalidConfiguration(message: String) : LibraryError(message)
    class Network(val exception: IOException) : LibraryError("Could not reach the server.")
    class NotFound : LibraryError("The requested item was not found.")
}

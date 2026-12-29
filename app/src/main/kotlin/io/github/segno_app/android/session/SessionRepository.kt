package io.github.segno_app.android.session

import io.github.segno_app.android.net.HttpClientFactory
import io.github.segno_app.core.model.LibraryError
import io.github.segno_app.core.net.ServerAnswer
import io.github.segno_app.core.net.ServerProbe
import io.github.segno_app.core.segno.DeviceInfo
import io.github.segno_app.core.segno.SegnoAccount
import io.github.segno_app.core.segno.SegnoClient
import io.github.segno_app.core.segno.SegnoError
import io.github.segno_app.core.segno.ServerInfo
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * A signed-in session. [segno] is the Segno client with the device token; [serverUrl] and [username] are what Settings
 * shows and the re-login sheet signs in with. [accountKey] is [SegnoAccount.key] of `(server.id, user.id)`.
 */
class Session internal constructor(
    /** The normalised server address ([io.github.segno_app.core.net.ServerUrl]) the requests go to. */
    val serverUrl: String,
    val username: String,
    /** The Segno client of this session (authenticated with the device token). */
    val segno: SegnoClient,
    /** [SegnoAccount.key] of `(server.id, user.id)`. */
    val accountKey: String,
    server: ServerInfo? = null,
    val token: UUID = UUID.randomUUID(),
    /** ADR-015 §2: the saved session's features, offered until [server] is known. */
    private val savedMedia: io.github.segno_app.core.segno.MediaFeatures? = null,
    /** The Segno device of the token (`GET /me` `device.id`); null when the stored record has none. */
    val deviceId: String? = null,
) {
    /**
     * The features media requests go by: those of [server] once it answered, else the saved ones of a restored,
     * unverified session; null when neither is known.
     */
    val knownFeatures: io.github.segno_app.core.segno.MediaFeatures? get() = server?.let(io.github.segno_app.core.segno.MediaFeatures::of) ?: savedMedia

    /** The `GET /server` answer (features); null until the server answered in this session. */
    @Volatile var server: ServerInfo? = server
        internal set
}

enum class LoginField { Server, Username, Password }
data class LoginError(val field: LoginField, val message: String)

sealed interface SessionState {
    /** §12.1: the start, until [SessionRepository.restore] has read the saved sign-in (shown as the plain background). */
    data object Restoring : SessionState
    /** No session: the sign-in screen (§12.1). */
    data object SignedOut : SessionState
    /** A sign-in from the sign-in screen is in progress. */
    data object Connecting : SessionState
    class Connected(val session: Session, val verified: Boolean) : SessionState
    /** The token was refused (§2.1): the shell of the stored account with the re-login sheet (§12.2); playback stops. */
    class NeedsLogin(val session: Session) : SessionState
    /** The server's advertised `apiVersions` do not fit this app (Connect v2 requires API version 2); playback stops. */
    class IncompatibleVersion(val session: Session, val message: String) : SessionState
}

/**
 * [url] as it may be persisted (credentials, recent servers): without query or fragment; null when it carries user info
 * (never stored, not even stripped: such an address did not come from the user).
 */
/** [server] as a usable sign-in address (normalized, without user info), else null. */
private fun usableServerUrl(server: String): okhttp3.HttpUrl? {
    val url = runCatching { io.github.segno_app.core.net.ServerUrl.normalizeServerURL(server) }.getOrNull()?.toHttpUrlOrNull()
    return url?.takeIf { it.username.isEmpty() && it.password.isEmpty() }
}

internal fun credentialFreeServerUrl(url: String): String? {
    val trimmed = url.trim()
    val parsed = trimmed.toHttpUrlOrNull() ?: return null
    if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
    return trimmed.substringBefore('#').substringBefore('?')
}

internal object LoginMessages {
    const val NOT_AN_ADDRESS = "That doesn't look like a server address."
    const val UNTRUSTED = "The server's certificate isn't trusted."
    const val UNREACHABLE = "Can't reach the server. Check the address and your network."
    /** A TLS failure that is not about the certificate (protocol or cipher mismatch, handshake cut off). */
    const val NO_SECURE_CONNECTION = "Couldn't set up a secure connection to the server."
    const val WRONG_PASSWORD = "Username or password is wrong."
    const val SERVER_ERROR = "Couldn't sign in. Check the server and try again."
    const val TOO_OLD = "This Segno is too old for this app. Update Segno and try again."
    const val APP_TOO_OLD = "This app is too old for this Segno. Update the app and try again."
    const val DEVICE_OF_ANOTHER_ACCOUNT =
        "Segno has this phone under another account. Remove the phone on Segno's Devices page, then try again."

    /** The message for a network failure: only certificate problems are "not trusted". */
    fun network(error: Throwable): String = when {
        error !is SSLException -> UNREACHABLE
        ServerProbe.isCertificateProblem(error) -> UNTRUSTED
        else -> NO_SECURE_CONNECTION
    }

    /**
     * §3.1, BP-AUTH-03: `429 rate_limited` after too many failed sign-ins from this address. [seconds] is its
     * `Retry-After`, rounded up to whole minutes; without one the message names no time.
     */
    fun rateLimited(seconds: Long?): String {
        val minutes = seconds?.let { ((it + 59) / 60).coerceAtLeast(1) }
        return when (minutes) {
            null -> "Too many failed sign-ins. Wait a few minutes, then try again."
            1L -> "Too many failed sign-ins. Try again in a minute."
            else -> "Too many failed sign-ins. Try again in $minutes minutes."
        }
    }
}

/** Where Sign in authenticates (spec §12.1): the resolved origin, or why there is none. */
sealed interface ServerCheck {
    /** [url] is the resolved origin, with the scheme that answered. */
    data class Found(val url: String) : ServerCheck
    data class Failed(val error: LoginError) : ServerCheck
}

/**
 * Sign-in, restore and sign-out through [SegnoClient] (§3.1, §3.6). The stored sign-in is the device token, the ids and
 * the device id the login answer named, never the password. The same `(server.id, user.id)` keeps the account key, so
 * the library, kept music, the local queue and unsent plays stay; a verified sign-in as another account deletes the
 * other accounts' offline storage first ([onVerifiedSignIn]).
 */
class SessionRepository internal constructor(
    private val store: SignInStorage,
    /** §3.1 `device` of the login, one id per install and account ([DeviceIdentity]; called off the main thread). */
    private val device: suspend (DeviceRequest) -> DeviceInfo,
    /** Internal for tests, which sign in over the same client. */
    internal val httpClient: () -> okhttp3.OkHttpClient,
    /**
     * A sign-in the server verified, after its login was saved and before the session is published (so nothing of the
     * new account was written yet): the offline storage of every other account goes. Never for a failed, cancelled or
     * superseded sign-in, a restore or a sign-out. A failure here does not fail the sign-in.
     */
    private val onVerifiedSignIn: suspend (Session) -> Unit = {},
    /** Before the login is cleared, while it still works: send what is unsent. The hook bounds its own time; a failure never stops the sign-out. */
    private val beforeSignOut: suspend () -> Unit = {},
    /** The sign-in check: an address without `scheme://` becomes https, or http under [ServerProbe]'s rules. */
    private val probeServer: suspend (String) -> ServerAnswer = { input -> ServerProbe(httpClient()).resolve(input) },
    /** A successful sign-in records its server (recent servers). */
    private val recordServer: suspend (String) -> Unit = {},
    /** A sign-in to this plain-http address succeeded, so the user agreed to it: [PlainHttpConsent.agree]. */
    private val recordPlainHttp: suspend (url: String, plain: Boolean) -> Unit = { _, _ -> },
    /** A sign-in succeeded with this device id, or one is stored ([DeviceIdentity.remember]). */
    private val recordDevice: suspend (DeviceRecord) -> Unit = {},
) {
    /** The addresses and user names that lead to [id], the device id that signed in as `(serverId, userId)`. */
    class DeviceRecord(val servers: List<String>, val usernames: List<String>, val serverId: String, val userId: String, val id: String)

    /** What the login's device id is chosen by: the address and user name as typed, and the stored sign-in. */
    class DeviceRequest(val server: String, val username: String, val signedIn: StoredSignIn?)

    /** The app's repository: the Keystore-encrypted store, this install's device identity, the shared HTTP client. */
    internal constructor(
        store: CredentialStore, identity: DeviceIdentity,
        recordServer: suspend (String) -> Unit, plainHttpConsent: PlainHttpConsent,
        onVerifiedSignIn: suspend (Session) -> Unit, beforeSignOut: suspend () -> Unit,
    ) : this(store, { DeviceInfo(identity.idFor(it.server, it.username, it.signedIn)) }, { HttpClientFactory.client },
        onVerifiedSignIn, beforeSignOut, recordServer = recordServer, recordPlainHttp = { url, plain -> if (plain) plainHttpConsent.agree(url) else plainHttpConsent.forget(url) },
        recordDevice = { identity.remember(it.servers, it.usernames, it.serverId, it.userId, it.id) })

    private val mutex = Mutex()
    private var generation = 0L
    /** The restore attempt and stored `server.id` whose `GET /server` is still owed; see [reverify]. */
    private var unverifiedRestore: Pair<Long, StoredSignIn>? = null
    /** One `GET /server` for a restored session at a time (restore's own, network back, app to the front). */
    private val verifying = AtomicBoolean(false)
    // Restoring until restore() ends it; the stable state (what a failed sign-in falls back to) starts SignedOut.
    private val mutableState = MutableStateFlow<SessionState>(SessionState.Restoring)
    val state = mutableState.asStateFlow()
    /** The session while [state] is [SessionState.Connected]; null otherwise. */
    val connected: Session? get() = (state.value as? SessionState.Connected)?.session
    private var stableState: SessionState = SessionState.SignedOut

    private fun publish(value: SessionState) {
        mutableState.value = value
        if (value !is SessionState.Connecting) stableState = value
    }
    private suspend fun session(value: StoredSignIn, server: ServerInfo?, client: SegnoClient? = null) = withContext(kotlinx.coroutines.Dispatchers.Default) {
        Session(io.github.segno_app.core.net.ServerUrl.normalizeServerURL(value.serverUrl), value.username.trim(),
            client ?: SegnoClient(value.serverUrl, value.token, httpClient()),
            SegnoAccount.key(value.serverId, value.userId), server, savedMedia = value.media, deviceId = value.deviceId)
    }
    fun isCurrent(token: UUID): Boolean = when (val current = state.value) {
        is SessionState.Connected -> current.session.token == token
        else -> false
    }
    /** The account key `(server.id, user.id)` of the stored sign-in (null: none or unreadable), for account-bound caches that load before [restore]. */
    suspend fun storedAccountKey(): String? = try {
        store.read()?.let { SegnoAccount.key(it.serverId, it.userId) }
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        null
    }

    /** Records [record] ([recordDevice]); a failure is logged (its class only) and never fails the caller. */
    private suspend fun keepDevice(record: DeviceRecord) = withContext(NonCancellable + kotlinx.coroutines.Dispatchers.IO) {
        try { recordDevice(record) } catch (e: Exception) {
            runCatching { android.util.Log.w("SegnoSession", "device id not recorded: ${e.javaClass.simpleName}") }
        }
    }

    /** The stored sign-in's device id stays with its account (also when the record at sign-in failed). */
    private suspend fun keepDevice(saved: StoredSignIn) {
        val id = saved.deviceId ?: return
        keepDevice(DeviceRecord(listOf(saved.serverUrl), listOf(saved.username), saved.serverId, saved.userId, id))
    }

    private suspend fun readStored(): StoredSignIn? = try { store.read() } catch (error: Exception) {
        if (error is CancellationException) throw error
        null
    }

    /**
     * Ends [SessionState.Restoring] on every path: Connected with a usable saved sign-in, else SignedOut (none, unreadable,
     * cancelled). Then `GET /server` (§3.6): the same `server.id` verifies the session; another id is another server at
     * this address (signed out locally, no logout there); `401` needs the password again; no answer keeps it offline.
     */
    suspend fun restore() {
        val restored = mutex.withLock {
            try {
                if (generation != 0L) return
                val saved = readStored() ?: return
                keepDevice(saved)
                val session = try { session(saved, null) } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    store.clear(); return
                }
                publish(SessionState.Connected(session, false))
                unverifiedRestore = generation to saved
                Triple(session, generation, saved)
            } finally {
                if (mutableState.value === SessionState.Restoring) publish(SessionState.SignedOut)
            }
        }
        val (session, attempt, saved) = restored
        verify(session, attempt, saved)
    }

    /**
     * While a restored session is still unverified (its `GET /server` got no answer), network back and the app coming to
     * the front ask again, with the same checks as [restore]; once verified, the library sync starts. Never after a refusal.
     */
    suspend fun reverify() {
        val (session, attempt, saved) = mutex.withLock {
            val (attempt, saved) = unverifiedRestore ?: return
            if (generation != attempt) return
            val session = when (val current = state.value) {
                is SessionState.Connected -> if (current.verified) return else current.session
                is SessionState.IncompatibleVersion -> current.session
                else -> return
            }
            Triple(session, attempt, saved)
        }
        verify(session, attempt, saved)
    }

    /** Restore's verify step: `GET /server` for the restored [session]; a no-op while another one is in flight. */
    private suspend fun verify(session: Session, attempt: Long, saved: StoredSignIn) {
        if (!verifying.compareAndSet(false, true)) return
        try {
            verifyOnce(session, attempt, saved)
        } finally { verifying.set(false) }
    }

    private suspend fun verifyOnce(session: Session, attempt: Long, saved: StoredSignIn) {
        try {
            val info = session.segno.server()
            mutex.withLock {
                if (generation != attempt) return
                if (info.id != saved.serverId) {
                    // Another server answers at this address: its account's local state is not reused (§3.6).
                    ++generation
                    withContext(NonCancellable) {
                        store.clear()
                        publish(SessionState.SignedOut)
                    }
                    return
                }
                session.server = info
                versionMismatchMessage(info.apiVersions)?.let { mismatch ->
                    publish(SessionState.IncompatibleVersion(session, mismatch))
                    return
                }
                // The answer's features replace the saved ones (a failed write only keeps the old hint).
                val media = io.github.segno_app.core.segno.MediaFeatures.of(info)
                if (media != saved.media) withContext(NonCancellable) {
                    try { store.write(saved.withMedia(media)) } catch (error: Exception) { if (error is CancellationException) throw error }
                }
                publish(SessionState.Connected(session, true))
            }
        } catch (error: SegnoError) {
            if (error is SegnoError.Problem && error.unauthorized) mutex.withLock {
                if (generation == attempt) {
                    publish(SessionState.NeedsLogin(session))
                }
            }
            // Anything else (no answer, a server error): the session stays, offline and unverified.
        }
    }

    /**
     * The scheme check of Sign in (spec §12.1); never sends credentials. A typed scheme is used as it is, otherwise
     * https first and http only when https could not connect at all.
     */
    suspend fun resolveServer(input: String): ServerCheck = try {
        // An unusable address (user info, no host, a bad port) is reported before anything is sent.
        if (usableServerUrl(input) == null) ServerCheck.Failed(LoginError(LoginField.Server, LoginMessages.NOT_AN_ADDRESS))
        else ServerCheck.Found(if (ServerProbe.hasScheme(input)) input.trim() else probeServer(input).url)
    } catch (error: LibraryError.InvalidConfiguration) {
        ServerCheck.Failed(LoginError(LoginField.Server, LoginMessages.NOT_AN_ADDRESS))
    } catch (error: LibraryError.Network) {
        ServerCheck.Failed(LoginError(LoginField.Server, LoginMessages.network(error.exception)))
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        ServerCheck.Failed(LoginError(LoginField.Server, LoginMessages.UNREACHABLE))
    }

    /**
     * §3.1 `POST /auth/login` at exactly [server] (the sign-in screen resolves and shows the scheme first), then
     * `GET /server` (§3.6). Stores the sign-in (ids, user name, the answer's device id) and publishes it. Null on success,
     * else the field and a plain message without the password, the token or the address. [onConnected] runs on the
     * caller's thread right before the new session is published, while the sign-in UI is still composed (the
     * password-manager save prompt is committed there).
     */
    suspend fun login(server: String, username: String, password: String, onConnected: () -> Unit = {}): LoginError? {
        val url = usableServerUrl(server) ?: return LoginError(LoginField.Server, LoginMessages.NOT_AN_ADDRESS)
        if (username.isBlank()) return LoginError(LoginField.Username, "Enter a username.")
        if (password.isEmpty()) return LoginError(LoginField.Password, "Enter a password.")
        val (attempt, previous) = mutex.withLock {
            val previous = stableState
            ++generation
            if (previous !is SessionState.NeedsLogin) publish(SessionState.Connecting)
            generation to previous
        }
        // The password's own answers (wrong password, too many attempts) come only from POST /auth/login.
        var signedIn = false
        try {
            val typedUrl = io.github.segno_app.core.net.ServerUrl.normalizeServerURL(server) // usable, checked above
            val anonymous = SegnoClient(typedUrl, null, httpClient())
            // Check unauthenticated GET /health apiVersions BEFORE sending credentials or minting a token.
            val healthVersions = runCatching { anonymous.health() }.getOrNull()?.apiVersions
            healthVersions?.let(::versionMismatchMessage)?.let { mismatch ->
                return failed(attempt, previous, LoginError(LoginField.Server, mismatch))
            }
            val request = DeviceRequest(typedUrl, username.trim(), readStored())
            val identity = withContext(kotlinx.coroutines.Dispatchers.IO) { device(request) }
            val answer = anonymous.login(username.trim(), password, identity)
            signedIn = true
            // An http server that upgraded to https on the same host (RedirectGuard) is kept as its https address, so the
            // device token never goes over cleartext afterwards.
            val serverUrl = anonymous.upgradedServerUrl?.let(::credentialFreeServerUrl) ?: typedUrl
            val client = SegnoClient(serverUrl, answer.token, httpClient())
            val info = client.server()
            versionMismatchMessage(info.apiVersions)?.let { mismatch ->
                withContext(NonCancellable) { runCatching { withTimeoutOrNull(LOGOUT_MS) { client.logout() } } }
                return failed(attempt, previous, LoginError(LoginField.Server, mismatch))
            }
            val deviceId = answer.device.id.takeIf { it.isNotBlank() }
                ?: return failed(attempt, previous, LoginError(LoginField.Server, LoginMessages.TOO_OLD))
            val signIn = StoredSignIn(serverUrl, answer.token, info.id, answer.user.id, answer.user.name,
                io.github.segno_app.core.segno.MediaFeatures.of(info), deviceId = deviceId)
            val session = session(signIn, info, client)
            mutex.withLock {
                if (generation != attempt) return null
                // Disk mutation and publication must complete together, even if the UI caller leaves.
                withContext(NonCancellable) {
                    store.write(signIn)
                    unverifiedRestore = null
                    keepDevice(DeviceRecord(listOf(typedUrl, serverUrl), listOf(request.username, answer.user.name),
                        signIn.serverId, signIn.userId, identity.id))
                    // The sign-in screen and the re-login sheet send nothing to an http address before the user agreed
                    // ("Sign in anyway"); the agreement is kept. Once a server answers over https, an earlier one is
                    // forgotten: whoever blocks https on the way must not get the password without that question.
                    runCatching { recordPlainHttp(serverUrl, PlainHttpConsent.isPlainHttp(serverUrl)) }
                    credentialFreeServerUrl(serverUrl)?.let { runCatching { recordServer(it) } }
                    runCatching(onConnected)
                    // The pass logs its own problems and leaves its marker for the next start.
                    runCatching { onVerifiedSignIn(session) }
                    // Another account's session ends first (the app clears its player state); the same account never
                    // passes SignedOut (that would forget its local queue).
                    val old = (previous as? SessionState.Connected)?.session ?: (previous as? SessionState.NeedsLogin)?.session
                    if (old != null && old.accountKey != session.accountKey) publish(SessionState.SignedOut)
                    publish(SessionState.Connected(session, true))
                }
            }
            return null
        } catch (error: Exception) {
            withContext(NonCancellable) {
                mutex.withLock { if (generation == attempt) publish(previous) }
            }
            if (error is CancellationException) throw error
            return when {
                !signedIn && error is SegnoError.Problem && error.unauthorized -> LoginError(LoginField.Password, LoginMessages.WRONG_PASSWORD)
                !signedIn && error is SegnoError.Problem && error.status == 429 && error.code == SegnoError.RATE_LIMITED ->
                    LoginError(LoginField.Password, LoginMessages.rateLimited(error.retryAfterSeconds))
                // BP-AUTH-08: Segno has this phone's id under another account.
                !signedIn && error is SegnoError.Problem && error.status == 400 && "device.id" in error.fields ->
                    LoginError(LoginField.Username, LoginMessages.DEVICE_OF_ANOTHER_ACCOUNT)
                error is SegnoError.Network -> LoginError(LoginField.Server, LoginMessages.network(error.exception))
                // Any other server answer (a problem code, an error page, an undecodable body): a generic server error.
                error is SegnoError -> LoginError(LoginField.Server, LoginMessages.SERVER_ERROR)
                else -> LoginError(LoginField.Password, "Couldn't save the login securely. Please try again.")
            }
        }
    }

    private suspend fun failed(attempt: Long, previous: SessionState, error: LoginError): LoginError {
        mutex.withLock { if (generation == attempt) publish(previous) }
        return error
    }

    /** §3.1: `POST /auth/logout` (best effort, bounded), then the stored sign-in is cleared. */
    suspend fun signOut() = mutex.withLock {
        val current = state.value
        if (current is SessionState.Connected) {
            // Not cancellable (a cancelled caller must still sign out); the hook bounds its own time.
            withContext(NonCancellable) { try { beforeSignOut() } catch (_: Exception) { /* never stops the sign-out */ } }
        }
        val session = (current as? SessionState.Connected)?.session
            ?: (current as? SessionState.NeedsLogin)?.session
            ?: (current as? SessionState.IncompatibleVersion)?.session
        ++generation
        withContext(NonCancellable) {
            if (session != null) {
                // Best effort. Only the outcome is logged (no message, URL or token): Segno releases the device's leases
                // only when the logout arrives (§3.1), so a lease left held after a sign-out starts here.
                val outcome = try {
                    if (withTimeoutOrNull(LOGOUT_MS) { session.segno.logout() } == null) "timed out" else "ok"
                } catch (e: Exception) { e.javaClass.simpleName }
                runCatching { android.util.Log.i("SegnoSession", "logout: $outcome") }
            }
            readStored()?.let { keepDevice(it) }
            store.clear()
            publish(SessionState.SignedOut)
        }
    }
    /** A Segno `401 unauthorized` for the session [token]: the device token was revoked, the password is needed again. */
    internal suspend fun segnoUnauthorized(token: UUID) = mutex.withLock {
        val current = state.value as? SessionState.Connected ?: return@withLock
        if (current.session.token == token) {
            ++generation // A pending restore must not re-verify this rejected session.
            publish(SessionState.NeedsLogin(current.session))
        }
    }

    private companion object {
        /** The logout is best effort: an unreachable server never holds the sign-out longer than this. */
        const val LOGOUT_MS = 5_000L

        fun versionMismatchMessage(apiVersions: List<Int>): String? {
            if (apiVersions.isEmpty()) return null
            val positive = apiVersions.filter { it >= 0 }.map { it.toUInt() }
            if (positive.isEmpty()) return null
            return when (uniffi.segno_core_ffi.checkApiVersions(positive)) {
                uniffi.segno_core_ffi.FfiVersionCheck.FIT -> null
                uniffi.segno_core_ffi.FfiVersionCheck.APP_TOO_OLD -> LoginMessages.APP_TOO_OLD
                uniffi.segno_core_ffi.FfiVersionCheck.SERVER_TOO_OLD -> LoginMessages.TOO_OLD
            }
        }
    }
}

package io.github.segno_app.core.segno

import kotlinx.serialization.Serializable

/**
 * §3.1 `device` of the login request: the client-generated id of this install. Name, platform, app and version go in the
 * login request's `Segno-Device` header (§7.9.17, [DeviceHeader]).
 */
@Serializable
data class DeviceInfo(val id: String)

/** §3.1 `POST /auth/login` body. Has no generated toString on purpose: it carries the password. */
@Serializable
class LoginRequest(val username: String, val password: String, val device: DeviceInfo)

/** §3.1 / §3.2 user. */
@Serializable
data class SegnoUser(val id: String, val name: String, val isAdmin: Boolean = false)

/** §3.4 Device as the server returns it. */
@Serializable
data class SegnoDevice(
    val id: String,
    val name: String,
    val platform: String? = null,
    val app: String? = null,
    val appVersion: String? = null,
    val createdAt: String? = null,
    val lastSeenAt: String? = null,
    val online: Boolean? = null,
)

/** §3.1 `server` of the login answer. */
@Serializable
data class ServerRef(val id: String, val name: String)

/** §3.1 login `200`. [token] is a credential: never log it (no generated toString). */
@Serializable
class LoginResponse(val token: String, val user: SegnoUser, val device: SegnoDevice, val server: ServerRef)

/** §3.6 `GET /health`. */
@Serializable
data class Health(val status: String, val serverTime: String? = null, val apiVersions: List<Int> = emptyList())

/**
 * §3.6 `GET /server`: the members the app reads (and the required `name`); every other field is ignored, nested blocks optional, and every field inside a
 * nested block optional too (a block missing one field must never fail sign-in; the slice that uses a value checks it).
 */
@Serializable
data class ServerInfo(
    val id: String,
    val name: String,
    /** Supported API versions (Connect v2 servers advertise `2`). */
    val apiVersions: List<Int> = emptyList(),
    /** Feature name → version (§3.6). Only features listed here may be used. */
    val features: Map<String, Int> = emptyMap(),
    val transcode: TranscodeInfo? = null,
    val covers: CoversInfo? = null,
    val accents: AccentsInfo? = null,
    val limits: Limits? = null,
    val connect: ConnectInfo? = null,
) {
    /** §7.9.9 `connect.resultTimeoutMs`: how long Segno waits for a routed command's result. */
    @Serializable data class ConnectInfo(val resultTimeoutMs: Long? = null)

    companion object {
        /** Until `GET /server` answered (or a server without the value): the wait Segno documents (§7.9.9). */
        private const val RESULT_TIMEOUT_MS = 6_000L

        /** §7.9.9: how long Segno waits for a routed command's result, as [info] publishes it (BP-PUSH-01). */
        fun resultTimeoutMs(info: ServerInfo?): Long = info?.connect?.resultTimeoutMs?.takeIf { it > 0 } ?: RESULT_TIMEOUT_MS
    }
    @Serializable data class TranscodeInfo(val formats: List<String> = emptyList())
    /** [version]: the renderer version; rendition URLs carry `&v=` and the app's cover keys include it (§6.5). */
    @Serializable data class CoversInfo(val sizes: List<Int> = emptyList(), val version: String? = null)
    /** §6.7 [fallback]: the brand colour's accent object (any JSON: [SegnoAccent.fallback] checks it, a bad one never fails sign-in). */
    @Serializable data class AccentsInfo(val fallback: kotlinx.serialization.json.JsonElement? = null)
    @Serializable data class Limits(val pageSize: Int? = null, val playsPerUpload: Int? = null, val waveformBatch: Int? = null)
}

/** §3.2 `GET /me`. */
@Serializable
data class Me(
    val id: String,
    val name: String,
    val isAdmin: Boolean = false,
    val libraries: List<LibraryRef> = emptyList(),
    val createdAt: String? = null,
    /** §3.2: the calling device, so an app with a built-in token learns its device id; null when not a device's. */
    val device: DeviceRef? = null,
) {
    @Serializable data class LibraryRef(val id: String, val name: String)
    @Serializable data class DeviceRef(val id: String, val name: String = "")
}

/**
 * §6.6: a `POST /batch/waveforms` answer. [items]: song id → the 808-byte blob as the server sent it (stored as is);
 * [pending]: not computed yet; [missing]: no waveform, including any item whose blob was bad.
 */
class WaveformBatch(val items: Map<String, ByteArray>, val pending: List<String>, val missing: List<String>)

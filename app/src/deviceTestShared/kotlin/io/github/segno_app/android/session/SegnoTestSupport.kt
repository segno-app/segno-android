package io.github.segno_app.android.session

import io.github.segno_app.android.net.HttpClientFactory
import io.github.segno_app.android.net.ServerContact
import io.github.segno_app.core.segno.DeviceInfo
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject

/**
 * An OkHttp client that answers Segno's sign-in endpoints itself (§3.1, §3.2, §3.6) for any host, without a network, so
 * tests of the session's other rules sign in like the app does. Synthetic values only.
 */
internal class FakeSegnoHttp {
    @Volatile var serverId = "6f0c2c8e-6c4b-4d0e-9b8a-2d1f3a9c7e11"
    /** Wrong credentials: `/auth/login` answers `401 unauthorized`. */
    @Volatile var rejectLogin = false
    /** Runs on every `/auth/login` before it answers (may block, or throw an IOException for "no answer"). */
    @Volatile var onLogin: () -> Unit = {}
    /** Runs on every `/server` before it answers (may block). */
    @Volatile var onServer: () -> Unit = {}
    /** A revoked token: every authenticated call answers `401 unauthorized`. */
    @Volatile var unauthorized = false
    private val issued = AtomicInteger()
    val logins = AtomicInteger()
    /** Every request's path, in order (to check that no library request goes out before verification). */
    val paths = java.util.concurrent.CopyOnWriteArrayList<String>()
    /** The `features` and blocks `/server` answers (default: none, as before). */
    @Volatile var serverMedia = """"features": {}"""
    /** Every `/covers/…` request as "path?query" (§6.5); answered with a few synthetic bytes. */
    val coverRequests = java.util.concurrent.CopyOnWriteArrayList<String>()

    val client: OkHttpClient = OkHttpClient.Builder().addInterceptor { chain -> answer(chain.request()) }.build()

    private fun answer(request: Request): Response {
        val path = request.url.encodedPath
        paths += path
        return when {
            path.endsWith("/api/v1/auth/login") -> {
                logins.incrementAndGet()
                onLogin()
                if (rejectLogin) return problem(request, 401, "unauthorized")
                val buffer = okio.Buffer().also { request.body?.writeTo(it) }
                val username = JSONObject(buffer.readUtf8()).getString("username")
                json(request, """{ "token": "synthetic-token-${issued.incrementAndGet()}", "user": { "id": "u_1", "name": "$username" },
                    "device": { "id": "${DEVICE.id}", "name": "$DEVICE_NAME" }, "server": { "id": "$serverId", "name": "Synthetic" } }""")
            }
            path.endsWith("/api/v1/health") -> json(request, """{ "status": "ok", "apiVersions": [2] }""")
            unauthorized -> problem(request, 401, "unauthorized")
            path.endsWith("/api/v1/server") -> { onServer(); json(request, """{ "id": "$serverId", "name": "Synthetic", "apiVersions": [2], $serverMedia }""") }
            // §3.2: the calling device.
            path.endsWith("/api/v1/me") -> json(request, """{ "id": "u_1", "name": "synthetic", "isAdmin": false, "libraries": [],
                "device": { "id": "${DEVICE.id}", "name": "$DEVICE_NAME" } }""")
            path.contains("/api/v1/covers/") -> {
                coverRequests += path.substringAfter("/api/v1") + "?" + request.url.encodedQuery.orEmpty()
                response(request, 200, "image/jpeg", "synthetic-cover")
            }
            path.endsWith("/api/v1/auth/logout") -> response(request, 204, null, "")
            else -> problem(request, 404, "not_found")
        }
    }

    private fun json(request: Request, body: String) = response(request, 200, "application/json", body)
    private fun problem(request: Request, status: Int, code: String) =
        response(request, status, "application/problem+json", """{"status":$status,"code":"$code"}""")
    private fun response(request: Request, status: Int, type: String?, body: String) = Response.Builder().request(request)
        .protocol(Protocol.HTTP_1_1).code(status).message("Synthetic")
        .body(body.toResponseBody(type?.toMediaType())).apply { if (type != null) header("Content-Type", type) }.build()

    companion object {
        val DEVICE = DeviceInfo(id = "0d3c6a2e-1b4f-4c2a-9e7d-5f8a1b2c3d4e")
        /** The name Segno shows for [DEVICE] (it comes from `Segno-Device`, §7.9.17). */
        const val DEVICE_NAME = "Synthetic phone"
    }
}

/** A stored sign-in in memory. */
internal class MemorySignIn(var saved: StoredSignIn? = null) : SignInStorage {
    override suspend fun read() = saved
    override suspend fun write(value: StoredSignIn) { saved = value }
    override suspend fun clear() { saved = null }
}

/** A repository that signs in against [segno] with [FakeSegnoHttp.DEVICE]. */
internal fun testSessions(
    store: SignInStorage = MemorySignIn(),
    segno: FakeSegnoHttp = FakeSegnoHttp(),
) = SessionRepository(store, { FakeSegnoHttp.DEVICE }, { segno.client })

/** A session at [serverUrl] with a fixed account key, no network for Segno. */
internal fun testSession(serverUrl: String, accountKey: String = "0123456789abcdef", username: String = "synthetic") = Session(serverUrl,
    username, io.github.segno_app.core.segno.SegnoClient(serverUrl, "synthetic-token", OkHttpClient()), accountKey)

/** A stored sign-in at [serverUrl] that [FakeSegnoHttp]'s default server verifies at restore (with the device id). */
internal fun testSignIn(serverUrl: String, username: String = "synthetic") =
    StoredSignIn(serverUrl, "synthetic-token", "6f0c2c8e-6c4b-4d0e-9b8a-2d1f3a9c7e11", "u_1", username, deviceId = FakeSegnoHttp.DEVICE.id)

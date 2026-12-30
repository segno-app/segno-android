package io.github.segno_app.core.testing

import io.github.segno_app.core.segno.DeviceInfo
import io.github.segno_app.core.segno.SegnoAccount
import io.github.segno_app.core.segno.SegnoClient
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * ADR-015 §10: one account per fake. Two instances answer different
 * `server.id` and `user.id` (so different account keys and `library.db`s), and given ids are answered as given (the
 * cold-start tests reach the same account again). The fake takes `POST /plays` (§9.2) for the plays device runs.
 */
class FakeAccountsTest {
    private val http = OkHttpClient()
    private val device = DeviceInfo(id = "0d3c6a2e-1b4f-4c2a-9e7d-5f8a1b2c3d4e")

    private class Account(val serverId: String, val userId: String, val token: String)

    private fun account(server: FakeSegnoServer): Account = runBlocking {
        val login = SegnoClient(server.baseUrl, null, http).login("synthetic", "synthetic-password", device)
        val client = SegnoClient(server.baseUrl, login.token, http)
        val info = client.server(); val me = client.me()
        assertEquals("login and GET /server agree", login.server.id, info.id)
        assertEquals("login and GET /me agree", login.user.id, me.id)
        Account(info.id, me.id, login.token)
    }

    @Test(timeout = 15_000) fun twoFakesAreTwoAccounts() {
        FakeSegnoServer().use { a ->
            FakeSegnoServer().use { b ->
                val first = account(a); val second = account(b)
                assertNotEquals(first.serverId, second.serverId)
                assertNotEquals(first.userId, second.userId)
                assertNotEquals(SegnoAccount.key(first.serverId, first.userId), SegnoAccount.key(second.serverId, second.userId))
                assertEquals("stable within one instance", first.serverId, account(a).serverId)
            }
        }
    }

    @Test(timeout = 15_000) fun givenIdsAreAnswered() {
        FakeSegnoServer(serverId = "5e9c0a1b-0000-4000-8000-00000000c01d", userId = "u_cold_start").use { server ->
            val account = account(server)
            assertEquals("5e9c0a1b-0000-4000-8000-00000000c01d", account.serverId)
            assertEquals("u_cold_start", account.userId)
        }
    }

    @Test(timeout = 15_000) fun playsAreAcceptedOnceThenDuplicates() {
        FakeSegnoServer().use { server ->
            val token = account(server).token
            val body = """{"clientNow":"2026-11-20T10:00:00.000Z","plays":[
                {"playInstanceId":"00000000-0000-4000-8000-000000000001","songId":"track-1","clientPlayedAt":"2026-11-20T09:58:00.000Z","playedMs":2080},
                {"playId":"00000000-0000-4000-8000-000000000002","songId":"track-2","clientPlayedAt":"2026-11-20T09:59:00.000Z","playedMs":2000}]}"""
            fun post(): Pair<Int, String> = http.newCall(Request.Builder().url(server.baseUrl + "api/v1/plays")
                .header("Authorization", "Bearer $token").post(body.toRequestBody("application/json".toMediaType())).build())
                .execute().use { it.code to it.body?.string().orEmpty() }
            val (status, first) = post()
            assertEquals(first, 200, status)
            val answer = Json.parseToJsonElement(first).jsonObject
            val accepted = answer["accepted"].toString()
            assertTrue(accepted.contains("00000000-0000-4000-8000-000000000001"))
            assertTrue(accepted.contains("00000000-0000-4000-8000-000000000002"))
            val replay = Json.parseToJsonElement(post().second).jsonObject
            assertEquals("replayed ids are acknowledged", answer["accepted"], replay["accepted"])
            assertEquals(2, server.segnoMedia.acceptedPlayIds.size)
        }
    }
}

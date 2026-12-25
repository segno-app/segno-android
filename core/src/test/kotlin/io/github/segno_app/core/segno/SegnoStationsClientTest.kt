package io.github.segno_app.core.segno

import io.github.segno_app.core.model.Station
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/**
 * §10.1: the stations decode from the contract's example (an unknown or missing `icon` is
 * `radio`); a dislike's Undo is `DELETE /autodj/{station}/dislikes/{album}`; `404 not_found` is its own outcome.
 * Synthetic values only. (Dislikes and `next` go through Segno Connect, `live/command`.)
 */
class SegnoStationsClientTest {
    init { Logger.getLogger(MockWebServer::class.java.name).level = Level.OFF }
    private val server = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
    private val http = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
    private val token = "synthetic-device-token_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
    private val client = SegnoClient(server.url("/music").toString().trimEnd('/'), token, http)

    @After fun stop() { server.shutdown() }

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setHeader("Cache-Control", "no-store").setBody(body)
    private fun problem(status: Int, code: String) = MockResponse().setResponseCode(status)
        .setHeader("Content-Type", "application/problem+json")
        .setBody("""{"type":"urn:segno:problem:$code","title":"Synthetic","status":$status,"code":"$code","detail":"Synthetic detail."}""")
    private fun take() = server.takeRequest(5, TimeUnit.SECONDS)!!

    /**
     * §10.1's example (summaries verbatim, BP-DJ-02; descriptions synthetic), plus a new station with an unknown icon and
     * one without an icon or a summary (an older server's row): both icons read as `radio`.
     */
    private val stationsJson = """
        { "stations": [
          { "id": "unlistened", "name": "Unrated", "summary": "Albums you have not rated yet", "description": "Synthetic. Two sentences.", "icon": "sparkle", "albumCount": 1870 },
          { "id": "liked", "name": "Liked", "summary": "Rated 3 to 5 stars, the best more often", "description": "Synthetic.", "icon": "heart", "albumCount": 672 },
          { "id": "calm", "name": "Calm", "summary": "Rated 3 to 5 stars, without the harsh ones", "description": "Synthetic.", "icon": "leaf", "albumCount": 540 },
          { "id": "energy", "name": "Energy", "summary": "Rated 4 or 5 stars, the loud ones", "description": "Synthetic.", "icon": "bolt", "albumCount": 130 },
          { "id": "st_new", "name": "Synthetic New", "summary": "A station added later", "icon": "comet", "albumCount": 3 },
          { "id": "st_bare", "name": "Synthetic Bare", "description": "No icon, no summary", "albumCount": 0, "futureMember": true }
        ] }
    """.trimIndent()

    @Test fun stationsDecodeFromTheContractExampleInOrder() = runBlocking {
        server.enqueue(json(stationsJson))
        val stations = client.autodjStations()
        val request = take()
        assertEquals("GET", request.method)
        assertEquals("/music/api/v1/autodj/stations", request.requestUrl!!.encodedPath)
        assertEquals("Bearer $token", request.getHeader("Authorization"))
        assertEquals("the server's order", listOf("unlistened", "liked", "calm", "energy", "st_new", "st_bare"), stations.map { it.id })
        assertEquals(Station("unlistened", "Unrated", "Albums you have not rated yet", "sparkle", 1870), stations[0])
        assertEquals("the row's line is the summary, never the description", "Rated 4 or 5 stars, the loud ones", stations[3].summary)
        assertEquals("no summary: nothing (the description is not cut to a line)", "", stations[5].summary)
        assertEquals(listOf("Unrated", "Liked", "Calm", "Energy"), stations.take(4).map { it.name })
        assertEquals(listOf("sparkle", "heart", "leaf", "bolt"), stations.take(4).map { it.icon })
        assertEquals(listOf(1870, 672, 540, 130), stations.take(4).map { it.albumCount })
        assertEquals("an unknown keyword reads as radio", Station.RADIO, stations[4].icon)
        assertEquals("a missing icon reads as radio", Station.RADIO, stations[5].icon)
        assertEquals(0, stations[5].albumCount)
    }

    @Test fun stationsWithoutAutodjAreNotFound() = runBlocking {
        server.enqueue(problem(404, "not_found"))
        try { client.autodjStations(); fail("expected not_found") }
        catch (e: SegnoError.Problem) { assertEquals(404, e.status); assertEquals("not_found", e.code) }
    }

    @Test fun undoADislikeIsADeleteOnTheStationsAlbum() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        client.autodjUndoDislike("calm", "al_01HZY3")
        val delete = take()
        assertEquals("DELETE", delete.method)
        assertEquals("/music/api/v1/autodj/calm/dislikes/al_01HZY3", delete.requestUrl!!.encodedPath)
        assertEquals("Bearer $token", delete.getHeader("Authorization"))
        assertEquals("no body", 0L, delete.bodySize)
    }

    @Test fun undoingADislikeOnAnUnknownStationIsNotFound() = runBlocking {
        server.enqueue(problem(404, "not_found"))
        try { client.autodjUndoDislike("work", "al_01"); fail("expected not_found") }
        catch (e: SegnoError.Problem) { assertEquals(404, e.status); assertEquals("not_found", e.code) }
    }
}

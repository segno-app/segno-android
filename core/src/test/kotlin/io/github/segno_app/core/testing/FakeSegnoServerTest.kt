package io.github.segno_app.core.testing

import io.github.segno_app.core.segno.DeviceInfo
import io.github.segno_app.core.segno.SegnoClient
import io.github.segno_app.core.segno.SegnoError
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The on-device fake server answers Segno's sign-in and library endpoints (§3.1, §3.2, §3.6, §5.1,
 * §5.2 `sort=name&fields=id`, §5.4) from the synthetic library, so the sign-in device tests and the sync run
 * against it. Sign-in and identity go through the real SegnoClient; the library answers are checked as raw JSON.
 */
class FakeSegnoServerTest {
    private val http = OkHttpClient()
    private val device = DeviceInfo(id = "0d3c6a2e-1b4f-4c2a-9e7d-5f8a1b2c3d4e")

    private fun signIn(server: FakeSegnoServer): String = runBlocking {
        SegnoClient(server.baseUrl, null, http).login("synthetic", "synthetic-password", device).token
    }

    private data class Answer(val status: Int, val body: String, val etag: String?)

    private fun get(server: FakeSegnoServer, path: String, token: String?, ifNoneMatch: String? = null): Answer =
        http.newCall(Request.Builder().url(server.baseUrl + "api/v1/" + path)
            .apply { if (token != null) header("Authorization", "Bearer $token") }
            .apply { if (ifNoneMatch != null) header("If-None-Match", ifNoneMatch) }.build()).execute()
            .use { Answer(it.code, it.body?.string().orEmpty(), it.header("ETag")) }

    private fun obj(answer: Answer): JsonObject {
        assertEquals(answer.body, 200, answer.status)
        return Json.parseToJsonElement(answer.body).jsonObject
    }

    @Test(timeout = 10_000) fun signInServerMeAndHealthAnswerAsSegno() = runBlocking {
        FakeSegnoServer().use { server ->
            val anonymous = SegnoClient(server.baseUrl, null, http)
            assertEquals("ok", anonymous.health().status)
            val login = anonymous.login("synthetic", "synthetic-password", device)
            assertTrue(login.token.isNotEmpty())
            assertEquals("synthetic", login.user.name)
            val client = SegnoClient(server.baseUrl, login.token, http)
            val info = client.server()
            assertEquals(login.server.id, info.id)
            assertTrue("features list the feed", "changes" in info.features && "letters" in info.features)
            assertNotNull(info.limits?.pageSize)
            assertEquals(login.user.id, client.me().id)
        }
    }

    @Test(timeout = 10_000) fun wrongPasswordAndMissingTokenAre401Unauthorized() = runBlocking {
        FakeSegnoServer().use { server ->
            try {
                SegnoClient(server.baseUrl, null, http).login("synthetic", "incorrect-password", device)
                fail("expected 401")
            } catch (error: SegnoError.Problem) {
                assertTrue(error.unauthorized)
            }
            for (path in listOf("server", "me", "library", "library/changes", "albums?sort=name&fields=id", "letters?type=album")) {
                assertEquals(path, 401, get(server, path, token = null).status)
            }
        }
    }

    @Test(timeout = 10_000) fun theFeedPagesASnapshotOfTheSyntheticLibraryThenAnswersChanges() {
        FakeSegnoServer().use { server ->
            val token = signIn(server)
            val library = obj(get(server, "library", token))
            val counts = library["counts"]!!.jsonObject.mapValues { it.value.jsonPrimitive.int }
            assertEquals(mapOf("artists" to 1, "albums" to 2, "songs" to 3, "playlists" to 1), counts)

            val upserts = mutableListOf<Pair<String, JsonObject>>()
            var cursor: String? = null
            var pages = 0
            val phases = mutableListOf<String>()
            var last: Answer
            do {
                last = get(server, "library/changes?limit=2" + (cursor?.let { "&cursor=$it" } ?: ""), token)
                val page = obj(last)
                pages++
                phases += page["phase"]!!.jsonPrimitive.content
                for (change in page["changes"]!!.jsonArray.map { it.jsonObject }) {
                    if (change["op"]!!.jsonPrimitive.content != "upsert") continue
                    val type = change["type"]!!.jsonPrimitive.content
                    val data = change["data"]!!.jsonObject
                    if (type != "userdata") assertEquals(change["id"]!!.jsonPrimitive.content, data["id"]!!.jsonPrimitive.content)
                    upserts += type to data
                }
                cursor = page["cursor"]!!.jsonPrimitive.content
                val more = page["hasMore"]!!.jsonPrimitive.boolean
                assertTrue("guard", pages < 50)
            } while (more || phases.last() != "changes")
            assertTrue("paged with limit=2", pages > 2)
            assertEquals("snapshot pages, then changes", "changes", phases.last())
            assertEquals("snapshot", phases.first())
            val order = upserts.map { it.first }.filter { it != "userdata" }
            assertEquals("§5.1 order: artists, albums, songs, playlists", order.sortedBy { listOf("artist", "album", "song", "playlist").indexOf(it) }, order)
            assertEquals(setOf("artist-1"), ids(upserts, "artist"))
            assertEquals(setOf("album-1", "album-2"), ids(upserts, "album"))
            assertEquals(setOf("track-1", "track-2", "track-3"), ids(upserts, "song"))
            assertEquals(setOf("playlist-1"), ids(upserts, "playlist"))
            val songs = upserts.filter { it.first == "song" }.map { it.second }
            assertTrue(songs.all { it["albumId"] != null && it["file"]!!.jsonObject["contentHash"] != null })
            val albums = upserts.filter { it.first == "album" }.map { it.second }
            assertEquals(mapOf("album-1" to 2, "album-2" to 1), albums.associate { it["id"]!!.jsonPrimitive.content to it["songCount"]!!.jsonPrimitive.int })
            // §4.5 (segno 208d41a): name order and letter come with the objects, the same order as `sort=name`.
            assertEquals(listOf("album-2", "album-1"), albums.sortedWith(compareBy<JsonObject> { it["sortKey"]!!.jsonPrimitive.content }
                .thenBy { it["id"]!!.jsonPrimitive.content }).map { it["id"]!!.jsonPrimitive.content })
            assertEquals(setOf("C"), albums.map { it["letter"]!!.jsonPrimitive.content }.toSet())
            assertEquals("S", upserts.single { it.first == "artist" }.second["letter"]!!.jsonPrimitive.content)
            val playlistSongs = upserts.single { it.first == "playlist" }.second["songIds"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertTrue(playlistSongs.isNotEmpty() && playlistSongs.all { it in ids(upserts, "song") })

            // Caught up: the same cursor, no changes; the ETag (§2.7) answers 304.
            val again = get(server, "library/changes?limit=2&cursor=$cursor", token)
            val empty = obj(again)
            assertEquals(cursor, empty["cursor"]!!.jsonPrimitive.content)
            assertEquals(0, empty["changes"]!!.jsonArray.size)
            assertNotNull(again.etag)
            assertEquals(304, get(server, "library/changes?limit=2&cursor=$cursor", token, ifNoneMatch = again.etag).status)
        }
    }

    @Test(timeout = 10_000) fun rankedIdListsAndLettersFollowTheNameOrder() {
        FakeSegnoServer().use { server ->
            val token = signIn(server)
            val generation = obj(get(server, "library", token))["generation"]!!.jsonPrimitive.content
            val albums = obj(get(server, "albums?sort=name&fields=id&offset=0&limit=500", token))
            assertEquals("Colour Study before Continuous Signal", listOf("album-2", "album-1"),
                albums["items"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
            assertEquals(2, albums["total"]!!.jsonPrimitive.int)
            assertEquals(generation, albums["generation"]!!.jsonPrimitive.content)
            val paged = obj(get(server, "albums?sort=name&fields=id&offset=1&limit=1", token))
            assertEquals(listOf("album-1"), paged["items"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
            val artists = obj(get(server, "artists?sort=name&fields=id&offset=0&limit=500", token))
            assertEquals(listOf("artist-1"), artists["items"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
            assertEquals(generation, artists["generation"]!!.jsonPrimitive.content)

            fun letters(type: String) = obj(get(server, "letters?type=$type", token))["letters"]!!.jsonArray.map {
                val o = it.jsonObject
                Triple(o["letter"]!!.jsonPrimitive.content, o["count"]!!.jsonPrimitive.int, o["offset"]!!.jsonPrimitive.int)
            }
            assertEquals(listOf(Triple("C", 2, 0)), letters("album"))
            assertEquals(listOf(Triple("S", 1, 0)), letters("artist"))
        }
    }

    // ---- artist page, search, covers ----

    private fun bytes(server: FakeSegnoServer, path: String, token: String?): Triple<Int, ByteArray, String?> =
        http.newCall(Request.Builder().url(server.baseUrl + "api/v1/" + path)
            .apply { if (token != null) header("Authorization", "Bearer $token") }.build()).execute()
            .use { Triple(it.code, it.body?.bytes() ?: ByteArray(0), it.header("Content-Type")) }

    private fun itemIds(answer: JsonObject, type: String) =
        answer[type]!!.jsonObject["items"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }

    @Test(timeout = 10_000) fun theArtistAnswersWithItsAlbumsInDiscographyOrder() {
        FakeSegnoServer().use { server ->
            val token = signIn(server)
            assertEquals(401, get(server, "artists/artist-1?include=albums", token = null).status)
            val answer = obj(get(server, "artists/artist-1?include=albums", token))
            assertEquals("artist-1", answer["artist"]!!.jsonObject["id"]!!.jsonPrimitive.content)
            val albums = answer["albums"]!!.jsonArray.map { it.jsonObject }
            // §5.2: own albums by release date, then sortName; both are 2026-01, so Colour Study before Continuous Signal.
            assertEquals(listOf("album-2", "album-1"), albums.map { it["id"]!!.jsonPrimitive.content })
            assertTrue(albums.all { !it["appearsOn"]!!.jsonPrimitive.boolean })
            assertTrue(albums.all { it["sortKey"] != null && it["cover"]!!.jsonObject["id"] != null })
            assertEquals(404, get(server, "artists/artist-missing?include=albums", token).status)
        }
    }

    @Test(timeout = 10_000) fun searchMatchesWordPrefixesOfNamesArtistsAndAlbums() {
        FakeSegnoServer().use { server ->
            val token = signIn(server)
            assertEquals(401, get(server, "search?q=colour", token = null).status)
            val colour = obj(get(server, "search?q=colour&types=album,artist,song", token))
            assertEquals(listOf("album-2"), itemIds(colour, "albums"))
            assertEquals(listOf("track-3"), itemIds(colour, "songs"))
            assertEquals(emptyList<String>(), itemIds(colour, "artists"))
            assertEquals(1, colour["albums"]!!.jsonObject["total"]!!.jsonPrimitive.int)
            val signal = obj(get(server, "search?q=sig&types=album,artist,song", token))
            assertEquals(listOf("album-1"), itemIds(signal, "albums"))
            assertEquals(setOf("track-1", "track-2"), itemIds(signal, "songs").toSet())
            val artist = obj(get(server, "search?q=synthetic%20art&types=artist", token))
            assertEquals(listOf("artist-1"), itemIds(artist, "artists"))
            assertEquals("every query word must match", emptyList<String>(),
                itemIds(obj(get(server, "search?q=colour%20signal&types=album", token)), "albums"))
            assertEquals("empty q", 400, get(server, "search?q=", token).status)
        }
    }

    @Test(timeout = 10_000) fun coversAnswerTheSyntheticImageByCoverIdAndContractSize() {
        FakeSegnoServer().use { server ->
            val token = signIn(server)
            assertEquals(401, bytes(server, "covers/cv_album-1?size=472", token = null).first)
            val (status, body, type) = bytes(server, "covers/cv_album-1?size=472", token)
            assertEquals(200, status)
            assertEquals("image/jpeg", type?.substringBefore(";"))
            assertTrue(body.contentEquals(SyntheticLibrary.albums.first { it.id == "album-1" }.coverBytes()))
            assertEquals("§6.5: other sizes are 400", 400, bytes(server, "covers/cv_album-1?size=300", token).first)
            assertEquals(404, bytes(server, "covers/cv_missing?size=472", token).first)
        }
    }

    /** The fake offers the new Segno set (192/472/1440) and can be switched to today's set; both are answered. */
    @Test(timeout = 10_000) fun coversOfferTheNewSetAndCanSwitchToTodaysSet() {
        FakeSegnoServer().use { server ->
            val token = signIn(server)
            assertEquals(listOf(192, 472, 1440), server.segnoMedia.coverSizes)
            assertEquals(listOf(192, 472, 1440), FakeSegnoMedia.NEW_COVER_SIZES)
            assertEquals(200, bytes(server, "covers/cv_album-1?size=192", token).first)
            assertEquals("not in the new set", 400, bytes(server, "covers/cv_album-1?size=288", token).first)
            server.segnoMedia.coverSizes = FakeSegnoMedia.OLD_COVER_SIZES
            assertEquals(listOf(64, 128, 288, 472, 1024, 1440), FakeSegnoMedia.OLD_COVER_SIZES)
            assertEquals(200, bytes(server, "covers/cv_album-1?size=288", token).first)
            assertEquals("not in today's set", 400, bytes(server, "covers/cv_album-1?size=192", token).first)
        }
    }

    /** The fake's write answers (§5.5, §5.3, §2.8), so the rating and playlist device tests run against it. */
    @Test(timeout = 10_000) fun writesAnswerAsSegnoAndReachTheFeed() = runBlocking {
        FakeSegnoServer().use { server ->
            val anonymous = SegnoClient(server.baseUrl, null, http)
            val client = SegnoClient(server.baseUrl, anonymous.login("synthetic", "synthetic-password", device).token, http)
            assertTrue("ratings" in client.server().features && "playlistEdit" in client.server().features)
            val head = obj(get(server, "library/changes?cursor=h1&limit=500", signIn(server)))["cursor"]!!.jsonPrimitive.content
            assertEquals(4, client.rateAlbum("album-1", 4))
            assertEquals(listOf(FakeSegnoServer.Rating("album-1", 4)), server.ratings)
            val created = client.createPlaylist("Evening", listOf("track-1", "track-2"), "key-1")
            assertEquals("a replay answers the same playlist", created, client.createPlaylist("Evening", listOf("track-1", "track-2"), "key-1"))
            assertEquals(1, server.createdPlaylists.size)
            val id = created["id"]!!.jsonPrimitive.content
            val appended = client.appendToPlaylist(id, listOf("track-3"), "key-2")
            assertEquals(2L, appended["version"]!!.jsonPrimitive.content.toLong())
            assertEquals("a replay adds nothing", appended, client.appendToPlaylist(id, listOf("track-3"), "key-2"))
            assertEquals("Night", client.renamePlaylist(id, "Night", version = 2)["name"]!!.jsonPrimitive.content)
            try {
                client.renamePlaylist(id, "Again", version = 2)
                fail("a used If-Match is a conflict")
            } catch (e: SegnoError.Problem) {
                assertEquals(409, e.status)
                assertEquals(device.id, e.current!!["updatedBy"]!!.jsonObject["deviceId"]!!.jsonPrimitive.content)
                assertEquals("3", e.current!!["version"]!!.jsonPrimitive.content)
            }
            server.foreignPlaylistChange = true
            try {
                client.deletePlaylist(id, version = 3)
                fail("someone else changed it first")
            } catch (e: SegnoError.Problem) {
                assertEquals(FakeSegnoApi.OTHER_DEVICE, e.current!!["updatedBy"]!!.jsonObject["deviceId"]!!.jsonPrimitive.content)
            }
            client.deletePlaylist(id, version = 4)
            val changes = obj(get(server, "library/changes?cursor=$head&limit=500", signIn(server)))["changes"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf("userdata", "playlist", "playlist", "playlist", "playlist", "playlist"), changes.map { it["type"]!!.jsonPrimitive.content })
            assertEquals("delete", changes.last()["op"]!!.jsonPrimitive.content)
        }
    }

    private fun ids(upserts: List<Pair<String, JsonObject>>, type: String) =
        upserts.filter { it.first == type }.map { it.second["id"]!!.jsonPrimitive.content }.toSet()
}

package io.github.segno_app.core.segno

import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.album
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.artist
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.json
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.playlist
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.song
import io.github.segno_app.core.model.AlbumProgress
import io.github.segno_app.core.model.AlbumResume
import io.github.segno_app.core.model.CreditPiece
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SegnoClient's online reads: §5.6 search, §5.2 `artists/{id}?include=albums`, §6.5 covers. Synthetic values only. */
class SegnoReadClientTest {
    private val fake = FakeSegnoFeed()
    private val client = fake.client()

    @After fun stop() = fake.close()

    /** The §4.5 object of a [FakeSegnoFeed] upsert. */
    private fun data(upsert: String) = Json.parseToJsonElement(upsert).jsonObject["data"].toString()

    private fun requests(path: String) = fake.requests.filter { it.requestUrl?.encodedPath == path }

    @Test(timeout = 10_000) fun searchAsksTheServerForAlbumsArtistsAndSongsWithTheirLimits() = runBlocking {
        fake.routes["/api/v1/search"] = {
            json("""{"albums":{"items":[${data(album("al_1", name = "Radio Days", artists = listOf("ar_1", "ar_2")))},
                                        ${data(album("al_2", name = "Radio Silence", coverId = null))}],"total":2},
                     "artists":{"items":[${data(artist("ar_1", name = "Radio Band"))}],"total":1},
                     "songs":{"items":[${data(song("so_1", "al_1", 1, title = "Radio"))}],"total":40}}""")
        }
        val results = client.search("radio d", artistLimit = 16, albumLimit = 24, songLimit = 40)
        val request = requests("/api/v1/search").single()
        val url = request.requestUrl!!
        assertEquals("radio d", url.queryParameter("q"))
        assertEquals(setOf("album", "artist", "song"), url.queryParameter("types")!!.split(",").toSet())
        assertEquals(mapOf("album" to "24", "artist" to "16", "song" to "40"),
            url.queryParameter("limits")!!.split(",").associate { it.substringBefore(":") to it.substringAfter(":") })
        assertEquals("Bearer synthetic-device-token", request.getHeader("Authorization"))

        assertEquals("server order kept", listOf("al_1", "al_2"), results.albums.map { it.id })
        assertEquals("cv_al_1", results.albums[0].artworkId)
        assertNull(results.albums[1].artworkId)
        assertEquals(listOf(CreditPiece("Name ar_1", "ar_1"), CreditPiece(" & "), CreditPiece("Name ar_2", "ar_2")), results.albums[0].credit)
        assertEquals(listOf("ar_1"), results.artists.map { it.id })
        assertEquals("Radio Band", results.artists[0].name)
        assertEquals(listOf("so_1"), results.songs.map { it.id })
        assertEquals("al_1", results.songs[0].albumId)
        assertEquals("cv_al_1", results.songs[0].albumArtworkId)
    }

    @Test(timeout = 10_000) fun artistIncludeAlbumsKeepsTheServerOrderAndAppearsOn() = runBlocking {
        fun withAppearsOn(upsert: String, appearsOn: Boolean) = data(upsert).removeSuffix("}") + ""","appearsOn":$appearsOn}"""
        fake.routes["/api/v1/artists/ar_1"] = {
            json("""{"artist":${data(artist("ar_1", name = "Synthetic Band"))},"albums":[
                ${withAppearsOn(album("al_9", name = "Newest Own"), false)},
                ${withAppearsOn(album("al_2", name = "Older Own"), false)},
                ${withAppearsOn(album("al_5", name = "Guest Spot", artists = listOf("ar_7")), true)}]}""")
        }
        val answer = client.artist("ar_1")
        assertEquals("albums", requests("/api/v1/artists/ar_1").single().requestUrl!!.queryParameter("include"))
        assertEquals("ar_1", answer.artist.id)
        assertEquals("Synthetic Band", answer.artist.name)
        assertEquals(listOf("al_9", "al_2", "al_5"), answer.albums.map { it.album.id })
        assertEquals(listOf(false, false, true), answer.albums.map { it.appearsOn })
        assertEquals("cv_al_9", answer.albums[0].album.artworkId)
    }

    /** BP-CONN-28 §4.5: live answers carry `progress` and the open `resume` point; a value Segno adds later reads as null. */
    @Test(timeout = 10_000) fun liveAlbumsCarryProgressAndTheirResumePoint() = runBlocking {
        fun with(upsert: String, extra: String) = data(upsert).removeSuffix("}") + ""","appearsOn":false,$extra}"""
        fake.routes["/api/v1/artists/ar_1"] = {
            json("""{"artist":${data(artist("ar_1"))},"albums":[
                ${with(album("al_7"), """"progress":"unfinished","resume":{"kind":"album","targetId":"al_7","songId":"so_3","index":2,
                    "positionMs":61000,"songDurationMs":180000,"heardMs":40000,"updatedAt":"2026-12-03T21:04:11.000Z","updatedBy":null}""")},
                ${with(album("al_8"), """"progress":"playing","resume":null""")},
                ${with(album("al_9"), """"progress":"finished"""")},
                ${with(album("al_6"), """"progress":"abandoned"""")},
                ${with(album("al_5"), """"progress":null""")}]}""")
        }
        val albums = client.artist("ar_1").albums.map { it.album }
        assertEquals(listOf(AlbumProgress.UNFINISHED, AlbumProgress.PLAYING, AlbumProgress.FINISHED, null, null), albums.map { it.progress })
        assertEquals(AlbumResume("so_3", 2, 61_000, 180_000), albums[0].resume)
        assertNull(albums[1].resume)
    }

    @Test(timeout = 10_000) fun coverUrlsAreKeyedByCoverIdAndSizeWithoutACredential() {
        val url = client.coverUrl("cv_1", 472, CONTRACT_SIZES)
        assertEquals(fake.baseUrl + "/api/v1/covers/cv_1?size=472", url)
        assertFalse("no credential in the URL", url.contains("synthetic-device-token"))
        assertEquals("the same id and size, the same URL", url, fake.client().coverUrl("cv_1", 472, CONTRACT_SIZES))
        // The server offers 64, 288, 472, 1024, 1440 (§3.6 example): another edge asks the next size up, never more than 1440.
        assertTrue(client.coverUrl("cv_1", 64, CONTRACT_SIZES).endsWith("size=64"))
        assertTrue(client.coverUrl("cv_1", 100, CONTRACT_SIZES).endsWith("size=288"))
        assertTrue(client.coverUrl("cv_1", 300, CONTRACT_SIZES).endsWith("size=472"))
        assertTrue(client.coverUrl("cv_1", 1025, CONTRACT_SIZES).endsWith("size=1440"))
        assertTrue(client.coverUrl("cv_1", 3000, CONTRACT_SIZES).endsWith("size=1440"))
    }

    @Test(timeout = 10_000) fun aCoverIsFetchedWithTheTokenInTheHeaderOnly() = runBlocking {
        val bytes = byteArrayOf(-1, -40, -1, -32, 1, 2, 3)
        fake.routes["/api/v1/covers/cv_1"] = {
            MockResponse().setHeader("Content-Type", "image/jpeg").setBody(Buffer().write(bytes))
        }
        assertArrayEquals(bytes, client.cover("cv_1", 288, CONTRACT_SIZES))
        val request = requests("/api/v1/covers/cv_1").single()
        assertEquals("288", request.requestUrl!!.queryParameter("size"))
        assertEquals("Bearer synthetic-device-token", request.getHeader("Authorization"))
        assertFalse(request.requestUrl.toString().contains("synthetic-device-token"))
    }

    @Test(timeout = 10_000) fun searchIgnoresPlaylistsTheServerSendsAnyway() = runBlocking {
        fake.routes["/api/v1/search"] = {
            json("""{"albums":{"items":[],"total":0},"artists":{"items":[],"total":0},"songs":{"items":[],"total":0},
                     "playlists":{"items":[${data(playlist("pl_1", listOf("so_1")))}],"total":1},"futureType":{"items":[]}}""")
        }
        val results = client.search("mix", artistLimit = 1, albumLimit = 1, songLimit = 1)
        assertTrue(results.albums.isEmpty() && results.artists.isEmpty() && results.songs.isEmpty())
    }

    private companion object {
        /** The `covers.sizes` of the §3.6 example (the old hard-coded list). */
        val CONTRACT_SIZES = listOf(64, 288, 472, 1024, 1440)
    }
}

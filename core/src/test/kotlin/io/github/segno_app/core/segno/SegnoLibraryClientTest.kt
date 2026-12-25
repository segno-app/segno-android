package io.github.segno_app.core.segno

import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.RESET
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.album
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.delete
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.json
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.notModified
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.page
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.problem
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.userdata
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The library calls of SegnoClient (§5.1, §2.6–2.7) against contract-shaped JSON. */
class SegnoLibraryClientTest {
    private val fake = FakeSegnoFeed()
    private val client = fake.client()

    @After fun stop() = fake.close()

    @Test(timeout = 10_000) fun aFeedPageDecodesWithUnknownMembersOpsAndTypes() = runBlocking {
        fake.pages[""] = {
            json("""{"phase":"snapshot","futureTopLevel":{"a":1},"changes":[
                ${album("al_1")},
                ${delete("song", "so_99")},
                ${userdata("album:al_1", 4, 12)},
                {"op":"merge","type":"album","id":"al_2","data":{}},
                {"op":"upsert","type":"genre","id":"ge_1","data":{"name":"Jazz"}},
                $RESET
            ],"cursor":"c_1","hasMore":true}""", etag = "\"c_1\"")
        }
        val answer = client.changes(cursor = null, limit = 500) as FeedAnswer.Page
        val page = answer.page
        assertEquals("snapshot", page.phase)
        assertEquals("c_1", page.cursor)
        assertTrue(page.hasMore)
        assertEquals("\"c_1\"", answer.etag)
        assertEquals(listOf("upsert", "delete", "upsert", "merge", "upsert", "reset"), page.changes.map { it.op })
        assertEquals(listOf("album", "song", "userdata", "album", "genre", null), page.changes.map { it.type })
        assertEquals("al_1", page.changes[0].data!!["id"]!!.jsonPrimitive.content)
        assertNull(page.changes[1].data)
        assertEquals("4", page.changes[2].data!!["rating"]!!.jsonPrimitive.content)
        assertNull(page.changes[5].id)
        val request = fake.feedRequests().single()
        assertNull("no cursor parameter on the first call", request.requestUrl!!.queryParameter("cursor"))
        assertEquals("500", request.requestUrl!!.queryParameter("limit"))
        assertEquals("Bearer synthetic-device-token", request.getHeader("Authorization"))
    }

    @Test(timeout = 10_000) fun theCursorAndIfNoneMatchGoOutAnd304IsNotModified() = runBlocking {
        fake.pages["c_7"] = { notModified("\"c_7\"") }
        assertEquals(FeedAnswer.NotModified, client.changes(cursor = "c_7", limit = 100, ifNoneMatch = "\"c_7\""))
        val request = fake.feedRequests().single()
        assertEquals("c_7", request.requestUrl!!.queryParameter("cursor"))
        assertEquals("100", request.requestUrl!!.queryParameter("limit"))
        assertEquals("\"c_7\"", request.getHeader("If-None-Match"))
    }

    @Test(timeout = 10_000) fun noIfNoneMatchWithoutAnEtag() = runBlocking {
        fake.pages["c_1"] = { page("changes", "c_1", false) }
        val answer = client.changes(cursor = "c_1", limit = 500) as FeedAnswer.Page
        assertFalse(answer.page.hasMore)
        assertEquals(emptyList<FeedChange>(), answer.page.changes)
        assertNull(fake.feedRequests().single().getHeader("If-None-Match"))
    }

    @Test(timeout = 10_000) fun gone410IsCursorExpired() = runBlocking {
        fake.pages["c_old"] = { problem(410, "cursor_expired") }
        try {
            client.changes(cursor = "c_old", limit = 500)
            fail("expected 410")
        } catch (error: SegnoError.Problem) {
            assertEquals(410, error.status)
            assertEquals(SegnoError.CURSOR_EXPIRED, error.code)
        }
    }

    @Test(timeout = 10_000) fun libraryDecodesGenerationAndCounts() = runBlocking {
        fake.generation = "g_42"
        fake.counts = """{"artists":1,"albums":2,"songs":3,"playlists":4}"""
        val info = client.library()
        assertEquals("g_42", info.generation)
        assertEquals(LibraryInfo.Counts(1, 2, 3, 4), info.counts)
        assertEquals("GET /api/v1/library", fake.log.single())
    }
}

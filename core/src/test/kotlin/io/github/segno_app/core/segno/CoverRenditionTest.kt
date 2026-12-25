package io.github.segno_app.core.segno

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ADR-015 §6: a cover request asks for the smallest size in `GET /server` `covers.sizes`
 * (§3.6) that is at least the wanted one, else the largest offered, else `size=original` when the server offers no
 * renditions. The sizes come with the media features. Synthetic ids only.
 */
class CoverRenditionTest {
    private val fake = FakeSegnoFeed()
    @After fun close() = fake.close()

    /** The app's own sizes (`CoverStore.SIZES`) and two in between. */
    private val wanted = listOf(64, 100, 288, 472, 600, 1024, 1440, 2000)

    @Test fun theContractSizesAskTheNextOneUp() {
        val offered = listOf(64, 288, 472, 1024, 1440)
        assertEquals(listOf("64", "288", "288", "472", "1024", "1024", "1440", "1440"), wanted.map { CoverRendition.size(it, offered) })
    }

    @Test fun fewerSizesAskTheNextOneUpOrTheLargest() {
        val offered = listOf(472, 1440)
        assertEquals(listOf("472", "472", "472", "472", "1440", "1440", "1440", "1440"), wanted.map { CoverRendition.size(it, offered) })
    }

    @Test fun anUnorderedListIsReadBySize() {
        assertEquals("472", CoverRendition.size(300, listOf(1440, 472, 64)))
    }

    @Test fun noRenditionsAskTheOriginal() {
        assertEquals(wanted.map { "original" }, wanted.map { CoverRendition.size(it, emptyList()) })
    }

    @Test fun theUrlCarriesTheChosenSizeAndNoCredential() {
        val client = fake.client()
        val url = client.coverUrl("cv_1", 288, listOf(472, 1440)).toHttpUrl()
        assertEquals("/api/v1/covers/cv_1", url.encodedPath)
        assertEquals("472", url.queryParameter("size"))
        assertEquals("original", client.coverUrl("cv_1", 288, emptyList()).toHttpUrl().queryParameter("size"))
        assertFalse(client.coverUrl("cv_1", 288, emptyList()).contains("synthetic-device-token"))
    }

    @Test fun theFetchAsksTheServersSize() = runBlocking {
        val image = byteArrayOf(1, 2, 3)
        fake.routes["/api/v1/covers/cv_1"] = { MockResponse().setHeader("Content-Type", "image/jpeg").setBody(okio.Buffer().write(image)) }
        assertArrayEquals(image, fake.client().cover("cv_1", 1024, listOf(64, 1440)))
        assertArrayEquals(image, fake.client().cover("cv_1", 64, emptyList()))
        val sizes = fake.requests.filter { it.requestUrl?.encodedPath == "/api/v1/covers/cv_1" }.map { it.requestUrl?.queryParameter("size") }
        assertEquals(listOf("1440", "original"), sizes)
    }

    /** Today's Segno set. Small wants 192 and gets the next one up, 288. */
    @Test fun theClassesPickFromTodaysSegnoSizes() {
        val offered = listOf(64, 128, 288, 472, 1024, 1440)
        assertEquals(listOf("288", "472", "1440"), CoverClass.entries.map { it.rendition(offered) })
    }

    /** The new Segno set (192/472/1440): each class gets its own size. */
    @Test fun theClassesPickFromTheNewSegnoSizes() {
        val offered = listOf(192, 472, 1440)
        assertEquals(listOf("192", "472", "1440"), CoverClass.entries.map { it.rendition(offered) })
        assertEquals(listOf(192, 472, 1440), CoverClass.entries.map { it.wanted })
        assertEquals("no renditions: the original", "original", CoverClass.SMALL.rendition(emptyList()))
    }

    /** WebP only (`image/jpeg` dropped); the decoder takes whatever comes. */
    @Test fun theFetchAcceptsWebpOnly() = runBlocking {
        fake.routes["/api/v1/covers/cv_1"] = { MockResponse().setHeader("Content-Type", "image/webp").setBody(okio.Buffer().write(byteArrayOf(1))) }
        fake.client().cover("cv_1", 472, listOf(192, 472, 1440))
        val request = fake.requests.single { it.requestUrl?.encodedPath == "/api/v1/covers/cv_1" }
        assertEquals("image/webp", request.getHeader("Accept"))
    }

    /** §3.6: the sizes come from `GET /server` with the other media features. */
    @Test fun theMediaFeaturesCarryTheServersSizes() = runBlocking {
        fake.routes["/api/v1/server"] = { FakeSegnoFeed.json("""{"id":"5e9c0a1b-2d3f-4e5a-8b6c-7d8e9f0a1b2c","name":"Synthetic",
            "apiVersions":[1],"features":{"covers":1,"transcode":1},"transcode":{"formats":["opus"]},
            "covers":{"sizes":[472,1440],"formats":["image/jpeg","image/webp"]}}""") }
        val media = MediaFeatures.of(fake.client().server())
        assertEquals(listOf(472, 1440), media.coverSizes)
        fake.routes["/api/v1/server"] = { FakeSegnoFeed.json("""{"id":"5e9c0a1b-2d3f-4e5a-8b6c-7d8e9f0a1b2c","name":"Synthetic",
            "apiVersions":[1],"features":{"covers":1}}""") }
        assertEquals("no covers block: no renditions", emptyList<Int>(), MediaFeatures.of(fake.client().server()).coverSizes)
    }
}

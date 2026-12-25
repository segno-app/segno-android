package io.github.segno_app.core.segno

import io.github.segno_app.core.cache.WaveformStore
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.json
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.problem
import java.nio.ByteBuffer
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * §6.6: `POST /batch/waveforms` `{songIds}` → `{items: {id: {etag, data}}, pending, missing}`. A good
 * blob comes back byte for byte (it is the stored format); a blob that fails [WaveformStore.decode] counts as missing.
 * Synthetic ids and bars.
 */
class SegnoWaveformsClientTest {
    private val fake = FakeSegnoFeed()
    private val client = fake.client()

    @After fun stop() = fake.close()

    private val good = WaveformStore.encode(List(200) { it / 199f })
    private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
    private fun blob(version: Int = 2, bars: Int = 200, value: (Int) -> Float = { 0.5f }): ByteArray =
        ByteBuffer.allocate(8 + bars * 4).apply { putInt(version); putInt(bars); repeat(bars) { putFloat(value(it)) } }.array()
    private fun item(bytes: ByteArray) = """{"etag":"\"w1\"","data":"${b64(bytes)}"}"""

    private fun route(body: String) {
        fake.routes["/api/v1/batch/waveforms"] = { json(body) }
    }

    @Test(timeout = 10_000) fun theRequestIsAPostOfTheSongIds() = runBlocking {
        route("""{"items":{},"pending":[],"missing":[]}""")
        client.waveforms(listOf("so_1", "so_2"))
        val request = fake.requests.single { it.requestUrl!!.encodedPath == "/api/v1/batch/waveforms" }
        assertEquals("POST", request.method)
        assertEquals("Bearer synthetic-device-token", request.getHeader("Authorization"))
        val sent = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals(listOf("so_1", "so_2"), sent["songIds"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test(timeout = 10_000) fun aGoodItemIsTheBlobByteForByteWithPendingAndMissing() = runBlocking {
        route("""{"items":{"so_1":${item(good)}},"pending":["so_2"],"missing":["so_3"]}""")
        val batch = client.waveforms(listOf("so_1", "so_2", "so_3"))
        assertEquals(setOf("so_1"), batch.items.keys)
        assertArrayEquals(good, batch.items.getValue("so_1"))
        assertEquals(listOf("so_2"), batch.pending)
        assertEquals(setOf("so_3"), batch.missing.toSet())
    }

    @Test(timeout = 10_000) fun aBadBlobCountsAsMissing() = runBlocking {
        val short = good.copyOf(807)
        val outOfRange = blob { if (it == 17) 1.5f else 0.5f }
        val negative = blob { if (it == 3) -0.25f else 0.5f }
        val nan = blob { if (it == 199) Float.NaN else 0.5f }
        val oldVersion = blob(version = 1)
        val otherCount = blob(bars = 100)
        route("""{"items":{"so_ok":${item(good)},"so_short":${item(short)},"so_range":${item(outOfRange)},
            "so_neg":${item(negative)},"so_nan":${item(nan)},"so_v1":${item(oldVersion)},"so_100":${item(otherCount)},
            "so_b64":{"etag":"\"w1\"","data":"not base64!"}},"pending":[],"missing":["so_gone"]}""")
        val batch = client.waveforms(listOf("so_ok", "so_short", "so_range", "so_neg", "so_nan", "so_v1", "so_100", "so_b64", "so_gone"))
        assertEquals(setOf("so_ok"), batch.items.keys)
        assertEquals(setOf("so_short", "so_range", "so_neg", "so_nan", "so_v1", "so_100", "so_b64", "so_gone"), batch.missing.toSet())
        assertTrue(batch.pending.isEmpty())
    }

    @Test(timeout = 10_000) fun aStoredItemReadsBackAsTheSameBytes() = runBlocking {
        // "items are stored as is": decoding and re-encoding the server's blob gives the server's bytes.
        val bars = List(200) { ((it * 37) % 200) / 200f }
        val sent = WaveformStore.encode(bars)
        route("""{"items":{"so_1":${item(sent)}},"pending":[],"missing":[]}""")
        val got = client.waveforms(listOf("so_1")).items.getValue("so_1")
        assertArrayEquals(sent, WaveformStore.encode(WaveformStore.decode(got)!!))
    }

    @Test(timeout = 10_000) fun a401IsTheSessionsUnauthorizedProblem() = runBlocking {
        fake.routes["/api/v1/batch/waveforms"] = { problem(401, "unauthorized") }
        try {
            client.waveforms(listOf("so_1"))
            fail("a 401 throws")
        } catch (e: SegnoError.Problem) {
            assertEquals(401, e.status)
            assertEquals(SegnoError.UNAUTHORIZED, e.code)
        }
    }
}

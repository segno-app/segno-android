package io.github.segno_app.core.testing

import io.github.segno_app.core.connect.ConnectEvent
import io.github.segno_app.core.connect.ConnectFrames
import io.github.segno_app.core.connect.LiveCommands
import io.github.segno_app.core.connect.Outcome
import io.github.segno_app.core.connect.connectTransport
import io.github.segno_app.core.segno.DeviceInfo
import io.github.segno_app.core.segno.SegnoClient
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F3: the fake's Segno Connect (`api-v1.md` §7.9.3–§7.9.8, §10.1), read through the app's own [SegnoClient],
 * [LiveCommands] and [ConnectFrames], so the device tests on [FakeSegnoServer] get answers the app understands.
 * `queues` is not listed (the default), as for those tests. Synthetic data only.
 */
class FakeSegnoLiveTest {
    private val http = OkHttpClient()
    private val device = DeviceInfo(id = "6f1e2d3c-4b5a-4968-8776-a5b4c3d2e1f0")

    private fun client(server: FakeSegnoServer, as_: DeviceInfo = device): SegnoClient = runBlocking {
        val token = SegnoClient(server.baseUrl, null, http).login("synthetic", "synthetic-password", as_).token
        SegnoClient(server.baseUrl, token, http)
    }

    /** A second synthetic device of the same account. */
    private val mac = DeviceInfo(id = "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d")

    /** [client]'s events socket: what it receives, in order. */
    private class Events(client: SegnoClient) {
        val events = LinkedBlockingQueue<ConnectEvent>()
        val failed = LinkedBlockingQueue<Throwable>()
        val socket: WebSocket = client.events(null, 25_000, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) { events += ConnectFrames.parse(text).second }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { failed += t }
        })
        fun next(): ConnectEvent = checkNotNull(events.poll(5, TimeUnit.SECONDS)) { "no event" }
        fun <T : ConnectEvent> await(type: Class<T>, check: (T) -> Boolean = { true }): T {
            while (true) { val e = next(); if (type.isInstance(e) && check(type.cast(e))) return type.cast(e) }
        }
        fun command(action: String) = await(ConnectEvent.Command::class.java) { it.command.action == action }.command
    }

    @Test(timeout = 20_000) fun loadPlaysHereAndTheHolderReadsItsQueueAndWritesPlayback() {
        FakeSegnoServer().use { server ->
            server.segnoMedia.generatedSongs = listOf(FakeSegnoMedia.GeneratedSong("gen-song-1", "album-1", 10))
            val client = client(server)
            val live = LiveCommands(client.connectTransport())
            runBlocking {
                assertNull("nothing live yet", live.live()!!.queue)
                val loaded = live.loadSongs(listOf("track-1", "gen-song-1"), index = 1) as Outcome.PlayHere
                assertEquals(listOf("track-1", "gen-song-1"), loaded.queue.items)
                assertEquals(1, loaded.queue.currentIndex)
                assertEquals("gen-song-1", loaded.queue.now?.songId)
                assertEquals(30_000L, loaded.lease.renewMs)
                val leaseId = loaded.lease.leaseId!!

                val view = live.live()!!
                assertEquals(loaded.queue.id, view.liveQueueId)
                assertEquals("the holder sees its lease", leaseId, view.queue?.lease?.leaseId)
                assertEquals(device.id, view.queue?.lease?.deviceId)

                // The holder's start read (§7.2 include=songs) answers without `queues` listed, with the songs' files.
                val read = client.queue(loaded.queue.id)
                assertEquals(setOf("track-1", "gen-song-1"), read.songs.keys)
                assertEquals("flac", read.songs.getValue("gen-song-1").suffix)
                val write = client.connectPlayback(loaded.queue.id, buildJsonObject { put("kind", "state"); put("state", "playing") },
                    leaseId, read.queue.version, null, null)
                assertEquals(200, write.status)
                assertEquals("playing", live.live()!!.lastPlayer?.state)

                assertEquals("the playing holder's own Play keeps its lease", leaseId, (live.play() as Outcome.PlayHere).lease.leaseId)
                val mismatch = live.jump(0, "track-9") as Outcome.Failed
                assertEquals(409 to "index_mismatch", mismatch.status to mismatch.code)
                assertEquals(loaded.queue.id, mismatch.current?.id)

                val cleared = live.newQueue() as Outcome.Applied
                assertEquals(emptyList<String>(), cleared.queue?.items)
                assertEquals("empty_queue", (live.play() as Outcome.Failed).code)
                assertEquals("empty_queue", (live.loadSongs(listOf("unknown-song")) as Outcome.Failed).code)
                val back = live.switch(loaded.queue.id) as Outcome.PlayHere
                assertNotEquals("new took the lease away", leaseId, back.lease.leaseId)
                assertEquals(loaded.queue.id, live.live()!!.liveQueueId)
            }
        }
    }

    @Test(timeout = 20_000) fun eventsSendHelloTheLiveViewAndCommandsForTheHolder() {
        FakeSegnoServer().use { server ->
            val client = client(server)
            val live = LiveCommands(client.connectTransport())
            val events = LinkedBlockingQueue<ConnectEvent>()
            val failed = LinkedBlockingQueue<Throwable>()
            val socket = client.events(null, 25_000, object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) { events += ConnectFrames.parse(text).second }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { failed += t }
            })
            fun next(): ConnectEvent = checkNotNull(events.poll(5, TimeUnit.SECONDS)) { "no event" }
            fun <T : ConnectEvent> await(type: Class<T>, check: (T) -> Boolean = { true }): T {
                while (true) { val e = next(); if (type.isInstance(e) && check(type.cast(e))) return type.cast(e) }
            }
            assertTrue(next() is ConnectEvent.Hello)
            val first = next() as ConnectEvent.Live
            assertNull(first.snapshot.queue)
            assertNotNull(first.serverTimeMs)
            runBlocking {
                val loaded = live.loadSongs(listOf("track-1", "track-2")) as Outcome.PlayHere
                val view = await(ConnectEvent.Live::class.java) { it.snapshot.queue?.lease != null }.snapshot
                assertEquals(device.id, view.queue?.lease?.deviceId)
                assertNull("live.updated shows nobody's lease id", view.queue?.lease?.leaseId)
                assertTrue(view.devices.single { it.deviceId == device.id }.online)

                // The holder is online: a pause goes to it (§7.9.5), new takes its lease (stop new_queue).
                assertTrue(live.pause() is Outcome.Sent)
                assertEquals(loaded.queue.id, await(ConnectEvent.Command::class.java).command.also { assertEquals("pause", it.action) }.queueId)
                live.newQueue()
                val stop = await(ConnectEvent.Command::class.java).command
                assertEquals("stop" to "new_queue", stop.action to stop.reason)
                assertEquals(loaded.lease.leaseId, stop.leaseId)
            }
            server.goOffline()
            assertNotNull("an outage breaks the socket", failed.poll(5, TimeUnit.SECONDS))
            socket.cancel()
        }
    }

    @Test(timeout = 20_000) fun aStationStartsWithTwoAlbumsSkipsDislikesAndTakesEdits() {
        FakeSegnoServer().use { server ->
            server.segnoMedia.stationOnlyAlbums = listOf(SyntheticLibrary.stationOnlyAlbum)
            server.segnoMedia.stationAlbums = listOf("album-1", "album-2", "album-3")
            val live = LiveCommands(client(server).connectTransport())
            fun calls() = server.segnoMedia.stationRequests.filter { it.station == "calm" }
            runBlocking {
                val started = live.loadStation("calm") as Outcome.PlayHere
                assertEquals("calm", started.queue.station)
                assertEquals("Calm", started.queue.name)
                assertEquals(listOf("track-1", "track-2", "track-3"), started.queue.items)
                assertEquals(listOf(emptyList(), listOf("album-1")), calls().map { it.exclude.orEmpty() })

                // Skip album (no holder online: Segno writes it): album-1 goes, album-2 from 0:00, a pick with `skipped`.
                val skipped = live.skipAlbum() as Outcome.Applied
                assertEquals(listOf("track-3", "track-4"), skipped.queue?.items)
                assertEquals(0, skipped.queue?.currentIndex)
                assertEquals("album-1", calls().last().skipped)
                // Dislike: recorded, album-2 goes, album-3 is current, a pick without `skipped` (nothing left: none added).
                val disliked = live.dislike() as Outcome.Applied
                assertEquals(listOf("track-4"), disliked.queue?.items)
                assertEquals(setOf("album-2"), server.segnoMedia.dislikes["calm"])
                assertNull(calls().last().skipped)
                assertEquals(4, calls().size)
                // BP-CONN-40: a DJ queue takes edits like any other.
                assertEquals(listOf("track-4", "track-1"), (live.append(listOf("track-1")) as Outcome.Applied).queue?.items)
            }
        }
    }

    /** BP-CONN-34: every DJ keeps its own queue; `load {stationId}` continues it, a finished one starts fresh in it. */
    @Test(timeout = 20_000) fun everyDjKeepsItsPlace() {
        FakeSegnoServer().use { server ->
            server.segnoMedia.stationAlbums = listOf("album-1", "album-2", "album-3")
            val client = client(server)
            val live = LiveCommands(client.connectTransport())
            runBlocking {
                val liked = live.loadStation("liked") as Outcome.PlayHere
                val write = client.connectPlayback(liked.queue.id, buildJsonObject { put("kind", "track"); put("cause", "jump"); put("currentIndex", 1)
                    put("songId", liked.queue.items!![1]); put("positionMs", 0); put("state", "playing") }, liked.lease.leaseId!!, liked.queue.version, null, null)
                assertEquals(200, write.status)
                val calm = live.loadStation("calm") as Outcome.PlayHere
                assertNotEquals("another DJ: its own queue", liked.queue.id, calm.queue.id)
                val back = live.loadStation("liked") as Outcome.PlayHere
                assertEquals("the same DJ queue", liked.queue.id, back.queue.id)
                assertEquals("at its place", 1, back.queue.currentIndex)
                val end = client.connectPlayback(back.queue.id, buildJsonObject { put("kind", "state"); put("state", "stopped")
                    put("finished", true); put("release", true) }, back.lease.leaseId!!, back.queue.version, null, null)
                assertEquals(200, end.status)
                server.segnoMedia.stationServed.clear() // the small pool is used up: a new round of picks
                val fresh = live.loadStation("liked") as Outcome.PlayHere
                assertEquals("a finished DJ starts fresh in the same queue", liked.queue.id, fresh.queue.id)
                assertEquals(0, fresh.queue.currentIndex)
                assertTrue(server.segnoQueues.queue(liked.queue.id)!!.finished.not())
            }
        }
    }

    @Test(timeout = 20_000) fun theHoldersMoveIntoTheLastAlbumRefillsAndPrunes() {
        FakeSegnoServer().use { server ->
            server.segnoMedia.stationOnlyAlbums = listOf(SyntheticLibrary.stationOnlyAlbum)
            server.segnoMedia.stationAlbums = listOf("album-1", "album-2", "album-3")
            val client = client(server)
            val started = runBlocking { LiveCommands(client.connectTransport()).loadStation("liked") } as Outcome.PlayHere
            val write = runBlocking {
                client.connectPlayback(started.queue.id, buildJsonObject { put("kind", "track"); put("cause", "jump"); put("currentIndex", 2); put("songId", "track-3")
                    put("positionMs", 0); put("state", "playing") }, started.lease.leaseId!!, started.queue.version, null, null)
            }
            assertEquals(200, write.status)
            val q = server.segnoQueues.queue(started.queue.id)!!
            assertEquals(listOf("track-3", "track-4"), q.items)
            assertEquals(0, q.currentIndex)
            // §7.9.5: `exclude` = the queue's albums as the move found them; album-1 is pruned after the pick.
            assertEquals(listOf("album-1", "album-2"), server.segnoMedia.stationRequests.last().exclude)
        }
    }

    @Test(timeout = 20_000) fun editsKeepTheCurrentSongAndCheckTheirGuards() {
        FakeSegnoServer().use { server ->
            val live = LiveCommands(client(server).connectTransport())
            runBlocking {
                live.loadSongs(listOf("track-1", "track-2", "track-3"), index = 1)
                fun Outcome.items() = (this as Outcome.Applied).queue!!.let { it.items to it.currentIndex }
                assertEquals(listOf("track-1", "track-2", "track-3", "track-1") to 1, live.append(listOf("track-1")).items())
                assertEquals(listOf("track-1", "track-2", "track-3", "track-3", "track-1") to 1, live.playNext(listOf("track-3")).items())
                assertEquals(listOf("track-2", "track-3", "track-3", "track-1") to 0, live.remove(listOf(0), listOf("track-1")).items())
                assertEquals("index_mismatch", (live.remove(listOf(0), listOf("track-3")) as Outcome.Failed).code)
                assertEquals(listOf("track-3", "track-3", "track-2", "track-1") to 2, live.move(0, 2, "track-2").items())
                assertEquals(listOf("track-3", "track-3", "track-1") to 2, live.remove(listOf(2), listOf("track-2")).items())
                assertEquals(422, (live.append(listOf("unknown-song")) as Outcome.Failed).status)
            }
        }
    }

    /**
     * BP-CONN-24 (§7.9.6): a group move is one change (one version step) that keeps the current song current; a refused
     * one (a stale guard, an `at` out of range) leaves the whole queue as it was, so an album is never half moved.
     */
    @Test(timeout = 20_000) fun aGroupMoveIsOneStepAndARefusedOneMovesNothing() {
        FakeSegnoServer().use { server ->
            val live = LiveCommands(client(server).connectTransport())
            runBlocking {
                val loaded = live.loadSongs(listOf("track-1", "track-2", "track-3", "track-4"), index = 1) as Outcome.PlayHere
                fun queue() = server.segnoQueues.queue(loaded.queue.id)!!
                val before = queue().version
                val moved = live.moveGroup(listOf(0, 1), 2, listOf("track-1", "track-2")) as Outcome.Applied
                assertEquals(listOf("track-3", "track-4", "track-1", "track-2"), moved.queue!!.items)
                assertEquals("the current song moved with its block", 3, moved.queue!!.currentIndex)
                assertEquals("one version step for the album", before + 1, queue().version)
                val after = queue().items to queue().version
                val stale = live.moveGroup(listOf(0, 1), 2, listOf("track-1", "track-2")) as Outcome.Failed
                assertEquals("index_mismatch", stale.code)
                assertEquals("a stale guard moves nothing", after, queue().items to queue().version)
                assertEquals(400, (live.moveGroup(listOf(2, 3), 3, listOf("track-1", "track-2")) as Outcome.Failed).status)
                assertEquals("`at` out of range moves nothing", after, queue().items to queue().version)
            }
        }
    }

    @Test(timeout = 20_000) fun aPlayOnAnotherDeviceStopsTheHolderAndEachDeviceHoldsOneLease() {
        FakeSegnoServer().use { server ->
            val phone = client(server)
            val events = Events(phone)
            assertTrue(events.next() is ConnectEvent.Hello)
            val macLive = LiveCommands(client(server, mac).connectTransport())
            runBlocking {
                val loaded = LiveCommands(phone.connectTransport()).loadSongs(listOf("track-1", "track-2")) as Outcome.PlayHere
                // §7.9.7: the Mac's Play here takes the lease; the phone, online, gets `stop resumed_elsewhere` for its lease.
                assertEquals(device.id, server.segnoQueues.queue(loaded.queue.id)!!.leaseDevice)
                val taken = macLive.play(here = true) as Outcome.PlayHere
                val stop = events.command("stop")
                assertEquals("resumed_elsewhere" to loaded.lease.leaseId, stop.reason to stop.leaseId)
                assertEquals(mac.id, server.segnoQueues.queue(loaded.queue.id)!!.leaseDevice)
                // One lease per device: the Mac's next start leaves the first queue without a lease.
                val second = macLive.loadSongs(listOf("track-3")) as Outcome.PlayHere
                assertNull(server.segnoQueues.queue(loaded.queue.id)!!.leaseDevice)
                assertEquals(mac.id, server.segnoQueues.queue(second.queue.id)!!.leaseDevice)
                assertNotEquals(taken.lease.leaseId, second.lease.leaseId)
                assertEquals(1, server.segnoQueues.allQueues.count { it.leaseDevice == mac.id })
            }
            events.socket.cancel()
        }
    }

    @Test(timeout = 20_000) fun anUnrenewedLeaseExpiresOnTheClockAndTheLastPlayerIsDropped() {
        FakeSegnoServer().use { server ->
            val clock = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
            server.segnoQueues.nowMs = clock::get
            val client = client(server)
            val live = LiveCommands(client.connectTransport())
            runBlocking {
                val loaded = live.loadSongs(listOf("track-1", "track-2")) as Outcome.PlayHere
                assertEquals(200, client.connectPlayback(loaded.queue.id, buildJsonObject { put("kind", "state"); put("state", "playing") },
                    loaded.lease.leaseId!!, null, null, null).status)
                clock.addAndGet(69_000)
                assertNotNull("not yet", live.live()!!.queue?.lease)
                clock.addAndGet(2_000)
                val view = live.live()!!
                assertNull("§7.5 expiry: the lease is gone", view.queue?.lease)
                assertEquals("paused", view.queue?.state)
                assertEquals("dropped", view.lastPlayer?.state)
                val late = client.connectPlayback(loaded.queue.id, buildJsonObject { put("kind", "heartbeat"); put("positionMs", 1_000) },
                    loaded.lease.leaseId!!, null, null, null)
                assertEquals(409, late.status)
                assertTrue(late.body.contains("lease_lost"))
            }
        }
    }

    @Test(timeout = 20_000) fun anOnlineHoldersStationGetsCommandsForSkipDislikeAndTheRefill() {
        FakeSegnoServer().use { server ->
            server.segnoMedia.stationOnlyAlbums = listOf(SyntheticLibrary.stationOnlyAlbum)
            server.segnoMedia.stationAlbums = listOf("album-1", "album-2", "album-3")
            val client = client(server)
            val events = Events(client)
            assertTrue(events.next() is ConnectEvent.Hello) // the holder must be online before the station starts
            val live = LiveCommands(client.connectTransport())
            runBlocking {
                val started = live.loadStation("calm") as Outcome.PlayHere
                // The holder's move into the last album: refill and prune, and the holder gets `items` (§7.9.5).
                val write = client.connectPlayback(started.queue.id, buildJsonObject { put("kind", "track"); put("cause", "jump"); put("currentIndex", 2)
                    put("songId", "track-3"); put("positionMs", 0); put("state", "playing") }, started.lease.leaseId!!, started.queue.version, null, null)
                assertEquals(200, write.status)
                val items = events.command("items")
                assertTrue("at least the refill's version", (items.version ?: 0L) > started.queue.version)
                // Skip album and dislike with the holder online: `sent`, and Segno sends it `load` from the new place.
                assertTrue(live.skipAlbum() is Outcome.Sent)
                assertEquals(0, events.command("load").index)
                assertTrue(live.dislike() is Outcome.Sent)
                assertEquals(0, events.command("load").index)
                assertEquals(setOf("album-3"), server.segnoMedia.dislikes["calm"])
            }
            events.socket.cancel()
        }
    }

    @Test(timeout = 20_000) fun aHolderWriteOnAnOlderVersionIsAConflictWithTheCurrentQueue() {
        FakeSegnoServer().use { server ->
            val client = client(server)
            val live = LiveCommands(client.connectTransport())
            runBlocking {
                val loaded = live.loadSongs(listOf("track-1", "track-2", "track-3")) as Outcome.PlayHere
                val lease = loaded.lease.leaseId!!
                fun state(version: Long?) = runBlocking { client.connectPlayback(loaded.queue.id,
                    buildJsonObject { put("kind", "state"); put("state", "playing") }, lease, version, null, null) }
                assertEquals(200, state(loaded.queue.version).status)
                val before = server.segnoQueues.queue(loaded.queue.id)!!.version
                // §7.6: another device's edit moved the version; the holder's write on the old one is refused.
                assertTrue(LiveCommands(client(server, mac).connectTransport()).append(listOf("track-1")) is Outcome.Applied)
                val stale = state(before)
                assertEquals(409, stale.status)
                assertTrue(stale.body.contains("version_conflict"))
                val current = server.segnoQueues.queue(loaded.queue.id)!!
                assertTrue("with the current queue", stale.body.contains("\"version\":${current.version}"))
                assertEquals("without If-Match the holder's write goes through", 200, state(null).status)
            }
        }
    }

    @Test(timeout = 20_000) fun anOutageBreaksTheSocketAndAReconnectGetsHelloAndTheView() {
        FakeSegnoServer().use { server ->
            val client = client(server)
            val first = Events(client)
            assertTrue(first.next() is ConnectEvent.Hello)
            assertTrue(first.next() is ConnectEvent.Live)
            server.goOffline()
            assertNotNull("an outage breaks the socket", first.failed.poll(5, TimeUnit.SECONDS))
            assertNull("no answer while offline", runBlocking { LiveCommands(client.connectTransport()).live() })
            server.goOnline()
            val second = Events(client)
            assertTrue(second.next() is ConnectEvent.Hello)
            assertTrue(second.next() is ConnectEvent.Live)
            assertNotNull(runBlocking { LiveCommands(client.connectTransport()).live() })
            second.socket.cancel()
        }
    }
}

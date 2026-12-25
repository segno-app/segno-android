package io.github.segno_app.android

import android.content.Intent
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.media3.common.util.UnstableApi
import io.github.segno_app.android.playback.PlaybackService
import io.github.segno_app.android.session.SessionState
import io.github.segno_app.core.cache.KeptItem
import io.github.segno_app.core.cache.KeptTrack
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters

/**
 * Offline as a plain fallback, steps 11 and 12 of the Connect test plan, against the local Segno with the
 * Python test device (see [ConnectDeviceTestBase]). Airplane mode is a device setting: `--system-settings` (handover.py).
 * - b1 (step 11): music started in flight mode, three songs played past half, network on: Segno counts +1 each (no
 *   duplicates), and the music goes on as the live queue held by this phone (the bot sees it).
 * - b2 (step 12): offline the playlists show Segno's picture (stored by the cover fill), and stars, Continue Listening,
 *   stations, the queue selector, shuffle and repeat are not offered.
 */
@UnstableApi
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class ConnectOfflineDeviceTest : ConnectDeviceTestBase() {
    private val session get() = (app.sessions.state.value as SessionState.Connected).session

    /** [album]'s song ids, read from Segno through the bot (a load as the bot, which also stops anything here). */
    private fun albumSongs(album: String): List<String> {
        botPlays(album)
        val q = (bot("get", "/live") as JSONObject).getJSONObject("body").getJSONObject("queue").getJSONArray("items")
        bot("pause")
        return (0 until q.length()).map { q.getString(it) }
    }

    /** [song]'s play count from a fresh change-feed snapshot of the user data (§5.1; Segno has no song endpoint). */
    private fun segnoPlayCount(song: String): Int {
        var cursor: String? = null
        repeat(20) {
            val path = "/library/changes?types=userdata&limit=500" + (cursor?.let { "&cursor=$it" } ?: "")
            val body = (bot("get", path) as JSONObject).getJSONObject("body")
            val changes = body.getJSONArray("changes")
            for (i in 0 until changes.length()) {
                val c = changes.getJSONObject(i)
                if (c.optString("id") == "song:$song") return c.optJSONObject("data")?.optInt("playCount", 0) ?: 0
            }
            if (!body.optBoolean("hasMore") || body.optString("phase") != "snapshot") return 0
            cursor = body.getString("cursor")
        }
        return 0
    }

    /** Keeps [album] on the phone ("Prefer offline") and waits for its audio. */
    private fun keep(album: String, ids: List<String>) {
        val songs = runBlocking { io.github.segno_app.core.segno.IndexReader(app.libraryStore(session.accountKey)).songs(ids) }
        val item = KeptItem("album/$album", ids.mapNotNull { songs[it] }.map(KeptTrack::from), "kept for the test")
        // The test emulator has ~2 GB free, below the default Keep free space: the smallest line (this test package only).
        app.cacheSettings.setPolicy(app.cacheSettings.policy.value.copy(keepFreeBytes = io.github.segno_app.core.cache.CachePolicy.GB))
        val added = runBlocking { app.offlineLibrary.value!!.add(item) }
        android.util.Log.i("ConnectOffline", "keep $album: $added")
        waitFor("the album is on the phone", 90_000) {
            val lib = app.offlineLibrary.value!!
            lib.status("album/$album", ids).let { it.added && it.complete } && lib.downloads.value.pending == 0
        }
    }

    private fun offline(on: Boolean) {
        if (on) SystemSettings.setAirplaneMode(true) else SystemSettings.restoreAll()
        waitFor(if (on) "Segno unreachable" else "Segno reachable", 60_000) { app.reachability.state.value.reachable != on }
    }

    @Test(timeout = 420_000) fun b1_flightModePlaysCountOnceAndTheMusicBecomesLive() {
        SystemSettings.assumeAllowed("flight mode plays (airplane mode)")
        val album = albums()[1]
        val ids = albumSongs(album)
        keep(album, ids)
        val before = ids.take(3).associateWith(::segnoPlayCount)
        val songs = runBlocking { io.github.segno_app.core.segno.IndexReader(app.libraryStore(session.accountKey)).songs(ids) }
        try {
            offline(true)
            onMain { p().apply { setMediaItems(ids.map { io.github.segno_app.android.playback.QueueMediaItems.from(songs.getValue(it)) }, 0, 0); prepare(); play() } }
            waitFor("plays offline from the phone", 20_000) { audio.isMusicActive }
            for (i in 0 until 3) {
                waitFor("song ${i + 1} past half", 40_000) { onMain { p().currentMediaItemIndex == i && p().currentPosition > 24_000 } }
                onMain { p().seekToNextMediaItem() }
            }
            waitFor("the fourth song plays", 10_000) { onMain { p().currentMediaItemIndex == 3 } && audio.isMusicActive }
        } finally {
            offline(false)
        }
        waitFor("the offline music is the live queue, held here", 30_000) { holder() == me && live().queue?.state == "playing" }
        assertTrue("it kept playing", audio.isMusicActive)
        assertEquals("the live queue is the offline one", ids, live().queue?.items)
        waitFor("the bot sees this phone play", 10_000) {
            val seen = (bot("status") as JSONObject).getJSONObject("live")
            seen.optString("holder") == live().queue?.lease?.deviceName && seen.optString("state") == "playing"
        }
        // The outbox is uploaded at reconnect; Segno drops a duplicate of the same play.
        waitFor("Segno counted each offline play once", 30_000) { ids.take(3).all { segnoPlayCount(it) == before.getValue(it) + 1 } }
        Thread.sleep(5_000)
        assertTrue("no duplicates", ids.take(3).all { segnoPlayCount(it) == before.getValue(it) + 1 })
        onMain { p().pause() }
    }

    /**
     * A holder that plays on through an outage longer than its lease keeps its hold. The
     * music never stops; back online its writes (old lease id) are accepted, Segno has this phone's place, and the
     * other device sees it play. Only `lease_lost` or an explicit stop would end it.
     */
    @Test(timeout = 300_000) fun b3_aHolderPlaysThroughALongOutageAndKeepsItsHold() {
        SystemSettings.assumeAllowed("long outage (airplane mode)")
        val album = albums()[1]
        val ids = albumSongs(album)
        keep(album, ids)
        assertTrue(app.connect.run { it.loadAlbum(album, here = true) })
        waitFor("this phone holds and plays", 20_000) { holder() == me && live().queue?.state == "playing" && audio.isMusicActive }
        val queueId = live().queue!!.id
        try {
            offline(true)
            val until = System.currentTimeMillis() + 75_000 // longer than the 70 s lease
            while (System.currentTimeMillis() < until) {
                assertTrue("the music plays on offline", audio.isMusicActive)
                Thread.sleep(2_000)
            }
        } finally {
            offline(false)
        }
        waitFor("Segno accepted the phone's writes: it still holds the same queue", 30_000) {
            holder() == me && live().queue?.id == queueId && live().queue?.state == "playing" && !live().stale
        }
        assertTrue("it kept playing", audio.isMusicActive)
        waitFor("Segno has the phone's place", 40_000) {
            val q = live().queue!!
            val (index, position) = onMain { p().currentMediaItemIndex to p().currentPosition }
            q.currentIndex == index && kotlin.math.abs(live().positionAt(android.os.SystemClock.elapsedRealtime()) - position) < 3_000
        }
        waitFor("the bot sees this phone play", 10_000) {
            val seen = (bot("status") as JSONObject).getJSONObject("live")
            seen.optString("holder") == live().queue?.lease?.deviceName && seen.optString("state") == "playing"
        }
        onMain { p().pause() }
    }

    @Test(timeout = 240_000) fun b2_offlineShowsPlaylistPicturesAndNoSegnoControls() {
        SystemSettings.assumeAllowed("offline views (airplane mode)")
        // The kept album of b1 puts the playlists with its songs on the phone; the cover fill stores their pictures.
        val store = app.libraryStore(session.accountKey)
        val catalogue = io.github.segno_app.core.library.OfflineCatalogue(store) { app.trackCache?.covers?.stored(it) == true }
        val onPhone = app.trackCache!!.records().mapTo(HashSet()) { it.songId }
        val shown = runBlocking { io.github.segno_app.core.library.OfflineCatalogue(store).playlists(onPhone).first }
        val pictures = shown.mapNotNull { it.coverArt }.filter { it.startsWith("pg_") }
        assumeTrue("no Segno playlist picture among the playlists shown offline (needs a 2+ album playlist with a kept song)", pictures.isNotEmpty())
        waitFor("the cover fill stored the playlists' pictures", 60_000) {
            pictures.all { id -> listOf(472, 1440).all { app.trackCache!!.covers.has(id, it) } }
        }
        try {
            offline(true)
            val tiles = runBlocking { catalogue.playlists(onPhone).first }
            assertTrue("offline tiles show Segno's picture", pictures.all { id -> tiles.any { it.coverArt == id } })
            compose.waitUntil(20_000) { compose.onAllNodesWithTag("home").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            assertTrue("no Continue Listening offline", compose.onAllNodesWithTag("shelf-Continue Listening").fetchSemanticsNodes().isEmpty())
            assertTrue("no stations offline", compose.onAllNodesWithTag("homeStations").fetchSemanticsNodes().isEmpty())
            assertTrue("no queue selector offline", compose.onAllNodesWithTag("homeQueues").fetchSemanticsNodes().isEmpty())
            // Now Playing over the phone's own queue: no stars, no shuffle/repeat, no DJ buttons.
            onMain { p().play() }
            compose.mainClock.autoAdvance = false
            try {
                compose.onNodeWithTag("miniPlayer").performClick()
                compose.mainClock.advanceTimeBy(1_500)
                for (tag in listOf("npsRating", "shuffleRemaining", "stationDislike", "stationSkipAlbum"))
                    assertTrue("no $tag offline", compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty())
                assertTrue("no repeat toggle offline", compose.onAllNodes(androidx.compose.ui.test.hasContentDescription("Repeat", substring = true))
                    .fetchSemanticsNodes().isEmpty())
            } finally { compose.mainClock.autoAdvance = true }
            onMain { p().pause() }
        } finally {
            offline(false)
        }
    }

    @Test fun z_cleanUp() {
        runCatching { bot("release") }
        runCatching { onMain { p().pause() } }
        context.stopService(Intent(context, PlaybackService::class.java))
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
    }

    private fun assumeTrue(message: String, condition: Boolean) = org.junit.Assume.assumeTrue(message, condition)
}

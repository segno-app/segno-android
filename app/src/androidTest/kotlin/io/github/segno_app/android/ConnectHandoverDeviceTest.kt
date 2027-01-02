package io.github.segno_app.android

import android.content.Intent
import android.media.AudioManager
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.playback.PlaybackConnection
import io.github.segno_app.android.playback.PlaybackService
import io.github.segno_app.android.session.SessionState
import io.github.segno_app.core.connect.LiveDevice
import io.github.segno_app.core.connect.LiveState
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runners.MethodSorters

/**
 * Segno Connect handovers between this phone and a second device: the Python test device
 * (`tools/segno-connect-client`, platform `test`), driven over its control port, against a local Segno built from
 * Segno main (never the owner's server). Run by `tools/segno-connect-client/handover.py`, which starts Segno's login file,
 * the bot and this class (`run_instrumentation.py --qa --qa-file … --arg botControl=http://10.0.2.2:4611`).
 * Segno runs with `resume_window_minutes = 1`. The phone's controls go through its MediaController (the same handlers
 * as the buttons); the "Play on" sheet through Compose.
 */
@UnstableApi
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class ConnectHandoverDeviceTest : ConnectDeviceTestBase() {
    // ---- scenarios ----

    @Test fun a1_followsTheBot() {
        botPlays()
        val song = botState().getString("songId")
        waitFor("Now Playing shows the bot's song") { onMain { p().currentMediaItem?.mediaId?.endsWith(song) == true } }
        assertTrue("the phone is a viewer, its engine silent", !audio.isMusicActive)
        waitFor("no media notification while a viewer", 5_000) { !mediaNotification() }
        // The followed song's waveform loads while only following (the engine is empty then).
        waitFor("the followed song's waveform", 20_000) { app.trackCache?.waveform(song) != null }
        // Following another device must never read audio tracks ahead (only waveforms load).
        val followed = live().queue?.resolvedItems.orEmpty()
        assertTrue("followed tracks are never read ahead while viewing", followed.isNotEmpty() && followed.none { app.trackCache?.contains(it) == true })
    }

    @Test fun a2_phoneControlsDriveTheBot() {
        botPlays()
        val index = botState().getInt("index")
        onMain { p().seekToNextMediaItem() }
        waitFor("the bot moved on") { botState().getInt("index") == index + 1 }
        onMain { p().pause() }
        waitFor("the bot paused") { !botState().getBoolean("playing") && live().queue?.state == "paused" }
        assertNull("a pause ends the lease (§7.9.4, BP-LEASE-03)", holder())
        assertEquals("the paused bot stays where Play goes", botId, live().snapshot?.playTarget?.deviceId)
        onMain { p().play() }
        waitFor("the bot plays again") { botState().getBoolean("playing") }
        // The fresh lease reaches the phone's live view after the bot's first write is answered.
        waitFor("the phone sees the bot hold the queue", 10_000) { holder() == botId }
    }

    @Test fun a3_playInsideTheResumeWindowGoesToTheBot() {
        botPlays()
        bot("pause")
        waitFor("paused on the bot") { live().queue?.state == "paused" }
        onMain { p().play() }
        waitFor("Play went to the bot") { botState().getBoolean("playing") }
        // The bot plays before its first write is answered; the phone's live view shows its lease a moment later.
        waitFor("the phone sees the bot hold the queue", 10_000) { holder() == botId }
        assertFalse("nothing plays here", audio.isMusicActive)
    }

    @Test fun a4_playAfterTheResumeWindowPlaysHere() {
        botPlays()
        bot("pause")
        waitFor("paused on the bot") { live().queue?.state == "paused" }
        // resume_window_minutes = 1 on the test Segno: the pause ended the bot's lease, so Play goes here once the window
        // closed (§7.9.7).
        waitFor("the resume window closed", 120_000) { live().snapshot?.playTarget?.here == true }
        onMain { p().play() }
        waitFor("Play plays here") { holder() == me && audio.isMusicActive }
        assertTrue("the bot does not hold", !botState().getBoolean("holding"))
    }

    @Test fun a5_playHereFromThePlayOnSheet() {
        botPlays()
        // Now Playing reads the position every frame while something plays: drive the clock by hand (never idle otherwise).
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithTag("miniPlayer").performClick()
            compose.mainClock.advanceTimeBy(1_500)
            compose.onNodeWithTag("statusChip").performClick()
            compose.mainClock.advanceTimeBy(1_500)
            compose.onNodeWithTag("outputSheet").assertExists()
            compose.onNodeWithText(io.github.segno_app.core.segno.DeviceHeader.ownLabel()).performClick() // §2.16: "This tablet" on a tablet
            compose.mainClock.advanceTimeBy(1_000)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        waitFor("this phone plays") { holder() == me && audio.isMusicActive }
        waitFor("the bot stopped") { !botState().getBoolean("holding") }
    }

    @Test fun a6_theBotTakesOverAndThePhoneStopsAtOnce() {
        phonePlays()
        waitFor("the holder's media notification") { mediaNotification() }
        bot("transfer", "here")
        waitFor("the bot holds", 5_000) { holder() == botId && botState().getBoolean("playing") }
        waitFor("the phone is silent at once", 3_000) { !audio.isMusicActive }
        waitFor("its media notification is gone at once", 3_000) { !mediaNotification() }
    }

    /**
     * A takeover that reaches the phone in the background (screen off) must really play; it is
     * confirmed only once audio runs. The socket is open in the background only briefly (5 s grace), so the takeover is
     * sent right after Home.
     */
    @Test fun a6b_aBackgroundTakeoverReallyPlays() {
        botPlays()
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_SLEEP").close()
        try {
            Thread.sleep(1_000)
            bot("transfer", me)
            waitFor("the phone holds and plays in the background", 10_000) { holder() == me && audio.isMusicActive }
            waitFor("the bot stopped", 5_000) { !botState().getBoolean("holding") }
        } finally {
            instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_WAKEUP").close()
            instrumentation.uiAutomation.executeShellCommand("wm dismiss-keyguard").close()
        }
    }

    /**
     * A phone that cannot really play (here forced: no audio) refuses the takeover with `cannot_play` (api-v1 §7.9.9,
     * Segno 76bcee8): the bot plays on, never stopped, and its transfer ends in `command.failed {reason: cannot_play}`.
     */
    @Test fun a6c_aPhoneThatCannotPlayRefusesTheTakeover() {
        botPlays()
        io.github.segno_app.android.connect.EngineHolderPlayer.noAudioForTests = true
        try {
            bot("transfer", me)
            waitFor("the bot's transfer failed with cannot_play", 15_000) {
                (bot("last-result") as JSONObject).optJSONObject("result")?.let { !it.getBoolean("done") && it.optString("reason") == "cannot_play" } == true
            }
            assertTrue("the bot plays on", botState().getBoolean("holding") && botState().getBoolean("playing"))
            assertEquals("the bot holds", botId, holder())
            assertTrue("the phone is silent", !audio.isMusicActive)
        } finally {
            io.github.segno_app.android.connect.EngineHolderPlayer.noAudioForTests = false
        }
    }

    /**
     * main20: the phone holds and plays with the screen off and the bot takes over with Play here.
     * The phone stops silently: a media key reaching it afterwards (headset, Bluetooth, the system: here
     * `cmd media_session dispatch pause`) must not become `/live/command pause`, which paused the new holder.
     */
    @Test fun a6d_aTakeoverOfAScreenOffPhoneStaysPlaying() {
        phonePlays()
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_SLEEP").close()
        try {
            Thread.sleep(3_000)
            val received0 = botState().getJSONArray("received").length()
            val sent0 = app.connect.commands!!.recent
            bot("load", "album", albums().first(), "here")
            waitFor("the bot holds and plays", 10_000) { holder() == botId && botState().getBoolean("playing") }
            waitFor("the phone is silent", 5_000) { !audio.isMusicActive }
            // Inside Segno's 5 s stale-pause window (54e8b6f would mask a pause there) and well after it.
            Thread.sleep(1_500)
            instrumentation.uiAutomation.executeShellCommand("cmd media_session dispatch pause").close()
            Thread.sleep(5_000)
            instrumentation.uiAutomation.executeShellCommand("cmd media_session dispatch pause").close()
            Thread.sleep(3_000)
            assertTrue("the bot still plays", botState().getBoolean("holding") && botState().getBoolean("playing"))
            // Our own fix, not Segno's safety net: the phone sent nothing at all.
            assertEquals("the phone sent no command", sent0, app.connect.commands!!.recent)
            val received = botState().getJSONArray("received")
            val fromPhone = (received0 until received.length()).map { received.getJSONObject(it) }.filter { it.optString("from") == me }
            assertTrue("no command from the phone reached the bot: $fromPhone", fromPhone.isEmpty())
        } finally {
            instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_WAKEUP").close()
            instrumentation.uiAutomation.executeShellCommand("wm dismiss-keyguard").close()
        }
    }

    @Test fun a7_screenOffHolderKeepsItsLeaseAndItsSocket() {
        phonePlays()
        val version = live().queue!!.version
        // In the background with the screen off: only playing keeps the socket (and the heartbeats the lease).
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_SLEEP").close()
        try {
            Thread.sleep(75_000) // longer than the 70 s lease
            val seen = (bot("status") as JSONObject).getJSONObject("live")
            assertEquals("the phone still holds", me, holder())
            assertEquals("Segno still sees it playing", "playing", seen.getString("state"))
            assertTrue("heartbeats moved the version", live().queue!!.version > version)
            assertTrue("still audible", audio.isMusicActive)
            assertTrue("the holder's events socket is open", live().connected)
            val phone = seen.getJSONArray("devices").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.first { it.getString("deviceId") == me }
            assertTrue("Segno sees the holder online", phone.getBoolean("online"))
            bot("pause") // routed to the holder over its socket
            waitFor("the routed pause reached the phone", 5_000) { !audio.isMusicActive && live().queue?.state == "paused" }
        } finally {
            instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_WAKEUP").close()
            instrumentation.uiAutomation.executeShellCommand("wm dismiss-keyguard").close()
        }
    }

    @Test fun a8_lostContactShowsLastSeenAndRecovers() {
        SystemSettings.assumeAllowed("lost contact (airplane mode)")
        botPlays()
        try {
            SystemSettings.setAirplaneMode(true)
            waitFor("lost contact", 80_000) { live().stale }
        } finally {
            SystemSettings.restoreAll()
        }
        waitFor("back in contact", 60_000) { !live().stale && live().connected }
        assertEquals("the bot played on", botId, holder())
        // After the outage the followed songs' waveforms load again (failed requests retried at once).
        bot("next")
        val next = botState().getString("songId")
        waitFor("the next followed song's waveform after the outage", 20_000) { app.trackCache?.waveform(next) != null }
    }

    @Test fun a9_stationSkipAlbumAndDislike() {
        botPlays()
        assertTrue(app.connect.run { it.loadStation("unlistened") })
        waitFor("the station plays") { live().queue?.station != null && live().queue?.now?.albumId != null }
        val first = live().queue!!.now!!.albumId!!
        assertTrue(app.connect.run { it.skipAlbum() })
        waitFor("Skip album moved on and dropped the album's run") {
            val q = live().queue!!
            q.now?.albumId != first && q.albumIds.orEmpty().drop(q.currentIndex).none { it == first }
        }
        val second = live().queue!!.now!!.albumId!!
        assertTrue(app.connect.run { it.dislike(second) })
        waitFor("Dislike moved on") { live().queue?.now?.albumId != second }
    }

    @Test fun a10_editsFromBothSides() {
        botPlays(albums().first())
        val count = live().queue!!.items!!.size
        val extra = run {
            bot("load", "album", albums().last(), "here") // read another album's songs, then back
            waitFor("the other album") { botState().getInt("itemCount") > 0 && live().queue?.items?.size == botState().getInt("itemCount") }
            live().queue!!.items!!.first()
        }
        botPlays(albums().first())
        assertTrue(app.connect.run { it.append(listOf(extra)) })
        waitFor("the bot has the appended song") { botState().getInt("itemCount") == count + 1 }
        bot("remove", count.toString())
        waitFor("the phone shows the bot's removal") { live().queue?.items?.size == count && onMain { p().mediaItemCount } == count }
    }

    @Test fun a11_aLivePlayCountsOnThePhone() {
        botPlays(albums().first())
        val song = botState().getString("songId")
        val key = (app.sessions.state.value as SessionState.Connected).session.accountKey
        val store = app.libraryStore(key)
        fun plays() = runBlocking { store.use(0) { db -> db.index().songsIn(listOf(song)).firstOrNull()?.playCount ?: 0 } }
        val before = plays()
        waitFor("half the song played on the bot", 40_000) { botState().getLong("positionMs") > 24_000 }
        bot("next") // the next holder write counts it (§2.13)
        waitFor("the phone's index counted the play", 20_000) {
            plays() == before + 1
        }
    }

    /**
     * Segno bda5b72 (§7.9.12): with "Continue with <station>" the album queue just finishes (the phone's finished
     * release); Segno switches to the station queue and routes its start back to this phone. The phone is in the
     * background with the screen off when the album ends. Note: under instrumentation Android lets the app start a
     * foreground service from the background (logcat "uidBFSL"), so this test cannot fail on that refusal; without the
     * end-of-queue grace the plain debug app is refused on the emulator ("startForegroundService() not allowed", main18).
     */
    @Test fun a12_endOfQueueContinuesWithTheStationOnAScreenOffPhone() {
        setEndOfQueue("unlistened")
        try {
            phoneAtTheLastSong(leftMs = 25_000)
            val albumQueue = live().queue!!.id
            instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
            instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_SLEEP").close()
            waitFor("the station queue plays on the phone", 60_000) {
                val q = live().queue
                q?.station == "unlistened" && q.id != albumQueue && holder() == me && audio.isMusicActive
            }
            waitFor("the test device sees the station playing on the phone", 10_000) {
                val v = (bot("status") as JSONObject).getJSONObject("live")
                // The bot's view names the holder by device name: not itself, and it does not play.
                v.optString("station") == "unlistened" && v.optString("state") == "playing" &&
                    !v.isNull("holder") && !botState().getBoolean("holding")
            }
            Thread.sleep(5_000)
            assertTrue("still playing after the command's result window", holder() == me && audio.isMusicActive)
        } finally {
            instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_WAKEUP").close()
            instrumentation.uiAutomation.executeShellCommand("wm dismiss-keyguard").close()
            setEndOfQueue("stop")
        }
    }

    /** With "Stop" the album queue finishes and nothing plays: the phone released, the queue is finished. */
    @Test fun a13_endOfQueueStopFinishesAndReleases() {
        setEndOfQueue("stop")
        phoneAtTheLastSong(leftMs = 6_000)
        val albumQueue = live().queue!!.id
        waitFor("the album queue finished and the phone released", 30_000) {
            val q = live().queue
            q?.id == albumQueue && live().activePlayer == null && q.state == "stopped" && !audio.isMusicActive
        }
        Thread.sleep(5_000)
        assertTrue("nothing plays", live().queue?.id == albumQueue && holder() == null && !audio.isMusicActive)
    }

    /** The holder's own edit (Add to queue) is in its player at once, not only after a later items/load. */
    @Test fun a14_theHoldersOwnEditReachesItsPlayerAtOnce() {
        botPlays() // a fresh hold: the transfer's own answer is in before the edit
        phonePlays()
        val before = onMain { p().mediaItemCount }
        val song = live().queue!!.items!!.first()
        assertTrue(app.connect.run { it.append(listOf(song)) })
        waitFor("the appended song is in the phone's player", 3_000) { onMain { p().mediaItemCount } == before + 1 }
    }

    /**
     * §7.9.4, §7.9.7: a phone paused in the background holds no lease and keeps its socket inside the resume window; when
     * another device takes the queue it lets go: back in front it shows the bot's playback, not its old paused queue.
     */
    @Test fun a15_aPausedPhoneLetsGoWhenAnotherDeviceTakesTheQueue() {
        botPlays() // a fresh hold: the transfer's own answer (a resume) is in before the pause
        phonePlays()
        onMain { p().pause() }
        waitFor("the phone paused") { live().queue?.state == "paused" && !audio.isMusicActive }
        assertNull("the pause ended the phone's lease", holder())
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
        Thread.sleep(8_000) // longer than the 5 s close grace: paused here, the socket stays open
        assertTrue("the paused phone keeps its socket", live().connected)
        bot("transfer", "here")
        waitFor("the bot holds and plays", 10_000) { botState().getBoolean("holding") && botState().getBoolean("playing") }
        instrumentation.uiAutomation.executeShellCommand("am start -n ${context.packageName}/io.github.segno_app.android.MainActivity").close()
        waitFor("the phone follows the bot again", 15_000) { holder() == botId && onMain { p().isPlaying } }
        assertTrue("the phone is silent", !audio.isMusicActive)
    }

    @Test fun z_cleanUp() {
        runCatching { bot("release") }
        context.stopService(Intent(context, PlaybackService::class.java))
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
    }
}

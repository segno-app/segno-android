package io.github.segno_app.core.sync

import io.github.segno_app.core.playback.QueueEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The start rule: a local queue resumes everywhere; without one the Liked station once the server's features are known
 * and it answers; otherwise nothing ("Nothing to play right now" / "Nothing to play offline"). The card-only resumption
 * request never reaches the station. Synthetic data only.
 */
class PlayMusicTest {
    private val queue = OwnQueue(listOf(QueueEntry("song-1", albumId = "album-1"), QueueEntry("song-2", albumId = "album-1")), 1, 42_000)

    @Test fun aQueueResumesOnlineAndOffline() {
        for (known in listOf(true, false)) for (reachable in listOf(true, false)) for (forPlayback in listOf(true, false))
            assertEquals("known=$known reachable=$reachable forPlayback=$forPlayback",
                PlayMusic.Choice.Resume(queue), PlayMusic.choose(queue, known, reachable, forPlayback))
    }

    @Test fun noQueueStartsTheLikedStation() {
        assertEquals(PlayMusic.Choice.LikedStation, PlayMusic.choose(null, known = true, reachable = true, forPlayback = true))
    }

    @Test fun noQueueAndUnknownFeaturesPlaysNothing() {
        // Features not known (no `GET /server` answer yet, none saved): no station call.
        assertEquals(PlayMusic.Choice.NothingToPlay(offline = false), PlayMusic.choose(null, known = false, reachable = true, forPlayback = true))
    }

    @Test fun noQueueOfflinePlaysNothingOffline() {
        assertEquals(PlayMusic.Choice.NothingToPlay(offline = true), PlayMusic.choose(null, known = true, reachable = false, forPlayback = true))
        assertEquals(PlayMusic.Choice.NothingToPlay(offline = true), PlayMusic.choose(null, known = false, reachable = false, forPlayback = true))
    }

    @Test fun anEmptyQueueCountsAsNone() {
        val empty = OwnQueue(emptyList(), 0, 0)
        assertEquals(PlayMusic.Choice.LikedStation, PlayMusic.choose(empty, known = true, reachable = true, forPlayback = true))
        assertEquals(PlayMusic.Choice.NothingToPlay(offline = false), PlayMusic.choose(empty, known = false, reachable = true, forPlayback = true))
    }

    @Test fun theCardOnlyRequestNeverReachesTheStation() {
        // isForPlayback = false: step 1 only, since every `next` answer is recorded as served (§10.1).
        assertEquals(PlayMusic.Choice.NothingToPlay(offline = false), PlayMusic.choose(null, known = true, reachable = true, forPlayback = false))
        assertEquals(PlayMusic.Choice.Resume(queue), PlayMusic.choose(queue, known = true, reachable = true, forPlayback = false))
    }

    // Requests that name nothing are "Play music"; titles stay searches.
    @Test fun genericVoiceRequests() {
        for (query in listOf(null, "", "  ", "music", "Music", "some music.", "songs", "something", "anything"))
            assertTrue("'$query'", PlayMusic.isGeneric(query, null))
        assertTrue(PlayMusic.isGeneric("Radiohead", PlayMusic.FOCUS_ANY))
        for (query in listOf("music for airports", "signal one", "musical"))
            assertTrue("'$query'", !PlayMusic.isGeneric(query, null))
        assertTrue(!PlayMusic.isGeneric("signal one", "vnd.android.cursor.item/audio"))
    }
}

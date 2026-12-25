package io.github.segno_app.core.sync

import io.github.segno_app.core.playback.FakeAudioEngine
import io.github.segno_app.core.playback.PlaybackController
import io.github.segno_app.core.playback.QueueEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * `LocalQueueCopy`'s optional `stationName` beside `station` (old copies read fine): the name survives the local copy, its index filter and a capture; a plain or older copy has
 * none. Synthetic data only.
 */
class StationNameCopyTest {
    @get:Rule val folder = TemporaryFolder()
    private val queue = listOf(QueueEntry("b1", albumId = "album-b"), QueueEntry("b2", albumId = "album-b"))

    @Test fun theNameSurvivesSaveAndRestore() {
        val store = LocalQueueStore(java.io.File(folder.root, "queue/account.json"))
        store.write(LocalQueueCopy.of(OwnQueue(queue, 1, 1_000, station = "calm", stationName = "Calm")))
        val read = LocalQueueStore(store.file).read()!!
        assertEquals("calm", read.station)
        assertEquals("Calm", read.stationName)
        assertEquals("Calm", read.toOwnQueue()!!.stationName)
        assertEquals("the index filter keeps it", "Calm", read.toOwnQueue(setOf("b2"))!!.stationName)
    }

    @Test fun aCaptureCarriesTheName() {
        val player = PlaybackController(FakeAudioEngine())
        player.replaceQueue(queue, 0, 0, startsPlaying = false)
        val copy = LocalQueueCopy.capture(player, "calm", "Calm")
        assertEquals("calm", copy.station)
        assertEquals("Calm", copy.stationName)
    }

    @Test fun aPlainOrOlderCopyHasNoName() {
        val store = LocalQueueStore(java.io.File(folder.root, "account.json"))
        store.write(LocalQueueCopy.of(OwnQueue(queue, 0, 0)))
        assertFalse(store.file.readText().contains("stationName"))
        // An older station copy (no `stationName` key) reads fine: the UI then shows the stations list's name, else the id.
        store.file.writeText("""{"entries":[{"songId":"b1","albumId":"album-b"}],"currentIndex":0,"positionMs":5,"station":"liked"}""")
        val old = store.read()!!
        assertEquals("liked", old.station)
        assertNull(old.stationName)
        assertNull(old.toOwnQueue()!!.stationName)
    }
}

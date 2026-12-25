package io.github.segno_app.core.segno

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.github.segno_app.core.library.LibraryStore
import io.github.segno_app.core.playback.AlbumSequenceContext
import io.github.segno_app.core.playback.ReplayGainDecision
import io.github.segno_app.core.playback.ReplayGainMetadata
import io.github.segno_app.core.playback.ReplayGainPolicy
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.album
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.artist
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.page
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.song
import io.github.segno_app.store.LibraryDatabase
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * ADR-015 §7: Segno's `replayGain {trackGainDb, trackPeak, albumGainDb, albumPeak}`
 * (§4.5, "members null when unknown; never omitted") maps into [ReplayGainMetadata], leniently: a member that is null or
 * not finite is absent. [ReplayGainPolicy] is unchanged, so a song with values gets its gain, not the −9 dB fallback.
 */
class SegnoReplayGainTest {
    @get:Rule val tmp = TemporaryFolder()
    private val fake = FakeSegnoFeed()
    private var store: LibraryStore? = null
    @After fun close() { store?.close(); fake.close() }

    private fun gain(track: String?, trackPeak: String?, album: String?, albumPeak: String?) =
        """{"trackGainDb":${track ?: "null"},"trackPeak":${trackPeak ?: "null"},"albumGainDb":${album ?: "null"},"albumPeak":${albumPeak ?: "null"}}"""

    /** The `data` of a feed upsert is the §4.5 Song object. */
    private fun mapped(replayGain: String): ReplayGainMetadata? {
        val data = SegnoMapping.json.parseToJsonElement(song("s1", "al_1", 1, replayGain = replayGain))
            .let { it as kotlinx.serialization.json.JsonObject }["data"].toString()
        return SegnoMapping.song(SegnoMapping.json.decodeFromString(SegnoSong.serializer(), data)).replayGain
    }

    @Test fun allFourMembersMap() {
        assertEquals(ReplayGainMetadata(trackGain = -7.5, albumGain = -6.25, trackPeak = 0.95, albumPeak = 0.98),
            mapped(gain("-7.5", "0.95", "-6.25", "0.98")))
    }

    @Test fun nullMembersAreAbsentAndAllNullIsNoGain() {
        assertEquals(ReplayGainMetadata(trackGain = -3.0), mapped(gain("-3.0", null, null, null)))
        assertEquals(ReplayGainMetadata(albumGain = 2.5, albumPeak = 1.1), mapped(gain(null, null, "2.5", "1.1")))
        assertNull("nothing known: no gain (the policy's fallback stays for these)", mapped(gain(null, null, null, null)))
    }

    /** JSON has no NaN; a number too large for a double is the non-finite case. It costs only its member, never the song. */
    @Test fun aNonFiniteMemberIsAbsentAndTheSongStillDecodes() {
        assertEquals(ReplayGainMetadata(trackGain = -4.0, trackPeak = 0.9), mapped(gain("-4.0", "0.9", "1e999", "-1e999")))
    }

    @Test fun aSongReadFromTheIndexGetsItsOwnGainNotTheFallback() = runBlocking {
        val db = LibraryStore(File(tmp.root, "library.db"), build = { path ->
            LibraryDatabase.open(Room.databaseBuilder<LibraryDatabase>(path), BundledSQLiteDriver(), Dispatchers.IO)
        }).also { store = it }
        fake.pages[""] = { page("snapshot", "c_1", true, artist("ar_1"), album("al_1", songCount = 2),
            song("s1", "al_1", 1, replayGain = gain("-7.5", "0.95", "-6.25", "0.98")),
            song("s2", "al_1", 2)) }
        fake.pages["c_1"] = { page("changes", "c_2", false) }
        assertTrue(LibrarySync(fake.client(), db, 500).run())
        val songs = IndexReader(db).album("al_1").first()!!.songs
        val withGain = songs.first { it.id == "s1" }.replayGain
        val single = ReplayGainPolicy.decision(true, null, withGain)
        assertEquals(ReplayGainDecision.Source.TRACK, single.source)
        assertEquals(-7.5, single.gainDb, 1e-9)
        val inAlbum = ReplayGainPolicy.decision(true, AlbumSequenceContext("al_1", continuesPrevious = true, continuesNext = true), withGain)
        assertEquals(ReplayGainDecision.Source.ALBUM, inAlbum.source)
        assertEquals(-6.25, inAlbum.gainDb, 1e-9)
        assertEquals("a song without values keeps the fallback", ReplayGainDecision.Source.FALLBACK,
            ReplayGainPolicy.decision(true, null, songs.first { it.id == "s2" }.replayGain).source)
    }
}

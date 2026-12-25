package io.github.segno_app.core.cache

import io.github.segno_app.core.playback.QueueEntry
import io.github.segno_app.core.playback.ReplayGainMetadata
import io.github.segno_app.core.model.Song
import io.github.segno_app.core.testing.TestCacheIndex
import io.github.segno_app.store.CacheSetRow
import io.github.segno_app.store.CacheStateRow
import io.github.segno_app.store.CacheTrackRow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** RG-1: the ReplayGain of each cached song lives on its cache row (TrackMeta), so offline playback never loses it. */
class ReplayGainCacheTest : CacheFixture() {
    private val rg = ReplayGainMetadata(trackGain = -4.5, albumGain = -6.25, trackPeak = 0.91, albumPeak = 0.98)

    @Test fun trackMetaTakesTheGainFromTheSongAndTheQueueEntry() {
        assertEquals(rg, TrackMeta.from(Song("s", "S", replayGain = rg)).replayGain)
        assertEquals(rg, TrackMeta.from(QueueEntry("s", replayGain = rg)).replayGain)
        assertEquals(rg, KeptTrack.from(QueueEntry("s", replayGain = rg)).meta!!.replayGain)
        assertNull(TrackMeta.from(Song("s", "S")).replayGain)
    }

    @Test fun theGainRoundTripsThroughTheCacheRows() {
        val meta = TrackMeta("T", "A", "B", "al-1", replayGain = rg)
        open().apply { put("t1", meta = meta); flush() }
        assertEquals(meta, open().record("t1")!!.meta)
    }

    /** Rows written by pre3 have no gain in their meta JSON: they still decode (no clear data), with no gain. */
    @Test fun anOldMetaWithoutGainStillDecodes() = runBlocking {
        TestCacheIndex.store(root).transact { d ->
            d.cache().upsertState(CacheStateRow(0, "old", null, null))
            d.cache().upsertTracks(listOf(CacheTrackRow("old", "f.orig", "RAW", 4, 1, 2, 3, "audio/flac", """{"suffix":"flac"}""",
                """{"title":"T","artist":"A","album":"B","albumId":"al-1","coverArtId":"c","durationSeconds":100,"track":2,"disc":1,"year":2001,"albumArtist":"A"}""")))
        }
        val meta = CacheIndexDb({}) { TestCacheIndex.store(root) }.load("me")!!.tracks.getValue("old").meta!!
        assertEquals(TrackMeta("T", "A", "B", "al-1", "c", 100, 2, 1, 2001, "A"), meta)
        assertNull(meta.replayGain)
    }

    /**
     * The exact meta JSON the former LossyReplayGainSerializer wrote: finite numbers under the four
     * names, absent members left out, `{}` for a gain with no member. A plain @Serializable must read them all, and a kept
     * set holding one must load (an unreadable set row is wiped).
     */
    @Test fun gainRowsWrittenByTheFormerSerializerStillDecode() = runBlocking {
        val shapes = mapOf(
            """{"title":"T","replayGain":{"trackGain":-6.5,"albumGain":-7.0,"trackPeak":0.9,"albumPeak":0.95}}""" to
                ReplayGainMetadata(-6.5, -7.0, 0.9, 0.95),
            """{"title":"T","replayGain":{"albumGain":2.5}}""" to ReplayGainMetadata(albumGain = 2.5),
            """{"title":"T","replayGain":{}}""" to ReplayGainMetadata(),
            """{"title":"T","replayGain":{"trackGain":-3.0,"trackPeak":1.0E-5,"albumPeak":1.0E20}}""" to
                ReplayGainMetadata(trackGain = -3.0, trackPeak = 1.0E-5, albumPeak = 1.0E20),
        )
        val ids = shapes.keys.indices.map { "s$it" }
        TestCacheIndex.store(root).transact { d ->
            d.cache().upsertState(CacheStateRow(0, "old", null, null))
            d.cache().upsertTracks(shapes.keys.mapIndexed { i, meta ->
                CacheTrackRow(ids[i], "f$i.orig", "RAW", 4, 1, 2, 3, "audio/flac", """{"suffix":"flac"}""", meta) })
            d.cache().upsertSets(listOf(CacheSetRow("album/al-1", 0, 11,
                """{"key":"album/al-1","tracks":[{"id":"s0","meta":${shapes.keys.first()}}]}""")))
        }
        val loaded = CacheIndexDb({}) { TestCacheIndex.store(root) }.load("me")!!
        shapes.values.forEachIndexed { i, gain -> assertEquals(gain, loaded.tracks.getValue(ids[i]).meta!!.replayGain) }
        assertEquals(ReplayGainMetadata(-6.5, -7.0, 0.9, 0.95), loaded.sets.single().tracks.single().meta!!.replayGain)
        // And the plain serializer writes them byte for byte as the former one did, under CacheIndexDb's flags
        // (copied here: the decode above, through CacheIndexDb itself, is the guard that matters).
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = false }
        shapes.forEach { (text, gain) -> assertEquals(text, json.encodeToString(TrackMeta.serializer(), TrackMeta("T", replayGain = gain))) }
    }

    @Test fun playingWithAFullerSongUpdatesTheGainAndALesserOneKeepsIt() {
        val cache = open()
        cache.put("p", meta = TrackMeta("T"))
        cache.markPlayed("p", TrackMeta("T", replayGain = rg))
        assertEquals(rg, cache.record("p")!!.meta!!.replayGain)
        cache.markPlayed("p", TrackMeta("T2"))
        assertEquals("T2", cache.record("p")!!.meta!!.title)
        assertEquals("an entry without gain never drops the stored one", rg, cache.record("p")!!.meta!!.replayGain)
        val newer = rg.copy(trackGain = -2.0)
        cache.markPlayed("p", TrackMeta("T2", replayGain = newer))
        assertEquals(newer, cache.record("p")!!.meta!!.replayGain)
    }

    @Test fun keepingWithAFullerSongUpdatesTheGainAndALesserOneKeepsIt() {
        val cache = open()
        cache.put("k", meta = TrackMeta("T"))
        cache.renew(KeptItem("album/al", listOf(KeptTrack("k", meta = TrackMeta("T", replayGain = rg)))))
        assertEquals(rg, cache.record("k")!!.meta!!.replayGain)
        cache.renew(KeptItem("album/al", listOf(KeptTrack("k", meta = TrackMeta("T")))))
        assertEquals(rg, cache.record("k")!!.meta!!.replayGain)
    }

    @Test fun aDownloadCommittedWithoutGainKeepsTheStoredOne() {
        val cache = open()
        cache.put("d", io.github.segno_app.core.playback.StreamFormat.OPUS_128, meta = TrackMeta("T", replayGain = rg))
        cache.put("d", meta = TrackMeta("T")) // the original replaces the Opus copy
        assertEquals(rg, cache.record("d")!!.meta!!.replayGain)
    }
}

package io.github.segno_app.core.cache

import io.github.segno_app.core.library.LibraryStore
import io.github.segno_app.core.playback.StreamFormat
import io.github.segno_app.core.playback.StreamFormat.OPUS_128
import io.github.segno_app.core.playback.StreamFormat.RAW
import io.github.segno_app.core.segno.FakeSegnoFeed
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.album
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.artist
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.delete
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.page
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.playlist
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.problem
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.song
import io.github.segno_app.core.segno.LibrarySync
import io.github.segno_app.core.testing.TestCacheIndex
import io.github.segno_app.core.testing.testTrackCache
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * ADR-015 §4: [CacheReconcile] against a real `library.db` (bundled
 * SQLite) that holds both the music cache's index and the library index, as one account's file does. The library index
 * is filled the real way, by [LibrarySync] from a scripted feed (§4.4 deletes for hidden and removed songs, §4.5 upserts
 * with `file.contentHash`); the cache by real downloads ([TrackCache.begin]/commit). Synthetic ids and bytes only.
 *
 * The library: ar_1; al_1 = s1, s2, s3 (cover cv_al_1); al_2 = s4; pl_1 = s1, s3. Each song's `contentHash` is
 * `hash-<id>` unless a test says otherwise.
 */
class CacheReconcileTest {
    @get:Rule val tmp = TemporaryFolder()
    private val fake = FakeSegnoFeed()
    private lateinit var dir: File
    private lateinit var store: LibraryStore
    private lateinit var cache: TrackCache
    private var cursor = 1

    @Before fun setUp() {
        dir = tmp.newFolder("music")
        store = TestCacheIndex.store(dir)
    }

    @After fun close() {
        TestCacheIndex.wipe(dir)
        fake.close()
    }

    // ---- the library index ----

    private val librarySongs = listOf(song("s1", "al_1", 1), song("s2", "al_1", 2), song("s3", "al_1", 3), song("s4", "al_2", 1))

    /** The first snapshot, complete (one snapshot page, then an empty `changes` page). */
    private fun snapshot(songs: List<String> = librarySongs) {
        fake.pages[""] = { page("snapshot", "c_1", true, artist("ar_1"), album("al_1", songCount = 3), album("al_2"),
            *songs.toTypedArray(), playlist("pl_1", listOf("s1", "s3"))) }
        fake.pages["c_1"] = { page("changes", "c_2", false) }
        cursor = 2
    }

    private fun sync(): Boolean = runBlocking { LibrarySync(fake.client(), store, 500).run() }

    private fun synced(songs: List<String> = librarySongs) {
        snapshot(songs)
        assertTrue("the first snapshot ends caught up", sync())
    }

    /** One `changes` page with [ops] after the current head, applied by a sync run. */
    private fun changes(vararg ops: String) {
        val from = "c_$cursor"
        val next = "c_${cursor + 1}"
        fake.pages[from] = { page("changes", next, false, *ops) }
        cursor++
        assertTrue("the changes are applied", sync())
    }

    // ---- the cache ----

    private fun open() { cache = testTrackCache(dir) }

    private fun bytes(id: String) = "synthetic audio of $id".toByteArray()

    private fun sha256(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    /** A completed download of [id] recording [hash] (null: a row written before 3a). */
    private fun cached(id: String, hash: String? = "hash-$id", kind: StreamFormat = RAW, data: ByteArray = bytes(id)) {
        val write = assertNotNull(cache.begin(TrackKey(id, kind)))
        write.output.write(data)
        assertTrue(write.commit(kind = kind, contentHash = hash))
        assertTrue(cache.contains(id))
    }

    private fun file(id: String, kind: StreamFormat = RAW) = File(dir, TrackKey(id, kind).fileName)

    private fun reconcile(): Boolean = runBlocking { CacheReconcile(store, cache).run() }

    /** Evicted: no row, no file, nothing the player could open. */
    private fun assertEvicted(id: String, kind: StreamFormat = RAW) {
        assertFalse("$id has no row", cache.contains(id))
        assertNull("$id resolves to no file", cache.resolve(id))
        assertNull("$id cannot be leased", cache.acquire(id))
        assertFalse("$id's file is gone", file(id, kind).exists())
    }

    private fun assertKept(id: String, kind: StreamFormat = RAW) {
        assertTrue("$id is kept", cache.contains(id))
        assertTrue("$id's file stays", file(id, kind).isFile)
    }

    private fun keepAlbum(vararg ids: String) = cache.renew(KeptItem("album/al_1", ids.map { KeptTrack(it) }, title = "Album al_1", coverArt = "cv_al_1"))
    private fun set(key: String) = cache.addedSets.firstOrNull { it.key == key }

    private fun <T> assertNotNull(value: T?): T { org.junit.Assert.assertNotNull(value); return value!! }

    // ---- replaced, hidden and removed songs ----

    @Test fun aChangedContentHashEvictsTheCopy() {
        synced()
        open()
        cached("s1"); cached("s2")
        changes(song("s1", "al_1", 1, contentHash = "hash-s1-replaced"))
        assertTrue(reconcile())
        assertEvicted("s1")
        assertKept("s2")
        assertEquals("hash-s2", cache.record("s2")?.contentHash)
    }

    @Test fun anIndexRowWithoutAHashEvictsNothing() {
        synced()
        open()
        cached("s1")
        // §4.5 makes contentHash always present, but `idx_songs.contentHash` is nullable.
        changes(song("s1", "al_1", 1).replace(""""contentHash":"hash-s1"""", """"contentHash":null"""))
        assertTrue(reconcile())
        assertKept("s1")
    }

    /** §4.4: a hidden song is `delete`d in the feed like a removed one; its copy goes and the next play streams (and 404s). */
    @Test fun aHiddenOrRemovedSongIsEvictedAndNeverPlayedFromTheCache() {
        synced()
        open()
        cached("s2"); cached("s4")
        changes(delete("song", "s2"), delete("song", "s4"))
        assertTrue(reconcile())
        assertEvicted("s2")
        assertEvicted("s4")
        assertNull("the hand-off finds no copy", cache.find(TrackKey("s2", RAW)))
    }

    /** The song that plays finishes; the next time it streams and is skipped. */
    @Test fun aLeasedFileStaysUntilReleasedButItsRowGoesAtOnce() {
        synced()
        open()
        cached("s2")
        val playing = assertNotNull(cache.acquire("s2"))
        changes(delete("song", "s2"))
        assertTrue(reconcile())
        assertFalse("the row goes at once", cache.contains("s2"))
        assertNull("no new hand-off to it", cache.acquire("s2"))
        assertTrue("the player still reads its file", playing.isFile)
        cache.retainLeases(emptyList())   // the occurrence ended
        assertFalse("released, the file goes", playing.exists())
        // Reopened (a restart): still gone, nothing adopted back.
        open()
        assertFalse(cache.contains("s2"))
    }

    @Test fun aRowWithoutAHashFromBefore3aIsEvicted() {
        synced()
        open()
        cached("s1", hash = null)
        cached("s2", hash = null, kind = OPUS_128)
        cached("s3")
        assertTrue(reconcile())
        assertEvicted("s1")
        assertEvicted("s2", OPUS_128)
        assertKept("s3")
    }

    /** The eviction is durable: a new cache on the same folder (a restart) does not see the evicted rows again. */
    @Test fun anEvictionSurvivesARestart() {
        synced()
        open()
        cached("s1"); cached("s2")
        changes(song("s1", "al_1", 1, contentHash = "hash-s1-replaced"), delete("song", "s2"))
        assertTrue(reconcile())
        open()
        assertFalse(cache.contains("s1"))
        assertFalse(cache.contains("s2"))
    }

    // ---- an index that is not complete ----

    @Test fun nothingHappensWhileTheFirstSnapshotIsIncomplete() {
        fake.pages[""] = { page("snapshot", "c_1", true, artist("ar_1"), album("al_1", songCount = 3), song("s1", "al_1", 1)) }
        fake.pages["c_1"] = { problem(500, "internal") }   // the snapshot stops after its first page
        assertFalse(sync())
        open()
        cached("s1", hash = "hash-s1-other")
        cached("s2")
        cached("s3", hash = null)
        assertFalse("the index is not complete: no pass", reconcile())
        assertKept("s1"); assertKept("s2"); assertKept("s3")
    }

    /** ADR-014 §2: during a later snapshot the old rows stay until its sweep, so nothing is missing yet. */
    @Test fun nothingIsEvictedForBeingMissingInTheMiddleOfALaterSnapshot() {
        synced()
        open()
        cached("s1"); cached("s2"); cached("s4")
        fake.pages["c_2"] = { problem(410, "cursor_expired") }
        fake.pages[""] = { page("snapshot", "n_1", true, artist("ar_1"), album("al_1", songCount = 3), song("s1", "al_1", 1)) }
        fake.pages["n_1"] = { problem(500, "internal") }   // the new snapshot stops before s2 and s4 are sent again
        assertFalse(sync())
        reconcile()
        assertKept("s1"); assertKept("s2"); assertKept("s4")
        // The snapshot ends without s2 and s4 (both removed meanwhile): the sweep drops them, the next reconcile evicts.
        fake.pages["n_1"] = { page("changes", "n_2", false) }
        assertTrue(sync())
        assertTrue(reconcile())
        assertKept("s1")
        assertEvicted("s2")
        assertEvicted("s4")
    }

    // ---- legacy files (found without an index) ----

    /**
     * An adopted original is checked once against the index. An adopted Opus copy gets no hash (it may be the doomed copy
     * of a replaced file), so the reconcile evicts it and it downloads again.
     */
    @Test fun anAdoptedLegacyOriginalIsKeptOnlyWithTheRightHash() {
        val good = bytes("s1")
        val opus = bytes("s3")
        synced(listOf(song("s1", "al_1", 1, contentHash = sha256(good)), song("s2", "al_1", 2, contentHash = sha256(bytes("s2"))),
            song("s3", "al_1", 3), song("s4", "al_2", 1)))
        // Audio on disk without a music cache index (a recreated database): the cache keeps it as legacy files.
        file("s1").writeBytes(good)
        file("s2").writeBytes("damaged bytes".toByteArray())
        file("s3", OPUS_128).writeBytes(opus)
        open()
        assertFalse(cache.contains("s1"))
        assertTrue(cache.adoptLegacy("s1"))
        assertTrue(cache.adoptLegacy("s2"))
        assertTrue(cache.adoptLegacy("s3"))
        assertTrue(reconcile())
        assertKept("s1")
        assertEquals("kept with its hash", sha256(good), cache.record("s1")?.contentHash)
        assertEvicted("s2")
        assertEvicted("s3", OPUS_128)
        // Checked once: a second pass changes nothing.
        assertTrue(reconcile())
        assertKept("s1")
    }

    // ---- kept sets follow the index ----

    @Test fun aHiddenMemberLeavesTheAlbumSetWithItsPendingRowAndItsFile() {
        synced()
        open()
        cached("s1"); cached("s3")
        val added = keepAlbum("s1", "s2", "s3").addedAt
        assertEquals(setOf("s2"), cache.pending("album/al_1"))
        changes(delete("song", "s2"), delete("song", "s3"))
        assertTrue(reconcile())
        val set = assertNotNull(set("album/al_1"))
        assertEquals("the members are the album's songs in the index", listOf("s1"), set.trackIds)
        assertEquals("no pending row for the hidden song", emptySet<String>(), cache.pending("album/al_1"))
        assertEvicted("s3", OPUS_128)
        assertEquals("the set keeps its date", added, set.addedAt)
        assertTrue("1 of 1: complete, still kept", cache.status("album/al_1", set.trackIds).complete)
    }

    @Test fun aShownAgainOrNewMemberBecomesPendingWithItsIndexMetadata() {
        synced(listOf(song("s1", "al_1", 1), song("s3", "al_1", 3), song("s4", "al_2", 1)))   // s2 hidden at first
        open()
        cached("s1"); cached("s3")
        keepAlbum("s1", "s3")
        assertEquals(emptySet<String>(), cache.pending("album/al_1"))
        changes(song("s2", "al_1", 2, title = "Shown Again"), song("s5", "al_1", 4, title = "New Song"))
        assertTrue(reconcile())
        val set = assertNotNull(set("album/al_1"))
        assertEquals(setOf("s1", "s2", "s3", "s5"), set.trackIds.toSet())
        assertEquals(setOf("s2", "s5"), cache.pending("album/al_1"))
        assertEquals("the new member's metadata comes from the index", "Shown Again", set.tracks.first { it.id == "s2" }.meta?.title)
        assertEquals("flac", set.tracks.first { it.id == "s5" }.format.suffix)
    }

    @Test fun aReplacedMemberBecomesPendingAgainAfterItsEviction() {
        synced()
        open()
        cached("s1"); cached("s2"); cached("s3")
        keepAlbum("s1", "s2", "s3")
        changes(song("s2", "al_1", 2, contentHash = "hash-s2-replaced"))
        assertTrue(reconcile())
        assertEvicted("s2")
        assertEquals(setOf("s2"), cache.pending("album/al_1"))
        assertEquals(listOf("s1", "s2", "s3"), set("album/al_1")!!.trackIds)
    }

    /**
     * The set follows the index's tracks, not only its ids. A file replaced in place (re-ripped as MP3 at
     * 320 kbit/s, retitled, with new ReplayGain) downloads again by the current format rules and with current metadata.
     */
    @Test fun aReplacedMemberIsRewrittenWithItsNewFormatAndMetadata() {
        synced()
        open()
        cached("s1"); cached("s2"); cached("s3")
        keepAlbum("s1", "s2", "s3")
        assertTrue(reconcile())
        assertEquals("flac", set("album/al_1")!!.tracks.first { it.id == "s2" }.format.suffix)
        changes(song("s2", "al_1", 2, title = "Re-ripped", contentHash = "hash-s2-replaced", suffix = "mp3", bitRate = 320_000,
            replayGain = """{"trackGainDb":-6.5,"trackPeak":0.9,"albumGainDb":null,"albumPeak":null}"""))
        assertTrue(reconcile())
        assertEvicted("s2")
        assertEquals(setOf("s2"), cache.pending("album/al_1"))
        val s2 = set("album/al_1")!!.tracks.first { it.id == "s2" }
        assertEquals("mp3", s2.format.suffix)
        assertEquals(320, s2.format.bitRateKbps)
        assertEquals("Re-ripped", s2.meta?.title)
        assertEquals(-6.5, s2.meta?.replayGain?.trackGain)
    }

    /** A retitle alone (same file) reaches the set and evicts nothing. */
    @Test fun aRetitledMemberIsRewrittenAndKeepsItsCopy() {
        synced()
        open()
        cached("s1"); cached("s2"); cached("s3")
        keepAlbum("s1", "s2", "s3")
        assertTrue(reconcile())
        changes(song("s2", "al_1", 2, title = "New Title"))
        assertTrue(reconcile())
        assertKept("s2")
        assertEquals(emptySet<String>(), cache.pending("album/al_1"))
        assertEquals("New Title", set("album/al_1")!!.tracks.first { it.id == "s2" }.meta?.title)
    }

    /** A kept album Segno removes disappears quietly and comes back by itself. */
    @Test fun aDeletedAlbumKeepsItsSetRowWithoutMembersAndItsReturnMakesItsSongsPending() {
        synced()
        open()
        cached("s1"); cached("s2"); cached("s3")
        keepAlbum("s1", "s2", "s3")
        changes(delete("song", "s1"), delete("song", "s2"), delete("song", "s3"), delete("album", "al_1"))
        assertTrue(reconcile())
        assertTrue("the kept mark stays", cache.isAdded("album/al_1"))
        assertEquals(emptyList<String>(), set("album/al_1")!!.trackIds)
        assertEquals(emptySet<String>(), cache.pending("album/al_1"))
        listOf("s1", "s2", "s3").forEach { assertEvicted(it) }
        cache.dropLapsedMarks()
        assertTrue("a set without members is not a lapsed mark", cache.isAdded("album/al_1"))
        // Back within 30 days with the same ids (§4.4).
        changes(album("al_1", songCount = 3), song("s1", "al_1", 1), song("s2", "al_1", 2), song("s3", "al_1", 3))
        assertTrue(reconcile())
        assertEquals(listOf("s1", "s2", "s3"), set("album/al_1")!!.trackIds)
        assertEquals(setOf("s1", "s2", "s3"), cache.pending("album/al_1"))
    }

    @Test fun aPlaylistSetFollowsThePlaylistAndKeepsOtherMusicAsOrdinaryCache() {
        synced()
        open()
        cached("s1"); cached("s3")
        cache.renew(KeptItem("playlist/pl_1", listOf(KeptTrack("s1"), KeptTrack("s3")), title = "Playlist pl_1"))
        changes(playlist("pl_1", listOf("s3", "s4"), version = 2))
        assertTrue(reconcile())
        assertEquals(listOf("s3", "s4"), set("playlist/pl_1")!!.trackIds)
        assertEquals(setOf("s4"), cache.pending("playlist/pl_1"))
        assertTrue("s1 left the playlist, not the library: its copy stays", cache.contains("s1"))
    }

    @Test fun aPlaylistMemberHiddenFromTheLibraryLeavesTheSet() {
        synced()
        open()
        cached("s1"); cached("s3")
        cache.renew(KeptItem("playlist/pl_1", listOf(KeptTrack("s1"), KeptTrack("s3"))))
        // §4.4: a hidden song leaves playlists too; the playlist row may still name it until its own upsert.
        changes(delete("song", "s1"))
        assertTrue(reconcile())
        assertEquals(listOf("s3"), set("playlist/pl_1")!!.trackIds)
        assertEvicted("s1")
    }

    @Test fun theKeptCoverFollowsTheAlbum() {
        synced()
        open()
        cached("s1"); cached("s2"); cached("s3")
        keepAlbum("s1", "s2", "s3")
        changes(album("al_1", songCount = 3, coverId = "cv_new"))
        assertTrue(reconcile())
        assertEquals("cv_new", set("album/al_1")!!.coverArt)
        assertTrue("the kept cover ids follow", "cv_new" in cache.keptCoverIds())
    }

    @Test fun aTrackSetIsItsOneSong() {
        synced()
        open()
        cached("s4")
        cache.renew(KeptItem("track/s4", listOf(KeptTrack("s4"))))
        changes(delete("song", "s4"))
        assertTrue(reconcile())
        assertTrue(cache.isAdded("track/s4"))
        assertEquals(emptyList<String>(), set("track/s4")!!.trackIds)
        changes(song("s4", "al_2", 1))
        assertTrue(reconcile())
        assertEquals(setOf("s4"), cache.pending("track/s4"))
    }

    @Test fun membershipSurvivesARestart() {
        synced()
        open()
        cached("s1"); cached("s3")
        keepAlbum("s1", "s2", "s3")
        changes(delete("song", "s2"), song("s5", "al_1", 4))
        assertTrue(reconcile())
        open()
        assertEquals(setOf("s1", "s3", "s5"), set("album/al_1")!!.trackIds.toSet())
        assertEquals(setOf("s5"), cache.pending("album/al_1"))
    }
}

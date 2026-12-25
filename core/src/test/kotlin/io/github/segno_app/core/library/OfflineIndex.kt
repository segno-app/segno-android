package io.github.segno_app.core.library

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.github.segno_app.core.cache.KeptItem
import io.github.segno_app.core.segno.FakeSegnoFeed
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.album
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.artist
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.delete
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.page
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.playlist
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.song
import io.github.segno_app.core.segno.LibrarySync
import io.github.segno_app.store.CacheSetRow
import io.github.segno_app.store.CacheTrackRow
import io.github.segno_app.store.LibraryDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import org.junit.Assert.assertTrue
import java.io.Closeable
import java.io.File

/**
 * ADR-014 §5: the offline views' input, filled the real way. The index comes from [LibrarySync] over a scripted
 * feed of contract-shaped objects (§4.5, §5.1, [FakeSegnoFeed]); the music on the phone is `cache_tracks` rows, and
 * [onPhone]/[playedAt] are read back from them as the app's callers build them. Synthetic ids and names only.
 *
 * [standard] library (name order = sortKey: al_2 "Arc" A01, al_1 "Bright" B01, al_3 "Cold" C01, al_4 "Dust" D01):
 * - al_1 "Bright" (ar_n): so_11 "Light One", so_12 "Light Two", so_13 "Light Three", so_14 "Light Four"
 * - al_2 "Arc" (ar_n): so_21 "Arc Song"
 * - al_3 "Cold" (ar_z): so_31 "Cold Open" (ar_z), so_32 "Cold Duet" (ar_n, ar_g: Nova appears on it, Guest only here)
 * - al_4 "Dust" (ar_z): so_41 "Dust Song"
 * - pl_1 "Road" = so_11, so_31, so_41; pl_2 "Big" = so_11, so_12, so_14, so_13, so_31, so_41; pl_3 "Far" = so_41;
 *   pl_4 "Kept" = so_31
 * - artists ar_n "Nova", ar_z "Zed", ar_g "Guest"
 * [cachedStandard] on the phone: so_11 (played 10), so_12, so_14 (played 30), so_21, so_32 (played 20).
 */
class OfflineIndex(root: File) : Closeable {
    val fake = FakeSegnoFeed()
    val store = LibraryStore(File(root, "library.db"), { path: String ->
        LibraryDatabase.open(Room.databaseBuilder<LibraryDatabase>(path), BundledSQLiteDriver(), Dispatchers.IO)
    })
    private var cursor = 1

    override fun close() {
        store.close()
        fake.close()
    }

    /** A snapshot of [changes] (one page), then an empty `changes` page: the index is complete. */
    suspend fun snapshot(vararg changes: String) {
        fake.pages[""] = { page("snapshot", "c_1", true, *changes) }
        fake.pages["c_1"] = { page("changes", "c_2", false) }
        cursor = 2
        assertTrue("the snapshot ends caught up", LibrarySync(fake.client(), store, 500).run())
    }

    /** One more `changes` page with [changes], applied by a sync run. */
    suspend fun change(vararg changes: String) {
        val from = "c_$cursor"
        val to = "c_${cursor + 1}"
        fake.pages[from] = { page("changes", to, false, *changes) }
        cursor++
        assertTrue("the changes page is applied", LibrarySync(fake.client(), store, 500).run())
    }

    /** Puts songs on the phone (`cache_tracks`), each with its phone play date or null. */
    suspend fun cache(vararg songs: Pair<String, Long?>) = store.transact { db ->
        db.cache().upsertTracks(songs.map { (id, played) ->
            CacheTrackRow(id, "$id.orig", "RAW", 10, 1, played, if (played == null) 0 else 1, "audio/flac", "{}", null)
        })
    }

    suspend fun uncache(vararg ids: String) = store.transact { db -> db.cache().deleteTracks(ids.toList()) }

    /** A kept set (`cache_sets`) by its key, e.g. `playlist/pl_4`. */
    suspend fun keep(key: String, vararg trackIds: String) = store.transact { db ->
        val position = db.cache().setKeys().size
        val item = KeptItem(key, trackIds.map { io.github.segno_app.core.cache.KeptTrack(it) })
        db.cache().upsertSets(listOf(CacheSetRow(key, position, 1, json.encodeToString(KeptItem.serializer(), item))))
    }

    /** The cached song ids, as the app's callers pass them ([io.github.segno_app.core.cache] records). */
    suspend fun onPhone(): Set<String> = store.use(emptySet()) { db -> db.cache().trackIds().toSet() }

    /** The phone's play dates from `cache_tracks.lastPlayedAt`, as the app's callers pass them. */
    suspend fun playedAt(): Map<String, Long> = store.use(emptyMap()) { db ->
        db.cache().tracks().mapNotNull { r -> r.lastPlayedAt?.let { r.songId to it } }.toMap()
    }

    suspend fun catalogue(stored: ((String) -> Boolean)? = null) = OfflineCatalogue(store, stored)

    /** The standard library, synced, and [cachedStandard] on the phone. */
    suspend fun standard(): OfflineIndex {
        snapshot(*STANDARD)
        cachedStandard()
        return this
    }

    suspend fun cachedStandard() = cache("so_11" to 10L, "so_12" to null, "so_14" to 30L, "so_21" to null, "so_32" to 20L)

    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        fun songOf(id: String, albumId: String, track: Int, title: String, artists: List<String>) =
            song(id, albumId, track, title = title, artists = artists)

        val STANDARD = arrayOf(
            artist("ar_n", "Nova", sortKey = "N4e"), artist("ar_z", "Zed", sortKey = "Z5a"), artist("ar_g", "Guest", sortKey = "G47"),
            album("al_1", "Bright", listOf("ar_n"), songCount = 4, sortKey = "B01"),
            album("al_2", "Arc", listOf("ar_n"), songCount = 1, sortKey = "A01"),
            album("al_3", "Cold", listOf("ar_z"), songCount = 2, sortKey = "C01"),
            album("al_4", "Dust", listOf("ar_z"), songCount = 1, sortKey = "D01"),
            songOf("so_11", "al_1", 1, "Light One", listOf("ar_n")), songOf("so_12", "al_1", 2, "Light Two", listOf("ar_n")),
            songOf("so_13", "al_1", 3, "Light Three", listOf("ar_n")), songOf("so_14", "al_1", 4, "Light Four", listOf("ar_n")),
            songOf("so_21", "al_2", 1, "Arc Song", listOf("ar_n")),
            songOf("so_31", "al_3", 1, "Cold Open", listOf("ar_z")), songOf("so_32", "al_3", 2, "Cold Duet", listOf("ar_n", "ar_g")),
            songOf("so_41", "al_4", 1, "Dust Song", listOf("ar_z")),
            playlist("pl_1", listOf("so_11", "so_31", "so_41"), name = "Road"),
            playlist("pl_2", listOf("so_11", "so_12", "so_14", "so_13", "so_31", "so_41"), name = "Big"),
            playlist("pl_3", listOf("so_41"), name = "Far"),
            playlist("pl_4", listOf("so_31"), name = "Kept"),
        )

        /** §4.4: a hidden song is `delete`d in the feed. */
        fun hide(id: String) = delete("song", id)
    }
}

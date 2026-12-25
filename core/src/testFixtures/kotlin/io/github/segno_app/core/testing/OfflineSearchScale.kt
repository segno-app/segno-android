package io.github.segno_app.core.testing

import io.github.segno_app.core.library.ArtistFilter
import io.github.segno_app.core.library.LibraryStore
import io.github.segno_app.core.library.OfflineCatalogue
import io.github.segno_app.store.CacheTrackRow
import io.github.segno_app.store.IdxAlbumArtistRow
import io.github.segno_app.store.IdxAlbumRow
import io.github.segno_app.store.IdxArtistRow
import io.github.segno_app.store.IdxSongArtistRow
import io.github.segno_app.store.IdxSongRow
import io.github.segno_app.store.IdxSyncStateRow
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * OF-1d: a synthetic cached library of [songs] songs on [albums] albums by [artists] artists (every 10th song features one
 * of 50 guests) and offline Search measured on it. Names come from a word list; only a handful of titles hold a "q" word,
 * so "q", "qua" and "quartz" are the rare queries and "s", "sil" and "silver" the common ones. JVM test and device test share it.
 */
object OfflineSearchScale {
    private val words = ("silver silence silk summer sky stone song shadow sun river light love night dream fire heart rain " +
        "blue gold city road home wild ocean echo glass storm winter garden velvet neon paper island morning cold " +
        "bright dark violet amber copper iron hollow golden secret lonely broken electric distant").split(" ")

    data class Library(val onPhone: Set<String>, val albumIds: List<String>)

    /**
     * Fills [store]'s Segno index with §4.5-shaped objects and puts every song on the
     * phone (`cache_tracks`). Written straight into the tables in one transaction, as a sync's pages would leave them.
     */
    suspend fun fill(store: LibraryStore, songs: Int = 20_000, albums: Int = 1_600, artists: Int = 600): Library {
        val rnd = kotlin.random.Random(1)
        fun name(n: Int) = (1..n).joinToString(" ") { words[rnd.nextInt(words.size)].replaceFirstChar(Char::uppercase) }
        val bands = (0 until artists).map { ("ar-%04d".format(it)) to (if (it == 7) "Quinn Quartzman" else name(2)) }
        val guests = (0 until 50).map { ("ft-%03d".format(it)) to name(2) }
        val perAlbum = songs / albums
        val extra = songs % albums
        var next = 0
        val albumRows = ArrayList<IdxAlbumRow>()
        val songRows = ArrayList<IdxSongRow>()
        val albumArtists = ArrayList<IdxAlbumArtistRow>()
        val songArtists = ArrayList<IdxSongArtistRow>()
        fun ref(id: String, name: String) = buildJsonObject { put("id", id); put("name", name) }
        for (a in 0 until albums) {
            val (bandId, bandName) = bands[a % artists]
            val id = "al-%05d".format(a)
            val title = if (a == 11) "Quartz Hours" else name(1 + rnd.nextInt(3))
            val count = perAlbum + if (a < extra) 1 else 0
            val key = "%05d".format(a)
            val json = buildJsonObject { put("id", id); put("name", title); put("artistName", bandName)
                put("artists", JsonArray(listOf(ref(bandId, bandName)))); put("year", 1960 + a % 60); put("songCount", count) }
            albumRows += IdxAlbumRow(id, title, title, key, "A", bandName, 1960 + a % 60, null, null, null, null, count, 0,
                ArtistFilter.fold("$title $bandName"), 1, 0, null, 0, null, json.toString(), 1960 + a % 60)
            albumArtists += IdxAlbumArtistRow(id, bandId, 0)
            for (k in 1..count) {
                val n = next++
                val (creditId, creditName) = if (n % 10 == 3) guests[n / 10 % guests.size] else bandId to bandName
                val songTitle = if (n % 4_000 == 7) "Quartzite " + name(1) else name(1 + rnd.nextInt(4))
                val songId = "s-%06d".format(n)
                val songJson = buildJsonObject { put("id", songId); put("title", songTitle); put("albumId", id); put("albumName", title)
                    put("artistName", creditName); put("artists", JsonArray(listOf(ref(creditId, creditName)))); put("track", k)
                    put("disc", 1); put("durationMs", 200_000) }
                songRows += IdxSongRow(songId, id, songTitle, songTitle, 1, k, 200_000, null, null,
                    ArtistFilter.fold("$songTitle $creditName $title"), 1, 0, null, 0, null, songJson.toString())
                songArtists += IdxSongArtistRow(songId, creditId)
            }
        }
        val artistRows = (bands + guests).mapIndexed { i, (id, artist) ->
            IdxArtistRow(id, artist, artist, "%05d".format(i), "A", ArtistFilter.fold(artist), null, null, 1, 0, null, 0, null,
                buildJsonObject { put("id", id); put("name", artist) }.toString())
        }
        store.transact { db ->
            val dao = db.index()
            artistRows.forEach { dao.upsertArtist(it) }
            albumRows.forEach { dao.upsertAlbum(it) }
            songRows.forEach { dao.upsertSong(it) }
            dao.putAlbumArtists(albumArtists)
            dao.putSongArtists(songArtists)
            dao.putSyncState(IdxSyncStateRow(cursor = "c", phase = "changes", etag = null, epoch = 1, complete = true, generation = "g", sweptEpoch = 1))
            db.cache().upsertTracks(songRows.map { CacheTrackRow(it.id, "${it.id}.orig", "RAW", 10, 0, null, 0, null, "{}", null) })
        }
        return Library(songRows.mapTo(HashSet()) { it.id }, albumRows.map { it.id })
    }

    /** One query's numbers: median and worst time of a search, results, a browse read's wait. */
    data class Row(val query: String, val medianMs: Double, val maxMs: Double, val artists: Int, val albums: Int, val songs: Int,
        val browseIdleMs: Double, val browseDuringMs: Double) {
        override fun toString() = "q=%-8s median=%7.1f ms  max=%7.1f ms  results=%d/%d/%d  browse idle=%.1f ms during=%.1f ms"
            .format("\"$query\"", medianMs, maxMs, artists, albums, songs, browseIdleMs, browseDuringMs)
    }

    val queries = listOf("s", "sil", "silver", "q", "qua", "quartz")

    /**
     * Each query [runs] times after a warm-up. The browse probe is an album page read ([OfflineCatalogue.album]) started 2 ms into a search: its time
     * against the same read idle is how long the library lock keeps browsing waiting.
     */
    suspend fun measure(store: LibraryStore, library: Library, runs: Int = 9): List<Row> {
        val catalogue = OfflineCatalogue(store)
        val shelf = catalogue.shelf(library.onPhone)
        val page = library.albumIds[library.albumIds.size / 2]
        repeat(3) { catalogue.search("silver", shelf, library.onPhone); checkNotNull(catalogue.album(page, library.onPhone)) }
        return queries.map { q ->
            val found = catalogue.search(q, shelf, library.onPhone)
            val times = (1..runs).map { ms { catalogue.search(q, shelf, library.onPhone) } }.sorted()
            val idle = (1..runs).map { ms { catalogue.album(page, library.onPhone) } }.sorted()[runs / 2]
            val during = (1..runs).map {
                coroutineScope {
                    val search = async { catalogue.search(q, shelf, library.onPhone) }
                    delay(2)
                    val t = ms { catalogue.album(page, library.onPhone) }
                    search.await()
                    t
                }
            }.sorted()[runs / 2]
            Row(q, times[runs / 2], times.last(), found.artists.size, found.albums.size, found.songs.size, idle, during)
        }
    }

    private inline fun ms(block: () -> Unit): Double { val t = System.nanoTime(); block(); return (System.nanoTime() - t) / 1e6 }
}

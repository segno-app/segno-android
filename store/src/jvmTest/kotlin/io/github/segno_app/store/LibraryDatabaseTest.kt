package io.github.segno_app.store

import androidx.room.Room
import androidx.room.useWriterConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * OF-1a `library.db` on the JVM target with the bundled SQLite (real SQLite, plain JUnit). STORE-0's FTS cases, on the
 * index's FTS tables.
 */
class LibraryDatabaseTest {
    private val db = LibraryDatabase.open(Room.inMemoryDatabaseBuilder<LibraryDatabase>(), BundledSQLiteDriver(), Dispatchers.IO)
    private val dao = db.index()

    @After fun close() = db.close()

    private fun song(id: String, title: String, artist: String) =
        IdxSongRow(id, "al-$id", title, title, 1, 1, 100, null, null, "$title $artist".lowercase(), 1, 0, null, 0, null, "{}")

    private suspend fun upsertSongs(rows: List<IdxSongRow>) = rows.forEach { dao.upsertSong(it) }

    private suspend fun ids(q: String) = dao.songHits(prefixMatch(q.lowercase())).map { it.id }.sorted()

    @Test fun ftsIsWordPrefix() = runBlocking {
        upsertSongs(listOf(song("1", "Angel", "Massive Attack"), song("2", "Orange Crush", "R.E.M.")))
        assertEquals(listOf("1"), ids("ange"))
        assertEquals(listOf("1"), ids("mass ang"))
        assertEquals(listOf("2"), ids("crush"))
    }

    @Test fun upsertAndDeleteKeepFtsInSync() = runBlocking {
        upsertSongs(listOf(song("1", "Angel", "Massive Attack")))
        upsertSongs(listOf(song("1", "Teardrop", "Massive Attack")))
        assertEquals(emptyList<String>(), ids("angel"))
        assertEquals(listOf("1"), ids("tear"))
        dao.deleteSong("1")
        assertEquals(emptyList<String>(), ids("tear"))
    }

    @Test fun albumAndArtistIndexes() = runBlocking {
        dao.upsertAlbum(IdxAlbumRow("a", "Mezzanine", "Mezzanine", "M", "M", "Massive Attack", 1998, null, null, "c", null, 1, 0,
            "mezzanine massive attack", 1, 0, null, 0, null, "{}"))
        dao.upsertArtist(IdxArtistRow("ar", "Massive Attack", "Massive Attack", "M", "M", "massive attack", null, null, 1, 0, null, 0, null, "{}"))
        assertEquals(listOf("a"), dao.albumHits(prefixMatch("mezz")).map { it.id })
        assertEquals(listOf("ar"), dao.artistHits(prefixMatch("mass")).map { it.id })
    }

    @Test fun prefixMatchDropsOperators() {
        assertEquals("ange de", prefixMatch("ange de").replace("*", ""))
        assertEquals("a* or* b*", prefixMatch(" \"a\" or-b "))
        assertEquals("", prefixMatch("  -* "))
    }

    /** STORE-0: the query splits words where the FTS tokenizer does. */
    @Test fun searchFindsPunctuatedAndUnicodeText() = runBlocking {
        upsertSongs(listOf(song("rem", "Orange Crush", "R.E.M."), song("acdc", "Highway to Hell", "AC/DC"),
            song("hyph", "Under-Pressure", "Queen"), song("dash", "Intro – Outro", "Band"), song("quote", "Don’t Stop", "Band")))
        assertEquals(listOf("rem"), ids("r.e.m."))
        assertEquals(listOf("acdc"), ids("ac dc"))
        assertEquals(listOf("hyph"), ids("under pressure"))
        assertEquals(listOf("dash"), ids("intro-outro"))
        assertEquals(listOf("quote"), ids("don't"))
    }

    /** DB-2: a rebuild (clearing [LibraryDatabase.INDEX_TABLES]) clears the index and keeps every cache row (the kept sets too). */
    @Test fun aRebuildKeepsEveryCacheRow() = runBlocking {
        upsertSongs(listOf(song("1", "Angel", "Massive Attack")))
        db.cache().upsertSets(listOf(CacheSetRow("album/a", 0, 0, "{}"), CacheSetRow("album/c", 1, 0, "{}")))
        db.covers().upsertPlayed(listOf(PlayedAlbumRow("al-1")))
        val songs = db.useWriterConnection { c ->
            LibraryDatabase.INDEX_TABLES.forEach { table -> c.usePrepared("DELETE FROM `$table`") { s -> s.step() } }
            c.usePrepared("SELECT COUNT(*) FROM idx_songs") { s -> s.step(); s.getLong(0) }
        }
        assertEquals(0L, songs)
        assertEquals(2, db.cache().sets().size)
        assertEquals(listOf("al-1"), db.covers().played())
    }

    /** The schema of the current version is recorded in the repository (OF-1a). */
    @Test fun schemaOfCurrentVersionIsExported() {
        val file = File("schemas/io.github.segno_app.store.LibraryDatabase/${LibraryDatabase.VERSION}.json")
        assertTrue("missing ${file.path}", file.isFile)
        assertTrue(file.readText().contains("\"version\": ${LibraryDatabase.VERSION}"))
    }

    /** DB-1/DB-3: every table is either rebuildable index data or durable cache data, never both. */
    @Test fun everyTableIsEitherRebuildableOrCacheData() {
        val tables = Regex("\"tableName\":\\s*\"([^\"]+)\"")
            .findAll(File("schemas/io.github.segno_app.store.LibraryDatabase/${LibraryDatabase.VERSION}.json").readText())
            .map { it.groupValues[1] }.toSet()
        val rebuildable = LibraryDatabase.INDEX_TABLES.toSet()
        val cache = LibraryDatabase.CACHE_TABLES.toSet()
        assertTrue("no table in both lists", rebuildable.intersect(cache).isEmpty())
        assertEquals("each table has its rule", tables, rebuildable + cache)
        assertTrue(cache.all { it.startsWith("cache_") || it == "waveforms" })
    }
}

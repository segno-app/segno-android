package io.github.segno_app.core.library

import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import io.github.segno_app.store.LibraryDatabase
import io.github.segno_app.store.WaveformRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * `library.db` on the JVM (bundled SQLite, real files): colours, damage and versions. The index's own tests are
 * LibrarySyncTest, IndexReaderTest and the offline ones. A waveform is the probe row here (the colour tables went in v7).
 */
class LibraryStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private val opened = mutableListOf<LibraryStore>()
    private val dbFile by lazy { File(tmp.root, "library/acct/library.db") }

    private fun build(path: String): LibraryDatabase =
        LibraryDatabase.open(Room.databaseBuilder<LibraryDatabase>(path), BundledSQLiteDriver(), Dispatchers.IO)

    private fun store() = LibraryStore(dbFile, ::build).also { opened += it }

    @After fun closeAll() = opened.forEach { it.close() }

    /** The probe row: one waveform, written and read through [LibraryStore.use] (quiet: a failure is the fallback). */
    private suspend fun LibraryStore.saveProbe() = use(Unit) { it.waveforms().upsert(WaveformRow("so_probe", byteArrayOf(1, 2), 7)) }
    private suspend fun LibraryStore.probe(): Long? = use(null) { db -> db.waveforms().dates().singleOrNull { it.songId == "so_probe" }?.datedAt }

    @Test fun damagedFileStartsFreshAndLeavesMusicAlone() = runBlocking {
        val music = File(tmp.root, "music/acct/abc.orig").apply { parentFile.mkdirs(); writeBytes(ByteArray(64) { 7 }) }
        dbFile.parentFile.mkdirs()
        dbFile.writeBytes(ByteArray(8192) { (it * 31).toByte() })
        val store = store()
        store.saveProbe()
        assertEquals(1, store.rebuilds)
        assertTrue(File(dbFile.path + ".broken").isFile)
        assertEquals(7L, store.probe())
        assertTrue(music.isFile)
        assertEquals(64L, music.length())
    }

    @Test fun corruptionFoundLaterRebuildsOnTheNextUse() = runBlocking {
        val store = store()
        store.saveProbe()
        store.close()
        // Overwrite the middle of the file (the header stays valid, the pages do not).
        java.io.RandomAccessFile(dbFile, "rw").use { f -> f.seek(4096); f.write(ByteArray((f.length() - 4096).toInt()) { 0x55 }) }
        val again = store()
        again.saveProbe()
        assertEquals(7L, again.probe())
        assertTrue(again.rebuilds >= 1)
    }

    /**
     * The file holds the music cache's index, so only real damage sets it aside. A downgrade (or a missing
     * migration) fails each use and keeps the file as it is; the transaction rethrows.
     */
    @Test fun anotherSchemaVersionIsKeptAndOnlyFailsItsUses() = runBlocking {
        val first = store()
        first.saveProbe()
        first.close()
        BundledSQLiteDriver().open(dbFile.path).let { c -> c.execSQL("PRAGMA user_version = ${LibraryDatabase.VERSION + 1}"); c.close() }
        val second = store()
        assertNull(second.probe())
        assertTrue(runCatching { second.transact { } }.isFailure)
        assertEquals(0, second.rebuilds)
        assertFalse(File(dbFile.path + ".broken").exists())
        second.close()
        // The data is still there for a build that has the migration (here: the version put back).
        BundledSQLiteDriver().open(dbFile.path).let { c -> c.execSQL("PRAGMA user_version = ${LibraryDatabase.VERSION}"); c.close() }
        assertEquals(7L, store().probe())
    }

    /**
     * A frozen v1 file: the current version number but another schema (Room's identity check fails) is
     * kept like a missing migration: no quarantine, no rebuild, the file untouched, and each use fails without a crash.
     */
    @Test fun sameVersionOtherSchemaIsKeptAndOnlyFailsItsUses() = runBlocking {
        dbFile.parentFile.mkdirs()
        BundledSQLiteDriver().open(dbFile.path).let { c ->
            c.execSQL("CREATE TABLE pages (`key` TEXT PRIMARY KEY, body BLOB)")
            c.execSQL("INSERT INTO pages VALUES ('home', x'00')")
            c.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
            c.execSQL("INSERT INTO room_master_table VALUES (42, 'not-this-schema')")
            c.execSQL("PRAGMA user_version = ${LibraryDatabase.VERSION}")
            c.close()
        }
        val store = store()
        assertNull(store.probe())
        assertTrue(runCatching { store.transact { } }.isFailure)
        store.saveProbe()
        assertNull(store.probe())
        assertEquals(0, store.rebuilds)
        store.close()
        assertFalse(File(dbFile.path + ".broken").exists())
        // The rows are untouched (opening only switches the journal to WAL), ready for a build with the migration.
        BundledSQLiteDriver().open(dbFile.path).let { c ->
            assertEquals("not-this-schema", c.prepare("SELECT identity_hash FROM room_master_table").use { it.step(); it.getText(0) })
            assertEquals(1L, c.prepare("SELECT count(*) FROM pages WHERE `key` = 'home'").use { it.step(); it.getLong(0) })
            c.close()
        }
    }

    // ---- DB-1 integrity check at open ----

    private var boot: Int? = 5
    private val marker by lazy { File(dbFile.path + ".checked") }
    private fun bootStore() = LibraryStore(dbFile, ::build, bootCount = { boot }).also { opened += it }

    /** Overwrites the pages of the waveforms table and its indexes: the file opens, its reads fail with SQLITE_CORRUPT. */
    private fun corruptWaveforms() {
        val (pageSize, roots) = BundledSQLiteDriver().open(dbFile.path).let { c ->
            val size = c.prepare("PRAGMA page_size").use { it.step(); it.getLong(0) }
            val roots = c.prepare("SELECT rootpage FROM sqlite_master WHERE tbl_name = 'waveforms' AND rootpage > 0")
                .use { s -> buildList { while (s.step()) add(s.getLong(0)) } }
            c.close()
            size to roots
        }
        assertTrue(roots.isNotEmpty())
        java.io.RandomAccessFile(dbFile, "rw").use { f ->
            for (page in roots) { f.seek((page - 1) * pageSize); f.write(ByteArray(pageSize.toInt()) { 0x55 }) }
        }
    }

    @Test fun db1APlainReopenRunsNoCheck() = runBlocking {
        val first = bootStore()
        first.saveProbe()
        assertEquals("no marker yet", 1, first.checks)
        first.close()
        val again = bootStore()
        assertEquals(7L, again.probe())
        assertEquals(0, again.checks)
    }

    @Test fun db1ARebootChecksAtTheNextOpen() = runBlocking {
        bootStore().apply { saveProbe(); close() }
        boot = 6
        val again = bootStore()
        assertEquals(7L, again.probe())
        assertEquals(1, again.checks)
        again.close()
        assertEquals("checked once per boot", 0, bootStore().also { it.probe() }.checks)
    }

    @Test fun db1AMissingOrUnreadableMarkerOrUnknownBootChecks() = runBlocking {
        bootStore().apply { saveProbe(); close() }
        marker.delete()
        assertEquals(1, bootStore().also { it.probe(); it.close() }.checks)
        marker.writeText("x")
        assertEquals(1, bootStore().also { it.probe(); it.close() }.checks)
        boot = null
        assertEquals(1, bootStore().also { it.probe(); it.close() }.checks)
        assertEquals("the JVM default checks every open", 1, store().also { it.probe() }.checks)
    }

    /** A corruption error in a read (no check at open) runs the check; it fails, and the next open checks again. */
    @Test fun db1ACorruptionErrorIsCheckedAndTheNextOpenChecksAgain() = runBlocking {
        bootStore().apply { saveProbe(); close() }
        corruptWaveforms()
        val damaged = bootStore()
        assertNull(damaged.probe())
        assertEquals(1, damaged.checks)
        assertEquals(1, damaged.rebuilds)
        assertFalse(marker.exists())
        damaged.close()
        val next = bootStore()
        assertNull("a fresh file", next.probe())
        assertEquals(1, next.checks)
        assertTrue(File(dbFile.path + ".broken").isFile)
    }

    /** An observer's read that hits damage gets the same check: the file is set aside and the observer reads the fresh one. */
    @Test(timeout = 20_000) fun db1AnObserverReadHittingDamageSetsTheFileAside() = runBlocking {
        bootStore().apply { saveProbe(); close() }
        corruptWaveforms()
        val store = bootStore()
        val rows = kotlinx.coroutines.withTimeout(10_000) { store.observe("waveforms") { it.waveforms().dates().size }.first() }
        assertEquals(0, rows)
        assertEquals(1, store.rebuilds)
    }

    /** Android's SQLiteDatabaseCorruptException by name: its default error handler has closed and deleted the file. */
    private class SQLiteDatabaseCorruptException : RuntimeException()

    private fun androidCorruptionHandler(db: LibraryDatabase): Nothing {
        db.close()
        for (suffix in listOf("", "-wal", "-shm", "-journal")) File(dbFile.path + suffix).delete()
        throw SQLiteDatabaseCorruptException()
    }

    /** DB-1: a corruption error whose check cannot run (closed handle, deleted file) is damage: a fresh file, not a dead handle. */
    @Test fun db1ACorruptionErrorAfterTheHandlerClosedTheFileStartsFresh() = runBlocking {
        val store = bootStore()
        store.saveProbe()
        assertNull(store.use(null) { androidCorruptionHandler(it) })
        assertEquals(1, store.rebuilds)
        assertNull("a fresh file", store.probe())
        store.saveProbe()
        assertEquals(7L, store.probe())
    }

    @Test(timeout = 20_000) fun db1AnObserverAfterTheHandlerClosedTheFileFollowsAFreshOne() = runBlocking {
        val store = bootStore()
        store.saveProbe()
        var reads = 0
        val rows = kotlinx.coroutines.withTimeout(10_000) {
            store.observe("waveforms") { db -> if (reads++ == 0) androidCorruptionHandler(db); db.waveforms().dates().size }.first()
        }
        assertEquals(0, rows)
        assertEquals(1, store.rebuilds)
    }

    @Test fun cacheWritesSyncEveryCommit() = runBlocking {
        val level = store().transact { db -> db.useReaderConnection { c -> c.usePrepared("PRAGMA synchronous") { it.step(); it.getLong(0) } } }
        assertEquals("FULL", 2L, level)
        val after = store().use(-1L) { db -> db.useWriterConnection { c -> c.usePrepared("PRAGMA synchronous") { it.step(); it.getLong(0) } } }
        assertEquals("NORMAL again for the other writes", 1L, after)
    }
}

package io.github.segno_app.core.library

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.github.segno_app.core.testing.OfflineSearchScale
import io.github.segno_app.store.LibraryDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** OF-1d: offline Search on a synthetic 20,000-song cache (JVM numbers). */
class OfflineSearchScaleTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun searchOnALargeCache() = runBlocking {
        val store = LibraryStore(File(tmp.root, "library.db"), { path ->
            LibraryDatabase.open(Room.databaseBuilder<LibraryDatabase>(path), BundledSQLiteDriver(), Dispatchers.IO)
        })
        try {
            val library = OfflineSearchScale.fill(store)
            val rows = OfflineSearchScale.measure(store, library)
            val log = java.util.logging.Logger.getLogger("OF-1d")
            rows.forEach { log.info("jvm $it") }
            assertTrue(rows.all { it.songs > 0 })
        } finally { store.close() }
    }
}

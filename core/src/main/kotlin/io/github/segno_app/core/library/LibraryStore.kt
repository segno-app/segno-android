package io.github.segno_app.core.library

import androidx.room.immediateTransaction
import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import io.github.segno_app.store.LibraryDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * OF-1 `library.db` of one account (server + user): the Segno library index (`idx_*`, ADR-014) and the music cache's
 * index. Opened lazily, off the main thread, on first use.
 *
 * DB-1: the file also holds the music cache's index ([transact], `CacheIndexDb`), so it is durable. Only as a last
 * resort, a damaged file (SQLITE_CORRUPT, SQLITE_NOTADB or a failed integrity check, also later) is renamed aside
 * (`library.db.broken`, one kept) and a fresh one starts silently. Any other failure to open (a missing migration, a
 * downgrade, a full disk) leaves the file alone and only fails the current use. A fresh file has no cache state row, which the music
 * cache reads as "no index": it adopts the audio files it finds and deletes none. Errors of [use] never reach the
 * caller: reads return their fallback, writes are dropped (class names only in the log); [transact] rethrows.
 *
 * DB-1 integrity check: the open runs `PRAGMA quick_check` only after a possibly unclean shutdown. Process death is the
 * normal end of an Android app and WAL survives it, so it does not count; a reboot does (power loss, an OS crash). A
 * marker next to the file (`library.db.checked`) holds the [bootCount] of the last passed check; the open checks when
 * the boot count differs or is unknown, or the marker is missing or unreadable. A check removes the marker first and
 * writes it again only when it passes, so a corruption error whose check failed or never finished is checked again at
 * the next open; setting a file aside removes it too. Without a check the open still makes a first real connection, so
 * an unreadable file or a failed migration surfaces there as with a check. A corruption error later (in [use],
 * [transact] or an [observe] read) runs the check and sets the file aside if it fails.
 */
class LibraryStore(
    val file: File,
    /** Builds the Room database at a path (AndroidSQLiteDriver on the phone, BundledSQLiteDriver in JVM tests). */
    private val build: (path: String) -> LibraryDatabase,
    private val log: (String) -> Unit = {},
    /** DB-1: the device's boot count (read off the main thread at the first open); null (unknown) checks every open. */
    private val bootCount: () -> Int? = { null },
) {
    private val mutex = Mutex()
    private var db: LibraryDatabase? = null
    @Volatile private var closed = false
    val isClosed: Boolean get() = closed
    private val closedSignal = CompletableDeferred<Unit>()
    /** Rebuilds after damage (tests). */
    @Volatile var rebuilds = 0
        private set
    /** `quick_check` runs (tests). */
    @Volatile internal var checks = 0
        private set
    /** DB-1: the boot count of the last passed check. */
    private val marker = File(file.path + ".checked")
    private val boot by lazy { runCatching(bootCount).getOrNull() }

    /** Runs [block] on the open database; on any failure returns [fallback], and rebuilds the file if it is damaged. */
    suspend fun <T> use(fallback: T, block: suspend (LibraryDatabase) -> T): T = mutex.withLock {
        if (closed) return fallback
        // Opening, renaming a damaged file and the queries all run on IO, whatever thread the caller is on.
        withContext(Dispatchers.IO) {
            try {
                block(openLocked())
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                log("library.db: ${e.javaClass.simpleName}")
                if (!healthyLocked(e)) rebuildLocked()
                fallback
            }
        }
    }

    /**
     * DB-1: runs [block] in one immediate write transaction and rethrows any failure: the music cache must know when its
     * write did not land (it then does not move or delete files). A damaged file is still set aside as in [use].
     */
    suspend fun <T> transact(block: suspend (LibraryDatabase) -> T): T = mutex.withLock {
        if (closed) throw java.io.IOException("library.db closed")
        withContext(Dispatchers.IO) {
            try {
                val database = openLocked()
                database.useWriterConnection { connection ->
                    // DB-1: Room's WAL default (synchronous=NORMAL) may lose the last commit on power loss while a file
                    // rename after it survives; FULL syncs every commit. Only the writer connection writes.
                    connection.usePrepared("PRAGMA synchronous = FULL") { it.step() }
                    // Back to Room's NORMAL afterwards, so the other writes keep their speed.
                    try { connection.immediateTransaction { block(database) } }
                    finally { runCatching { connection.usePrepared("PRAGMA synchronous = NORMAL") { it.step() } } }
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                log("library.db cache write: ${e.javaClass.simpleName}")
                if (!healthyLocked(e)) rebuildLocked()
                throw e
            }
        }
    }

    /**
     * ADR-014 §4: [read] now and again after every write to one of [tables] (Room's invalidation tracker). The
     * reads bypass [use]'s lock (Room's reader connections; WAL lets them run beside a sync write) and are not fallbacks:
     * a failed read ends the flow (class name only in the log), unless it was a corruption error and DB-1's check sets
     * the file aside. When the file is set aside as damaged, the flow follows
     * the fresh file; it ends only when the store closes (sign-out, account change) or the file cannot be
     * opened, so no reader outlives its database.
     */
    fun <T> observe(vararg tables: String, read: suspend (LibraryDatabase) -> T): kotlinx.coroutines.flow.Flow<T> =
        kotlinx.coroutines.flow.channelFlow {
            while (!closed) {
                val (database, setAside) = use(null) { it to reopened } ?: break
                val reader = launch {
                    try {
                        database.invalidationTracker.createFlow(*tables).collectLatest { send(read(database)) }
                    } catch (e: CancellationException) { throw e } catch (e: Exception) {
                        // DB-1: a corruption error here gets the check of [use] (the open may not have run one).
                        if (isCorruption(e)) mutex.withLock { if (!closed && !setAside.isCompleted && !healthyLocked(e)) rebuildLocked() }
                        // A read that raced the quarantine closing its file is not a failure: the next file is read.
                        if (!setAside.isCompleted || closed) throw e
                    }
                }
                select<Unit> { reader.onJoin { }; closedSignal.onAwait { }; setAside.onAwait { } }
                reader.cancel()
                if (closed || !setAside.isCompleted) break
            }
        }.catch { e -> log("library.db observe: ${e.javaClass.simpleName}") }.flowOn(Dispatchers.IO)

    /** Sets the open file aside as [use] does on damage (tests of the observers' quarantine path). */
    internal suspend fun quarantineNow() = mutex.withLock { quarantine() }

    /** Completed when the open database is set aside (quarantine): the observers of that file end. */
    @Volatile private var reopened = CompletableDeferred<Unit>()

    private suspend fun openLocked(): LibraryDatabase {
        db?.let { return it }
        file.parentFile?.mkdirs()
        val opened = try { buildProbed() } catch (e: CancellationException) { throw e } catch (e: Exception) {
            // DB-1: only real damage sets the file aside. Anything else (a missing migration, a downgrade, an identity
            // mismatch, a full disk, a file that cannot be opened now) fails this use and keeps the file as it is.
            if (!isCorruption(e)) { log("library.db cannot be opened now: ${e.javaClass.simpleName}"); throw e }
            log("library.db damaged, starting fresh: ${e.javaClass.simpleName}")
            quarantine()
            buildProbed()
        }
        if (closed) { runCatching { opened.close() }; throw java.io.IOException("closed") }
        db = opened
        return opened
    }

    private suspend fun buildProbed(): LibraryDatabase {
        val database = build(file.path)
        try {
            if (checkDue()) check(database)
            // DB-1: no check due: the first real connection (Room's open and migration, the schema page) still runs here.
            else database.useReaderConnection { it.usePrepared("SELECT count(*) FROM sqlite_master") { s -> s.step() } }
        } catch (e: Exception) { runCatching { database.close() }; throw e }
        return database
    }

    /** DB-1: whether the open runs `quick_check`: unless the marker names the current boot. */
    private fun checkDue(): Boolean {
        val current = boot ?: return true
        return runCatching { marker.readText().trim().toInt() }.getOrNull() != current
    }

    /** A failed `quick_check`: the file is damaged. */
    private class IntegrityFailure : IllegalStateException("integrity check failed")

    /** DB-1: `quick_check`; the marker is gone while it runs and comes back only when it passes. */
    private suspend fun check(database: LibraryDatabase) {
        marker.delete()
        checks++
        val result = database.useReaderConnection { connection ->
            connection.usePrepared("PRAGMA quick_check") { statement -> if (statement.step()) statement.getText(0) else "" }
        }
        if (result != "ok") throw IntegrityFailure()
        boot?.let { current -> runCatching { marker.writeText(current.toString()) } }
    }

    /**
     * False only when the open file is damaged (corrupt, not a database, or a failed `quick_check`) after [error]. DB-1:
     * after a corruption error, a check that cannot run at all or a missing file also counts as damage: Android's
     * default error handler closes the database and deletes the file on SQLITE_CORRUPT before the error arrives here.
     */
    private suspend fun healthyLocked(error: Throwable): Boolean {
        val current = db ?: return true
        val corrupt = isCorruption(error)
        if (corrupt && !file.exists()) return false
        return try { check(current); true } catch (e: CancellationException) { throw e } catch (e: Exception) { !corrupt && !isCorruption(e) }
    }

    private fun rebuildLocked() {
        log("library.db damaged, starting fresh")
        quarantine()
    }

    /** Moves the damaged file aside (one copy kept) with its journal files; the next use builds a fresh database. */
    private fun quarantine() {
        rebuilds++
        reopened.complete(Unit)
        reopened = CompletableDeferred()
        db?.let { runCatching { it.close() } }
        db = null
        marker.delete()
        val broken = File(file.path + ".broken")
        broken.delete()
        if (file.exists() && !file.renameTo(broken)) file.delete()
        for (suffix in listOf("-wal", "-shm", "-journal")) File(file.path + suffix).delete()
    }

    /** Closes the database file (may checkpoint the WAL): call it off the main thread. */
    fun close() {
        closed = true
        closedSignal.complete(Unit)
        db?.let { runCatching { it.close() } }
        db = null
    }
}

/**
 * DB-1: whether [error] (or a cause) is real damage: SQLITE_CORRUPT (11), SQLITE_NOTADB (26) or a failed `quick_check`.
 * The Android driver throws `SQLiteDatabaseCorruptException`; the bundled one an `SQLiteException` naming the code.
 */
internal fun isCorruption(error: Throwable): Boolean = generateSequence(error) { it.cause }.take(8).any { e ->
    e.javaClass.simpleName == "IntegrityFailure" || e.javaClass.simpleName.contains("Corrupt") ||
        CORRUPTION.containsMatchIn(e.message.orEmpty())
}

private val CORRUPTION = Regex("SQLITE_CORRUPT|SQLITE_NOTADB|code:? ?(11|26)\\b|not a database|malformed", RegexOption.IGNORE_CASE)

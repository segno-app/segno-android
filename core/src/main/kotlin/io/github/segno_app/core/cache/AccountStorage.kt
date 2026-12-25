package io.github.segno_app.core.cache

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * OF-1e: the phone keeps the offline storage of one account (Segno `server.id` + `user.id`, `SegnoAccount.key`).
 *
 * - A verified sign-in as the same account reconnects to its own folders: nothing is deleted or downloaded again.
 * - A verified sign-in as another account first deletes everything account-bound of every other key (music cache with
 *   its parts, sets, pending state and waveforms; `library.db` with WAL/SHM (also the library pages); own-queue copies; the picture
 *   cache; plus the in-process stores via [InProcess]). App settings (with recent servers and plain-http
 *   consents) and developer switches are not here and are never touched.
 * - Leftovers of other keys go in the same pass.
 * - Sign-out and a failed or cancelled sign-in never call this.
 *
 * Crash safety: a marker naming the account to keep is written before anything is deleted and removed only after the
 * pass completed; [resume] finishes an interrupted pass at the next start (before the session is restored). An
 * unreadable marker deletes nothing (fail closed for data; the next sign-in finds the leftovers on disk anyway).
 *
 * Only names this app writes are touched: `<dir>/<16 hex>` folders, `queue/<16 hex>.json*` and `cache/artwork`.
 * Blocking file work runs on [io]; calls are serialised.
 */
class AccountStorage(
    private val noBackup: File,
    private val cache: File,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val log: (String) -> Unit = {},
) {
    /** Account-bound state held by objects in this process (caches of other keys, playback colour); [key] stays. */
    fun interface InProcess { suspend fun keepOnly(key: String) }

    /** What a pass did (tests and the log; no names or addresses). */
    data class Result(val accountChanged: Boolean, val deleted: List<String>, val complete: Boolean)

    private val mutex = Mutex()
    private val marker get() = File(noBackup, MARKER)
    private val lastKeyFile get() = File(noBackup, LAST_KEY)

    /** After a verified sign-in as [key] (before the session is published). Never throws for a file problem. */
    suspend fun signedIn(key: String, inProcess: InProcess = InProcess {}): Result = mutex.withLock {
        withContext(io) {
            val previous = runCatching { lastKeyFile.takeIf { it.isFile }?.readText()?.trim() }.getOrNull()?.takeIf { KEY.matches(it) }
            val accountChanged = previous != null && previous != key
            if (!accountChanged && otherKeyEntries(key).isEmpty()) {
                // Never leave a marker of an earlier pass: it would name another account.
                runCatching { marker.delete() }
                writeLastKey(key)
                return@withContext Result(false, emptyList(), true)
            }
            // Before the first deletion, so an interrupted pass resumes with the same account.
            // The picture cache only goes for a real account change.
            runCatching { writeAtomically(marker, "$key\n${if (accountChanged) 1 else 0}\n") }
                .onFailure { log("OF-1e: wipe marker not written: ${it.javaClass.simpleName}") }
            wipe(key, accountChanged, inProcess)
        }
    }

    /**
     * At start, before the session is restored: finish a pass that was interrupted. Null when none was pending.
     * [storedKey] is the account of the stored login: a marker that names another account is dropped without
     * deleting anything, as is any marker when no login is stored.
     */
    suspend fun resume(storedKey: String?, inProcess: InProcess = InProcess {}): Result? = mutex.withLock {
        withContext(io) {
            if (!marker.isFile) return@withContext null
            val lines = runCatching { marker.readText().lines().map(String::trim) }.getOrNull().orEmpty()
            val key = lines.getOrNull(0)?.takeIf { KEY.matches(it) }
            if (key == null) {
                // Unknown account to keep: delete nothing.
                log("OF-1e: unreadable wipe marker dropped")
                marker.delete()
                return@withContext Result(false, emptyList(), false)
            }
            if (storedKey != key) {
                // The signed-in account is not the one this pass was for: its data must stay.
                log("OF-1e: stale wipe marker dropped")
                marker.delete()
                return@withContext Result(false, emptyList(), false)
            }
            wipe(key, lines.getOrNull(1) == "1", inProcess)
        }
    }

    /** True while a pass is pending (an interrupted one, until [resume] completed it). */
    fun pending(): Boolean = marker.isFile

    private suspend fun wipe(key: String, pictures: Boolean, inProcess: InProcess): Result {
        val deleted = mutableListOf<String>()
        var complete = true
        try { inProcess.keepOnly(key) } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            complete = false
            log("OF-1e: in-process stores not cleared: ${error.javaClass.simpleName}")
        }
        val picture = if (pictures) listOf(File(cache, PICTURE_CACHE)).filter { it.exists() } else emptyList()
        for (entry in otherKeyEntries(key) + picture) {
            val ok = if (entry.isDirectory) entry.deleteRecursively() else entry.delete() || !entry.exists()
            if (ok) deleted += entry.relativeName() else { complete = false; log("OF-1e: could not delete ${entry.relativeName()}") }
        }
        if (complete) {
            writeLastKey(key)
            marker.delete()
        }
        return Result(true, deleted, complete)
    }

    /** Folders and files of keys other than [key] (only names this app writes). */
    private fun otherKeyEntries(key: String): List<File> {
        val folders = KEYED_FOLDERS.flatMap { name ->
            File(noBackup, name).listFiles().orEmpty().filter { it.isDirectory && KEY.matches(it.name) && it.name != key }
        }
        val queues = File(noBackup, QUEUE).listFiles().orEmpty().filter { file ->
            val owner = QUEUE_FILE.matchEntire(file.name)?.groupValues?.get(1)
            owner != null && owner != key
        }
        return folders + queues
    }

    private fun writeLastKey(key: String) {
        runCatching { if (lastKeyFile.takeIf { it.isFile }?.readText() != key) writeAtomically(lastKeyFile, key) }
            .onFailure { log("OF-1e: account key not saved: ${it.javaClass.simpleName}") }
    }

    private fun writeAtomically(file: File, text: String) {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(temp).use { out -> out.write(text.toByteArray()); out.fd.sync() }
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun File.relativeName(): String = (parentFile?.name?.let { "$it/" } ?: "") + name

    companion object {
        /** `no_backup/<name>/<key>/`: the music cache (CA-2; with parts, sets, pending state, waveforms), `library.db` (with the library pages since DB-2). */
        val KEYED_FOLDERS = listOf("music", "library")
        const val QUEUE = "queue"
        /** `cache/artwork`: the picture cache, whose file names hash the server + user (CoverArtFetcher). */
        const val PICTURE_CACHE = "artwork"
        const val MARKER = "account-wipe"
        const val LAST_KEY = "account-key"
        private val KEY = Regex("[0-9a-f]{16}")
        /** AA-3 queue copy plus a crashed write's `.tmp`. */
        private val QUEUE_FILE = Regex("([0-9a-f]{16})\\.json(\\.tmp)?")
    }
}

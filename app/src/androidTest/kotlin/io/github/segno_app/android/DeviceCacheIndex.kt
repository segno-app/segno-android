package io.github.segno_app.android

import io.github.segno_app.core.cache.CacheIndexDb
import io.github.segno_app.core.cache.CachePolicy
import io.github.segno_app.core.cache.FreeSpace
import io.github.segno_app.core.cache.TrackCache
import io.github.segno_app.core.library.LibraryStore
import io.github.segno_app.store.LibraryDatabase
import kotlinx.coroutines.Dispatchers
import java.io.File

/**
 * DB-1 for device tests that build their own [TrackCache]: its index in a `library.db` inside the cache folder
 * (`.index/`, never listed as music), so deleting the folder deletes the index with it. One store per folder, as one
 * process has; a new cache on the same folder is a restart.
 */
object DeviceCacheIndex {
    private val stores = HashMap<String, LibraryStore>()

    @Synchronized fun store(directory: File): LibraryStore {
        val file = File(directory, ".index/library.db").absoluteFile
        stores[file.path]?.takeIf { !it.isClosed && file.isFile }?.let { return it }
        stores.remove(file.path)?.let { runCatching { it.close() } }
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        return LibraryStore(file, { path ->
            LibraryDatabase.open(androidx.room.Room.databaseBuilder<LibraryDatabase>(context, path),
                androidx.sqlite.driver.AndroidSQLiteDriver(), Dispatchers.IO)
        }).also { stores[file.path] = it }
    }
}

/** A device test's own [TrackCache] on [directory] (index in [DeviceCacheIndex]). */
fun deviceTrackCache(
    directory: File,
    freeSpace: FreeSpace = FreeSpace.of(directory),
    deletes: java.util.concurrent.Executor = java.util.concurrent.Executor { it.run() },
    policy: () -> CachePolicy = { CachePolicy.DEFAULT },
    wall: () -> Long = System::currentTimeMillis,
): TrackCache = TrackCache(directory, CacheIndexDb { DeviceCacheIndex.store(directory) }, freeSpace, deletes, policy, wall = wall)

/**
 * The reconcile evicts a copy without a hash, or with another one: the `file.contentHash` the index has
 * for [songId]. A synthetic library song has the fake's hash of its original (what the index row says); any other song
 * (an [io.github.segno_app.core.testing.FakeSegnoMedia.originalOverrides] entry) is read from [store] once its row is there.
 */
fun indexContentHash(store: LibraryStore?, songId: String, timeoutMs: Long = 20_000): String {
    io.github.segno_app.core.testing.SyntheticLibrary.albums.flatMap { it.tracks }.firstOrNull { it.id == songId }
        ?.let { return io.github.segno_app.core.testing.FakeSegnoMedia().contentHash(it) }
    val end = System.nanoTime() + timeoutMs * 1_000_000
    while (true) {
        kotlinx.coroutines.runBlocking { store?.use(null) { it.index().songHashes(listOf(songId)).firstOrNull()?.contentHash } }?.let { return it }
        check(System.nanoTime() < end) { "no index hash for $songId" }
        Thread.sleep(100)
    }
}

/** Plants [bytes] as [key]'s cached copy with the index's `contentHash` ([indexContentHash]), as a real download is. */
fun plantCopy(cache: TrackCache, key: io.github.segno_app.core.cache.TrackKey, bytes: ByteArray, store: LibraryStore?,
    contentType: String? = null, format: io.github.segno_app.core.cache.SongFormat = io.github.segno_app.core.cache.SongFormat(),
    meta: io.github.segno_app.core.cache.TrackMeta? = null): Boolean {
    val hash = indexContentHash(store, key.songId)
    return cache.begin(key)!!.use { it.output.write(bytes); it.commit(contentType, format, meta, contentHash = hash) }
}

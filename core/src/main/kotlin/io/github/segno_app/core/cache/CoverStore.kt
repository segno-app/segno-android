package io.github.segno_app.core.cache

import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import io.github.segno_app.core.segno.CoverClass

/**
 * ART-1: the account's one durable artwork store (`no_backup/music/<key>/covers/`), merging the picture cache and the
 * OF-1c1 kept-cover store. Every cover size the app asks the server for is kept as delivered, keyed by the stable cover
 * id plus size (`<sha1("cover:<id>")>-<size>`, never a URL), never in backups, **never evicted and without a cap**: it
 * sits on the same disk as the music, so it counts against Keep free space like kept music, and songs give way
 * ([TrackCache.putCover]). Only the OF-1e account wipe (the whole `music/<key>` folder) removes it.
 *
 * DB-2: its index ([CoverIndex], the `cache_played_albums` table of `library.db`) holds the albums played on this phone,
 * whose [WANTED] copies [fill] completes. (ADR-015 §6): a Segno `coverId` names one image for good, so there is
 * no revalidation and no stamp (v4 dropped `cache_cover_stamps`). Reads never touch the network.
 */
class CoverStore(
    val directory: File,
    private val index: CoverIndex = CoverIndex.Memory(),
    /** Whether [Long] more bytes fit above the Keep free space line (CA-3): a write never pushes free space below it. */
    private val room: (Long) -> Boolean = { true },
    /** OF-1e-b: the owning cache was retired before the account wipe; nothing is written any more. */
    private val retired: () -> Boolean = { false },
) {
    companion object {
        /**
         * One file per cover and class ([CoverClass]); the 1024 name is the [SESSION] slot.
         */
        val SMALL = CoverClass.SMALL.wanted
        /** Grids and shelves; the accent's source (ART-1). */
        val MEDIUM = CoverClass.MEDIUM.wanted
        /** Now Playing, the album header, the artist banner, the session cover. */
        val LARGE = CoverClass.LARGE.wanted
        /** The sizes the app asks the server for, ascending: one per class. */
        val SIZES = CoverClass.entries.map { it.wanted }
        /**
         * The session cover's copy, held to the hosts' 1024 px ceiling: written once per cover
         * when the large copy had to be re-encoded, read before any fetch. Not a class: never asked of the server.
         */
        const val SESSION = 1024
        /**
         * ADR-015 §6: the key of an original fetched because the server offers no renditions
         * (`covers.sizes: []`): stored once, it answers every size of its cover (decoded down where it is shown).
         */
        const val ORIGINAL = Int.MAX_VALUE
        /** Segno's generated playlist pictures (`pg_…`); a playlist edit gives a new id, so old copies are pruned. */
        const val GENERATED_PREFIX = "pg_"
        private const val PICTURES = "playlist-pictures.txt"
        /** What a played or kept album gets (ART-1); offline, a small request reads the medium copy (decoded down). */
        val WANTED = listOf(MEDIUM, LARGE)
        fun base(id: String): String = MessageDigest.getInstance("SHA-1").digest("cover:$id".toByteArray()).toHexString()
        /** A rendition's file: its renderer version's tag (§6.5 `covers.version`); `original` is content-addressed. */
        private fun name(id: String, size: Int, tag: String = "") = if (size == ORIGINAL) "${base(id)}-original" else "${base(id)}-$size$tag"
        /** The file-name tag of a renderer [version] ("" when the server names no version). */
        fun tagOf(version: String?): String = version?.let { v ->
            "-v" + MessageDigest.getInstance("SHA-1").digest(v.toByteArray()).copyOf(4).toHexString() } ?: ""
        private const val TAGS = "renderer-versions.txt"
        private fun recordable(value: String) = value.isNotEmpty() && value.none { it == '\t' || it == '\n' || it == '\r' }
    }

    /** Image bytes from somewhere other than the store. Implementations return only verified images, or null. */
    interface Source {
        /** The old picture cache's copy (written while the account had no store, or the store refused it), no network. */
        fun cached(id: String, size: Int): ByteArray?
        /** One network fetch. */
        suspend fun fetch(id: String, size: Int): ByteArray?
        /** The size the bytes fetched for [size] are stored as: [ORIGINAL] while the server offers no renditions. */
        fun storedAs(size: Int): Int = size
        /** §6.5 `covers.version` now (null: unknown, the store keeps its own). */
        fun version(): String? = null
    }

    /** Bytes of the copies on disk, kept in memory once counted ([open] or the first [sizeBytes]), moved by every write. */
    @Volatile private var total: Long? = null
    private var loaded = false
    private val played = LinkedHashSet<String>()

    /**
     * §6.5 `covers.version`: the server's renderer version; copies are written under its tag. A copy of an
     * older renderer stays usable (offline above all) until the current one replaces it ([current] tells them apart).
     */
    @Volatile var version: String? = null
    private val tag get() = tagOf(version)
    private val tagList get() = File(directory, TAGS)
    /** Every tag written so far, newest first (older renderers' copies are still read). */
    private fun tags(): List<String> = runCatching { tagList.takeIf { it.isFile }?.readLines()?.filter { it.isNotBlank() } }.getOrNull().orEmpty()

    private fun usable(f: File) = f.takeIf { it.isFile && it.length() > 0 }
    /** The copy of [size] of the current renderer, else the [ORIGINAL] (which stands for every size). */
    private fun currentFile(id: String, size: Int): File? = usable(File(directory, name(id, size, tag)))
        ?: if (size != ORIGINAL) usable(File(directory, name(id, ORIGINAL))) else null
    /** The current copy, else one of an older renderer (or of builds before renderer versions). */
    private fun file(id: String, size: Int): File? = currentFile(id, size)
        ?: if (size == ORIGINAL) null else (tags() + "").asSequence().filter { it != tag }.firstNotNullOfOrNull { usable(File(directory, name(id, size, it))) }
    private fun copies() = directory.listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(".tmp") && it.name != PICTURES && it.name != TAGS }

    /** Whether the current renderer's copy of [size] is here (an older one is fetched again while online). */
    fun hasCurrent(id: String, size: Int) = currentFile(id, size) != null
    /** The current renderer's exact copy. */
    fun current(id: String, size: Int): File? = currentFile(id, size)
    /** The current renderer's smallest copy above [size]. */
    fun largerCurrent(id: String, size: Int): File? = SIZES.filter { it > size }.firstNotNullOfOrNull { currentFile(id, it) }

    /** Segno's playlist pictures stored here (ids `pg_…`): the list [pruneGenerated] checks. */
    private val pictureList get() = File(directory, PICTURES)
    private fun pictures(): MutableSet<String> =
        runCatching { pictureList.takeIf { it.isFile }?.readLines()?.filter { it.isNotBlank() }?.toMutableSet() }.getOrNull() ?: mutableSetOf()

    /**
     * Drops the copies of Segno's playlist pictures that no playlist names any more ([named]: every playlist's cover id in
     * the index; a playlist edit mints a new picture id). Run with the cover fill (maintenance). The count removed.
     */
    @Synchronized fun pruneGenerated(named: Set<String>): Int {
        val ids = pictures()
        val gone = ids - named
        if (gone.isEmpty()) return 0
        val allTags = (tags() + "").distinct()
        for (id in gone) for (size in SIZES + SESSION + ORIGINAL) for (t in allTags) File(directory, name(id, size, t)).takeIf { it.isFile }?.let { f ->
            val length = f.length(); if (f.delete()) total = total?.minus(length) }
        runCatching { pictureList.writeText((ids - gone).joinToString("\n")) }
        return gone.size
    }

    fun has(id: String, size: Int) = file(id, size) != null

    /** The stored copy of exactly [size]. */
    fun exact(id: String, size: Int): File? = file(id, size)

    /** The smallest stored copy above [size] (decoded down). */
    fun larger(id: String, size: Int): File? = SIZES.filter { it > size }.firstNotNullOfOrNull { file(id, it) }

    /** A copy a browse tile can be drawn from without the network: any class's copy, not the session slot. */
    fun stored(id: String): Boolean = SIZES.any { file(id, it) != null }

    /** The exact size, else the smallest stored copy above it. */
    fun lookup(id: String, size: Int): File? = exact(id, size) ?: larger(id, size)

    /**
     * The lookup before the network (OF-1c1): the store's exact size, then the old picture cache's exact copy ([picture],
     * which the caller moves into the store), then the store's larger copy, so a small request never decodes a large file.
     */
    fun <T : Any> beforeNetwork(id: String, size: Int, read: (File) -> T?, picture: () -> T?): T? =
        exact(id, size)?.let(read) ?: picture() ?: larger(id, size)?.let(read)

    /** The offline fallback once nothing else answered: the largest stored copy below [size], at least a quarter of it. */
    fun fallback(id: String, size: Int): File? =
        SIZES.filter { it < size && it * 4 >= size }.sortedDescending().firstNotNullOfOrNull { file(id, it) }

    /**
     * Reads the index and drops temp files of an interrupted write; counts the copies. The music cache's init (IO).
     */
    @Synchronized fun open() {
        directory.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }.forEach { it.delete() }
        ensureLoaded()
        total = copies().sumOf { it.length() }
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        val saved = runCatching { index.load() }.getOrNull() ?: return
        played.addAll(saved.played)
    }

    /** Writes a copy (atomically, a unique temp file) when it fits above the line; false otherwise. */
    @Synchronized fun put(id: String, size: Int, bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || size <= 0 || retired()) return false
        ensureLoaded()
        val tag = if (size == ORIGINAL) "" else this.tag
        val target = File(directory, name(id, size, tag))
        val old = if (target.isFile) target.length() else 0L
        val grows = bytes.size - old
        if (grows > 0 && !room(grows)) return false
        directory.mkdirs()
        val temp = File.createTempFile(target.name + "-", ".tmp", directory)
        try {
            temp.writeBytes(bytes)
            if (!temp.renameTo(target)) return false
        } finally { temp.delete() }
        total = total?.let { it - old + bytes.size }
        if (size != ORIGINAL) {
            // The older renderers' copies of this size go; the tag is recorded so they are still read until then.
            val known = tags()
            if (tag.isNotEmpty() && tag !in known) runCatching { tagList.writeText((listOf(tag) + known).joinToString("\n")) }
            for (t in (known + "").distinct()) if (t != tag) File(directory, name(id, size, t)).takeIf { it.isFile }?.let { f ->
                val length = f.length(); if (f.delete()) total = total?.minus(length) }
        }
        if (id.startsWith(GENERATED_PREFIX)) pictures().let { ids -> if (ids.add(id)) runCatching { pictureList.writeText(ids.joinToString("\n")) } }
        return true
    }

    /**
     * ART-1: moves a picture-cache copy into the store as [id] at [size], without a download. When the
     * store already has that copy the old file just goes. Same disk, so no space is needed. True: the store has it.
     */
    @Synchronized fun adopt(id: String, size: Int, old: File): Boolean {
        if (retired() || !old.isFile) return false
        val target = File(directory, name(id, size, if (size == ORIGINAL) "" else tag))
        if (target.isFile && target.length() > 0) { old.delete(); return true }
        directory.mkdirs()
        val moved = old.renameTo(target) || runCatching { old.copyTo(target, overwrite = true); old.delete(); true }.getOrDefault(false)
        if (moved) total = total?.plus(target.length())
        return moved
    }


    /** Played albums not written to the index yet ([save]). */
    private val unsaved = ArrayList<String>()

    /**
     * An album of [id] was played on this phone (its [WANTED] copies). Memory only (the player calls it on
     * the main thread); [save] writes it. No fetch.
     */
    @Synchronized fun markPlayed(id: String) {
        if (!recordable(id) || id in played) return
        played += id; unsaved += id
    }

    /** Writes what [markPlayed] noted (the music cache's flush, IO). */
    @Synchronized fun save() {
        if (unsaved.isEmpty()) return
        ensureLoaded()
        if (!retired()) runCatching { index.savePlayed(unsaved.toList()) }
        unsaved.clear()
    }

    @Synchronized fun played(): Set<String> { ensureLoaded(); save(); return played.toSet() }

    /** Bytes of the copies on disk (Music storage's size counts them): memory only once counted. */
    fun sizeBytes(): Long = total ?: synchronized(this) { total ?: copies().sumOf { it.length() }.also { total = it } }

    /**
     * Completes the [WANTED] sizes of [kept] covers (each fetch only while [canFetchKept]: proper Wi-Fi and transfers
     * allowed, i.e. during a keep) and of [played] albums (only while [canFetchPlayed]: also the screen on). Old picture-cache
     * copies are taken first. Each missing copy is fetched once per entry in [tried]; at most [limit] fetches per call;
     * cancellable between and during fetches. Returns true when fetches are left for a later pass because [limit] was reached.
     */
    suspend fun fill(kept: Set<String>, played: Set<String>, source: Source, canFetchKept: () -> Boolean,
        canFetchPlayed: () -> Boolean, tried: MutableSet<String>, limit: Int = Int.MAX_VALUE,
        write: ((String, Int, ByteArray) -> Boolean)? = null): Boolean {
        val put = write ?: { id: String, size: Int, bytes: ByteArray -> put(id, size, bytes) }
        source.version()?.let { version = it }
        var fetched = 0
        var left = false
        val work = kept.map { it to canFetchKept } + (played - kept).map { it to canFetchPlayed }
        for ((id, allowed) in work) for (size in WANTED) {
            currentCoroutineContext().ensureActive()
            if (hasCurrent(id, size)) continue
            source.cached(id, size)?.let { put(id, size, it) }
            val key = "$id@$size"
            if (hasCurrent(id, size) || key in tried || !allowed()) continue
            if (fetched >= limit) { left = true; continue }
            tried.add(key); fetched++
            // A fetch cut short by a stop (cancelled, or failed once the network no longer allows it) is tried again later.
            val bytes = try { source.fetch(id, size).also { currentCoroutineContext().ensureActive() } }
                catch (e: CancellationException) { tried.remove(key); throw e }
            if (bytes == null && !allowed()) tried.remove(key)
            bytes?.let { put(id, source.storedAs(size), it) }
        }
        return left
    }

    /** Whether [kept] covers still miss a [WANTED] size that [tried] has not tried yet (OF-1c1b V1: the job waits for them). */
    fun keptMissing(kept: Set<String>, tried: Set<String>): Boolean =
        kept.any { id -> WANTED.any { size -> "$id@$size" !in tried && !has(id, size) } }
}

/** DB-2: where [CoverStore] keeps its index (played albums). IO; the store calls it under its lock. */
interface CoverIndex {
    data class Saved(val played: Set<String> = emptySet())
    fun load(): Saved
    fun savePlayed(ids: Collection<String>)

    /** Kept in memory only (tests whose classpath has no Room JVM builder). */
    class Memory : CoverIndex {
        private val played = LinkedHashSet<String>()
        @Synchronized override fun load() = Saved(played.toSet())
        @Synchronized override fun savePlayed(ids: Collection<String>) { played += ids }
    }
}

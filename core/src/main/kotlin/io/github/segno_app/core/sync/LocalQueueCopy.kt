package io.github.segno_app.core.sync

import io.github.segno_app.core.playback.PlaybackController
import io.github.segno_app.core.playback.QueueEntry
import io.github.segno_app.core.io.atomicTemp
import io.github.segno_app.core.io.atomicWrite
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Our own queue as the player holds it (or held it): what "resume" plays. (§10.1): [station] is the station that
 * feeds it (`liked`), null on a plain queue.
 */
data class OwnQueue(val entries: List<QueueEntry>, val currentIndex: Int, val positionMs: Long, val station: String? = null,
    /** The station's name as shown when it started (null: plain queue). */
    val stationName: String? = null)

/**
 * A local copy of our last saved queue (queue, index, position): what the empty voice request
 * and Android's playback resumption play, also offline. Written by [QueueSync]. Library metadata only: no
 * URLs, credentials or stream locations. Unknown keys are ignored.
 */
@Serializable
data class LocalQueueCopy(
    val entries: List<Entry>, val currentIndex: Int, val positionMs: Long,
    /** §10.1: the station feeding this queue (`liked`); absent on a plain queue. */
    val station: String? = null,
    /** The station's name (absent on a plain queue). */
    val stationName: String? = null,
) {
    @Serializable
    data class Entry(
        val songId: String, val title: String = "", val artist: String = "", val album: String = "",
        val albumId: String? = null, val coverArtId: String? = null, val trackNumber: Int? = null,
        val discNumber: Int? = null, val durationMs: Long = 0, val albumRating: Int? = null,
        val formatName: String? = null, val bitRate: Int? = null,
        val trackGain: Double? = null, val albumGain: Double? = null, val trackPeak: Double? = null, val albumPeak: Double? = null,
        val albumContinuationId: String? = null, val year: Int? = null, val albumArtist: String? = null,
        val bitDepth: Int? = null, val sampleRate: Int? = null, val sizeBytes: Long? = null,
    ) {
        fun toQueueEntry() = QueueEntry(songId, title = title, artist = artist, album = album, albumId = albumId,
            coverArtId = coverArtId, trackNumber = trackNumber, discNumber = discNumber, durationMs = durationMs,
            albumRating = albumRating, formatName = formatName, bitRate = bitRate?.let(::kbps),
            replayGain = if (listOf(trackGain, albumGain, trackPeak, albumPeak).all { it == null }) null
                else io.github.segno_app.core.playback.ReplayGainMetadata(trackGain, albumGain, trackPeak, albumPeak),
            albumContinuationId = albumContinuationId, year = year, albumArtist = albumArtist, bitDepth = bitDepth,
            sampleRate = sampleRate, sizeBytes = sizeBytes)

        companion object {
            /** Copies saved before 6e2fdc45 hold Segno's bit/s; no real kbps value reaches 10 000. */
            internal fun kbps(saved: Int): Int = if (saved >= 10_000) (saved + 500) / 1000 else saved

            fun of(e: QueueEntry) = Entry(e.songId, e.title, e.artist, e.album, e.albumId, e.coverArtId, e.trackNumber,
                e.discNumber, e.durationMs, e.albumRating, e.formatName, e.bitRate, e.replayGain?.trackGain,
                e.replayGain?.albumGain, e.replayGain?.trackPeak, e.replayGain?.albumPeak, e.albumContinuationId, e.year,
                e.albumArtist, e.bitDepth, e.sampleRate, e.sizeBytes)
        }
    }

    val isEmpty: Boolean get() = entries.isEmpty()

    /** The queue to resume, or null when there is nothing to resume. A stale index is clamped. */
    fun toOwnQueue(): OwnQueue? = entries.takeIf { it.isNotEmpty() }?.let { list ->
        OwnQueue(list.map(Entry::toQueueEntry), currentIndex.coerceIn(list.indices), positionMs.coerceAtLeast(0), station, stationName)
    }

    /**
     * ADR-015 §4: [toOwnQueue] without the entries whose song is not in [present] (the songs a complete index
     * has); the current index follows its entry, or the next remaining one at position 0 when it went. [present] null (an
     * incomplete index) filters nothing. Memory only: the saved copy is never rewritten by the filter.
     */
    fun toOwnQueue(present: Set<String>?): OwnQueue? {
        if (present == null) return toOwnQueue()
        if (entries.isEmpty()) return null
        val current = currentIndex.coerceIn(entries.indices)
        val kept = entries.withIndex().filter { it.value.songId in present }
        if (kept.isEmpty()) return null
        val at = kept.indexOfFirst { it.index == current }
        val list = kept.map { it.value.toQueueEntry() }
        if (at >= 0) return OwnQueue(list, at, positionMs.coerceAtLeast(0), station, stationName)
        // The current entry went: the next remaining one from its start; none after it: the last remaining one.
        val next = kept.indexOfFirst { it.index > current }.takeIf { it >= 0 } ?: kept.lastIndex
        return OwnQueue(list, next, 0, station, stationName)
    }

    companion object {
        val EMPTY = LocalQueueCopy(emptyList(), 0, 0)

        fun of(queue: OwnQueue) = LocalQueueCopy(queue.entries.map(Entry::of),
            queue.currentIndex.coerceIn(0, (queue.entries.size - 1).coerceAtLeast(0)), queue.positionMs.coerceAtLeast(0), queue.station,
            queue.stationName.takeIf { queue.station != null })

        /** No current item means an empty queue. [station]: the station feeding the player's queue, [stationName] its name. */
        fun capture(player: PlaybackController, station: String? = null, stationName: String? = null): LocalQueueCopy {
            val index = player.currentIndex
            return if (player.queue.isEmpty() || index == null) EMPTY
            else of(OwnQueue(player.queue, index.coerceIn(player.queue.indices), player.positionMs.coerceAtLeast(0), station, stationName))
        }
    }
}

/**
 * One account's local queue copy in one JSON file (the caller picks a per-account path in app-private, no-backup
 * storage). Blocking file I/O: call from an I/O dispatcher. A write replaces the file atomically ([atomicWrite]); an empty
 * copy deletes it, and [retire] removes it for good (sign-out). [beforeWrite]: a test's hook inside the write lock.
 */
class LocalQueueStore internal constructor(val file: File, private val beforeWrite: () -> Unit) {
    constructor(file: File) : this(file, {})

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    fun read(): LocalQueueCopy? = synchronized(LOCK) {
        if (!file.isFile) return null
        try { json.decodeFromString(LocalQueueCopy.serializer(), file.readText()).takeUnless { it.isEmpty } }
        catch (_: Exception) { null } // A damaged copy is no copy.
    }

    @Volatile private var retired = false

    fun write(copy: LocalQueueCopy) = synchronized(LOCK) {
        if (retired) return // sign-out fence: a late writer (an exit save, a worker that was mid-write) cannot bring the copy back
        if (copy.isEmpty) { delete(); return }
        file.parentFile?.mkdirs()
        beforeWrite()
        atomicWrite(file, json.encodeToString(LocalQueueCopy.serializer(), copy).encodeToByteArray())
    }

    /**
     * Sign-out: wait for a write in flight (they share [LOCK]), delete the copy and refuse every later [write] of this
     * instance. A later sign-in uses a new instance.
     */
    fun retire() = synchronized(LOCK) { retired = true; delete() }

    /** The copy and a crashed write's temp file. */
    private fun delete() {
        listOf(file, atomicTemp(file)).forEach { it.delete() }
    }

    private companion object { val LOCK = Any() }
}

package io.github.segno_app.core.testing

import io.github.segno_app.core.playback.AlbumSequenceResolver
import io.github.segno_app.core.playback.QueueEntry

/**
 * These entries with track numbers in album order: each run of one album ([AlbumSequenceResolver]) counts 1, 2, 3… on
 * one disc.
 */
fun List<QueueEntry>.inAlbumOrder(): List<QueueEntry> {
    val track = IntArray(size)
    AlbumSequenceResolver.groups(map { it.albumId }).forEach { run -> run.range.forEachIndexed { n, i -> track[i] = n + 1 } }
    return mapIndexed { i, e -> e.copy(trackNumber = track[i], discNumber = null) }
}

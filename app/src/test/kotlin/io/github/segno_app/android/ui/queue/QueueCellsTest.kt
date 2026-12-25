package io.github.segno_app.android.ui.queue

import io.github.segno_app.core.testing.inAlbumOrder
import io.github.segno_app.core.library.QueueReorder
import io.github.segno_app.core.playback.QueueEntry
import org.junit.Assert.*
import org.junit.Test

class QueueCellsTest {
    private val entries = listOf("a", "a", "a", "b", "b", "b", "single").map { QueueEntry("song", albumId = it) }.inAlbumOrder()

    @Test fun defaultHidesAlbumTracksButKeepsHeadersAndSingletons() {
        val cells = queueCells(entries)
        assertEquals(listOf(entries[6].id), cells.filter { it.group == null }.map { it.entry.id })
        assertEquals(listOf(entries[0].id, entries[3].id), cells.mapNotNull { it.group?.id })
    }

    @Test fun anExpandedGroupShowsItsTracks() {
        val expanded = entries.take(3).map { it.id }.toSet()
        assertEquals(entries.take(3).map { it.id } + entries[6].id,
            queueCells(entries, expanded).filter { it.group == null }.map { it.entry.id })
    }

    @Test fun expansionUsesRunOccurrenceRatherThanAlbumId() {
        val repeated = entries + entries.take(3).map { it.copy(id = java.util.UUID.randomUUID()) }
        val visible = queueCells(repeated, setOf(entries[0].id)).filter { it.group == null }.map { it.entry.id }
        assertEquals(entries.take(3).map { it.id } + entries[6].id, visible)
    }

    @Test fun albumPickupLeavesEveryCellInPlace() {
        // QU-7: no slot and no fold while an album is held, wherever its target is; its rows stay expanded.
        val expanded = setOf(entries[0].id, entries[3].id)
        val before = queueCells(entries, expanded)
        for (target in 0..entries.size) {
            assertEquals(before, queueDragCells(QueueReorder(entries, 3..5, true).at(target), expanded))
        }
    }

    @Test fun movingFirstTrackDoesNotCollapseTheRestOfAnExpandedAlbum() {
        // The block's first track is now another occurrence (a new id): the block stays expanded by its other tracks.
        val expanded = entries.take(3).map { it.id }.toSet()
        val block = listOf(entries[0].copy(id = java.util.UUID.randomUUID())) + entries.subList(1, 3) + entries.drop(3)
        val cells = queueCells(block, expanded)
        assertTrue(cells.any { it.group?.id == block[0].id })
        assertTrue(cells.any { it.group == null && it.entry.id == entries[1].id })
        assertFalse(queueCells(block).any { it.group == null && it.entry.id == entries[1].id })
    }

    /** Disc 0 is disc 1 for disc headers: no DISC 0 heading. */
    @Test fun discZeroIsDiscOne() {
        val block = listOf(0 to 1, 1 to 2, 1 to 3).map { (d, t) -> QueueEntry("z$t", albumId = "z", discNumber = d, trackNumber = t) }
        assertFalse(showsDiscs(block))
        assertTrue(queueCells(block, block.mapTo(HashSet()) { it.id }).none { it.disc != null })
    }

    /** Mac queue-display spec §2.2: disc headers only for a block over more than one disc, or with a disc subtitle. */
    @Test fun discHeadersOnlyForMultiDiscBlocksOrSubtitles() {
        val two = listOf(1, 1, 2, 2).mapIndexed { i, d -> QueueEntry("m$i", albumId = "multi", discNumber = d, trackNumber = i % 2 + 1) }
        val cells = queueCells(two, two.map { it.id }.toSet())
        assertEquals(listOf("header", "disc 1", "row", "row", "disc 2", "row", "row"),
            cells.map { if (it.group != null) "header" else it.disc?.let { d -> "disc $d" } ?: "row" })
        assertEquals(2, cells.first { it.disc == 2 }.discTracks.size)
        val one = listOf(1, 1, 1).mapIndexed { i, d -> QueueEntry("s$i", albumId = "single", discNumber = d, trackNumber = i + 1) }
        assertTrue(queueCells(one, one.map { it.id }.toSet()).none { it.disc != null })
        val subtitled = one.mapIndexed { i, e -> if (i == 0) e.copy(discSubtitle = "Live") else e }
        assertEquals(1, queueCells(subtitled, subtitled.map { it.id }.toSet()).count { it.disc != null })
    }
}

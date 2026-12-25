package io.github.segno_app.android.playback

import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import java.util.UUID

/** A queue item's occurrence: its queue entry id, else (an item from elsewhere without one) its media id. */
internal fun MediaItem.occurrenceId(): String = QueueInsertions.entryId(this) ?: mediaId

/**
 * Tracked queue inserts (AL-3 Undo). Every inserted item carries its own entry id in its metadata extras, so Undo
 * removes exactly those queue entries: not "the songs with these IDs" (duplicates, a replaced queue) and not an index
 * recomputed from the current queue (playback advanced, empty queue).
 */
internal object QueueInsertions {
    const val ENTRY_ID = "queueEntryId"

    fun entryId(item: MediaItem): String? = item.mediaMetadata.extras?.getString(ENTRY_ID)

    private fun tagged(item: MediaItem, id: String): MediaItem = item.buildUpon().setMediaMetadata(
        item.mediaMetadata.buildUpon().setExtras(Bundle(item.mediaMetadata.extras ?: Bundle()).apply { putString(ENTRY_ID, id) }).build()).build()

    /** Inserts [items] after the current item ([next]) or at the end, and returns their entry ids. */
    fun insert(player: Player, items: List<MediaItem>, next: Boolean): List<String> {
        val ids = items.map { UUID.randomUUID().toString() }
        val tagged = items.mapIndexed { i, item -> tagged(item, ids[i]) }
        val count = player.mediaItemCount
        if (next) player.addMediaItems((player.currentMediaItemIndex + 1).coerceIn(0, count), tagged) else player.addMediaItems(tagged)
        return ids
    }

    /** Session command of [undo]: [ARG_ENTRY_IDS] the entry ids [insert] returned. */
    const val UNDO_INSERT = "io.github.segno_app.queue.UNDO_INSERT"
    const val ARG_ENTRY_IDS = "entryIds"

    /**
     * Removes the entries still in the queue that were inserted by [insert]; whatever is gone stays gone. A session
     * command, not `removeMediaItems` ([SegnoPlayer.undoInsert]): offline the entry ids name the rows; under Connect, where
     * Segno's items carry none, the add's answer does (`InsertUndo`).
     */
    fun undo(player: MediaController, ids: List<String>) {
        if (ids.isEmpty()) return
        player.sendCustomCommand(SessionCommand(UNDO_INSERT, Bundle.EMPTY), Bundle().apply { putStringArrayList(ARG_ENTRY_IDS, ArrayList(ids)) })
    }
}

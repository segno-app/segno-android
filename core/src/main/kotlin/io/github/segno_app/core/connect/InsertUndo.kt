package io.github.segno_app.core.connect

/**
 * The Undo of an add under Segno Connect: Segno's items carry no entry ids, so the
 * phone keeps what its own `/live/edit` add put where, read from the `200` answer's queue: [queueId], the [indices] and
 * the [songIds] at them. Undo is `/live/edit remove {indices, songIds}`; when the queue shifted meanwhile, Segno's index
 * guard answers `409 index_mismatch` and nothing changes (fails closed). No API change.
 */
data class InsertUndo(val queueId: String, val indices: List<Int>, val songIds: List<String>) {
    /** How the add went out (§7.9.6): at the end, after the current item, or before index `at`. */
    sealed interface Add {
        data object Append : Add
        data object PlayNext : Add
        data class Insert(val at: Int) : Add
    }

    /**
     * Whether the Undo may go out now (`/live/edit` names no queue, so it edits whatever is live): the
     * live view [live] is current (connected, caught up, not stale) and shows [queueId] live, and a queue this phone
     * holds ([heldQueueId], null when it holds none) is that one too (a local load or switch runs ahead of the view).
     */
    fun sendable(live: LiveState, heldQueueId: String?): Boolean =
        live.connected && !live.catchingUp && !live.stale && live.queue?.id == queueId && (heldQueueId == null || heldQueueId == queueId)

    /**
     * Removes the added rows again (after [sendable]): Segno's answer. A refusal (the queue shifted: `index_mismatch`)
     * just ends the Undo: the caller shows no error.
     */
    suspend fun undo(commands: LiveCommands): Outcome = commands.remove(indices, songIds)

    companion object {
        /**
         * What [add] of [songIds] put in the queue, from its [answer]. Null when there is nothing to undo: no `200`
         * with a queue, or the answer's list does not hold [songIds] where the add put them (read as not ours).
         */
        fun of(add: Add, songIds: List<String>, answer: Outcome): InsertUndo? {
            if (songIds.isEmpty()) return null
            val q = (answer as? Outcome.Applied)?.queue ?: return null
            val items = q.items.orEmpty()
            val start = when (add) {
                Add.Append -> items.size - songIds.size
                // The current song stays current (§7.9.6): the added ones follow it (into an empty queue: from 0).
                Add.PlayNext -> if (items.size == songIds.size) 0 else q.currentIndex + 1
                is Add.Insert -> add.at
            }
            val indices = (start until start + songIds.size).toList()
            if (start < 0 || start + songIds.size > items.size || indices.map { items[it] } != songIds) return null
            return InsertUndo(q.id, indices, songIds)
        }
    }
}

/**
 * The adds this phone may still undo, by the entry ids the Undo names (AL-3 `QueueInsertions`): an add is [sent] when it
 * goes out and [answered] with what Segno's answer said it added. A small bounded memory (an Undo snackbar lives
 * seconds). An Undo [take]n before the answer finds nothing and ends that add's Undo, also when the answer comes later.
 */
class InsertUndos(private val max: Int = 8) {
    /** Entry ids → the add's Undo; null while its answer is outstanding. */
    private val adds = LinkedHashMap<Set<String>, InsertUndo?>()

    /** A queue-replacing command (load, new, switch, a station start) or the session's end: no earlier add is undone. */
    @Synchronized fun clear() = adds.clear()

    /** An answer showed [queueId] live: the answered adds of other queues are over (an add still in flight stays). */
    @Synchronized fun keepOnly(queueId: String) { adds.entries.removeAll { (_, undo) -> undo != null && undo.queueId != queueId } }

    @Synchronized fun sent(entryIds: Set<String>) {
        if (entryIds.isEmpty()) return
        adds.remove(entryIds); adds[entryIds] = null
        while (adds.size > max) adds.remove(adds.keys.first())
    }

    /** [undo] null: nothing to undo (refused, no answer, not where the add put it). An add no longer known stays gone. */
    @Synchronized fun answered(entryIds: Set<String>, undo: InsertUndo?) {
        if (entryIds !in adds) return
        if (undo == null) adds.remove(entryIds) else adds[entryIds] = undo
    }

    /** The Undo of the add these [entryIds] name, once; null (and that add forgotten) when its answer is not in yet. */
    @Synchronized fun take(entryIds: Set<String>): InsertUndo? {
        val key = adds.keys.firstOrNull { it == entryIds } ?: adds.keys.firstOrNull { k -> k.any { it in entryIds } } ?: return null
        return adds.remove(key)
    }
}

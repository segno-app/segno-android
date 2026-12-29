package io.github.segno_app.core.connect

/**
 * Connect v2 Undo of a queue add: tracks the exact server-assigned `entryId`s returned in the add's
 * `LiveSnapshot` and undoes with `edit_remove { entryIds }` (never breaks when the queue shifts!).
 */
data class InsertUndo(val queueId: String, val entryIds: List<String>) {
    sealed interface Add {
        data object Append : Add
        data object PlayNext : Add
        data class Insert(val at: Int) : Add
    }

    fun sendable(live: LiveState, heldQueueId: String?): Boolean =
        live.connected && !live.catchingUp && !live.stale && live.queue?.id == queueId && (heldQueueId == null || heldQueueId == queueId)

    suspend fun undo(commands: LiveCommands): Outcome = commands.removeEntries(entryIds)

    companion object {
        /**
         * Extracts the added `entryId`s by diffing [beforeEntryIds] against the [answer]'s updated `entries`,
         * or by matching [songIds] at the insertion slot if [beforeEntryIds] is not available.
         */
        fun of(add: Add, songIds: List<String>, answer: Outcome, beforeEntryIds: Set<String> = emptySet()): InsertUndo? {
            if (songIds.isEmpty()) return null
            val q = (answer as? Outcome.Applied)?.queue ?: return null
            val entries = q.entries ?: return null
            if (beforeEntryIds.isNotEmpty()) {
                val added = entries.filter { it.entryId !in beforeEntryIds }
                if (added.size == songIds.size && added.map { it.songId } == songIds) {
                    return InsertUndo(q.id, added.map { it.entryId })
                }
            }
            val start = when (add) {
                Add.Append -> entries.size - songIds.size
                Add.PlayNext -> if (entries.size == songIds.size) 0 else q.resolvedIndex + 1
                is Add.Insert -> add.at
            }
            if (start < 0 || start + songIds.size > entries.size) return null
            val slice = entries.subList(start, start + songIds.size)
            if (slice.map { it.songId } != songIds) return null
            return InsertUndo(q.id, slice.map { it.entryId })
        }
    }
}

class InsertUndos(private val max: Int = 8) {
    private val adds = LinkedHashMap<Set<String>, InsertUndo?>()

    @Synchronized fun clear() = adds.clear()

    @Synchronized fun keepOnly(queueId: String) {
        adds.entries.removeAll { (_, undo) -> undo != null && undo.queueId != queueId }
    }

    @Synchronized fun sent(entryIds: Set<String>) {
        if (entryIds.isEmpty()) return
        adds.remove(entryIds); adds[entryIds] = null
        while (adds.size > max) adds.remove(adds.keys.first())
    }

    @Synchronized fun answered(entryIds: Set<String>, undo: InsertUndo?) {
        if (entryIds !in adds) return
        if (undo == null) adds.remove(entryIds) else adds[entryIds] = undo
    }

    @Synchronized fun take(entryIds: Set<String>): InsertUndo? {
        val key = adds.keys.firstOrNull { it == entryIds } ?: adds.keys.firstOrNull { k -> k.any { it in entryIds } } ?: return null
        return adds.remove(key)
    }
}

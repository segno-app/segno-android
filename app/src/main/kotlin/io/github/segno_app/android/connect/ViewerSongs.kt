package io.github.segno_app.android.connect

/**
 * The viewer's live queue rows, read from the index once per queue (id, version). A song the index does not know yet
 * becomes a placeholder; while any row is one, [stale] asks for another read after each library sync run (the first
 * snapshot may still be filling the index when the follow view opens). A queue
 * whose songs were all found is never read again for its version. Main thread.
 */
internal class ViewerSongs<S, T> {
    private var key: Pair<String, Long>? = null
    var items: List<T> = emptyList()
        private set
    /** True while [items] holds a placeholder for a song the index did not know. */
    var missing = false
        private set
    private var reads = 0

    /** [items] belong to this queue version. */
    fun shows(id: String, version: Long) = key == (id to version)

    /** A read is due: another queue version, or (after a sync run, [indexChanged]) one still showing placeholders. */
    fun stale(id: String, version: Long, indexChanged: Boolean = false) = !shows(id, version) || (indexChanged && missing)

    /**
     * Reads [ids] ([read], off the main thread) and keeps the rows unless [current] no longer names (id, version) or a newer
     * read started meanwhile.
     */
    suspend fun resolve(id: String, version: Long, ids: List<String>, current: () -> Pair<String, Long>?,
                        read: suspend (List<String>) -> Map<String, S>, item: (S) -> T, placeholder: (Int, String) -> T) {
        val mine = ++reads
        val songs = read(ids)
        if (mine != reads || current() != (id to version)) return
        var absent = false
        items = ids.mapIndexed { i, songId -> songs[songId]?.let(item) ?: placeholder(i, songId).also { absent = true } }
        missing = absent
        key = id to version
    }
}

package io.github.segno_app.core.connect

/**
 * An album dragged under Connect as one §7.9.6 group move (BP-CONN-24): Segno moves the
 * block in one step, so a refusal leaves the queue as it was (no half-moved album).
 */
object LiveMoves {
    /** One `move` with `indices`: Segno's [indices], the block's first ending up at [at], the songs there ([songIds], the guard). */
    data class Group(val indices: List<Int>, val at: Int, val songIds: List<String>)

    /**
     * The [count] items at [from] of Segno's [items] moved so the first is at [target] (as Media3's `moveMediaItems`
     * newIndex). Null when nothing moves or the range does not fit (`at` is 0 … itemCount − count).
     */
    fun group(items: List<String>, from: Int, count: Int, target: Int): Group? {
        if (count <= 0 || from < 0 || from + count > items.size || target < 0 || target + count > items.size || target == from) return null
        val indices = (from until from + count).toList()
        return Group(indices, target, indices.map(items::get))
    }

    /**
     * The shown block [shownFrom] until [shownTo], dropped at [newIndex] of the shown list without it, in Segno's
     * indices: (from, count, target) for [group]. [serverIndex] maps a shown row to Segno's index (the holder leaves
     * songs it cannot play out of the engine); null when a row has none.
     */
    fun serverBlock(shownFrom: Int, shownTo: Int, newIndex: Int, shownSize: Int, serverSize: Int,
        serverIndex: (Int) -> Int?): Triple<Int, Int, Int>? {
        val n = shownTo - shownFrom
        if (n <= 0 || shownTo > shownSize) return null
        val sFrom = serverIndex(shownFrom) ?: return null
        val sLast = serverIndex(shownTo - 1) ?: return null
        val count = sLast - sFrom + 1
        if (count <= 0) return null
        val target = if (newIndex >= shownSize - n) serverSize - count else {
            val anchor = serverIndex(if (newIndex < shownFrom) newIndex else newIndex + n) ?: return null
            if (anchor < sFrom) anchor else anchor - count
        }
        return Triple(sFrom, count, target)
    }
}

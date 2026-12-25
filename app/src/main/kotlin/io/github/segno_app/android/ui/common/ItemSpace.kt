package io.github.segno_app.android.ui.common

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates

/**
 * Where parts of a lazy list's first item sit in the list's document space: their position inside the item plus the list's
 * top padding [top] (px). Unlike root positions this never depends on the scroll (an item placed inside the top padding
 * while the next one is first visible), on where the page sits in the window (split screen), or on which placement
 * callback runs first. The item reports itself with [item], each part with [part]; a report waits until both are placed.
 */
internal class ItemSpace {
    var top = 0f
    private var item: LayoutCoordinates? = null
    private val parts = HashMap<String, Pair<LayoutCoordinates, (top: Float, bottom: Float) -> Unit>>()

    fun item(coordinates: LayoutCoordinates) { item = coordinates; parts.keys.forEach(::report) }

    fun part(key: String, coordinates: LayoutCoordinates, report: (top: Float, bottom: Float) -> Unit) {
        parts[key] = coordinates to report; report(key)
    }

    private fun report(key: String) {
        val item = item?.takeIf { it.isAttached } ?: return
        val (coordinates, report) = parts[key] ?: return
        if (!coordinates.isAttached) return
        val y = item.localPositionOf(coordinates, Offset.Zero).y + top
        report(y, y + coordinates.size.height)
    }
}

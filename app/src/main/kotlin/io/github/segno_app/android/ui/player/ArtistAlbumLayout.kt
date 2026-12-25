package io.github.segno_app.android.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** NPS-1: the artist may take at most this share of the free width when the album also needs room. */
internal const val ArtistShareCap = .55f

/**
 * The split stage's least album the line shows cut (the Mac's `NowPlayingLayout.minimumAlbumCut`); less, and the line
 * shows the artist alone, never "Artist · " with nothing after.
 */
internal val MinimumAlbumCut = 80.dp

/**
 * Widths for the "Artist · Album" line (one line each, ellipsis, never wrap; design/spec.md §9) in [available] px
 * after the separator. Both names at their natural width when they fit. Otherwise the artist takes its natural width up
 * to [ArtistShareCap], the album gets all the rest, and a very long artist may use what a short album doesn't need.
 * With [minAlbum] (px, the split stage; Now Playing header spec) the artist keeps its width and the album is cut first,
 * but never below [minAlbum]: then null, the artist alone.
 */
internal fun artistAlbumWidths(artist: Int, album: Int, available: Int, minAlbum: Int? = null): Pair<Int, Int>? {
    if (artist + album <= available) return artist to album
    if (minAlbum != null) return (available - artist).takeIf { it >= minAlbum }?.let { artist to it }
    val cap = (available * ArtistShareCap).roundToInt()
    val artistWidth = min(artist, max(cap, available - album))
    return artistWidth to min(album, available - artistWidth)
}

/**
 * Lays out exactly three children: the artist text, the separator and the album text. Texts must be `maxLines = 1`.
 * [minAlbum]: as [artistAlbumWidths]'; the artist alone takes the whole line.
 */
@Composable
internal fun ArtistAlbumLayout(modifier: Modifier = Modifier, minAlbum: Dp? = null, content: @Composable () -> Unit) {
    Layout(content, modifier) { measurables, constraints ->
        val (artist, dot, album) = measurables
        // The separator is bounded by the parent too: in a zero-width or very narrow row nothing is placed outside it.
        val dotMax = if (constraints.hasBoundedWidth) constraints.maxWidth else Constraints.Infinity
        val dotPlaceable = dot.measure(Constraints(maxWidth = dotMax, maxHeight = constraints.maxHeight))
        val available = if (constraints.hasBoundedWidth) max(0, constraints.maxWidth - dotPlaceable.width) else Int.MAX_VALUE / 4
        val widths = artistAlbumWidths(artist.maxIntrinsicWidth(Constraints.Infinity), album.maxIntrinsicWidth(Constraints.Infinity),
            available, minAlbum?.roundToPx())
        if (widths == null) {
            val artistPlaceable = artist.measure(Constraints(maxWidth = constraints.maxWidth, maxHeight = constraints.maxHeight))
            return@Layout layout(artistPlaceable.width.coerceIn(constraints.minWidth, constraints.maxWidth), artistPlaceable.height) {
                artistPlaceable.placeRelative(0, 0)
            }
        }
        val (artistWidth, albumWidth) = widths
        val artistPlaceable = artist.measure(Constraints(maxWidth = artistWidth, maxHeight = constraints.maxHeight))
        val albumPlaceable = album.measure(Constraints(maxWidth = albumWidth, maxHeight = constraints.maxHeight))
        val height = maxOf(artistPlaceable.height, dotPlaceable.height, albumPlaceable.height)
        val width = (artistPlaceable.width + dotPlaceable.width + albumPlaceable.width).coerceIn(constraints.minWidth, constraints.maxWidth)
        layout(width, height) {
            artistPlaceable.placeRelative(0, 0)
            dotPlaceable.placeRelative(artistPlaceable.width, 0)
            albumPlaceable.placeRelative(artistPlaceable.width + dotPlaceable.width, 0)
        }
    }
}

package io.github.segno_app.android.ui.player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import io.github.segno_app.core.model.CreditPiece
import kotlinx.coroutines.CancellationException

/**
 * The artist part of the "Artist · Album" line. A track whose Segno `credit` (§4.5) links at least two
 * artists shows the credit's pieces with each artist's name tappable, opening its own page. Each tap target meets the
 * 48 dp rule through Compose's minimum touch target, with no change to the line's size or spacing. Otherwise [single]
 * draws today's line (the whole text opens the first artist). [style]: the line's role, as [single]'s (`title2`, 18 / 24 on tablets).
 */
@Composable
internal fun ArtistCreditLine(
    albumId: String?, songId: String?, color: Color, style: TextStyle,
    artistsOf: suspend (albumId: String, songId: String) -> List<CreditPiece>,
    open: (artistId: String) -> Unit, single: @Composable () -> Unit,
) {
    val credited by produceState<List<CreditPiece>>(emptyList(), albumId, songId) {
        value = emptyList()
        if (albumId != null && songId != null) value = try { artistsOf(albumId, songId) }
            catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
    }
    // Segno writes the credit; the app never cuts names out of the display text (ADR-014 §4).
    val segments = remember(credited) { credited.takeIf { pieces -> pieces.mapNotNull { it.artistId }.distinct().size >= 2 } }
    if (segments == null) { single(); return }
    Row(Modifier.testTag("nowPlayingArtist")) {
        segments.forEach { segment ->
            val id = segment.artistId
            val modifier = if (id == null) Modifier else Modifier.testTag("nowPlayingArtist-$id")
                .clickable(onClickLabel = "Open artist ${segment.text}") { open(id) }
            Text(segment.text, if (id == null) modifier else modifier.then(Modifier.weight(segment.text.length.toFloat().coerceAtLeast(1f), fill = false)),
                color = color, style = style, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
        }
    }
}

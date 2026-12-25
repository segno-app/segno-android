package io.github.segno_app.android.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*

/**
 * PF-9b: the rating badge's three sizes, by the cover it sits on (one badge, one rule): [Large] on covers of 140 dp and more (Home, Albums tab;
 * spec 5.3, unchanged), [Medium] on 72-139 dp (the artist page Timeline), [Small] on 64 dp and less (Search album rows, about 24 x 14 dp).
 */
enum class BadgeSize(val height: Dp, val textSp: Float, val lineSp: Float, val star: Dp, val inset: Dp, val radius: Dp, val padding: Dp, val gap: Dp) {
    Large(22.dp, 12f, 14f, 10.dp, 7.dp, 11.dp, 6.dp, 2.dp),
    Medium(18.dp, 10.5f, 12f, 9.dp, 5.dp, 9.dp, 5.dp, 1.5.dp),
    Small(14.dp, 9f, 10f, 7.dp, 3.dp, 7.dp, 4.dp, 1.dp)
}

/** A11Y-1: what an album cell adds after its title and artist: the rating its badge shows (null when unrated). */
internal fun albumCellState(rating: Int): String? = if (rating > 0) "Rated $rating of 5" else null

/**
 * The album cover badge, one rule for every screen: the plate is the accent of the view it is shown
 * in (the page's [io.github.segno_app.android.ui.theme.LocalSegnoAccent], `raw`: the playing colour on Home, the library tabs, Search and the
 * playlist page; the album's or the artist's own colour on its page), never the tile's own cover colour, at 35 % over near-black
 * at 86 %, with a 1 dp inner hairline. No special handling per screen. [size] follows the cover (PF-9b, [BadgeSize]).
 */
@Composable
internal fun BoxScope.AlbumRatingBadge(rating: Int, size: BadgeSize) {
    if (rating <= 0) return
    val accent = io.github.segno_app.android.ui.theme.LocalSegnoAccent.current.raw
    val shape = RoundedCornerShape(size.radius)
    // Allow enlarged text to measure beyond a small cover's inset constraints. The overlay never participates in the title or cover dimensions.
    Row(Modifier.align(Alignment.TopEnd).wrapContentSize(Alignment.TopEnd, unbounded = true)
        .width(IntrinsicSize.Max).padding(size.inset).heightIn(min = size.height)
        .clip(shape).background(Color(0xFF0E0E10).copy(alpha = .86f)).background(accent.copy(alpha = .35f))
        .border(1.dp, Color.White.copy(alpha = .08f), shape).padding(horizontal = size.padding)
        // A11Y-1 H1: drawn, not a TalkBack stop; the cell says its rating ([albumCellState]).
        .semantics(mergeDescendants = true) { contentDescription = "Rated $rating of 5"; hideFromAccessibility() },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(size.gap)) {
        Icon(Icons.Default.Star, null, Modifier.size(size.star), tint = Color.White)
        Text("$rating", fontSize = size.textSp.sp, lineHeight = size.lineSp.sp, fontWeight = FontWeight.Bold,
            color = Color.White)
    }
}

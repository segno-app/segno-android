package io.github.segno_app.android.ui.album

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import kotlin.math.roundToInt
import io.github.segno_app.android.ui.common.ratingSemantics
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import io.github.segno_app.android.ui.library.RatingControl
import io.github.segno_app.android.ui.player.LocalPageTextAlpha
import io.github.segno_app.android.ui.theme.AccentState
import io.github.segno_app.core.model.Album
import io.github.segno_app.core.model.Song
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.res.pluralStringResource
import io.github.segno_app.android.R
import io.github.segno_app.android.ui.common.HiddenSubtree
import io.github.segno_app.android.ui.common.TextInset
import io.github.segno_app.android.ui.common.WindowShape
import io.github.segno_app.android.ui.common.hiddenWhen
import io.github.segno_app.android.ui.common.itemLabel
import io.github.segno_app.android.ui.common.spokenText
import io.github.segno_app.android.ui.common.detailLinkRole
import io.github.segno_app.android.ui.common.detailTitleRole
import io.github.segno_app.android.ui.theme.SegnoType
import io.github.segno_app.android.ui.theme.oneLineSteps
import io.github.segno_app.android.ui.theme.Ink

/** The sleeve fade's length (the plain look, not the darker one). */
internal val AlbumSleeveFade = 72.dp

/** The Play button's overlap with the sleeve (it is 64 dp tall, centred on the sleeve's bottom edge). */
internal val PlayOverlap = 32.dp

/**
 * Phone portrait's album hero: its parts in a [column] wide, [page] tall page, for a text block [text] tall
 * ([albumTextHeight]). The sleeve is a square of min(column, 0.6 × page). As wide as the column (a phone in portrait), the
 * text block is centred on the sleeve's bottom edge and so is Play, half over the cover. Narrower (a short
 * split-screen window), the block and Play go below the sleeve, [AlbumBelowGap] under it, Play still centred
 * on the block: nothing overlaps the cover. Wider windows use the wide layout (wide-layouts §3).
 */
@Immutable
internal data class AlbumHero(val sleeve: Dp, val textTop: Dp, val playTop: Dp)

internal fun albumHero(column: Dp, page: Dp, text: Dp): AlbumHero {
    val sleeve = minOf(column, page * .6f)
    if (sleeve >= column) return AlbumHero(sleeve, sleeve - text / 2, sleeve - PlayOverlap)
    val centre = sleeve + AlbumBelowGap + maxOf(text, PlayOverlap * 2) / 2
    return AlbumHero(sleeve, centre - text / 2, centre - PlayOverlap)
}

/** Below a narrow sleeve: the gap between the cover and the title block (or Play, if taller). */
internal val AlbumBelowGap = 16.dp

/** Hard end padding of the text block: Play is 64 dp wide with a 16 dp end margin, and the text stops 16 dp before it. */
internal val AlbumBlockEnd = 96.dp

/** The block's hit areas may reach this far below its text rows (the gap above the first track). */
internal val AlbumBlockGap = 8.dp

/** Hard end padding of the wide block (wide-layouts §3): the text stops 80 dp before the block's end, where Play's 64 dp end on the rows' edge. */
internal val WideAlbumBlockEnd = TextInset + 80.dp

/** The block's title and artist-link roles: `display` and `title2`, or `display.wide` and `title2` 18 / 24 on tablets (wide-layouts §8). */
@Immutable
internal data class AlbumBlockRoles(val title: TextStyle, val artist: TextStyle) {
    companion object {
        fun of(shape: WindowShape?) = AlbumBlockRoles(detailTitleRole(shape), detailLinkRole(shape))
        val Phone = of(null)
    }
}

private val MetaLineSp = SegnoType.detailHeader.lineHeight.value
private val TitleArtistGap = 4.dp
private val ArtistMetaGap = 3.dp
private val StarSize = 14.dp
private val MinTouch = 48.dp
private val RatingTouchSide = 12.dp

/**
 * Height of the three text rows (each Text is forced to its row height: at large or non-linear font scales a font can be
 * taller than its line height, and the block must not grow): fixed (it only follows the font scale), so a long title or a missing rating never moves anything. */
@Composable
internal fun albumTextHeight(roles: AlbumBlockRoles = AlbumBlockRoles.Phone): Dp = with(LocalDensity.current) {
    roles.title.lineHeight.value.sp.toDp() + roles.artist.lineHeight.value.sp.toDp() + MetaLineSp.sp.toDp() } + TitleArtistGap + ArtistMetaGap

/** Which of the block's rows are fully scrolled under the pinned bar: they leave the TalkBack tree (HD-1b). */
@Immutable
internal data class AlbumRowCover(val artist: Boolean = false, val meta: Boolean = false)

/** Bottom edges of the artist row and of the meta/rating row inside the block, in px (they follow the font scale like the rows). */
internal fun Density.albumRowBottomsPx(roles: AlbumBlockRoles = AlbumBlockRoles.Phone): Pair<Float, Float> {
    // Each line converted on its own: with a non-linear font scale the sum of sp is not the sum of the dp.
    val artistBottom = roles.title.lineHeight.value.sp.toPx() + roles.artist.lineHeight.value.sp.toPx() + TitleArtistGap.toPx()
    return artistBottom to artistBottom + ArtistMetaGap.toPx() + MetaLineSp.sp.toPx()
}

/** The hit rectangle's top edge above the artist line so that, with its 1.5 dp share of the gap below, it reaches 48 dp. */
internal fun artistHitUp(artistLine: Dp, artistTop: Dp): Dp = (MinTouch - artistLine - ArtistMetaGap / 2).coerceIn(0.dp, artistTop)


/**
 * Spec §7: the 3-row block (title 26/30 800, artist link, then meta and album stars) sits at
 * the Play button's height, left of it. All three rows stop [AlbumBlockEnd] before the end. Hit areas are explicit and never
 * overlap: the artist link reaches up into the (non-tappable) title, the stars down into the gap above the first track;
 * neither reaches right of the block, so Play always wins.
 */
@Composable
internal fun AlbumInfo(detail: Album, songs: List<Song>, accent: AccentState, artistTarget: String?, artist: (String) -> Unit,
    titleModifier: Modifier, infoModifier: Modifier, covered: AlbumRowCover = AlbumRowCover(),
    roles: AlbumBlockRoles = AlbumBlockRoles.Phone, end: Dp = AlbumBlockEnd) {
    val density = LocalDensity.current
    val pageAlpha = LocalPageTextAlpha.current
    val titleLine = with(density) { roles.title.lineHeight.value.sp.toDp() }
    val artistLine = with(density) { roles.artist.lineHeight.value.sp.toDp() }
    val metaLine = with(density) { MetaLineSp.sp.toDp() }
    val artistTop = titleLine + TitleArtistGap
    val metaTop = artistTop + artistLine + ArtistMetaGap
    val share = ArtistMetaGap / 2
    val base = LocalViewConfiguration.current
    val viewConfiguration = remember(base) { object : ViewConfiguration by base { override val minimumTouchTargetSize = DpSize.Zero } }
    CompositionLocalProvider(LocalViewConfiguration provides viewConfiguration) {
        Box(infoModifier.fillMaxWidth().padding(start = TextInset, end = end).height(metaTop + metaLine + AlbumBlockGap)
            .graphicsLayer { alpha = pageAlpha() }
            .semantics { isTraversalGroup = true; traversalIndex = 1f }.testTag("albumInfo")) {
            // The title is one line, stepped down from its role's size (26, tablets 40: wide-layouts §3) in 1 sp steps to 20,
            // then an ellipsis. Its line height stays fixed; the text is laid out at its own height (a fixed height
            // would count a rounded pixel as overflow) at the top of the row.
            Box(Modifier.height(titleLine)) {
                Text(detail.name, Modifier.requiredHeight(titleLine).then(titleModifier).semantics { heading(); traversalIndex = 0f }.testTag("albumTitle")
                    .wrapContentHeight(Alignment.Top, unbounded = true),
                    style = roles.title, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
                    autoSize = roles.title.oneLineSteps())
            }
            // The stars' invisible 94 × 48 touch area: 12 dp beyond each side, from the block's bottom edge
            // up 48 dp (the artist line's top). Declared before the artist link, so where the two meet the link wins.
            var rate by remember(detail.id) { mutableStateOf(false) }
            var starsX by remember { mutableFloatStateOf(Float.NaN) }
            val blockHeight = metaTop + metaLine + AlbumBlockGap
            // It is also the rating's one TalkBack node (the node has the touch bounds), read after the meta line.
            val ratings = io.github.segno_app.android.ui.library.LocalLibraryActions.current
            val busy = ratings?.ratings?.collectAsState()?.value?.busy == true
            val rating = io.github.segno_app.android.ui.library.currentRating(detail.id, detail.userRating)
            if (!covered.meta && !starsX.isNaN()) Box(Modifier
                .offset { IntOffset((starsX - RatingTouchSide.toPx()).roundToInt(), (blockHeight - MinTouch).coerceAtLeast(0.dp).roundToPx()) }
                .size(StarSize * 5 + RatingTouchSide * 2, MinTouch)
                .testTag("albumRatingTouch").semantics { traversalIndex = 3f }
                .then(if (ratings == null) Modifier else Modifier.ratingSemantics("Album rating", rating, enabled = { !ratings.ratings.value.busy },
                    rate = { ratings.rate(detail.id, it) }, onClick = { if (!busy) rate = true }, clickLabel = "Rate album"))
                .pointerInput(Unit) { detectTapGestures { rate = true } })
            // Artist link: painted as before; its hit rectangle also covers the lower part of the title row and half of the gap below.
            val linked = artistTarget != null && detail.isCompilation != true
            val up = artistHitUp(artistLine, artistTop)
            Box(Modifier.offset(y = artistTop - up).height(up + artistLine + share).widthIn(min = MinTouch)
                .hiddenWhen(covered.artist)
                .semantics { traversalIndex = 1f }
                .clickable(enabled = linked, role = Role.Button) { artistTarget?.let(artist) }.testTag("albumArtist")) {
                Text(detail.artistName, Modifier.padding(top = up).requiredHeight(artistLine), color = accent.text, style = roles.artist,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            // Meta line and album stars: one line (the stars keep their size). The stars' hit area reaches down into the gap above the first track.
            Row(Modifier.offset(y = metaTop - share).height(share + metaLine + AlbumBlockGap).fillMaxWidth(), verticalAlignment = Alignment.Top) {
                // OF-1c-b: offline, a partial album says how much of it is here ("7 of 12"), in this line under the cover.
                val part = io.github.segno_app.android.ui.offline.LocalOnPhone.current?.album(detail.id)
                val count = part ?: pluralStringResource(R.plurals.songs, songs.size, songs.size)
                Text(listOfNotNull(detail.releaseYear?.toString(), count,
                    detail.duration?.let { io.github.segno_app.core.library.CollectionLength.of(it) }).joinToString(" · "),
                    Modifier.weight(1f, fill = false).padding(top = share).requiredHeight(metaLine)
                        .then(if (covered.meta) HiddenSubtree else Modifier.semantics { traversalIndex = 2f }.testTag("albumMeta")
                            .spokenText(itemLabel(detail.releaseYear?.toString(), count, detail.duration?.let { io.github.segno_app.core.library.CollectionLength.spoken(it) }))),
                    style = SegnoType.detailHeader, color = Ink.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                // The stars only when the server offers `ratings` (hidden, not greyed, otherwise).
                val showStars = io.github.segno_app.android.ui.menu.LocalMenuWrites.current.ratings
                if (showStars) Spacer(Modifier.width(10.dp))
                if (showStars) Box(Modifier.width(StarSize * 5).fillMaxHeight().onPlaced { starsX = it.positionInParent().x }
                    .pointerInput(Unit) { detectTapGestures { rate = true } }
                    .then(if (covered.meta) HiddenSubtree else Modifier.testTag("albumRatingHit"))) {
                    Column(Modifier.padding(top = share)) {
                        RatingControl(detail.id, detail.userRating ?: 0, accent.raw, starSize = StarSize, compact = true,
                            requested = rate, onDismiss = { rate = false }, showError = false, semantics = false)
                    }
                }
            }
        }
    }
}

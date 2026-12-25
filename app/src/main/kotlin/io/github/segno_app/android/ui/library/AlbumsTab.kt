package io.github.segno_app.android.ui.library

import io.github.segno_app.core.segno.CoverClass
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.indication
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.segno_app.android.artwork.CoverArtFetcher
import io.github.segno_app.android.artwork.CoverImage
import io.github.segno_app.android.ui.common.*
import io.github.segno_app.android.ui.theme.AccentState
import io.github.segno_app.core.library.AlbumSectionThreshold
import io.github.segno_app.core.model.Album
import java.text.NumberFormat
import kotlin.math.ceil
import io.github.segno_app.android.ui.theme.SegnoType
import io.github.segno_app.android.ui.theme.Ink

/** Two-finger pinch (spec §2 Grid): zoom below 0.85 → dense (small covers), above 1.15 → normal. One finger passes through. */
private fun Modifier.pinchDensity(dense: Boolean, set: (Boolean) -> Unit) = pointerInput(dense) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false)
        var zoom = 1f
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            if (event.changes.none { it.pressed }) break
            if (event.changes.count { it.pressed } >= 2) {
                zoom *= event.calculateZoom()
                if (zoom < .85f && !dense) { set(true); zoom = 1f } else if (zoom > 1.15f && dense) { set(false); zoom = 1f }
                event.changes.forEach { it.consume() }
            }
        }
    }
}

/** The grid index of the album with [key] (an album id) after one header per section; else null (a header key too). */
internal fun albumGridIndex(albums: List<Album>, sections: List<io.github.segno_app.core.library.LibrarySection>, key: Any): Int? =
    albums.indexOfFirst { it.id == key }.takeIf { it >= 0 }?.let { io.github.segno_app.android.ui.offline.sectionedIndex(it, 0, sections) }

/**
 * Albums tab (spec §2): enter-always header with count and density toggle, the Mac's sorts as chips
 * ([AlbumSort]), per-sort pinned sections on a backdrop band and the fast-scroll thumb.
 */
@Composable
internal fun AlbumsTab(state: CollectionState, sort: AlbumSort, dense: Boolean, fetcher: CoverArtFetcher, accent: AccentState,
    backdrop: GraphicsLayer?, retry: () -> Unit, openAlbum: (Album) -> Unit, selectSort: (AlbumSort) -> Unit,
    setDense: (Boolean) -> Unit) {
    val albums = state.albums
    val sections = state.sections
    val letters = state.sectionKind?.letters == true
    val density = LocalDensity.current
    // The way back's cross-fade keeps the same album in view (by its key: the phone's list is shorter).
    val grid = io.github.segno_app.android.ui.offline.rememberAnchoredGridState { albumGridIndex(albums, sections, it) }
    val header = rememberEnterAlwaysHeader(grid)
    val statusBar = statusBarTop()
    val statusPx = with(density) { statusBar.toPx() }
    val dock = io.github.segno_app.android.ui.shell.LocalDockPadding.current
    val fromPhone = io.github.segno_app.android.ui.offline.LocalOnPhone.current != null
    val scroller = sections.isNotEmpty() && albums.size >= AlbumSectionThreshold
    val headers = remember(sections) { IntArray(sections.size) { sections[it].start + it } }
    val line = { statusPx + header.bottomPx.coerceAtLeast(0f) - with(density) { 4.dp.toPx() } }
    val pinned = remember(headers, statusPx) { derivedStateOf { pinnedSection(headers, grid.visibleItems(), line()) } }
    // Chip change: the grid crossfades in 150 ms from the top (spec §0.5).
    val fade = rememberSortFade(sort, header) { grid.scrollToItem(0) }
    // Density change keeps the anchor item (spec §0.5).
    var shownDense by remember { mutableStateOf(dense) }
    LaunchedEffect(dense) {
        if (shownDense != dense) { shownDense = dense; grid.requestScrollToItem(grid.firstVisibleItemIndex, grid.firstVisibleItemScrollOffset) }
    }
    val scrollTarget = remember(grid) { grid.scrollTarget() }
    BoxWithConstraints(Modifier.fillMaxSize().pageSemantics("Albums").testTag("albumsTab")) {
        // The grid spans the page (by width, no 720 column), clear of a landscape cutout; beside the rail 88 from the edge.
        val sides = pageSafeSides() + pageMargins(pageMargin(maxWidth), LocalRail.current)
        val content = maxWidth - sides.start - sides.end
        val columns = albumGridColumns(content, dense)
        val gap = if (dense) 8.dp else 12.dp
        // The tile's edge picks the frame's radius (always 12 here: tiles are 100 dp and more).
        val tile = (content - gap * (columns - 1)) / columns
        val headerHeight = with(density) { header.heightPx.toDp() }
        LazyVerticalGrid(GridCells.Fixed(columns), Modifier.fillMaxSize().nestedScroll(header.connection).pinchDensity(dense, setDense)
            .graphicsLayer { alpha = fade.value }.testTag("albumsGrid")
            .semantics { collectionInfo = CollectionInfo(rowCount = (albums.size + columns - 1) / columns, columnCount = columns) },
            state = grid, contentPadding = PaddingValues(start = sides.start, end = sides.end, top = statusBar + headerHeight,
                bottom = dock + 16.dp),
            horizontalArrangement = Arrangement.spacedBy(gap),
            verticalArrangement = Arrangement.spacedBy(if (dense) 14.dp else 18.dp)) {
            val full: LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(maxLineSpan) }
            when {
                albums.isEmpty() && state.failed -> item(key = "failed", span = full) {
                    io.github.segno_app.android.ui.offline.CantLoadBlock("Couldn't load albums", "Check your connection and try again.", retry)
                }
                albums.isEmpty() && state.loading -> {
                    item(key = "progress", span = full) { DelayedProgress(true) }
                    items(6, key = { "skeleton-$it" }) {
                        Column(Modifier.testTag("albumsSkeleton")) { Skeleton(Modifier.fillMaxWidth().aspectRatio(1f), ArtFrame.radius(tile)); SkeletonText(Modifier.padding(top = 10.dp)) }
                    }
                }
                albums.isEmpty() && fromPhone -> item(key = "empty", span = full) {
                    // Recently Played and Best New list only some albums: their empty list is not an empty phone.
                    if (sort == AlbumSort.PLAYED || sort == AlbumSort.BEST_NEW)
                        StateBlock(Icons.Default.Album, "No saved albums in “${sort.label}”", "Other sorts show every album here.")
                    else StateBlock(Icons.Default.Album, "No saved music yet", "Albums you play or prefer offline show here.")
                }
                // Best New lists only the albums rated 4 or 5 (the Mac's empty sort: "Nothing in this sort yet.").
                albums.isEmpty() && sort == AlbumSort.BEST_NEW -> item(key = "empty", span = full) { StateBlock(Icons.Default.Album, "No albums", "Nothing in this sort yet.") }
                albums.isEmpty() -> item(key = "empty", span = full) { StateBlock(Icons.Default.Album, "No albums", "The server hasn't indexed any albums yet.") }
                sections.isEmpty() -> items(albums, key = { it.id }, contentType = { "album" }) { album ->
                    AlbumGridTile(album, fetcher, dense, tile, openAlbum, Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null, placementSpec = spring(stiffness = 600f)))
                }
                else -> sections.forEachIndexed { s, section ->
                    item(key = "section-$s-${section.label}", span = full, contentType = "section") {
                        SectionHeader(section.label, section.count, letters, accent, Modifier.testTag("section-${section.label}"))
                    }
                    items(section.count, key = { albums[section.start + it].id }, contentType = { "album" }) { i ->
                        AlbumGridTile(albums[section.start + i], fetcher, dense, tile, openAlbum,
                            Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null, placementSpec = spring(stiffness = 600f)))
                    }
                }
            }
        }
        // Spec §0.3: one pinned header under the title bar, pushed up by the next one, on its own backdrop band.
        val s = pinned.value
        if (s >= 0 && sections.isNotEmpty()) PinnedHeaderBand(backdrop, grid, header.connection, line, { pinnedPush(headers, grid.visibleItems(), s, line(), it) },
            Modifier.padding(start = sides.start, end = sides.end)) {
            val section = sections[s]
            SectionHeader(section.label, section.count, letters, accent)
        }
        EnterAlwaysHeaderBar(header, backdrop, grid, statusPx) {
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = sides.start, end = sides.end - 4.dp), verticalAlignment = Alignment.CenterVertically) {
                LibraryTitle("Albums", if (albums.isEmpty()) null else NumberFormat.getIntegerInstance().format(albums.size), Modifier.weight(1f))
                DensityToggle(dense, setDense, accent)
            }
            SortChips(AlbumSort.entries, sort, { it.label }, "albumSortChips", "albumSort-", selectSort, accent, sides)
        }
        if (scroller) FastScroller(sections, scrollTarget, { pinned.value }, header,
            { statusPx + 16.dp.toPx() + header.bottomPx.coerceAtLeast(0f) }, maxHeight - dock - 10.dp, accent)
    }
}

/**
 * Wide layouts (wide-layouts §6): as many columns as fit tiles of at most 200 dp (gap 12), at least 2; dense
 * fits 128 dp tiles (gap 8), at least 3. [content] is the page width less its margins and side insets; a 412 dp phone keeps 2 and 3.
 */
internal fun albumGridColumns(content: Dp, dense: Boolean): Int =
    if (dense) maxOf(3, ceil((content.value + 8) / 136).toInt()) else maxOf(2, ceil((content.value + 12) / 212).toInt())

/**
 * Spec §2 density toggle: a connected 2 × 44 × 32 dp group; the selected segment wears accentContainer. TalkBack:
 * each segment's touch box is 48 × 48 (4 dp beyond the pill's outer side, 8 dp above and below, invisible); the pill is drawn
 * as before and the ripple stays inside the visible half.
 */
@Composable
private fun DensityToggle(dense: Boolean, set: (Boolean) -> Unit, accent: AccentState) {
    val segments = listOf(Triple(true, Icons.Default.GridOn, "Small covers"), Triple(false, Icons.Default.GridView, "Large covers"))
    val sources = remember { List(2) { androidx.compose.foundation.interaction.MutableInteractionSource() } }
    Box(Modifier.size(96.dp, 48.dp)) {
        Row(Modifier.padding(horizontal = 4.dp, vertical = 8.dp).clip(RoundedCornerShape(16.dp)).border(1.dp, LibOutline, RoundedCornerShape(16.dp))) {
            segments.forEachIndexed { i, (value, icon, _) ->
                val selected = dense == value
                Box(Modifier.size(44.dp, 32.dp).background(if (selected) accent.wash else Color.Transparent)
                    .indication(sources[i], androidx.compose.material3.ripple()), contentAlignment = Alignment.Center) {
                    Icon(icon, null, Modifier.size(20.dp), tint = if (selected) accent.text else Ink.secondary)
                }
            }
        }
        Row(Modifier.selectableGroup()) {
            segments.forEachIndexed { i, (value, _, label) ->
                Box(Modifier.size(48.dp).selectable(dense == value, sources[i], indication = null, role = Role.RadioButton) { set(value) }
                    .semantics { contentDescription = label }.testTag(if (value) "density3" else "density2"))
            }
        }
    }
}

/** Spec §2 tiles: dense 13 / 17 title and 12 artist, normal 14 / 18 and 12.5 (columns: [albumGridColumns]); both one line so rows align. */
@Composable
private fun AlbumGridTile(album: Album, fetcher: CoverArtFetcher, dense: Boolean, edge: Dp, open: (Album) -> Unit, modifier: Modifier) {
    val menus = io.github.segno_app.android.ui.menu.LocalItemMenus.current
    Column(modifier.testTag("grid-album-${album.id}").albumCell(currentRating(album.id, album.userRating), { open(album) }, { menus?.album(album) })) {
        Box {
            CoverImage(fetcher, album.artworkId, Modifier.fillMaxWidth().aspectRatio(1f).framedArt(edge), sizeClass = CoverClass.MEDIUM)
            AlbumRatingBadge(currentRating(album.id, album.userRating), BadgeSize.Large)
        }
        Text(album.name, Modifier.padding(top = if (dense) 6.dp else 8.dp), fontSize = if (dense) 13.sp else 14.sp,
            lineHeight = if (dense) 17.sp else 18.sp, fontWeight = FontWeight.SemiBold, color = Ink.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        // OF-1c-b: offline, a partial album's line under the cover ends with "7 of 12" (never on the artwork).
        val part = io.github.segno_app.android.ui.offline.LocalOnPhone.current?.album(album.id)
        Text(if (part == null) album.artistName else "${album.artistName} · $part", style = SegnoType.detail,
            color = Ink.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

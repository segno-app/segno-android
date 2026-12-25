package io.github.segno_app.android.ui.library

import io.github.segno_app.core.segno.CoverClass
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridItemSpanScope
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.segno_app.android.R
import io.github.segno_app.android.artwork.CoverArtFetcher
import io.github.segno_app.android.artwork.CoverImage
import io.github.segno_app.android.ui.common.*
import io.github.segno_app.android.ui.theme.AccentState
import io.github.segno_app.core.accent.AccentPalette
import io.github.segno_app.core.library.*
import io.github.segno_app.core.model.Album
import io.github.segno_app.core.model.Artist
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import kotlin.math.roundToInt
import io.github.segno_app.android.ui.theme.SegnoType
import io.github.segno_app.android.ui.theme.Ink

/** Artist initials: first letters of the first two words (spec v1 §8). */
internal fun initials(name: String) = name.split(" ").map { word -> word.dropWhile { !it.isLetterOrDigit() } }
    .filter { it.isNotEmpty() }.take(2).joinToString("") { it.take(1) }.uppercase()

/** Photo (crop) or initials on the wash over the page surface, with an accent `text` 22 % ring (spec v1 §8 Avatar). */
@Composable
internal fun ArtistAvatar(artist: Artist, fetcher: CoverArtFetcher, size: androidx.compose.ui.unit.Dp, accent: AccentState, modifier: Modifier = Modifier) {
    Box(modifier.size(size).clip(CircleShape).background(accent.wash).border(1.dp, accent.text.copy(alpha = .22f), CircleShape),
        contentAlignment = Alignment.Center) {
        // Initials are artwork, not text: sized to the circle, not to the font scale. They also stand in for a photo that failed to load (AV-4).
        val initialsText: @Composable BoxScope.() -> Unit = {
            // A11Y-1 R1: never read before the name.
            Text(initials(artist.name), Modifier.align(Alignment.Center).decorative(), fontSize = with(LocalDensity.current) { (size * .35f).toSp() }, fontWeight = FontWeight(800), color = accent.text, maxLines = 1)
        }
        if (artist.coverArt != null) CoverImage(fetcher, artist.coverArt, Modifier.fillMaxSize(), missing = initialsText, sizeClass = CoverClass.SMALL) else initialsText()
    }
}

private val LetterInset = 19.dp     // the gutter letter's top inside a 64 dp row
private val LetterHeight = 26.dp

/**
 * Artists tab (spec §1): enter-always title, filter, Recently played, rows with a Contacts-style
 * sticky gutter letter and the fast-scroll thumb. The index features
 * switch on at 30 artists. Wide-layouts §6: on wide windows the rows run in [artistColumns] columns under full-span
 * letter headers, the pinned one on a band as on the Albums tab.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ArtistsScreen(state: LibraryState, fetcher: CoverArtFetcher, retry: () -> Unit, open: (Artist) -> Unit,
    recent: List<Album> = emptyList(), accent: AccentState = remember { AccentState.of(AccentPalette.brand) },
    backdrop: GraphicsLayer? = null) {
    val index = state.index?.takeIf { it.artists.size == state.artists.size } ?: remember(state.artists) { ArtistIndex.ordered(state.artists, emptyList()) }
    val all = index.artists
    val sections = index.sections
    val density = LocalDensity.current
    val indexed = all.size >= ArtistIndexThreshold
    var query by rememberSaveable { mutableStateOf("") }
    var debounced by remember { mutableStateOf(query) }
    LaunchedEffect(query) { if (query.isNotBlank()) delay(120); debounced = query }
    val filtering = indexed && debounced.isNotBlank()
    // Names are folded once per list (off the main thread), not again on every keystroke.
    val folded by produceState<ArtistFilter.Index?>(null, all, indexed) {
        value = if (!indexed) null else withContext(Dispatchers.Default) { ArtistFilter.Index(all) }
    }
    val matches by produceState<List<ArtistFilter.Match>?>(null, folded, debounced, filtering) {
        val names = folded
        value = if (!filtering || names == null) null else withContext(Dispatchers.Default) { names.matches(debounced) }
    }
    io.github.segno_app.android.ui.shell.PageBackHandler(query.isNotEmpty()) { query = "" }
    val faces = remember(recent, all) { if (indexed) recentArtists(recent, all) else emptyList() }
    val showRecent = indexed && faces.isNotEmpty() && !filtering
    val showIndex = indexed && !filtering
    val lead = (if (indexed) 1 else 0) + (if (showRecent) 1 else 0)
    // Wide-layouts §6: rows in columns on wide windows, with full-span letter headers instead of the gutter letter.
    val columns = artistColumns(windowShape(), density.fontScale)
    val headed = columns > 1 && showIndex && sections.isNotEmpty()
    // One grid at every size, so a rotation keeps the first artist in view by its key (the headers come and go).
    // OF-1c4: the way back's cross-fade keeps the same artist in view (by its key: the phone's list is shorter).
    val list = io.github.segno_app.android.ui.offline.rememberAnchoredGridState { key ->
        when (key) {
            "filter" -> 0.takeIf { indexed }
            "recent" -> (if (indexed) 1 else 0).takeIf { showRecent }
            else -> all.indexOfFirst { it.id == key }.takeIf { it >= 0 }
                ?.let { io.github.segno_app.android.ui.offline.sectionedIndex(it, lead, if (headed) sections else emptyList()) }
        }
    }
    // Headers going away (columns back to one, the activity keeps this state): a header at the top has no key to follow,
    // so the grid would keep its raw index, one artist further per header above. Start at its section's first artist.
    // Read without observing: the remember runs once per flip, not on every scroll frame.
    remember(headed) {
        // firstVisibleItemIndex, not visibleItemsInfo.first(): the top content padding keeps the row above it laid out.
        if (!headed && showIndex) Snapshot.withoutReadObservation {
            val first = list.firstVisibleItemIndex
            list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == first }?.key
        }?.let { letterHeaderRow(it, sections, lead) }?.let { list.requestScrollToItem(it) }
    }
    val header = rememberEnterAlwaysHeader(list)
    val statusBar = statusBarTop()
    val statusPx = with(density) { statusBar.toPx() }
    val dock = io.github.segno_app.android.ui.shell.LocalDockPadding.current
    // Lazy index of each section's first item: its first row (gutter) or its letter header (columns).
    val starts = remember(sections, lead, headed) { artistSectionStarts(sections, lead, headed) }
    // Gutter: the letter sticks at the status bar (or under the returning title).
    val gutterTop = { statusPx + header.bottomPx.coerceAtLeast(0f) + with(density) { 6.dp.toPx() } }
    val gutterLine = { gutterTop() - with(density) { LetterInset.toPx() } }
    // Columns: the letter header pins under the title bar, as the Albums tab's sections do.
    val bandLine = { statusPx + header.bottomPx.coerceAtLeast(0f) - with(density) { 4.dp.toPx() } }
    val pinned = remember(starts, showIndex, headed, statusPx) { derivedStateOf {
        if (!showIndex) -1 else pinnedSection(starts, list.visibleItems(), if (headed) bandLine() else gutterLine())
    } }
    val scrollTarget = remember(list) { list.scrollTarget() }
    BoxWithConstraints(Modifier.fillMaxSize().pageSemantics("Artists").testTag("artistsTab")) {
        // Read during layout (the filter scrolls away, the title bar moves): no recomposition per frame.
        val thumbTop: androidx.compose.ui.unit.Density.() -> Float = {
            val filter = list.visibleItems().firstOrNull { it.key == "filter" }?.let { it.top + it.size }?.toFloat() ?: 0f
            maxOf(statusPx + 16.dp.toPx(), filter + 16.dp.toPx(), statusPx + header.bottomPx + 16.dp.toPx())
        }
        val headerHeight = with(density) { header.heightPx.toDp() }
        // Columns span the page as the Albums grid does (no 720 column); one column keeps the centred column. Beside the rail
        // the rows start at the rail's clearance (no touch area or ripple nearer the rail) and their content RailContentGap
        // in, on the 88 dp line where the Albums tiles start (wide-layouts §1).
        val rail = LocalRail.current
        val besideRail = rail && columns > 1
        val inset = if (besideRail) RailContentGap else ArtistRowInset
        val margins = pageMargins(pageMargin(maxWidth), rail).let { if (rail) it.copy(start = 0.dp) else it }
        val sides = if (columns > 1) pageSafeSides() + margins else pageColumnSides(maxWidth)
        val text = PageSides(sides.start + inset, sides.end + ArtistRowInset)
        val shown = if (filtering) matches?.size ?: 0 else all.size
        LazyVerticalGrid(GridCells.Fixed(columns), Modifier.fillMaxSize().nestedScroll(header.connection).testTag("artists")
            .semantics {
                // Rows only: a filter shows just its matches.
                collectionInfo = CollectionInfo(rowCount = (shown + columns - 1) / columns, columnCount = columns)
            }, state = list,
            contentPadding = PaddingValues(start = sides.start, end = sides.end, top = statusBar + headerHeight, bottom = dock + 16.dp)) {
            val full: LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(maxLineSpan) }
            if (indexed) item(key = "filter", span = full, contentType = "filter") {
                ArtistFilterField(query, { query = it }, accent, Modifier.padding(start = inset, end = 16.dp, top = 4.dp))
            }
            if (showRecent) item(key = "recent", span = full, contentType = "recent") { RecentlyPlayed(faces, fetcher, accent, open, inset) }
            if (state.loading && all.isEmpty()) {
                item(key = "progress", span = full) { DelayedProgress(true) }
                items(8, key = { "skeleton-$it" }) {
                    Row(Modifier.fillMaxWidth().padding(start = inset, end = 16.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Skeleton(Modifier.size(48.dp).clip(CircleShape), 24.dp)
                        SkeletonText(Modifier.weight(1f).padding(start = 14.dp))
                    }
                }
            }
            if (state.failed && all.isEmpty()) item(key = "failed", span = full) {
                io.github.segno_app.android.ui.offline.CantLoadBlock("Couldn't load artists", "Check your connection and try again.", retry)
            }
            if (!state.loading && !state.failed && all.isEmpty()) item(key = "empty", span = full) {
                if (io.github.segno_app.android.ui.offline.LocalOnPhone.current != null)
                    StateBlock(Icons.Default.Person, "No saved music yet", "Artists of the music you play or prefer offline show here.")
                else StateBlock(Icons.Default.Person, "No artists in your library", "The server hasn't indexed any artists yet.")
            }
            val found = matches
            if (filtering && found != null) {
                if (found.isEmpty()) item(key = "noMatch", span = full) {
                    StateBlock(Icons.Default.Search, "No artists match “${debounced.trim()}”", compact = true)
                }
                gridItems(found, key = { it.artist.id }, contentType = { "artist" }) { match ->
                    ArtistRow(match.artist, fetcher, accent, gutter = null, group = -1, pinned = null, highlight = match.range,
                        open = open, start = inset)
                }
            } else if (headed) {
                // A letter header before each section's rows; rows before the first section (none from Segno) keep their place.
                val rows: LazyGridScope.(Int, Int) -> Unit = { from, until ->
                    items(until - from, key = { all[from + it].id }, contentType = { "artist" }) { i ->
                        ArtistRow(all[from + i], fetcher, accent, gutter = null, group = -1, pinned = null, highlight = null,
                            open = open, start = inset)
                    }
                }
                rows(0, sections.first().start)
                sections.forEachIndexed { s, section ->
                    item(key = letterKey(s, section.label), span = full, contentType = "letter") {
                        LetterHeader(section.label, accent, Modifier.testTag("letter-${section.label}"), start = inset)
                    }
                    rows(section.start, sections.getOrNull(s + 1)?.start ?: all.size)
                }
            } else if (!filtering) items(all.size, key = { all[it].id }, contentType = { "artist" }) { i ->
                val s = if (showIndex) index.sectionOf(i) else -1
                val first = s >= 0 && sections[s].start == i
                ArtistRow(all[i], fetcher, accent, if (first) sections[s].label else null, s, pinned.takeIf { showIndex }, null,
                    open = open, start = inset)
            }
        }
        if (headed) {
            // Spec §0.3 as on the Albums tab: one pinned letter under the title bar, pushed up by the next one.
            val s = pinned.value
            if (s >= 0) PinnedHeaderBand(backdrop, list, header.connection, bandLine, { pinnedPush(starts, list.visibleItems(), s, bandLine(), it) },
                Modifier.padding(start = sides.start, end = sides.end)) { LetterHeader(sections[s].label, accent, pinnedCopy = true, start = inset) }
        } else if (showIndex) {
            // Gutter mode: the sticky letter (spec §0.3 Artists), pushed up by the next group's letter.
            val group = pinned.value
            if (group >= 0) Box(Modifier.offset { IntOffset((sides.start + 4.dp).roundToPx(), gutterTop().roundToInt()) }
                .graphicsLayer {
                    translationY = pinnedPush(starts, list.visibleItems(), group, gutterLine(), LetterHeight.toPx())
                }.size(40.dp, LetterHeight).testTag("stickyLetter").semantics { contentDescription = sections[group].label; hideFromAccessibility() },
                contentAlignment = Alignment.Center) {
                Text(sections[group].label, style = SegnoType.capsLetter, color = accent.text, maxLines = 1)
            }
        }
        EnterAlwaysHeaderBar(header, backdrop, list, statusPx) {
            val count = NumberFormat.getIntegerInstance().format(all.size)
            val titleCount = if (all.isEmpty()) null else if (filtering) matches?.let { "${it.size} of $count" } ?: count else count
            LibraryTitle("Artists", titleCount,
                Modifier.padding(start = text.start, end = text.end).heightIn(min = 56.dp).wrapContentHeight(Alignment.CenterVertically))
        }
        if (showIndex) FastScroller(sections, scrollTarget, { pinned.value }, header, thumbTop, maxHeight - dock - 10.dp, accent)
    }
}

/** Where a row's (and the title's) content starts inside the row. */
private val ArtistRowInset = 16.dp

/**
 * Wide-layouts §6: artist rows per line. One on phone portrait (the gutter letter), two on
 * phone landscape and tablet portrait, three on tablet landscape unless the font scale is 1.5 or more.
 */
internal fun artistColumns(shape: WindowShape, fontScale: Float): Int = when (shape) {
    WindowShape.PhonePortrait -> 1
    WindowShape.PhoneLandscape, WindowShape.TabletPortrait -> 2
    WindowShape.TabletLandscape -> if (fontScale >= 1.5f) 2 else 3
}

/**
 * The lazy index of each section's first item after [lead] items: its first row (gutter mode), or with [headers] its
 * letter header, one per section before it. The pinned letter and the fast scroller's bubble read sections through it.
 */
internal fun artistSectionStarts(sections: List<LibrarySection>, lead: Int, headers: Boolean): IntArray =
    IntArray(sections.size) { lead + sections[it].start + if (headers) it else 0 }

/** The key of section [s]'s letter header in the columns layout. */
internal fun letterKey(s: Int, label: String) = "letter-$s-$label"

/** The lazy index a letter header's [key] stands for once the headers are gone: its section's first artist; else null. */
internal fun letterHeaderRow(key: Any?, sections: List<LibrarySection>, lead: Int): Int? =
    (key as? String)?.takeIf { it.startsWith("letter-") }?.removePrefix("letter-")?.substringBefore('-')?.toIntOrNull()
        ?.let { sections.getOrNull(it) }?.let { lead + it.start }

/**
 * A full-span letter header in the columns layout: a plain letter in `index` (`accent.text`), as the Albums tab's Title
 * letters (as the Mac), then the section rule.
 * The [pinnedCopy] on the band is drawn only: TalkBack reads the header in the list once (as the portrait sticky letter).
 */
@Composable
private fun LetterHeader(letter: String, accent: AccentState, modifier: Modifier = Modifier, pinnedCopy: Boolean = false,
    start: Dp = ArtistRowInset) {
    Row(modifier.fillMaxWidth().heightIn(min = 40.dp).padding(start = start, end = 16.dp, top = 10.dp)
        .then(if (pinnedCopy) Modifier.clearAndSetSemantics { hideFromAccessibility() } else Modifier.semantics(mergeDescendants = true) { heading() }),
        verticalAlignment = Alignment.CenterVertically) {
        Text(letter, style = SegnoType.index, color = accent.text, maxLines = 1)
        Box(Modifier.padding(start = 8.dp).weight(1f).height(1.dp).background(LibOutline))
    }
}

@Composable
private fun ArtistFilterField(query: String, change: (String) -> Unit, accent: AccentState, modifier: Modifier) {
    var focused by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    BasicTextField(query, change, modifier.fillMaxWidth().testTag("artistFilter").onFocusChanged { focused = it.isFocused },
        singleLine = true, textStyle = SegnoType.row.copy(color = Ink.primary), cursorBrush = SolidColor(accent.text),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        decorationBox = { field ->
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(24.dp)).background(Color.White.copy(alpha = .075f))
                .then(if (focused) Modifier.border(1.5.dp, accent.text, RoundedCornerShape(24.dp)) else Modifier),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Search, null, Modifier.padding(start = 14.dp, end = 10.dp).size(22.dp), tint = Ink.secondary)
                Box(Modifier.weight(1f)) {
                    if (query.isEmpty()) Text("Search artists", style = SegnoType.row,
                        color = Ink.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    field()
                }
                if (query.isNotEmpty()) IconButton(onClick = { change("") }, Modifier.size(48.dp).testTag("artistFilterClear")) {
                    Icon(Icons.Default.Close, "Clear search", tint = Ink.primary)
                } else Spacer(Modifier.width(16.dp))
            }
        })
}

@Composable
private fun RecentlyPlayed(faces: List<Artist>, fetcher: CoverArtFetcher, accent: AccentState, open: (Artist) -> Unit, start: Dp) {
    Column(Modifier.padding(top = 16.dp, bottom = 12.dp).testTag("recentArtists")) {
        CapsText("Recently played", Modifier.padding(start = start, bottom = 10.dp).semantics { heading() })
        LazyRow(contentPadding = PaddingValues(start = start, end = 16.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            items(faces, key = { it.id }) { artist ->
                val menus = io.github.segno_app.android.ui.menu.LocalItemMenus.current
                Column(Modifier.width(64.dp).combinedClickable(onClick = { open(artist) }, onLongClick = { menus?.artist(artist) },
                    onLongClickLabel = "Artist actions").testTag("recent-${artist.id}"),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    ArtistAvatar(artist, fetcher, 64.dp, accent)
                    Text(artist.name, Modifier.padding(top = 6.dp), fontSize = 12.sp, fontWeight = FontWeight(600), color = Ink.primary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                }
            }
        }
    }
}

/** Spec §1 ArtistRow: 64 dp, gutter letter on a group's first row, 48 dp avatar, name and plural release count. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ArtistRow(artist: Artist, fetcher: CoverArtFetcher, accent: AccentState, gutter: String?, group: Int, pinned: State<Int>?,
    highlight: IntRange?, open: (Artist) -> Unit, start: Dp) {
    val menus = io.github.segno_app.android.ui.menu.LocalItemMenus.current
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).testTag("artist-${artist.id}")
        // The first row of a letter group is the heading TalkBack jumps to (the gutter letter itself is hidden from it).
        .then(if (gutter != null) Modifier.semantics { heading() } else Modifier)
        .combinedClickable(onClick = { open(artist) }, onLongClick = { menus?.artist(artist) }, onLongClickLabel = "Artist actions")
        .padding(start = if (pinned != null) 4.dp else start, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (pinned != null) Box(Modifier.width(40.dp).height(LetterHeight).drawWithContent {
            // The sticky copy takes over once this letter reaches it; never both at once.
            if (pinned.value != group) drawContent()
        }, contentAlignment = Alignment.Center) {
            if (gutter != null) Text(gutter, Modifier.clearAndSetSemantics { }, style = SegnoType.capsLetter,
                color = accent.text, maxLines = 1)
        }
        ArtistAvatar(artist, fetcher, 48.dp, accent, Modifier.padding(vertical = 8.dp))
        Column(Modifier.weight(1f).padding(start = 14.dp, top = 8.dp, bottom = 8.dp)) {
            Text(buildAnnotatedString {
                val range = highlight?.takeIf { !it.isEmpty() && it.last < artist.name.length }
                if (range == null) append(artist.name) else {
                    append(artist.name.substring(0, range.first))
                    withStyle(SpanStyle(color = accent.text, fontWeight = FontWeight(700))) { append(artist.name.substring(range.first, range.last + 1)) }
                    append(artist.name.substring(range.last + 1))
                }
            }, style = SegnoType.item, color = Ink.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            artist.albumCount?.let { Text(pluralStringResource(R.plurals.releases, it, it), style = SegnoType.detail, color = Ink.secondary, maxLines = 1) }
        }
    }
}

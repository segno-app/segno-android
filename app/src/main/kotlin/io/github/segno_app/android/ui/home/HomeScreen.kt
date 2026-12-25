@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package io.github.segno_app.android.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import io.github.segno_app.android.artwork.*
import io.github.segno_app.android.ui.common.*
import io.github.segno_app.android.ui.library.AlbumSort
import io.github.segno_app.android.ui.library.BEST_NEW_TITLE
import io.github.segno_app.android.ui.library.currentRating
import io.github.segno_app.core.model.*
import io.github.segno_app.core.segno.CoverClass
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.roundToInt
import io.github.segno_app.android.ui.theme.SegnoType
import io.github.segno_app.android.ui.theme.Ink

/**
 * Home shelves whose heading opens the full list: Albums in the shelf's own [sort] (as on macOS; Best New
 * too), or the Playlists tab ([sort] null).
 */
enum class HomeList(val title: String, val sort: AlbumSort?) {
    RECENTLY_PLAYED("Recently Played", AlbumSort.PLAYED), NEWEST("New in Library", AlbumSort.ADDED),
    BEST_NEW(BEST_NEW_TITLE, AlbumSort.BEST_NEW), PLAYLISTS("Playlists", null)
}

/**
 * The top block (the Mac's `lastPlayed` and `wall`): the big cover is the newest Recently Played album that
 * is not playing; the wall is the rest, in Segno's order, without the playing one (it has the mini player and Best New).
 */
internal data class HomeTop(val big: Album?, val wall: List<Album>)

internal fun homeTop(state: HomeState): HomeTop {
    val shown = state.recentlyPlayed.filter { it.id != state.playingAlbumId }
    return HomeTop(shown.firstOrNull(), shown.drop(1))
}

private fun shelvesEmpty(state: HomeState) = state.albums.isEmpty() && state.recentlyPlayed.isEmpty() && state.playlists.isEmpty()

/** Home's list keys in order; the LazyColumn below is built from them (OF-1c4 scroll anchor). */
internal fun homeKeys(state: HomeState): List<String> {
    val skeleton = state.loading && shelvesEmpty(state)
    return buildList {
        add("title")
        if (skeleton) add("progress")
        if (homeTop(state).big != null || skeleton) add(HomeList.RECENTLY_PLAYED.title)
        if (state.albums.isNotEmpty() || skeleton) add(HomeList.NEWEST.title)
        if (state.bestNew.isNotEmpty()) add(HomeList.BEST_NEW.title)
        if (state.playlists.isNotEmpty()) add(HomeList.PLAYLISTS.title)
    }
}

/**
 * Home (wide-layouts §6): the title row, Recently Played (the lead page), New in
 * Library, Best New, Playlists as rows, the Settings footer. Sizes come from [HomeLayout], per shelf from the width it is
 * measured at ([MeasuredLayout]); shelves page by whole pages, 30 between sections.
 */
@Composable
fun HomeScreen(state: HomeState, fetcher: CoverArtFetcher, retry: () -> Unit, openSettings: () -> Unit = {}, openPlaylist: (Playlist) -> Unit = {}, openList: (HomeList) -> Unit = {},
    /** The radio button or station pill left of the gear; null without `autodj`. */
    stationButton: (@Composable () -> Unit)? = null, open: (Album) -> Unit) {
    val keys = homeKeys(state)
    // OF-1c4: the way back's cross-fade keeps the same shelf in view (by its key: the phone may lack a shelf).
    val list = io.github.segno_app.android.ui.offline.rememberAnchoredListState { keys.indexOf(it).takeIf { i -> i >= 0 } }
    // The page's sides: on phone landscape clear of the rail too (wide-layouts §7); the margins inside them are HomeLayout's.
    val safe = pageSafeSides()
    val shape = windowShape()
    val rail = LocalRail.current
    Box(Modifier.fillMaxSize().padding(start = safe.start, end = safe.end)) {
    // The title row's and the footer's margins depend on the window's shape only; the shelves' sizes on their width.
    val sides = HomeLayout.margins(shape, rail)
    val skeleton = state.loading && shelvesEmpty(state)
    LazyColumn(Modifier.fillMaxSize().statusBarsPadding().pageSemantics("Home").testTag("home"), state = list,
        contentPadding = PaddingValues(bottom = io.github.segno_app.android.ui.shell.LocalDockPadding.current + 16.dp)) {
        for (key in keys) item(key = key) {
            when (key) {
                "title" -> Row(Modifier.fillMaxWidth().padding(start = sides.start, end = sides.end), verticalAlignment = Alignment.CenterVertically) {
                    Text("Home", Modifier.weight(1f).semantics { heading() }, style = SegnoType.appbar)
                    // DJ, then Queues (as on the Mac); Settings is a quiet row at the end of Home.
                    stationButton?.invoke()
                }
                "progress" -> DelayedProgress(true)
                HomeList.RECENTLY_PLAYED.title -> MeasuredLayout(rail) { TopBlock(homeTop(state), it, skeleton, fetcher, openList, open) }
                HomeList.NEWEST.title -> MeasuredLayout(rail) { NewInLibrary(state.albums, it, skeleton, fetcher, openList, open) }
                HomeList.BEST_NEW.title -> MeasuredLayout(rail) { BestNew(state.bestNew, state.playingAlbumId, it, fetcher, openList, open) }
                HomeList.PLAYLISTS.title -> MeasuredLayout(rail) { Playlists(state.playlists, it, fetcher, openList, openPlaylist) }
            }
        }
        if (state.failed && shelvesEmpty(state)) item(key = "error") {
            io.github.segno_app.android.ui.offline.CantLoadBlock("Couldn't load Home", "Check your connection and try again.", retry)
        }
        if (!state.loading && !state.failed && shelvesEmpty(state) && state.bestNew.isEmpty()) item(key = "empty") {
            if (io.github.segno_app.android.ui.offline.LocalOnPhone.current != null) StateBlock(Icons.Default.LibraryMusic, "No saved music yet", "Albums you play or prefer offline show here.")
            else StateBlock(Icons.Default.LibraryMusic, "Your library is empty", "The server hasn't indexed any albums yet.")
        }
        // Settings is Home's footer: a hairline, then a full-width row (gear, "Settings", chevron).
        item(key = "settings") {
            Column(Modifier.fillMaxWidth().padding(top = SECTION_GAP)) {
                HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
                val muted = MaterialTheme.colorScheme.onSurfaceVariant
                // 24 in on a phone in portrait; elsewhere on the page's lines like everything else (wide-layouts §1): 88 beside
                // the rail, 40 on a tablet.
                val portrait = shape == io.github.segno_app.android.ui.common.WindowShape.PhonePortrait
                Row(Modifier.fillMaxWidth().clickable(onClickLabel = "Open settings", onClick = openSettings)
                    .padding(start = if (portrait) 24.dp else sides.start, end = if (portrait) 24.dp else sides.end, top = 24.dp, bottom = 24.dp)
                    .testTag("homeSettings"),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Settings, null, tint = muted)
                    // The chevron right after the label: 20 dp beside the 16 sp row text; the shelf headings
                    // use 16 dp.
                    Text("Settings", Modifier.padding(start = 16.dp), style = SegnoType.row, color = muted)
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.padding(start = 2.dp).size(20.dp), tint = muted)
                }
            }
        }
    }
    }
}

/**
 * A shelf's [HomeLayout] from the width this block is measured at, not from a value its lazy item captured when it was
 * composed. On the Pixel Tablet in landscape (1280 dp) Best New showed the portrait geometry (7 columns
 * of 89, three pages) while New in Library beside it had the landscape one. Best New's columns, cover and page count all
 * came from the `layout` its LazyColumn item was composed with, so that item most likely kept a stale composition after
 * the width changed; why Compose skipped its recomposition is unconfirmed. Measuring per shelf makes every frame, the
 * first included, use the current width whatever the cause.
 */
@Composable
private fun MeasuredLayout(rail: Boolean, content: @Composable (HomeLayout) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val shape = windowShape()
        val layout = remember(maxWidth, shape, rail) { HomeLayout.of(maxWidth, shape, rail) }
        content(layout)
    }
}

private val SECTION_GAP = 30.dp
/** The heading's row (24) and its gap to the covers (12). */
private val HEADING_GAP = 12.dp

/**
 * The lead tile's day (wide-layouts §6) from the album's last start ([Album.played]): Today, Yesterday, the weekday within the
 * week, else the date (with the year when not this one). Null without a date.
 */
internal fun lastPlayedDay(played: String?, now: java.time.ZonedDateTime, locale: java.util.Locale = java.util.Locale.getDefault()): String? {
    val day = io.github.segno_app.core.library.AlbumSectioner.parseDate(played, now.zone)?.toLocalDate() ?: return null
    val today = now.toLocalDate()
    return when {
        !day.isBefore(today) -> "Today"
        day == today.minusDays(1) -> "Yesterday"
        day.isAfter(today.minusDays(7)) -> day.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, locale)
        else -> java.time.format.DateTimeFormatter.ofPattern(if (day.year == today.year) "d MMM" else "d MMM yyyy", locale).format(day)
    }
}

/**
 * The lead cover's TalkBack words: "Last played · <day>". Nothing is drawn for it (the Mac shows no label on that cover).
 */
internal fun lastPlayedSaid(day: String?) = day?.let { "Last played · $it" } ?: "Last played"

/** Playlists reserve only the rows they show: 1–3 playlists take no four-row block. */
internal fun playlistRowsShown(count: Int, layout: HomeLayout) = min(count, layout.playlistRows)

/** The items of this shown list on [paging]'s [page]. */
private fun <T> List<T>.onPage(paging: ShelfPaging, page: Int): List<T> =
    paging.items(page).let { subList(it.first.coerceAtMost(size), (it.last + 1).coerceAtMost(size)) }

/**
 * A shelf's pager over [items] shown items in [paging]'s pages. A rotate or a fold changes the page sizes: the pager then
 * goes to the page holding the item that led the page it was on, never past the last page (every page
 * full after a layout change too), and stays where it is when that page still holds it ([ShelfPaging.pageAfterChange]).
 */
@Composable
private fun rememberShelfPager(paging: ShelfPaging, items: Int): PagerState {
    val pager = rememberPagerState { paging.pages(items) }
    // Saveable, as the pager's page: the shelf's lazy item is disposed when scrolled away and comes back on the same page.
    var lead by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(paging, items > 0) {
        // Empty (loading, the first frame after process death): the saved page and lead wait for the items.
        if (items == 0) return@LaunchedEffect
        val page = paging.pageAfterChange(lead, pager.currentPage, pager.pageCount)
        // A swipe or fling under way is left alone; the lead follows where it settles.
        if (page != pager.currentPage && !pager.isScrollInProgress) {
            // A drag that starts meanwhile wins the pager (user input outranks this scroll); tracking goes on below.
            try { pager.scrollToPage(page) } catch (e: CancellationException) { currentCoroutineContext().ensureActive() }
        }
        // Only after the move: the page before it would replace the lead it is looking for.
        snapshotFlow { pager.settledPage }.collect { lead = paging.leadOn(lead, it, pager.pageCount) }
    }
    return pager
}

/** The badge by the cover it sits on (PF-9b). */
private fun badgeSize(size: Dp) = if (size >= 140.dp) BadgeSize.Large else BadgeSize.Medium

/**
 * A shelf heading: 24 visible (more with a larger font), 48 to touch (the 12 above it comes out of the section gap or
 * the top block's start, the 12 below is the gap to the covers). It opens its [list] (chevron, "Show all"). [pager]: page dots at its end.
 */
@Composable
private fun ShelfHeading(title: String, list: HomeList, open: (HomeList) -> Unit, pager: PagerState, start: Dp, end: Dp) {
    Row(Modifier.fillMaxWidth().clickable(onClickLabel = "Show all $title") { open(list) }
        .padding(start = start, end = end, top = HEADING_GAP, bottom = HEADING_GAP).heightIn(min = 24.dp).testTag("shelfHeading-$title"),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).semantics(mergeDescendants = true) { heading() }, verticalAlignment = Alignment.CenterVertically) {
            CapsText(title)
            // 16 dp, tertiary, no gap (the glyph's own margin clears the text); the
            // whole 48 dp row is the touch target.
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(16.dp).testTag("shelfChevron-$title"),
                tint = Ink.tertiary)
        }
        if (pager.pageCount >= 2) PageDots(pager)
    }
}

/**
 * Material 3 has no page indicator: quiet dots (6, the current page 16 wide, 6 apart), one a page; a shelf has at
 * most [HomeLayout.MAX_PAGES] pages ([ShelfPaging]).
 */
@Composable
private fun PageDots(pager: PagerState) {
    val ink = MaterialTheme.colorScheme.onSurface
    Row(Modifier.padding(start = 8.dp).clearAndSetSemantics { }.testTag("pageDots"), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (i in 0 until pager.pageCount) {
            val current = i == pager.currentPage
            Box(Modifier.size(width = if (current) 16.dp else 6.dp, height = 6.dp).clip(CircleShape)
                .background(ink.copy(alpha = if (current) .85f else .28f)))
        }
    }
}

/**
 * Whole pages of a shelf ([HorizontalPager]); [start] and [end] are where the pages sit inside the pager, which runs to the
 * screen's edge so a turning page is not cut at the margin. [height] keeps every page the first one's height.
 */
@Composable
private fun ShelfPager(pager: PagerState, start: Dp, end: Dp, height: Dp, page: @Composable (Int) -> Unit) {
    HorizontalPager(pager, Modifier.fillMaxWidth().height(height), contentPadding = PaddingValues(start = start, end = end),
        pageSpacing = end, verticalAlignment = Alignment.Top) { page(it) }
}

/** Rows of fixed cells, [columns] a row, left-aligned; gaps never stretch. */
@Composable
private fun <T> CoverRows(items: List<T>, columns: Int, columnGap: Dp, rowGap: Dp, cell: @Composable (T) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(rowGap)) {
        items.chunked(columns).forEach { row -> Row(horizontalArrangement = Arrangement.spacedBy(columnGap)) { row.forEach { cell(it) } } }
    }
}

/**
 * Recently Played (wide-layouts §6): the heading and its dots span the block; page 1 is the lead tile (the newest album
 * that is not playing; TalkBack reads its last-played day) and two rows of the wall beside it, every later page a full grid at
 * the same tile. The lead swipes away with page 1. Whole pages only ([HomeLayout.recentPaging]).
 */
@Composable
private fun TopBlock(top: HomeTop, layout: HomeLayout, skeleton: Boolean, fetcher: CoverArtFetcher, openList: (HomeList) -> Unit, open: (Album) -> Unit) {
    val title = HomeList.RECENTLY_PLAYED.title
    val tile = layout.wallTile
    val gap = HomeLayout.WALL_GAP.dp
    val now = rememberNow()
    val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    // The heading's 48 touch height starts 12 above it, so the block starts 12 under the title row.
    Column(Modifier.fillMaxWidth().testTag("shelf-$title")) {
        val paging = layout.recentPaging
        // Item 0 is the lead; the playing album is already out of the wall ([homeTop]).
        val shelf = remember(top, paging) { top.big?.let { (listOf(it) + top.wall).take(paging.shown(1 + top.wall.size)) }.orEmpty() }
        val pager = rememberShelfPager(paging, shelf.size)
        ShelfHeading(title, HomeList.RECENTLY_PLAYED, openList, pager, layout.start, layout.end)
        val big = top.big
        if (big == null || skeleton) Row(Modifier.padding(start = layout.start), horizontalArrangement = Arrangement.spacedBy(gap)) {
            Skeleton(Modifier.size(layout.heroSize), ArtFrame.radius(layout.heroSize))
            CoverRows(List(layout.wallFirstPage) { it }, layout.wallColumns, gap, gap) { Skeleton(Modifier.size(tile), ArtFrame.radius(tile)) }
        } else ShelfPager(pager, layout.start, layout.end, layout.heroSize) { page ->
            val tiles = shelf.onPage(paging, page).let { if (page == 0) it.drop(1) else it }
            Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                if (page == 0) {
                    val day = remember(big.played, now, locale) { lastPlayedDay(big.played, now, locale) }
                    // One TalkBack stop: the day is part of the cover's words, with "Last played" before it.
                    AlbumCover(big, layout.heroSize, fetcher, CoverClass.MEDIUM, "album-$title-${big.id}", open, badge = true, pie = true,
                        said = lastPlayedSaid(day))
                }
                CoverRows(tiles, if (page == 0) layout.wallColumns else layout.wallColumns + 2, gap, gap) { album ->
                    AlbumCover(album, tile, fetcher, CoverClass.SMALL, "album-$title-${album.id}", open, badge = false, pie = true)
                }
            }
        }
    }
}

/**
 * Now, for day labels ("Today", "Tue"): read again on every resume (a new day, another time zone set meanwhile) and at
 * the next local midnight while shown; never per frame.
 */
@Composable
private fun rememberNow(): java.time.ZonedDateTime {
    var now by remember { mutableStateOf(java.time.ZonedDateTime.now()) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        // Only while started (a stopped activity keeps its composition; the playback service keeps the process): checked
        // on every start and at each midnight, and `now` changes only with the day or the zone (no recomposition on mount).
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) {
                val t = java.time.ZonedDateTime.now()
                if (t.toLocalDate() != now.toLocalDate() || t.zone != now.zone) now = t
                val midnight = t.toLocalDate().plusDays(1).atStartOfDay(t.zone)
                kotlinx.coroutines.delay(java.time.Duration.between(t, midnight).toMillis() + 1_000)
            }
        }
    }
    return now
}

/** New in Library: captioned covers, one row a page; whole pages ([HomeLayout.newPaging]). */
@Composable
private fun NewInLibrary(albums: List<Album>, layout: HomeLayout, skeleton: Boolean, fetcher: CoverArtFetcher, openList: (HomeList) -> Unit, open: (Album) -> Unit) {
    val title = HomeList.NEWEST.title
    // OF-1c-c: Home drawn from the phone (offline): partial albums say "7 of 12" under the cover.
    val onPhone = io.github.segno_app.android.ui.offline.LocalOnPhone.current
    val menus = io.github.segno_app.android.ui.menu.LocalItemMenus.current
    val cover = layout.shelfCover
    val gap = HomeLayout.SHELF_GAP.dp
    // The caption's lines at the font scale in use, so a larger font never cuts the artist line.
    val caption = 8.dp + with(LocalDensity.current) { SegnoType.bodyStrong.lineHeight.toDp() + SegnoType.detail.lineHeight.toDp() }
    Column(Modifier.padding(top = SECTION_GAP - HEADING_GAP).testTag("shelf-$title")) {
        val paging = layout.newPaging
        val shown = albums.take(paging.shown(albums.size))
        val pager = rememberShelfPager(paging, shown.size)
        ShelfHeading(title, HomeList.NEWEST, openList, pager, layout.start, layout.end)
        if (skeleton) Row(Modifier.padding(start = layout.start, end = layout.end), horizontalArrangement = Arrangement.spacedBy(gap)) {
            repeat(layout.shelfColumns) { Column(Modifier.width(cover)) { Skeleton(Modifier.size(cover), ArtFrame.radius(cover)); SkeletonText(Modifier.padding(top = 10.dp)) } }
        } else ShelfPager(pager, layout.start, layout.end, cover + caption) { page ->
            CoverRows(shown.onPage(paging, page), layout.shelfColumns, gap, 0.dp) { album ->
                val rating = currentRating(album.id, album.userRating)
                // The album sheet (it finds Resume album itself).
                Column(Modifier.width(cover).testTag("album-${album.id}").albumCell(rating, { open(album) }, { menus?.album(album) })) {
                    CoverBox(album, cover, fetcher, CoverClass.MEDIUM, badge = true, playing = false, pie = false)
                    Text(album.name, Modifier.padding(top = 8.dp), style = SegnoType.bodyStrong,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val part = onPhone?.album(album.id)
                    Text(if (part == null) album.artistName else "${album.artistName} · $part", style = SegnoType.detail,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/**
 * Best New (Segno's Highlights): two rows of covers, no text, no badge (every one is rated 4 or 5), no pie; the
 * playing album keeps its playing chip (its second job). One row while every album fits in it. The heading opens Albums
 * sorted by Best New.
 */
@Composable
private fun BestNew(albums: List<Album>, playingAlbumId: String?, layout: HomeLayout, fetcher: CoverArtFetcher, openList: (HomeList) -> Unit, open: (Album) -> Unit) {
    val title = HomeList.BEST_NEW.title
    val cover = layout.highlightCover
    val paging = layout.bestNewPaging
    val shown = albums.take(paging.shown(albums.size))
    val rows = if (shown.size > layout.highlightColumns) HomeLayout.HIGHLIGHT_ROWS else 1
    val rowGap = HomeLayout.HIGHLIGHT_ROW_GAP.dp
    Column(Modifier.padding(top = SECTION_GAP - HEADING_GAP).testTag("shelf-$title")) {
        val pager = rememberShelfPager(paging, shown.size)
        ShelfHeading(title, HomeList.BEST_NEW, openList, pager, layout.start, layout.end)
        ShelfPager(pager, layout.start, layout.end, rows * cover + (rows - 1) * rowGap) { page ->
            CoverRows(shown.onPage(paging, page), layout.highlightColumns, HomeLayout.HIGHLIGHT_COLUMN_GAP.dp, rowGap) { album ->
                AlbumCover(album, cover, fetcher, CoverClass.SMALL, "album-$title-${album.id}", open,
                    badge = false, pie = false, playing = album.id == playingAlbumId)
            }
        }
    }
}

/** Playlists as rows (60 high, a 50 picture, name and "n songs"): two columns of three from content 660, else one of four; at most four pages ([ShelfPaging.upToMaxPages]). */
@Composable
private fun Playlists(playlists: List<Playlist>, layout: HomeLayout, fetcher: CoverArtFetcher, openList: (HomeList) -> Unit, openPlaylist: (Playlist) -> Unit) {
    val title = HomeList.PLAYLISTS.title
    val menus = io.github.segno_app.android.ui.menu.LocalItemMenus.current
    // 60, or the two lines and a little air when the font is larger.
    val rowHeight = maxOf(60.dp, 10.dp + with(LocalDensity.current) { SegnoType.row.lineHeight.toDp() + SegnoType.detail.lineHeight.toDp() })
    Column(Modifier.padding(top = SECTION_GAP - HEADING_GAP).testTag("shelf-$title")) {
        val paging = layout.playlistPaging
        // Not whole pages (coordinator 14:28): a part-full last page of rows doesn't look like the shelf ended.
        val shown = playlists.take(paging.upToMaxPages(playlists.size))
        val pager = rememberShelfPager(paging, shown.size)
        ShelfHeading(title, HomeList.PLAYLISTS, openList, pager, layout.start, layout.end)
        ShelfPager(pager, layout.start, layout.end, playlistRowsShown(shown.size, layout) * rowHeight) { page ->
            Row(horizontalArrangement = Arrangement.spacedBy(HomeLayout.PLAYLIST_COLUMN_GAP.dp)) {
                shown.onPage(paging, page).chunked(layout.playlistRows).forEach { column ->
                    Column(Modifier.width(layout.playlistColumnWidth)) {
                        column.forEach { playlist ->
                            Row(Modifier.fillMaxWidth().height(rowHeight).testTag("playlist-${playlist.id}")
                                .combinedClickable(onClick = { openPlaylist(playlist) }, onLongClick = { menus?.playlist(playlist) }, onLongClickLabel = "Playlist actions"),
                                verticalAlignment = Alignment.CenterVertically) {
                                CoverImage(fetcher, playlist.coverArt, Modifier.size(50.dp).framedPlaylistArt(playlist.coverArt, playlist.coverGenerated, 50.dp),
                                    sizeClass = CoverClass.SMALL)
                                Column(Modifier.padding(start = 12.dp).weight(1f)) {
                                    Text(playlist.name, style = SegnoType.row, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("${playlist.songCount ?: 0} songs", style = SegnoType.detail,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** A cover without text (the big cover, the wall, Best New): tap opens, long-press the album sheet; read as the album cells are. */
@Composable
private fun AlbumCover(album: Album, size: Dp, fetcher: CoverArtFetcher, sizeClass: CoverClass, tag: String, open: (Album) -> Unit,
    badge: Boolean, pie: Boolean, playing: Boolean = false, said: String? = null) {
    val menus = io.github.segno_app.android.ui.menu.LocalItemMenus.current
    // [said]: extra words read with the cover (the lead's "Last played · <day>"); nothing is drawn for them.
    Box(Modifier.testTag(tag).semantics { contentDescription = itemLabel(album.name, album.artistName) + said?.let { ", $it" }.orEmpty() }
        .albumCell(currentRating(album.id, album.userRating), { open(album) }, { menus?.album(album) })) {
        CoverBox(album, size, fetcher, sizeClass, badge, playing, pie)
    }
}

@Composable
private fun CoverBox(album: Album, size: Dp, fetcher: CoverArtFetcher, sizeClass: CoverClass, badge: Boolean, playing: Boolean, pie: Boolean) {
    Box(Modifier.size(size)) {
        CoverImage(fetcher, album.artworkId, Modifier.fillMaxSize().framedArt(size), sizeClass = sizeClass)
        if (badge) AlbumRatingBadge(currentRating(album.id, album.userRating), badgeSize(size))
        ProgressChip(album, playing, pie, Modifier.align(Alignment.BottomStart))
    }
}

/** Whether a cover shows the unfinished pie ([pie] where the cover may show one; never on the playing album). */
private fun showsPie(album: Album, pie: Boolean, playing: Boolean) =
    pie && !playing && album.resume != null && album.progress == AlbumProgress.UNFINISHED

/**
 * BP-CONN-28, the Mac's chip slot (design language §7): one slot bottom-left on a cover, three states: playing (the
 * speaker), unfinished (a white pie to the stop point, where [pie]) or nothing (finished albums look like any cover).
 * 16 on dark glass, 5 inside the cover, the same on every cover and in no album colour.
 */
@Composable
private fun ProgressChip(album: Album, playing: Boolean, pie: Boolean, modifier: Modifier) {
    val resume = album.resume?.takeIf { showsPie(album, pie, playing) }
    if (!playing && resume == null) return
    val fraction = resume?.fraction(album.songCount) ?: 0f
    Box(modifier.padding(5.dp).size(16.dp).clip(CircleShape).background(Color.Black.copy(alpha = .78f))
        .border(0.5.dp, Color.White.copy(alpha = .14f), CircleShape)
        .testTag(if (playing) "playingChip-${album.id}" else "resumePie-${album.id}")
        .semantics { contentDescription = if (playing) "Playing" else "Unfinished, ${(fraction * 100).roundToInt()} percent" },
        contentAlignment = Alignment.Center) {
        if (playing) Icon(Icons.AutoMirrored.Filled.VolumeUp, null, Modifier.size(8.dp), tint = Color.White)
        // Material's CircularProgressIndicator draws a ring, not a filled wedge: the pie is one drawArc (as the Mac's trimmed circle).
        else androidx.compose.foundation.Canvas(Modifier.size(10.dp)) {
            drawCircle(Color.White.copy(alpha = .2f))
            drawArc(Color.White.copy(alpha = .92f), -90f, 360f * fraction.coerceIn(.04f, 1f), useCenter = true)
        }
    }
}

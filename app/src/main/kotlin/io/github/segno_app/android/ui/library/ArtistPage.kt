package io.github.segno_app.android.ui.library

import androidx.compose.animation.AnimatedVisibility
import io.github.segno_app.core.segno.CoverClass
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.BasicText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.segno_app.android.R
import io.github.segno_app.android.artwork.CoverArtFetcher
import io.github.segno_app.android.artwork.CoverImage
import io.github.segno_app.android.ui.common.*
import io.github.segno_app.android.ui.theme.AccentState
import io.github.segno_app.android.ui.theme.Base
import io.github.segno_app.android.ui.theme.pageBackdrop
import io.github.segno_app.core.model.Album
import io.github.segno_app.core.model.Artist
import io.github.segno_app.android.ui.theme.SegnoType
import io.github.segno_app.android.ui.theme.Ink
import io.github.segno_app.android.ui.theme.tabular
import io.github.segno_app.android.ui.theme.oneLineSteps

@Composable
private fun ArtistName(name: String, role: androidx.compose.ui.text.TextStyle, modifier: Modifier = Modifier) {
    val style = role.copy(color = Ink.primary)
    // AR-2 / LT-1: the block is always as tall as one line at the largest step (measured with the same style), so the
    // auto-size step the name lands on, and so its length, never changes the header height. A smaller step sits at the
    // bottom, next to the meta line.
    val oneLine = rememberTextMeasurer().measure("A", style, maxLines = 1).size.height
    Box(modifier.heightIn(min = with(LocalDensity.current) { oneLine.toDp() }), contentAlignment = Alignment.BottomStart) {
        // One line, stepped down to fit; above 130 % font the name may wrap to two lines instead (spec §3).
        BasicText(name, Modifier.testTag("artistName").semantics { heading() }, style = style,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            autoSize = style.oneLineSteps(22.sp))
    }
}

/** The banner's (and the wide page's square photo's) vertical alignment. */
private const val BannerBiasY = -.33f
/** The banner monogram's size to the banner's width on a 412 dp phone: a square's initials keep that proportion. */
private const val MonogramToBanner = 190f / 412f
/** Neutral avatar (pinned bar, no photo): #26292E with white initials, no accent. */
private val NeutralAvatar = AccentState(raw = Ink.primary, fill = Ink.primary, text = Ink.primary, onAccent = Base,
    wash = Color(0xFF26292E), backdrop = Color(0xFF26292E), strength = 0f, page = Base)

/**
 * The artist / discography page (spec §3.1): the Stage banner and name, then the
 * "Discography" heading with the sort control and one Timeline row per release (the same rows for 1, few and many
 * releases), then "Appears on" in the same rows. No divider line. [accent] is the artist's own Segno accent (the
 * resolver's artist page context, worn like an album page's): its dye and pinned bar, `text` for the
 * Timeline years, `raw` for the rating badges; the shell's menus and snackbars follow the same context. Best of, Play newest (or Play for one release), Shuffle and
 * Add to queue live in ⋮.
 */
@Composable fun ArtistScreen(state: LibraryState, fetcher: CoverArtFetcher, accent: AccentState,
    newest: Boolean, sort: () -> Unit, back: () -> Unit, retry: () -> Unit,
    open: (Album) -> Unit) {
    val page = state.artist
    val layout = state.projection.layout(newest)
    val albums = layout.albums
    // Sections by release type (a heading each only when there is more than one section).
    val sections = state.projection.sections(newest)
    val headed = sections.size > 1
    val appearances = state.projection.appearancesLayout(newest)
    // Wide-layouts §4: phone portrait keeps today's banner page; wider windows frame a square photo at the start (WideDetailLayout).
    val wide = wideDetail()
    val cover = timelineCover(wide?.shape)
    // OF-1c4: the way back's cross-fade keeps the same release in view (by its key: the phone has fewer of them).
    val list = io.github.segno_app.android.ui.offline.rememberAnchoredListState { key ->
        val keys = buildList {
            add("header")
            sections.forEach { s -> if (headed) add("section-${s.title}"); s.layout.albums.forEach { add(it.id) } }
            if (appearances.albums.isNotEmpty()) { add("appearsOn"); appearances.albums.forEach { add("appearance-${it.id}") } }
        }
        keys.indexOf(key).takeIf { it >= 0 }
    }
    // The screen's view model doesn't outlive the activity (ScreenModels), so after a rotation or recreation the
    // discography loads again and the first, item-less layout clamps the restored scroll position. Keep the restored
    // position and apply it once the releases are back.
    var restore by remember { mutableStateOf(list.firstVisibleItemIndex.takeIf { it > 0 }?.let { it to list.firstVisibleItemScrollOffset }) }
    LaunchedEffect(restore, page != null) {
        val (index, offset) = restore ?: return@LaunchedEffect
        if (page == null) return@LaunchedEffect
        list.scrollToItem(index, offset); restore = null
    }
    val density = LocalDensity.current
    val statusPx = with(density) { statusBarTop().toPx() }
    // The bar's bottom: a wide page's content top, else the status bar plus 56.
    val barBottom = wide?.let { with(density) { it.top.toPx() } } ?: (statusPx + with(density) { 56.dp.toPx() })
    // The name's bottom inside the header item. Pinning reads it against the list's scroll offset: the header's own
    // global position isn't reported when only the lazy list's placement moves it (a short list that never scrolls the
    // header out kept the bar pinned after scrolling back to the top).
    var nameBottom by remember { mutableFloatStateOf(Float.MAX_VALUE) }
    val pinned by remember(barBottom) { derivedStateOf { list.firstVisibleItemIndex > 0 ||
        nameBottom - list.firstVisibleItemScrollOffset < barBottom } }
    // A wide page measures the name in document space (item-local plus the list's top padding), as the album page does its block.
    val space = remember { ItemSpace() }
    space.top = wide?.let { with(density) { it.top.toPx() } } ?: 0f
    val menus = io.github.segno_app.android.ui.menu.LocalItemMenus.current
    // The page's ⋮ opens the one artist sheet.
    val openMenu = { page?.let { menus?.artist(it.artist) }; Unit }
    val menuIcon: @Composable () -> Unit = { Icon(Icons.Default.MoreVert, "Artist actions") }
    // The header item's lead (banner and name, or the wide header), then the load states and the Discography heading.
    @Composable fun Header(modifier: Modifier = Modifier, lead: @Composable () -> Unit) {
        Column(modifier) {
            lead()
            if (page == null && state.failed) io.github.segno_app.android.ui.offline.CantLoadBlock("Couldn't load artist",
                if (state.offline) "You're offline and this artist isn't saved." else "Check your connection and try again.", retry)
            if (page != null) {
                if (albums.isEmpty()) Text("No albums by this artist in your library", Modifier.padding(horizontal = TextInset, vertical = 8.dp))
                // The heading row sits 26 dp under the meta line; the rows start 6 dp below it (12 dp row gap, so 10 + 12).
                // Wide-layouts §4: "DISCOGRAPHY 7", the count of the artist's own releases.
                else DiscographyHeading("Discography", albums.size, Modifier.padding(bottom = 10.dp).testTag("artistDiscographyHeader")) {
                    TimelineSort(newest, sort)
                }
            }
        }
    }
    // Everything after the header: the Timeline as today, then "Appears on".
    val releases: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {
        if (page == null && state.loading) items(4) { SkeletonRow(cover) }
        sections.forEach { section ->
            if (headed) item(key = "section-${section.title}") {
                val count = section.layout.albums.size
                CapsHeading(section.title, count, Ink.secondary, Modifier.padding(start = TextInset, end = TextInset, top = 8.dp)
                    .semantics(mergeDescendants = true) { heading() }.testTag("artistSection-${section.title}"),
                    spokenCount = pluralStringResource(R.plurals.releases, count, count))
            }
            itemsIndexed(section.layout.albums, key = { _, album -> album.id }) { index, album ->
                TimelineRow(album, section.layout.yearLabels[index], accent.text, null, fetcher, open, cover)
            }
        }
        if (appearances.albums.isNotEmpty()) {
            item(key = "appearsOn") { DiscographyHeading("Appears on", null, Modifier.padding(top = 16.dp).testTag("artistAppearsOn")) {} }
            itemsIndexed(appearances.albums, key = { _, album -> "appearance-${album.id}" }) { index, album ->
                TimelineRow(album, appearances.yearLabels[index], accent.text, album.artistName.takeIf { it.isNotBlank() },
                    fetcher, open, cover, tag = "artist-appearance-${album.id}")
            }
        }
    }
    val dockPadding = io.github.segno_app.android.ui.shell.LocalDockPadding.current
    Box(Modifier.fillMaxSize().pageBackdrop(accent)
        .pageSemantics(page?.artist?.name ?: "Artist").testTag("artistBackdrop")) {
        if (wide != null) {
            // Wide-layouts §4: the framed square photo (no fade); no photo, today's monogram in the square.
            val photo: @Composable (Modifier) -> Unit = { modifier ->
                Box(modifier.framedArt(wide.art, FrameShadow.Framed).background(io.github.segno_app.android.artwork.CoverTile).testTag("artistPhoto")) {
                    val artist = page?.artist
                    val monogram: @Composable BoxScope.() -> Unit = { if (artist != null) ArtistMonogram(artist, Modifier.fillMaxSize(), wide.art) }
                    if (artist?.coverArt != null) CoverImage(fetcher, artist.coverArt, Modifier.fillMaxSize().testTag("artistBanner"), sizeClass = CoverClass.LARGE,
                        alignment = BiasAlignment(0f, BannerBiasY), missing = monogram)
                    else monogram()
                }
            }
            WideDetailLayout(wide, back, openMenu, "Artist actions", "artistMenu", menuEnabled = page != null,
                list = list, barShown = pinned, art = photo) {
                LazyColumn(Modifier.fillMaxSize().testTag("discography"), state = list,
                    contentPadding = PaddingValues(start = wide.listStart, end = wide.listEnd, top = wide.top, bottom = dockPadding + 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    item(key = "header") {
                        Header(Modifier.onPlaced(space::item)) {
                            // Name and meta beside the photo (bottom-aligned beside it on tablet portrait); the Timeline below.
                            WideDetailHeader(wide, photo) {
                                Column(Modifier.padding(horizontal = TextInset)) {
                                    if (page?.artist == null && state.loading) { DelayedProgress(true); SkeletonText() }
                                    page?.artist?.let { artist ->
                                        ArtistIdentity(artist, albums, artistNameRole(wide.shape), kicker = false) { name ->
                                            space.part("name", name) { _, bottom -> nameBottom = bottom }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    releases()
                }
                // The pinned bar spans the end column (the page on tablet portrait); Back and ⋮ stay on the top row above it.
                ArtistPinnedBar(pinned && page != null, page?.artist, fetcher, accent.page, WideTopRow,
                    PageSides(wide.barStart, wide.barEnd), height = wide.top)
            }
        } else {
        // The bars' controls keep clear of a landscape cutout or side navigation bar (0 in portrait).
        val safe = pageSafeSides()
        LazyColumn(Modifier.fillMaxSize().testTag("discography"), state = list,
            contentPadding = PaddingValues(start = safe.start, end = safe.end, bottom = dockPadding + 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item(key = "header") { Header { StageHeader(page?.artist, state, albums, fetcher) { nameBottom = it } } }
            releases()
        }
        // Glass back and overflow over the banner until the pinned bar takes over (spec §3.1).
        if (!pinned) {
            // 40 dp glass circles with 48 dp hit areas, as on the album page.
            // A11Y-1 P1: Back and the menu are read before the timeline they are drawn over.
            StageGlassButton(back, Modifier.statusBarsPadding().padding(start = safe.start).pageHeader(), slotTag = "stageBackSlot") {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Ink.primary)
            }
            StageGlassButton(openMenu, Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(end = safe.end).pageHeader(),
                buttonTag = "artistMenu", enabled = page != null, content = menuIcon)
        }
        ArtistPinnedBar(pinned && page != null, page?.artist, fetcher, accent.page, 56.dp, safe,
            leading = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            trailing = { IconButton(onClick = openMenu, Modifier.testTag("artistMenu"), enabled = page != null, content = menuIcon) })
        }
    }
}

/**
 * The pinned bar (spec §3.1): the page colour with a 1 dp rule at its foot, then the 32 dp avatar and the name, between
 * [leading] and [trailing]; it fades in once the name is under it. Its row is [rowHeight] under the status bar, within [sides];
 * a wide page's bar is [height] tall (its content top).
 */
@Composable
private fun ArtistPinnedBar(visible: Boolean, artist: Artist?, fetcher: CoverArtFetcher, color: Color, rowHeight: Dp,
    sides: PageSides, height: Dp? = null, leading: @Composable () -> Unit = {}, trailing: @Composable () -> Unit = {}) {
    AnimatedVisibility(visible, Modifier.pageHeader(), enter = fadeIn(tween(150)), exit = fadeOut(tween(150))) {
        Box(Modifier.fillMaxWidth().then(if (height != null) Modifier.height(height) else Modifier).background(color).drawWithContent {
            drawContent(); drawRect(LibOutline, Offset(0f, size.height - 1.dp.toPx()), Size(size.width, 1.dp.toPx()))
        }.testTag("artistPinnedBar")) {
            Row(Modifier.fillMaxWidth().statusBarsPadding().height(rowHeight).padding(start = sides.start, end = sides.end),
                verticalAlignment = Alignment.CenterVertically) {
                leading()
                artist?.let { ArtistAvatar(it, fetcher, 32.dp, NeutralAvatar) }
                Text(artist?.name.orEmpty(), Modifier.weight(1f).padding(start = 12.dp), style = SegnoType.bar,
                    color = Ink.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                trailing()
            }
        }
    }
}

/**
 * The "Discography" / "Appears on" heading row on the 20 dp text edge, 48 dp tall for the sort control ([trailing]):
 * `caps` with the [count] in quaternary ink (wide-layouts §4, design language §5.3; "APPEARS ON" has none).
 */
@Composable
private fun DiscographyHeading(title: String, count: Int?, modifier: Modifier, trailing: @Composable RowScope.() -> Unit) {
    Row(modifier.fillMaxWidth().padding(start = TextInset, end = 12.dp, top = 26.dp).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically) {
        // TalkBack: "Discography, 7 releases" (the drawn count alone would read as a bare number).
        CapsHeading(title, count, Ink.secondary, Modifier.weight(1f).semantics(mergeDescendants = true) { heading() },
            spokenCount = count?.let { pluralStringResource(R.plurals.releases, it, it) })
        trailing()
    }
}

/** The sort control: "Newest first" / "Oldest first" with the sort glyph, white, no accent, 48 dp tall. */
@Composable
private fun TimelineSort(newest: Boolean, sort: () -> Unit) {
    val state = if (newest) "Sorted newest first" else "Sorted oldest first"
    val action = if (newest) "sort oldest first" else "sort newest first"
    Row(Modifier.testTag("artistSort").heightIn(min = 48.dp).clickable(onClick = sort)
        .clearAndSetSemantics { contentDescription = state; role = Role.Button; onClick(action) { sort(); true } }
        .padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(Icons.AutoMirrored.Filled.Sort, null, Modifier.size(18.dp), tint = Ink.primary)
        Text(if (newest) "Newest first" else "Oldest first", style = SegnoType.label, color = Ink.primary, maxLines = 1)
    }
}

/**
 * One Timeline row: a 46 dp year column ([year] only on the first row of a year, 15 sp, weight 800,
 * in [yearColor], the artist accent's `text`) on the cover's top line, a 112 dp cover with the rating badge (Medium, in
 * the artist's `raw`: the page's view accent, PF-9a), the title in 16 sp on up to two lines and the meta line "[artist ·] type · 52m"
 * ([timelineMeta]).
 */
@Composable
private fun TimelineRow(album: Album, year: String?, yearColor: Color, artist: String?,
    fetcher: CoverArtFetcher, open: (Album) -> Unit, cover: Dp,
    tag: String = "artist-album-${album.id}") {
    val menus = io.github.segno_app.android.ui.menu.LocalItemMenus.current
    @Composable fun Year(modifier: Modifier) = androidx.compose.foundation.text.BasicText(year.orEmpty(), modifier.testTag("artistYear-${album.id}"),
        style = SegnoType.year.copy(color = yearColor), maxLines = 1, softWrap = false)
    val rating = currentRating(album.id, album.userRating)
    // TalkBack: the year (when the row does not show it) and the badge's rating, after the title. Long-press: the album sheet; Go
    // to artist is hidden on the artist's own releases (shown for appearances).
    val state = listOfNotNull(if (year == null) album.year?.toString() else null, albumCellState(rating)).takeIf { it.isNotEmpty() }?.joinToString(", ")
    Row(Modifier.fillMaxWidth().testTag(tag).albumCell(state, { open(album) },
            { menus?.album(album, io.github.segno_app.android.ui.menu.AlbumMenuContext(onArtistPage = artist == null)) })
        .padding(horizontal = TextInset).heightIn(min = cover), verticalAlignment = Alignment.CenterVertically) {
        // Year, cover and the title/meta column are centred on the cover.
        Year(Modifier.width(46.dp))
        Box(Modifier.testTag("artistCover-${album.id}")) {
            CoverImage(fetcher, album.artworkId, Modifier.size(cover).framedArt(cover), sizeClass = CoverClass.MEDIUM)
            if (rating > 0) AlbumRatingBadge(rating, BadgeSize.Medium)
        }
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Text(album.name, Modifier.testTag("artistTitle-${album.id}"), style = SegnoType.item,
                color = Ink.primary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Row(Modifier.padding(top = 2.dp).testTag("artistMeta-${album.id}"), verticalAlignment = Alignment.CenterVertically) {
                val meta = timelineMeta(artist, io.github.segno_app.core.library.ReleaseTypeLabel.of(album.releaseTypes),
                    io.github.segno_app.android.ui.offline.LocalOnPhone.current?.album(album.id), album.duration,
                    album.songCount?.let { pluralStringResource(R.plurals.songs, it, it) })
                // A11Y-1 X4: TalkBack hears the runtime spelled out ("52 minutes", not "52m"), as for track durations.
                Text(meta.text, Modifier.weight(1f, fill = false).then(meta.spoken?.let { Modifier.spokenText(it) } ?: Modifier),
                    style = SegnoType.detail.tabular(), color = Ink.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** A Timeline row's meta line: the drawn [text] and, when it shows a runtime, the [spoken] form for TalkBack. */
internal data class TimelineMeta(val text: String, val spoken: String? = null)

/**
 * "[artist ·] type · runtime" (as on the Mac: the album's runtime, Segno's `durationMs` (§4.5), as every length
 * is written, [io.github.segno_app.core.library.CollectionLength]: "1h 12m" / "52m"). Offline, a partial album keeps how much of it is here, [onPhone] ("7 of 12", OF-1c-b);
 * an album without a runtime keeps its track count [tracks].
 */
internal fun timelineMeta(artist: String?, type: String?, onPhone: String?, durationSeconds: Int?, tracks: String?): TimelineMeta {
    val runtime = durationSeconds?.takeIf { onPhone == null }?.toLong()
    val amount = onPhone ?: runtime?.let { io.github.segno_app.core.library.CollectionLength.of(it) } ?: tracks
    val text = listOfNotNull(artist, type, amount).joinToString(" · ")
    return TimelineMeta(text, runtime?.let { io.github.segno_app.core.library.CollectionLength.spoken(it) }?.let { listOfNotNull(artist, type, it).joinToString(", ") })
}

/** A loading Timeline row: the year column, a [cover] and two text lines. */
@Composable
private fun SkeletonRow(cover: Dp) {
    Row(Modifier.fillMaxWidth().padding(horizontal = TextInset).height(cover), verticalAlignment = Alignment.CenterVertically) {
        Spacer(Modifier.width(46.dp))
        Skeleton(Modifier.size(cover), ArtFrame.radius(cover))
        SkeletonText(Modifier.weight(1f).padding(start = 14.dp))
    }
}

/** Stage (spec §3.1): a 272 dp banner from the artist image (or cropped initials), then the name block. */
@Composable
private fun StageHeader(artist: Artist?, state: LibraryState, albums: List<Album>, fetcher: CoverArtFetcher, nameBottom: (Float) -> Unit) {
    // Banner (300 dp image melting into the page) behind a name block at 196 dp; the header is 272 dp tall unless a
    // wrapped name (above 130 % font) needs more.
    androidx.compose.ui.layout.Layout(content = {
        Box(Modifier.graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen).drawWithContent {
            drawContent()
            drawRect(Brush.verticalGradient(0f to Color.Black, .5f to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn)
        }) {
            // No photo, or one that failed to load: initials in white at 7 % (no accent). A photo still loading is only the dark tile.
            val initialsBanner: @Composable BoxScope.() -> Unit = {
                if (artist != null) ArtistMonogram(artist, Modifier.fillMaxWidth().height(272.dp))
            }
            if (artist?.coverArt != null) CoverImage(fetcher, artist.coverArt, Modifier.fillMaxSize().testTag("artistBanner"), sizeClass = CoverClass.LARGE, alignment = BiasAlignment(0f, BannerBiasY), missing = initialsBanner)
            else initialsBanner()
            Box(Modifier.fillMaxWidth().height(TopScrimHeight).background(TopScrim))
            Box(Modifier.fillMaxWidth().padding(top = 150.dp).height(150.dp).background(Brush.verticalGradient(
                0f to Color.Transparent, .5f to Color.Black.copy(alpha = .28f), 1f to Color.Transparent)))
        }
        Column(Modifier.padding(horizontal = TextInset)) {
            if (artist == null && state.loading) { DelayedProgress(true); SkeletonText() }
            val top = with(LocalDensity.current) { 196.dp.toPx() }
            if (artist != null) ArtistIdentity(artist, albums, artistNameRole(null), kicker = true) {
                nameBottom(top + it.positionInParent().y + it.size.height)
            }
        }
    }, modifier = Modifier.fillMaxWidth().testTag("artistStage")) { measurables, constraints ->
        val width = constraints.maxWidth
        val banner = measurables[0].measure(Constraints.fixed(width, 300.dp.roundToPx()))
        val text = measurables[1].measure(Constraints(maxWidth = width))
        val top = 196.dp.roundToPx()
        layout(width, maxOf(272.dp.roundToPx(), top + text.height + 6.dp.roundToPx())) {
            banner.place(0, 0); text.place(0, top)
        }
    }
}

/** The artist page's meta line "releases · span · genre"; a null or blank part is left out. */
internal fun artistMetaLine(releases: String, span: String?, genre: String?): String =
    listOf(releases, span, genre).filterNot { it.isNullOrBlank() }.joinToString(" · ")

/**
 * No photo: the artist's initials in white at 7 % at the bottom end of [modifier]'s box. The banner's are 190 dp and
 * cropped past its end; in a wide page's [square] they keep the banner's size relative to its (phone) width and stay inside.
 */
@Composable
private fun ArtistMonogram(artist: Artist, modifier: Modifier, square: Dp? = null) {
    val size = square?.let { it * MonogramToBanner } ?: 190.dp
    val offset = if (square == null) DpOffset(18.dp, 34.dp) else DpOffset(0.dp, 34.dp * (size / 190.dp))
    Box(modifier.clipToBounds().testTag("artistBannerInitials")) {
        Text(initials(artist.name), Modifier.align(Alignment.BottomEnd).offset(offset.x, offset.y).wrapContentSize(unbounded = true).clearAndSetSemantics { },
            fontSize = with(LocalDensity.current) { size.toSp() }, lineHeight = with(LocalDensity.current) { size.toSp() },
            fontWeight = FontWeight(800), color = Color.White.copy(alpha = .07f), maxLines = 1, softWrap = false)
    }
}

/**
 * Autosized name ([role], wide-layouts §4) and meta (genre appended to the meta line). [kicker]: phone portrait's empty kicker line
 * above the name (the banner places the block by it); [name] gets the name's coordinates once placed.
 */
@Composable
private fun ArtistIdentity(artist: Artist, albums: List<Album>, role: androidx.compose.ui.text.TextStyle, kicker: Boolean,
    name: (androidx.compose.ui.layout.LayoutCoordinates) -> Unit) {
    val years = albums.mapNotNull { it.releaseYear }
    val span = if (years.isEmpty()) null else if (years.min() == years.max()) "${years.min()}" else "${years.min()}–${years.max()}"
    val releases = pluralStringResource(R.plurals.releases, albums.size, albums.size)
    // No "ARTIST" kicker; its line (24 sp, so it follows the font scale) stays empty and the name and
    // meta don't move.
    if (kicker) Spacer(Modifier.height(with(LocalDensity.current) { 24.sp.toDp() }))
    ArtistName(artist.name, role, Modifier.onPlaced(name))
    Text(artistMetaLine(releases, span, artist.genre), style = SegnoType.detailHeader.tabular(),
        color = Ink.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/**
 * Stage's glass buttons (Back and ⋮ over the banner): a 40 dp circle centred in a 48 dp slot, as on the album page. AV-2: the
 * whole circle is the ripple ([GlassIconButton]); the 48 dp slot is the touch target. [slotTag] tags the 48 dp slot,
 * [buttonTag] the button itself.
 */
@Composable
private fun StageGlassButton(onClick: () -> Unit, modifier: Modifier, slotTag: String? = null, buttonTag: String? = null,
    enabled: Boolean = true, content: @Composable () -> Unit) {
    Box(modifier.padding(4.dp).size(48.dp).then(if (slotTag != null) Modifier.testTag(slotTag) else Modifier), contentAlignment = Alignment.Center) {
        GlassIconButton(onClick, if (buttonTag != null) Modifier.testTag(buttonTag) else Modifier, size = 40.dp, enabled = enabled, content = content)
    }
}

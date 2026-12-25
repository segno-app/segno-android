package io.github.segno_app.android.ui.album

import io.github.segno_app.core.segno.CoverClass
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import io.github.segno_app.android.artwork.*
import io.github.segno_app.android.ui.theme.AccentState
import io.github.segno_app.android.ui.theme.SleeveFade
import io.github.segno_app.android.ui.theme.pageBackdrop
import io.github.segno_app.core.library.AlbumRow
import io.github.segno_app.core.library.AlbumSections
import io.github.segno_app.core.model.Album
import io.github.segno_app.core.model.AlbumResume
import io.github.segno_app.android.ui.common.*
import io.github.segno_app.android.ui.offline.missingOffline
import io.github.segno_app.android.ui.theme.SegnoType
import io.github.segno_app.android.ui.theme.Ink

/** Applied (not state-read inside semantics) so lazy-item semantics invalidation never walks an unattached child. */
private val HideFromTalkBack = Modifier.semantics { hideFromAccessibility() }

/**
 * AV-3: a page opened from a list that never held the album starts with a stub that has no cover id. Until the page has
 * loaded (or failed) that "no cover" is only "not known yet", so the header shows the loading tile, not the logo.
 */
internal fun albumCoverPending(coverId: String?, state: AlbumState) = coverId == null && state.page == null && !state.failed

@Composable
fun AlbumScreen(album: Album, state: AlbumState, fetcher: CoverArtFetcher, accent: AccentState,
    currentId: String?, playing: Boolean, ready: Boolean, back: () -> Unit, retry: () -> Unit, play: (Int) -> Unit, toggle: () -> Unit,
    artist: (String) -> Unit = {},
    /** Wide-layouts §2: the album's own resume point (the index's), and Continue: its song's [index] at [positionMs]. */
    resume: AlbumResume? = null, resumePlay: (index: Int, positionMs: Long) -> Unit = { _, _ -> },
    ) {
    val detail = state.page?.album ?: album
    val songs = state.page?.songs.orEmpty()
    val rows = remember(songs, detail.discLengthsMs) { AlbumSections.rows(songs, detail.discLengthsMs) }
    val ownsPlayback = songs.any { "song/${it.id}" == currentId }
    val artistTarget = detail.artistId ?: detail.artists?.firstOrNull()?.id
    val onPhone = io.github.segno_app.android.ui.offline.LocalOnPhone.current
    // Offline, Resume album is offered only when the track it resumes is on the phone (one rule with the ⋮ sheet).
    val songIds = remember(songs) { songs.map { it.id } }
    val resumeIndex = albumResumeIndex(songIds, resume?.songId, currentId, onPhone?.let { it::has })
    // Wide-layouts §2: Continue while the point is past the album's very start (one rule with the ⋮ sheet); Pause and Play as before.
    val songCount = detail.songCount ?: songs.size
    val point = continuePoint(resume, resumeIndex, songCount)
    val fraction = point?.fraction(songCount) ?: 0f
    val button = when {
        ownsPlayback && playing -> AlbumButton.PAUSE
        point != null && fraction > 0f -> AlbumButton.CONTINUE
        else -> AlbumButton.PLAY
    }
    val continueLabel = point?.let { continueDescription(resumeIndex + 1, songs[resumeIndex].title, it.positionMs) }
    val onButton = { if (ownsPlayback) toggle() else if (button == AlbumButton.CONTINUE && point != null) resumePlay(resumeIndex, point.positionMs) else play(0) }
    val menus = io.github.segno_app.android.ui.menu.LocalItemMenus.current
    val notice = io.github.segno_app.android.ui.offline.LocalPhoneNotice.current
    // The way back's cross-fade keeps the same row in view.
    // By key, as the Albums grid, since the tracks here differ by side.
    val list = io.github.segno_app.android.ui.offline.rememberAnchoredListState { key -> albumListIndex(rows, key) }
    // NPS-5: publish the sleeve and play button, so Now Playing can open and close in place over this page.
    val stage = io.github.segno_app.android.ui.player.LocalAlbumStage.current
    val stagePage = remember(album.id) { io.github.segno_app.android.ui.player.AlbumStage.Page(album.id) }
    stagePage.scrolled = { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > 0 }
    stagePage.scrollToTop = { list.scrollToItem(0) }
    if (stage != null) DisposableEffect(stage, stagePage) { stage.register(stagePage); onDispose { stage.unregister(stagePage) } }
    fun rootRect(coordinates: androidx.compose.ui.layout.LayoutCoordinates) =
        androidx.compose.ui.geometry.Rect(coordinates.positionInRoot(), androidx.compose.ui.geometry.Size(coordinates.size.width.toFloat(), coordinates.size.height.toFloat()))
    val actionsEnabled = ready && songs.isNotEmpty()
    val snackbar = remember { SnackbarHostState() }
    // The header has no room for the rating's error line, so a failed save is told through the snackbar.
    val ratingState = io.github.segno_app.android.ui.library.LocalLibraryActions.current?.ratings?.collectAsState()?.value
    val ratingFailed = ratingState?.failed == true && ratingState.failedId == detail.id
    LaunchedEffect(ratingFailed, ratingState) {
        if (ratingFailed) { snackbar.replaceNotice("Couldn't save rating. Try again.") }
    }
    var playTop by remember(detail.id) { mutableFloatStateOf(Float.POSITIVE_INFINITY) }
    var titleTop by remember(detail.id) { mutableFloatStateOf(Float.POSITIVE_INFINITY) }
    // Document-space bottoms of the hero controls the opaque bar can cover (for TalkBack, see below).
    var playBottom by remember(detail.id) { mutableFloatStateOf(Float.POSITIVE_INFINITY) }
    var titleBottom by remember(detail.id) { mutableFloatStateOf(Float.POSITIVE_INFINITY) }
    var infoBottom by remember(detail.id) { mutableFloatStateOf(Float.POSITIVE_INFINITY) }
    var infoTop by remember(detail.id) { mutableFloatStateOf(Float.POSITIVE_INFINITY) }
    // Wide-layouts §3: phone portrait keeps today's page; wider windows frame the cover at the start (WideDetailLayout).
    val wide = wideDetail()
    val roles = AlbumBlockRoles.of(wide?.shape)
    // A wide page's bar ends at its content top (the top row), phone portrait's at the status bar plus 56.
    val barHeight = wide?.top ?: collapsedBarHeight()
    val density = androidx.compose.ui.platform.LocalDensity.current
    val barBottom = with(density) { barHeight.toPx() }
    // Store document coordinates while the hero is composed; they survive lazy-item disposal. Item-local plus the list's
    // top padding, so neither the scroll nor the page's place in the window skews them.
    val space = remember { ItemSpace() }
    space.top = with(density) { (wide?.top ?: 0.dp).toPx() }
    val surfaceVisible by remember(barBottom) { derivedStateOf {
        list.firstVisibleItemIndex > 0 || (list.firstVisibleItemScrollOffset > 0 &&
            list.firstVisibleItemScrollOffset >= minOf(playTop, titleTop) - barBottom)
    } }
    // Header controls scrolled fully under the opaque bar must not stay focusable for TalkBack.
    fun covered(bottom: Float) = list.firstVisibleItemIndex > 0 ||
        (list.firstVisibleItemScrollOffset > 0 && list.firstVisibleItemScrollOffset >= bottom - barBottom)
    // The title sits at Play's height. The pinned title fades in once the real title (measured) is fully under the bar,
    // so the page never shows two titles; the pinned Play follows once the real Play is fully under it.
    val titleUnder by remember(barBottom) { derivedStateOf { covered(titleBottom) } }
    val playUnder by remember(barBottom) { derivedStateOf { covered(playBottom) } }
    val infoCovered by remember(barBottom) { derivedStateOf { covered(infoBottom) } }
    // Rows of the block go under the bar one by one: the artist link first, then the meta line and stars.
    val (artistRowBottom, metaRowBottom) = with(density) { albumRowBottomsPx(roles) }
    val rowCover by remember(barBottom, artistRowBottom, metaRowBottom) { derivedStateOf {
        AlbumRowCover(covered(infoTop + artistRowBottom), covered(infoTop + metaRowBottom))
    } }
    val surfaceAlpha = collapsedBarAlpha(surfaceVisible, "Album header surface")
    val titleAlpha = collapsedBarAlpha(titleUnder, "Album header title")
    val playAlpha = collapsedBarAlpha(playUnder, "Album header play")
    // The cover: phone portrait's full-bleed sleeve, or a wide page's framed art (both publish the sleeve for NPS-5).
    @Composable fun Cover(modifier: Modifier) {
        // AV-3: like the artist banner, no logo while the cover id is still unknown; the tile, then the cover's fade.
        if (albumCoverPending(detail.coverId, state)) Box(modifier.testTag("albumHeaderFullBleed")) { CoverPlaceholder(missing = false) }
        else CoverImage(fetcher, detail.artworkId, modifier.testTag("albumHeaderFullBleed"), sizeClass = CoverClass.LARGE)
    }
    val framedCover: @Composable (Modifier) -> Unit = { modifier ->
        // NPS-5 on a wide page: hidden while Now Playing's framed cover moves from or onto it (not a crossfade: the two rects differ).
        Cover(modifier.graphicsLayer { alpha = if (stage?.covers(stagePage) == true) 0f else 1f }
            .framedArt(wide?.art ?: 0.dp, FrameShadow.Framed).onGloballyPositioned { stagePage.sleeve = rootRect(it) })
    }
    // The title block (title, artist link, meta and stars), its text stopping [end] before the block's end.
    @Composable fun TitleBlock(end: Dp, modifier: Modifier = Modifier) {
        Column(modifier) {
            AlbumInfo(detail, songs, accent, artistTarget, artist, Modifier.onPlaced { space.part("title", it) { top, bottom -> titleTop = top; titleBottom = bottom } }
                    .then(if (titleUnder) HideFromTalkBack else Modifier),
                Modifier.onPlaced { space.part("info", it) { top, bottom -> infoTop = top; infoBottom = bottom } }
                    .hiddenWhen(infoCovered), rowCover, roles, end)
            // PF-10a: no download chip on the page; the ⋮ menu holds the state and the actions.
            // OF-1c-b: never from the phone's copy, only from a live answer.
            io.github.segno_app.android.ui.common.KeepOfflineSync("album/${detail.id}", songs, io.github.segno_app.android.ui.offline.keepSyncFresh(state.loading, state.failed, onPhone), title = detail.name)
        }
    }
    @Composable fun PlayButton(modifier: Modifier) {
        AlbumPlayButton(button, fraction, continueLabel, accent, actionsEnabled, onButton, big = true,
            modifier = modifier
                // NPS-5: hidden while Now Playing's play button stands in for it (in place).
                .graphicsLayer { alpha = if (stage?.covers(stagePage) == true) 0f else 1f }
                .shadow(12.dp, RoundedCornerShape(if (button == AlbumButton.PAUSE) 22.dp else 32.dp)).size(64.dp)
                .onPlaced { space.part("play", it) { top, bottom -> playTop = top; playBottom = bottom } }
                .onGloballyPositioned { stagePage.play = rootRect(it) }
                .testTag("playAlbum").semantics { traversalIndex = 2f }.then(if (playUnder) HideFromTalkBack else Modifier))
    }
    // The pinned bar's title and Play, over the bar surface.
    @Composable fun PinnedRow(modifier: Modifier) {
        if (titleAlpha > 0f || playAlpha > 0f) {
            Row(modifier.pageHeader(), verticalAlignment = Alignment.CenterVertically) {
                if (titleAlpha > 0f) Text(detail.name, Modifier.weight(1f).padding(end = 8.dp).graphicsLayer { alpha = titleAlpha }
                    .then(if (titleUnder) Modifier else Modifier.clearAndSetSemantics { }).testTag("pinnedAlbumTitle"),
                    style = SegnoType.bar, maxLines = 1, overflow = TextOverflow.Ellipsis)
                else Spacer(Modifier.weight(1f))
                if (playAlpha > 0f) Box(Modifier.size(48.dp).graphicsLayer { alpha = playAlpha }
                    .then(if (playUnder) Modifier else Modifier.clearAndSetSemantics { }), contentAlignment = Alignment.Center) {
                    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
                        AlbumPlayButton(button, fraction, continueLabel, accent, actionsEnabled && playUnder, onButton, big = false,
                            modifier = Modifier.size(40.dp).testTag("pinnedPlayAlbum"))
                    }
                }
            }
        }
    }
    // A song's length for the resume row: its own, else the point's.
    fun lengthMs(song: io.github.segno_app.core.model.Song): Long = song.lengthMs.takeIf { it > 0 } ?: point?.songDurationMs ?: 0L
    // Wide-layouts §2: with a resume row every row's duration column is as wide as its "1:09 of 5:01", so the ⋮
    // stays in one column, on the resume row too. Without one the column is today's (48 sp at least).
    val resumeColumnText = point?.let { p -> songs.getOrNull(resumeIndex)?.let { resumeRowTime(p.positionMs, lengthMs(it)) } }
    // Measured once, not reserved: rows of a LazyColumn can't share an IntrinsicSize, and a fixed sp reserve drifts under
    // Android's non-linear font scaling (or wastes title width on shorter times). A minimum, so a wider time still grows.
    val textMeasurer = androidx.compose.ui.text.rememberTextMeasurer()
    val durationColumn = remember(resumeColumnText, density, textMeasurer) {
        resumeColumnText?.let { with(density) { textMeasurer.measure(it, SegnoType.small).size.width.toDp() } }
    }
    val durationModifier = durationColumn?.let { Modifier.widthIn(min = it) } ?: Modifier
    // Everything after the header: the load states and the songs (the same rows on every size).
    val songList: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {
        if (state.failed && state.page == null) item {
            io.github.segno_app.android.ui.offline.CantLoadBlock("Couldn't load songs", "Check your connection and try again.", retry)
        }
        if (state.loading && state.page == null) items(6) {
            SkeletonText(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = TextInset, vertical = 8.dp))
        }
        if (!state.loading && !state.failed && songs.isEmpty()) item {
            StateBlock(Icons.Default.MusicOff, "No songs", null)
        }
        items(rows, key = ::albumRowKey,
            contentType = { it::class }) { row ->
            if (row is AlbumRow.Disc) { DiscHeader(row); return@items }
            val index = (row as AlbumRow.Track).index
            val song = row.song
            val current = currentId == "song/${song.id}"
            // Offline, a track not on the phone is dimmed only; a tap says why instead of playing.
            val missing = onPhone != null && !onPhone.has(song.id)
            // Wide-layouts §2: the resume song's row carries the point ("1:09 of 5:01") and continues there. No line under it
            // The Continue button's ring shows the progress.
            val songMs = lengthMs(song)
            val resumePoint = point?.takeIf { index == resumeIndex }
            val resumeTime = resumePoint?.let { resumeRowTime(it.positionMs, songMs) }
            Row(Modifier.padding(horizontal = 8.dp).fillMaxWidth().clip(RoundedCornerShape(10.dp))
                .background(if (current) Color.White.copy(alpha = .07f) else Color.Transparent)
                .combinedClickable(enabled = ready || missing, onClickLabel = if (resumePoint != null) "Continue" else "Play",
                    // The resume row continues even when its time is not shown (before 0:01, no length).
                    onClick = { if (missing) notice(io.github.segno_app.android.ui.offline.NOT_SAVED)
                        else if (resumePoint != null) resumePlay(resumeIndex, resumePoint.positionMs) else play(index) },
                    onLongClick = { menus?.track(song, io.github.segno_app.android.ui.menu.TrackMenuContext(onAlbumPage = true)) },
                    onLongClickLabel = "Track actions").heightIn(min = 48.dp).padding(vertical = 8.dp, horizontal = 12.dp)
                .missingOffline(missing)
                .testTag("track-${song.id}"), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(28.dp), contentAlignment = Alignment.CenterEnd) {
                    if (current) Icon(Icons.AutoMirrored.Filled.VolumeUp, "Playing", Modifier.size(16.dp), tint = accent.text)
                    else Text("${song.track ?: index + 1}", color = Ink.tertiary, style = SegnoType.small)
                }
                Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                    Text(song.title, style = SegnoType.row, color = if (current) accent.text else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (song.artistName != detail.artistName) Text(song.artistName, style = SegnoType.detail, color = Ink.secondary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                // A11Y-1: one stop per row; the row's long-press action ("Track actions") opens the same sheet.
                IconButton(onClick = { menus?.track(song, io.github.segno_app.android.ui.menu.TrackMenuContext(onAlbumPage = true)) },
                    Modifier.testTag("track-menu-${song.id}").decorative()) { Icon(Icons.Default.MoreVert, "Actions for ${song.title}") }
                if (resumeTime != null) TrackDuration(resumeTime, Ink.secondary, durationModifier, said = resumeRowSpoken(point?.positionMs ?: 0, songMs))
                else TrackDuration(song.duration?.toLong(), Ink.tertiary, durationModifier)
            }
        }
    }
    val dockPadding = io.github.segno_app.android.ui.shell.LocalDockPadding.current
    // One backdrop (PF-1 item 1): the Now Playing page dye and glow, fixed behind the scrolling list.
    BoxWithConstraints(Modifier.fillMaxSize().pageBackdrop(accent)
        .pageSemantics(detail.name)) {
        val pageHeight = maxHeight
        // The bar's controls keep clear of a landscape cutout or side navigation bar (0 in portrait).
        val safe = io.github.segno_app.android.ui.common.pageSafeSides()
        if (wide != null) WideDetailLayout(wide, back, { menus?.album(detail) }, "Album actions", "albumMenu",
            list = list, barShown = surfaceVisible, art = framedCover) {
            LazyColumn(Modifier.fillMaxSize().testTag("albumScreen"), state = list, contentPadding = PaddingValues(start = wide.listStart,
                end = wide.listEnd, top = wide.top, bottom = dockPadding + 16.dp)) {
                item(key = "header") {
                    // Wide-layouts §3: today's block beside the cover (bottom-aligned beside it on tablet portrait), Play at its end, centred on the text.
                    WideDetailHeader(wide, framedCover, Modifier.onPlaced(space::item).padding(bottom = 8.dp)) {
                        Box(Modifier.fillMaxWidth().semantics { isTraversalGroup = true }) {
                            TitleBlock(WideAlbumBlockEnd)
                            PlayButton(Modifier.align(Alignment.TopEnd).padding(top = ((albumTextHeight(roles) - 64.dp) / 2).coerceAtLeast(0.dp),
                                end = TextInset))
                        }
                    }
                }
                songList()
            }
            io.github.segno_app.android.ui.common.CollapsedBarSurface(accent, surfaceAlpha, "albumPinnedSurface", height = wide.top)
            PinnedRow(Modifier.fillMaxWidth().statusBarsPadding().height(WideTopRow).padding(start = wide.barStart, end = wide.barEnd))
        } else {
            LazyColumn(Modifier.fillMaxSize().testTag("albumScreen"), state = list, contentPadding = PaddingValues(start = safe.start, end = safe.end,
                bottom = dockPadding + 16.dp)) {
                item(key = "header") {
                    // TalkBack order: title, artist link, meta, rating (the block, a traversal group), then Play.
                    BoxWithConstraints(Modifier.fillMaxWidth().onPlaced(space::item).semantics { isTraversalGroup = true }) {
                        // A centred square of min(column, 0.6 × height): a short split-screen window still shows the title; a
                        // phone in portrait keeps the full-width sleeve. A narrower sleeve has the title block and Play below it (see AlbumHero).
                        val hero = albumHero(maxWidth, pageHeight, albumTextHeight())
                        val sleeve = hero.sleeve
                        Box(Modifier.align(Alignment.TopCenter).size(sleeve).onGloballyPositioned { stagePage.sleeve = rootRect(it) }) {
                            Cover(Modifier.fillMaxSize())
                            Box(Modifier.fillMaxWidth().height(TopScrimHeight).background(TopScrim))
                            // PF-1 item 3: fade into the backdrop colour at the sleeve's current edge, like Now Playing.
                            SleeveFade(accent, edge = {
                                if (list.firstVisibleItemIndex == 0) sleeve.toPx() - list.firstVisibleItemScrollOffset else 0f
                            }, height = { pageHeight.toPx() }, fade = AlbumSleeveFade)
                        }
                        // The title block is centred on the Play button's centre (the sleeve's bottom edge, or below a narrow
                        // sleeve), left of it; the track list starts right below. The block has a fixed height (see AlbumInfo).
                        TitleBlock(AlbumBlockEnd, Modifier.padding(top = hero.textTop))
                        PlayButton(Modifier.align(Alignment.TopEnd).padding(top = hero.playTop, end = 16.dp))
                    }
                }
                songList()
            }
            // A fixed copy takes over from the scrolling sleeve scrim from the first pixel.
            Box(Modifier.fillMaxWidth().height(TopScrimHeight).graphicsLayer {
                alpha = if (list.firstVisibleItemIndex > 0) 1f else
                    (list.firstVisibleItemScrollOffset / with(density) { TopScrimHeight.toPx() }).coerceIn(0f, 1f)
            }.background(TopScrim))
            io.github.segno_app.android.ui.common.CollapsedBarSurface(accent, surfaceAlpha, "albumPinnedSurface")
            PinnedRow(Modifier.fillMaxWidth().statusBarsPadding().height(56.dp).padding(start = safe.start + 56.dp, end = safe.end + 56.dp))
            // A11Y-1 P1: Back, the pinned title and the menu are read before the track list they are drawn over.
            Box(Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(end = safe.end).pageHeader()) {
                // AV-2: same 48 dp glass circle (fill and ripple) as the back button.
                // The album's ⋮ opens the one album sheet, as everywhere else.
                GlassIconButton({ menus?.album(detail) }, Modifier.padding(4.dp).testTag("albumMenu"), Color.Black.copy(alpha = .36f * (1f - surfaceAlpha))) { Icon(Icons.Default.MoreVert, "Album actions") }
            }
        }
        io.github.segno_app.android.ui.common.SegnoSnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter)
            .padding(start = safe.start, end = safe.end, bottom = dockPadding))
        if (state.loading && state.page == null) DelayedProgress(true, Modifier.statusBarsPadding())
        if (wide == null) GlassIconButton(back, Modifier.statusBarsPadding().padding(start = safe.start).padding(4.dp).pageHeader(), Color.Black.copy(alpha = .36f * (1f - surfaceAlpha))) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
        }
    }
}


/** The track list's LazyColumn key of [row]. */
internal fun albumRowKey(row: AlbumRow): Any = when (row) { is AlbumRow.Disc -> "disc-${row.disc}"; is AlbumRow.Track -> row.song.id }

/**
 * This album list's index of a [key] seen on the other side of the phone/live cross-fade ([ScrollAnchor]).
 * The phone may have fewer tracks, so a row keeps its place by key, not index. The list: the header, then [rows]. Null:
 * not in this list.
 */
internal fun albumListIndex(rows: List<AlbumRow>, key: Any): Int? = when (key) {
    "header" -> 0
    else -> rows.indexOfFirst { albumRowKey(it) == key }.takeIf { it >= 0 }?.let { 1 + it }
}

/** Wide-layouts §2: the album's one button, in one footprint for every state. */
internal enum class AlbumButton { PLAY, CONTINUE, PAUSE }

/**
 * Wide-layouts §2: Play (circle), Continue (circle, a smaller play glyph and a progress ring to [fraction], the cover pie's
 * number) or Pause (squircle) in one footprint: [big] the header's 64 dp, else the pinned bar's 40 dp copy. The ring is
 * decorative; Continue says where it continues ([continueLabel]) and acts as "Continue".
 */
@Composable
private fun AlbumPlayButton(button: AlbumButton, fraction: Float, continueLabel: String?, accent: AccentState, enabled: Boolean,
    act: () -> Unit, big: Boolean, modifier: Modifier) {
    val continues = button == AlbumButton.CONTINUE
    val shape = RoundedCornerShape(when { button == AlbumButton.PAUSE -> if (big) 22.dp else 14.dp; big -> 32.dp; else -> 20.dp })
    FilledIconButton(onClick = act, enabled = enabled, shape = shape,
        colors = IconButtonDefaults.filledIconButtonColors(containerColor = accent.fill, contentColor = accent.onAccent),
        modifier = modifier.then(if (continues && enabled) Modifier.semantics { onClick(label = "Continue") { act(); true } } else Modifier)) {
        Box(contentAlignment = Alignment.Center) {
            if (continues) {
                // The ring's centre line sits 6 dp (pinned 5) inside the edge: the indicator's bounds reach half a stroke further out.
                val stroke = if (big) 3.dp else 2.5.dp
                CircularProgressIndicator({ fraction }, Modifier.size((if (big) 64.dp - 12.dp else 40.dp - 10.dp) + stroke).clearAndSetSemantics { },
                    color = accent.onAccent, strokeWidth = stroke, trackColor = accent.onAccent.copy(alpha = .3f), strokeCap = StrokeCap.Round, gapSize = 0.dp)
            }
            Icon(if (button == AlbumButton.PAUSE) Icons.Default.Pause else Icons.Default.PlayArrow,
                when (button) { AlbumButton.PAUSE -> "Pause album"; AlbumButton.CONTINUE -> continueLabel ?: "Continue album"; else -> "Play album" },
                Modifier.size(if (big) (if (continues) 26.dp else 30.dp) else (if (continues) 20.dp else 24.dp)))
        }
    }
}

/**
 * Spec 5.2: a disc heading with a disc icon ("DISC 1 · 7 songs · 43m": only the disc's name in caps, as the Mac's
 * `DiscSectionHeading`; the facts in `small`, plain), 14 dp above, plus the disc's own title. TalkBack hears [AlbumRow.Disc.spokenLabel].
 */
@Composable
private fun DiscHeader(row: AlbumRow.Disc) {
    Column(Modifier.fillMaxWidth().padding(start = TextInset, end = TextInset, top = 14.dp, bottom = 4.dp).testTag("disc-${row.disc}")
        .semantics(mergeDescendants = true) { heading() }) {
        Row(Modifier.clearAndSetSemantics { text = androidx.compose.ui.text.AnnotatedString(row.spokenLabel) },
            verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Album, null, Modifier.size(16.dp), tint = Ink.secondary)
            CapsText(row.name, Modifier.padding(start = 8.dp))
            Text(" · ${row.facts}", Modifier.weight(1f, fill = false), style = SegnoType.small, color = Ink.secondary, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
        }
        // Design language §5.3: `detail` in secondary ink (the accent is for links and states).
        row.title?.let { Text(it, Modifier.padding(start = 24.dp, top = 2.dp), style = SegnoType.detail, color = Ink.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis) }
    }
}

package io.github.segno_app.android.ui.library

import androidx.compose.animation.animateColorAsState
import io.github.segno_app.core.segno.CoverClass
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.segno_app.android.artwork.*
import io.github.segno_app.android.ui.common.*
import io.github.segno_app.android.ui.theme.*
import io.github.segno_app.android.R
import io.github.segno_app.android.ui.offline.missingOffline
import io.github.segno_app.core.library.TrackListPresentation
import io.github.segno_app.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** P3 Album slabs. Group membership and occurrence order are exclusively QF-1's policy. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun PlaylistScreen(state: CollectionState, fetcher: CoverArtFetcher, accent: AccentState, ready: Boolean,
    back: () -> Unit, retry: () -> Unit, play: (List<Song>, Int) -> Unit, currentSongId: String? = null,
    playbackAccent: AccentState = accent, currentPlaylistIndex: Int? = null,
    /** An album header's album from the library index. */
    liveAlbum: suspend (String) -> io.github.segno_app.core.model.AlbumPage? = { null },
    /** The saved album page a header shown from the phone takes its metadata from (no request offline). */
    phoneAlbum: suspend (String) -> AlbumPage? = { null }) {
    val page = state.playlist
    val songs = page?.songs.orEmpty()
    val groups = remember(songs) { TrackListPresentation.playlistGroups(songs) }
    val playingIndex = currentPlaylistIndex?.takeIf { currentSongId != null && songs.getOrNull(it)?.id == currentSongId }
        ?: songs.indexOfFirst { it.id == currentSongId }
    var playingRowHeight by remember { mutableIntStateOf(0) }
    val runs = groups.filterNot { it.isStandalone }
    var collapsed by rememberSaveable(page?.playlist?.id) { mutableStateOf(emptyList<Int>()) }
    // The way back's cross-fade keeps the same row in view.
    val list = io.github.segno_app.android.ui.offline.rememberAnchoredListState()
    val scope = rememberCoroutineScope()
    val session = LocalLibrarySession.current
    // getPlaylist omits album totals. Resolve only visible headers, once per page/session.
    val albums = remember(session, page?.playlist?.id) { mutableStateMapOf<String, Album>() }
    // The phone's side of the cross-fade (OF-1c: offline, no requests).
    val fromPhone = io.github.segno_app.android.ui.offline.LocalOnPhone.current != null
    val title = page?.playlist?.name.orEmpty()
    // Segno makes the playlist's picture and serves it as its cover; without one, Segno's mosaic (2×2), else the
    // placeholder. Offline ONE stored picture (headerCovers: its own, else its first stored song cover).
    val offlineHeader = state.headerCovers
    val covers = remember(page?.playlist?.mosaic, offlineHeader) { if (offlineHeader != null) emptyList() else page?.playlist?.mosaic.orEmpty() }
    val ownCover = if (offlineHeader != null) offlineHeader.firstOrNull() else page?.playlist?.coverArt
    val scrolled by remember { derivedStateOf { list.firstVisibleItemIndex > 0 } }
    val menus = io.github.segno_app.android.ui.menu.LocalItemMenus.current
    // Remove from playlist only on a playlist you can edit (`playlistEdit` and not `readOnly`).
    val writes = io.github.segno_app.android.ui.menu.LocalMenuWrites.current
    val editable = page != null && session != null && io.github.segno_app.android.ui.menu.playlistEditable(page.playlist, writes)

    val generatedCover = page?.playlist?.coverGenerated == true && ownCover == page.playlist.coverArt
    // Wide-layouts §5: phone portrait keeps today's page; wider windows frame the picture at the start (WideDetailLayout).
    val wide = io.github.segno_app.android.ui.common.wideDetail()
    // PF-14: the album page's collapsed bar surface; it also fills the status bar, which so takes the bar's colour.
    val barAlpha = collapsedBarAlpha(scrolled, "Playlist header surface")
    // The pinned bar's picture, title and Play, once the header has scrolled away.
    @Composable fun RowScope.PinnedTitle() {
        PlaylistHeaderCover(fetcher, ownCover, covers, 28.dp, generatedCover)
        Text(title, Modifier.weight(1f).padding(start = 10.dp), style = SegnoType.bar,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        PlaylistPlay(accent, ready && songs.isNotEmpty(), "pinnedPlayPlaylist", pinned = true) { play(songs, 0) }
    }
    // The header's text and today's action row. The title is [titleStyle] (`display`, tablets `display.wide`) on one line,
    // stepped down to 20 like the album's before it truncates (design language §1).
    @Composable fun HeaderText(modifier: Modifier, titleStyle: androidx.compose.ui.text.TextStyle) {
        Column(modifier) {
            Text(title, Modifier.testTag("playlistTitle").semantics { heading() }, style = titleStyle, maxLines = 1, softWrap = false,
                overflow = TextOverflow.Ellipsis, autoSize = titleStyle.oneLineSteps())
            val count = page?.playlist?.id?.let { io.github.segno_app.android.ui.offline.LocalOnPhone.current?.playlist(it) } ?: pluralStringResource(R.plurals.songs, songs.size, songs.size)
            Text(listOfNotNull(count, playlistDuration(songs)).joinToString(" · "), color = Ink.secondary, style = SegnoType.detailHeader,
                modifier = Modifier.testTag("playlistMeta").spokenText(itemLabel(count, playlistDurationSpoken(songs))))
            // The kind line only for an album list ("5 albums": most songs sit in album runs);
            // on a track list it only repeated the track count ("23 singles").
            val inRuns = runs.sumOf { it.songs.size }
            if (runs.isNotEmpty() && inRuns * 5 >= songs.size * 4) Text(pluralStringResource(R.plurals.albums, runs.size, runs.size),
                color = Ink.tertiary, style = SegnoType.detail, modifier = Modifier.testTag("playlistKind"))
            Row(verticalAlignment = Alignment.CenterVertically) {
                PlaylistPlay(accent, ready && songs.isNotEmpty(), "playPlaylist") { play(songs, 0) }
                if (TrackListPresentation.canShufflePlaylist(groups)) TextButton(onClick = { play(TrackListPresentation.shuffledPlaylist(songs), 0) }, enabled = ready,
                    modifier = Modifier.testTag("shufflePlaylist")) { Icon(Icons.Default.Shuffle, null, Modifier.size(16.dp)); Text("Shuffle", style = SegnoType.label) }
                if (runs.size >= 2) IconButton(onClick = {
                    collapsed = if (runs.all { it.startIndex in collapsed }) emptyList() else runs.map { it.startIndex }
                }, modifier = Modifier.testTag("collapseAllAlbums")) {
                    // The icon points the way a tap goes (PL-4), with the matching label.
                    val action = collapseAllAction(runs.all { it.startIndex in collapsed })
                    Icon(action.icon, action.label)
                }
            }
        }
    }
    // The runs and singles under the [hero] (the same on every size). The list is padded to [sides] (the album headers'
    // background and the playing wash reach them), the rows' content further by [edge] (a wide page's content edges).
    @Composable fun Tracks(modifier: Modifier, sides: PageSides, edge: PageSides, hero: @Composable () -> Unit) {
        Box(modifier) {
            // The album header pinned under the top bar (a standalone run's empty header pins too, and then nothing is pinned).
            val pinnedKey by remember { derivedStateOf {
                list.layoutInfo.visibleItemsInfo.lastOrNull { it.key.toString().startsWith("album-") && it.offset <= 0 }?.key
            } }
            val pinnedHeight by remember { derivedStateOf {
                list.layoutInfo.visibleItemsInfo.filter { it.key.toString().startsWith("album-") && it.offset <= 0 }
                    .maxOfOrNull { it.size } ?: 0
            } }
            val playingItem by remember(playingIndex) { derivedStateOf {
                list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == "track-$playingIndex" }
                    ?.takeIf { it.offset + it.size > pinnedHeight && it.offset < list.layoutInfo.viewportEndOffset }
                    // LazyListItemInfo instances change on every layout. Observe only value coordinates,
                    // otherwise composing the visible playing wash can keep invalidating the list.
                    ?.let { it.offset to it.size }
            } }
            // A single wash moves between visible occurrences instead of flashing a separate row background.
            val washY by animateFloatAsState(playingItem?.let { (it.first + it.second - playingRowHeight).toFloat() } ?: 0f, tween(if (list.isScrollInProgress) 0 else 300), label = "Playing wash position")
            val washHeight by animateFloatAsState(if (playingItem != null) playingRowHeight.toFloat() else 0f, tween(300), label = "Playing wash height")
            LazyColumn(Modifier.fillMaxSize().testTag("playlistTracks").drawWithContent {
                drawContent()
                if (playingItem != null) clipRect(top = pinnedHeight.toFloat()) { drawRoundRect(Color.White.copy(alpha = .07f), Offset(((if (layoutDirection == LayoutDirection.Rtl) sides.end + edge.end else sides.start + edge.start) + 8.dp).toPx(), washY),
                    Size(size.width - (sides.start + sides.end + edge.start + edge.end + 16.dp).toPx(), washHeight), CornerRadius(10.dp.toPx())) }
            }, state = list, contentPadding = PaddingValues(start = sides.start, end = sides.end,
                bottom = io.github.segno_app.android.ui.shell.LocalDockPadding.current + 16.dp)) {
                item("hero") {
                    hero()
                    if (page != null) io.github.segno_app.android.ui.common.KeepOfflineSync("playlist/${page.playlist.id}", songs,
                        io.github.segno_app.android.ui.offline.keepSyncFresh(state.loading, state.failed, io.github.segno_app.android.ui.offline.LocalOnPhone.current), title = page.playlist.name)
                    if (state.failed && page == null) io.github.segno_app.android.ui.offline.CantLoadBlock("Couldn't load playlist", "Check your connection and try again.", retry)
                    if (page != null && songs.isEmpty()) StateBlock(Icons.Default.MusicOff, "No songs", null, compact = true)
                }
                groups.forEachIndexed { groupIndex, group ->
                    val first = group.songs.first()
                    val closed = group.startIndex in collapsed
                    if (hasLeadingGap(groups, groupIndex)) item("lead-${group.startIndex}") { Spacer(Modifier.height(AlbumGap)) }
                    stickyHeader(key = "album-${group.startIndex}") {
                        if (group.isStandalone) Spacer(Modifier.height(0.dp)) else {
                        LaunchedEffect(session, first.albumId, fromPhone) {
                            val id = first.albumId ?: return@LaunchedEffect
                            if (id !in albums) try {
                                playlistHeaderAlbum(id, fromPhone, phoneAlbum, liveAlbum)?.let { albums[id] = it }
                            }
                            catch (e: CancellationException) { throw e } catch (_: Exception) { /* Rows remain playable offline. */ }
                        }
                        // No block. The pinned header takes the top bar's background, opaque so rows don't ghost through its text.
                        Column(Modifier.fillMaxWidth().background(if (pinnedKey == "album-${group.startIndex}") accent.page else Color.Transparent)) {
                            Row(Modifier.fillMaxWidth().testTag("playlist-album-${group.startIndex}").combinedClickable(
                                onLongClick = first.albumId?.let { id -> { menus?.album(albums[id] ?: Album(id, first.album.orEmpty().ifEmpty { "Album" },
                                    coverId = first.albumArtworkId)) } }, onLongClickLabel = "Album actions") {
                                collapsed = if (closed) collapsed - group.startIndex else collapsed + group.startIndex
                            }.padding(start = edge.start, end = edge.end).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                PlaylistCover(fetcher, first.albumArtworkId, 52, closed && playingIndex in group.startIndex until group.startIndex + group.songs.size)
                                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                    Text(first.album.orEmpty().ifEmpty { "Unknown Album" }, style = SegnoType.bodyStrong,
                                        modifier = Modifier.semantics { heading() }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    val metadata = albums[first.albumId]
                                    val total = metadata?.songCount
                                    val parts = listOfNotNull((metadata?.artistName?.takeIf { it.isNotEmpty() } ?: first.albumArtistName).takeIf { it.isNotEmpty() },
                                        (metadata?.releaseYear ?: first.year)?.toString(),
                                        total?.takeIf { it > group.songs.size }?.let { "${group.songs.size} of $it" })
                                    Text((parts + listOfNotNull(playlistDuration(group.songs))).joinToString(" · "),
                                        Modifier.spokenText(itemLabel(*parts.toTypedArray(), playlistDurationSpoken(group.songs))),
                                        style = SegnoType.detail, color = Ink.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                if (closed) Text("${group.songs.size}", style = SegnoType.small)
                                Icon(if (closed) Icons.Default.ExpandMore else Icons.Default.ExpandLess,
                                    if (closed) "Expand album" else "Collapse album", Modifier.size(24.dp))
                            }
                        }
                    }
                    }
                    group.songs.forEachIndexed { offset, song ->
                        val index = group.startIndex + offset
                        item("track-$index") {
                            val current = index == playingIndex
                            androidx.compose.animation.AnimatedVisibility(!closed || current || group.isStandalone,
                                enter = expandVertically(tween(300, easing = CubicBezierEasing(.2f, 0f, 0f, 1f))) + fadeIn(tween(150, delayMillis = minOf(offset, 4) * 20)),
                                exit = shrinkVertically(tween(300, easing = CubicBezierEasing(.2f, 0f, 0f, 1f))) + fadeOut(tween(150))) {
                                Column(Modifier.padding(start = edge.start, end = edge.end).padding(horizontal = 8.dp)) {
                                    if (!closed && !group.isStandalone && group.songs.map { it.discNumber ?: 1 }.distinct().size > 1 &&
                                        (offset == 0 || song.discNumber != group.songs[offset - 1].discNumber)) {
                                        val discSongs = group.songs.count { it.discNumber == song.discNumber }
                                        CapsText("Disc ${song.discNumber ?: 1} · ${pluralStringResource(R.plurals.songs, discSongs, discSongs)}",
                                            Modifier.padding(start = 68.dp, top = 10.dp, bottom = 4.dp))
                                    }
                                    Box(Modifier.onSizeChanged { if (current) playingRowHeight = it.height }) {
                                        PlaylistTrack(fetcher, song, index, group.isStandalone, current, playbackAccent.text, ready,
                                            menu = { menus?.track(song, io.github.segno_app.android.ui.menu.TrackMenuContext(removable = editable), page?.playlist?.id, index, songs.map { it.id }) }) { play(songs, index) }
                                    }
                                }
                            }
                        }
                    }
                    if (!group.isStandalone) item("gap-${group.startIndex}") { Spacer(Modifier.height(AlbumGap)) }
                }
            }
            val currentIndex = playingIndex
            if (currentIndex >= 0 && playingItem == null) FilledTonalButton(onClick = {
                scope.launch {
                    val target = list.layoutInfo.totalItemsCount
                    // Keys include hidden rows, so collapse never changes the occurrence's address.
                    val position = playlistItemPosition(groups, currentIndex)
                    if (position in 0 until target) list.animateScrollToItem(position, -80)
                }
            }, modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = io.github.segno_app.android.ui.shell.LocalDockPadding.current).padding(8.dp).testTag("returnToPlaying"),
                // It floats over the scrolling rows: the wash composited on the base, as the other floating pills.
                colors = ButtonDefaults.filledTonalButtonColors(containerColor = accent.washOn(Base), contentColor = Ink.primary)) { Text("↑ playing") }
        }
    }

    if (wide != null) {
        // The picture: framed (an uploaded one or the mosaic), Segno's generated Shelf / Fan straight on the page (wide-layouts §1).
        val art: @Composable (Modifier) -> Unit = { modifier ->
            if (page != null) Box(modifier.testTag("playlistCover")) { PlaylistHeaderCover(fetcher, ownCover, covers, wide.art, generatedCover, FrameShadow.Framed) }
            else if (state.loading) Skeleton(modifier.testTag("playlistSkeleton"), ArtFrame.radius(wide.art))
        }
        Box(Modifier.fillMaxSize().pageSemantics("Playlist").testTag("playlistScreen")) {
            if (state.loading && page == null) DelayedProgress(true, Modifier.statusBarsPadding())
            // No glass: the list starts below the top row, so nothing scrolls under Back and ⋮.
            io.github.segno_app.android.ui.common.WideDetailLayout(wide, back, { page?.let { menus?.playlist(it.playlist) } }, "Playlist actions", "playlistMenu",
                menuEnabled = page != null, art = art) {
                CollapsedBarSurface(accent, barAlpha, "playlistPinnedSurface", height = wide.top)
                Column(Modifier.fillMaxSize()) {
                    // The bar's row sits on the top row; the list (and its pinned album headers) starts at the content top.
                    Box(Modifier.fillMaxWidth().height(wide.top)) {
                        Row(Modifier.fillMaxWidth().statusBarsPadding().height(io.github.segno_app.android.ui.common.WideTopRow)
                            .padding(start = wide.barStart, end = wide.barEnd).pageHeader(), verticalAlignment = Alignment.CenterVertically) {
                            if (scrolled) PinnedTitle()
                        }
                    }
                    // One start and one end edge for everything in the column: the rows' own 16 dp inset lands on the text edge
                    // beside the art (the art's edge on tablet portrait) and on the end margin.
                    val safe = pageSafeSides()
                    val inset = io.github.segno_app.android.ui.common.TextInset
                    val edge = PageSides((if (wide.beside) inset else wide.start - safe.start) - 16.dp, wide.end - safe.end - 16.dp)
                    Tracks(Modifier.weight(1f), PageSides(if (wide.beside) 0.dp else safe.start, safe.end), edge) {
                        if (page != null || state.loading) io.github.segno_app.android.ui.common.WideDetailHeader(wide, art,
                            Modifier.padding(start = edge.start + 16.dp - inset, end = edge.end + 16.dp - inset, bottom = 12.dp)) {
                            if (page != null) HeaderText(Modifier.padding(horizontal = inset), io.github.segno_app.android.ui.common.detailTitleRole(wide.shape))
                        }
                    }
                }
            }
        }
        return
    }
    Box(Modifier.fillMaxSize()) {
        CollapsedBarSurface(accent, barAlpha, "playlistPinnedSurface")
        Column(Modifier.fillMaxSize().statusBarsPadding().pageSemantics("Playlist").testTag("playlistScreen")) {
            // The bar's controls keep clear of a landscape cutout or side navigation bar (0 in portrait).
            val safe = pageSafeSides()
            Row(Modifier.fillMaxWidth().padding(start = safe.start, end = safe.end).heightIn(min = 56.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                if (scrolled) PinnedTitle() else Spacer(Modifier.weight(1f))
                IconButton(onClick = { page?.let { menus?.playlist(it.playlist) } }, Modifier.testTag("playlistMenu"), enabled = page != null) {
                    Icon(Icons.Default.MoreVert, "Playlist actions")
                }
            }
            Tracks(Modifier.weight(1f), safe, PageSides(0.dp, 0.dp)) {
                if (page != null) Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.testTag("playlistCover")) {
                        PlaylistHeaderCover(fetcher, ownCover, covers, 128.dp, generatedCover)
                    }
                    HeaderText(Modifier.weight(1f).padding(start = 16.dp), SegnoType.display)
                }
                if (state.loading && page == null) { DelayedProgress(true); Skeleton(Modifier.padding(16.dp).size(128.dp).testTag("playlistSkeleton"), ArtFrame.radius(128.dp)) }
            }
        }
    }
}

/**
 * An album header's metadata (album artist, year, total). [fromPhone]: the phone's side reads the saved
 * catalogue only (OF-1c: no requests offline); the live side asks the server ([live]) and keeps the page ([save], NF-4).
 */
internal suspend fun playlistHeaderAlbum(id: String, fromPhone: Boolean, saved: suspend (String) -> AlbumPage?,
    live: suspend (String) -> AlbumPage?): Album? =
    if (fromPhone) saved(id)?.album else live(id)?.album

/** The space above an album header (below the previous album's last row, or the singles before it). */
private val AlbumGap = 16.dp

/** A run that follows singles gets its own gap item; one that follows an album already has that album's trailing gap. */
internal fun hasLeadingGap(groups: List<TrackListPresentation.PlaylistGroup>, index: Int) =
    index > 0 && groups[index - 1].isStandalone && !groups[index].isStandalone

/**
 * LazyColumn index of the row for [currentIndex]: the hero item, then per group an optional leading gap, the header, the
 * rows (hidden ones keep their items, so collapse never moves an address) and, for an album run, its trailing gap.
 * -1 when no group holds it.
 */
internal fun playlistItemPosition(groups: List<TrackListPresentation.PlaylistGroup>, currentIndex: Int): Int {
    var position = 1
    for ((groupIndex, group) in groups.withIndex()) {
        if (hasLeadingGap(groups, groupIndex)) position++
        position++
        if (currentIndex in group.startIndex until group.startIndex + group.songs.size) return position + currentIndex - group.startIndex
        position += group.songs.size + if (group.isStandalone) 0 else 1
    }
    return -1
}

/** The collapse/expand-all button: icon and label both name what a tap does. */
internal class CollapseAllAction(val icon: androidx.compose.ui.graphics.vector.ImageVector, val label: String)

internal fun collapseAllAction(allCollapsed: Boolean) =
    if (allCollapsed) CollapseAllAction(Icons.Default.UnfoldMore, "Expand all albums") else CollapseAllAction(Icons.Default.UnfoldLess, "Collapse all albums")

/** The songs' length as everywhere ([io.github.segno_app.core.library.CollectionLength]): "1h 32m", "45m"; null when there is none. */
internal fun playlistDuration(songs: List<Song>): String? = io.github.segno_app.core.library.CollectionLength.ofMs(songs.sumOf { it.lengthMs })

/** [playlistDuration] as TalkBack says it: "1 hour 32 minutes". */
internal fun playlistDurationSpoken(songs: List<Song>): String? = io.github.segno_app.core.library.CollectionLength.spokenMs(songs.sumOf { it.lengthMs })

@Composable
private fun PlaylistPlay(accent: AccentState, enabled: Boolean, tag: String, pinned: Boolean = false, play: () -> Unit) {
    val colors = IconButtonDefaults.filledIconButtonColors(containerColor = accent.fill, contentColor = accent.onAccent)
    // PF-14: the bar's button is the album bar's (a 40 dp disc with a 24 dp icon in a 48 dp slot; the touch target stays 48 dp).
    if (pinned) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
            FilledIconButton(onClick = play, enabled = enabled, modifier = Modifier.size(40.dp).testTag(tag), colors = colors) {
                Icon(Icons.Default.PlayArrow, "Play playlist", Modifier.size(24.dp))
            }
        }
    } else FilledIconButton(onClick = play, enabled = enabled, modifier = Modifier.size(48.dp).testTag(tag), colors = colors) {
        Icon(Icons.Default.PlayArrow, "Play playlist")
    }
}

/** The playlist's cover (Segno's picture or an upload) as one image, else the 2×2 of [covers], else the placeholder. */
@Composable
private fun PlaylistHeaderCover(fetcher: CoverArtFetcher, own: String?, covers: List<String>, edge: Dp, generated: Boolean = false,
    shadow: FrameShadow = FrameShadow.Tile) {
    if (own != null || covers.isEmpty()) CoverImage(fetcher, own, Modifier.size(edge).framedPlaylistArt(own, generated, edge, shadow).testTag("playlistOwnCover"),
        sizeClass = if (shadow == FrameShadow.Framed) CoverClass.LARGE else CoverClass.MEDIUM)
    else PlaylistMosaic(fetcher, covers, edge, shadow)
}

@Composable
private fun PlaylistMosaic(fetcher: CoverArtFetcher, covers: List<String>, edge: Dp, shadow: FrameShadow) {
    Column(Modifier.size(edge).framedArt(edge, shadow)) {
        repeat(2) { row -> Row(Modifier.weight(1f)) {
            repeat(2) { col -> CoverImage(fetcher, covers.getOrNull((row * 2 + col) % covers.size.coerceAtLeast(1)), Modifier.weight(1f).fillMaxHeight(), sizeClass = CoverClass.SMALL) }
        } }
    }
}

@Composable
private fun PlaylistCover(fetcher: CoverArtFetcher, cover: String?, size: Int, playing: Boolean) {
    Box(Modifier.size(size.dp).framedArt(size.dp)) {
        CoverImage(fetcher, cover, Modifier.fillMaxSize(), sizeClass = CoverClass.SMALL)
        if (playing) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .4f)), contentAlignment = Alignment.Center) {
            Icon(Icons.Default.VolumeUp, "Current track", Modifier.size(18.dp), tint = Color.White)
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun PlaylistTrack(fetcher: CoverArtFetcher, song: Song, index: Int, single: Boolean, playing: Boolean,
    accent: Color, enabled: Boolean, menu: () -> Unit, play: () -> Unit) {
    val titleColour by animateColorAsState(if (playing) accent else Ink.primary, tween(150), label = "Playing title")
    // OF-1c-b: offline, a track not on the phone is dimmed only; a tap says why instead of playing.
    val onPhone = io.github.segno_app.android.ui.offline.LocalOnPhone.current
    val missing = onPhone != null && !onPhone.has(song.id)
    val notice = io.github.segno_app.android.ui.offline.LocalPhoneNotice.current
    Row(Modifier.fillMaxWidth().testTag("playlist-track-$index").combinedClickable(enabled = enabled || missing,
        onClickLabel = "Play", onClick = { if (missing) notice(io.github.segno_app.android.ui.offline.NOT_SAVED) else play() }, onLongClick = menu,
        onLongClickLabel = "Track actions")
        .missingOffline(missing)
        .heightIn(min = if (single) 60.dp else 48.dp).padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (single) PlaylistCover(fetcher, song.albumArtworkId, 44, playing)
        else Box(Modifier.width(44.dp), contentAlignment = Alignment.CenterEnd) {
            if (playing) Icon(Icons.Default.VolumeUp, "Current track", Modifier.size(16.dp), tint = accent)
            else Text(song.track?.toString().orEmpty(), style = SegnoType.small, color = Ink.tertiary)
        }
        Column(Modifier.weight(1f).padding(start = 12.dp, end = 8.dp)) {
            Text(song.title, style = SegnoType.row, color = titleColour,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (single) Text(song.artistName, style = SegnoType.detail, color = Ink.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        IconButton(onClick = menu, Modifier.testTag("playlist-track-menu-$index").decorative()) { Icon(Icons.Default.MoreVert, "Actions for ${song.title}") }
        io.github.segno_app.android.ui.common.TrackDuration(song.duration?.toLong(), Ink.tertiary)
    }
}

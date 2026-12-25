package io.github.segno_app.android.ui.player

import androidx.compose.animation.Crossfade
import io.github.segno_app.core.connect.EndOfQueue
import io.github.segno_app.core.segno.CoverClass
import io.github.segno_app.core.waveform.WaveformIntro
import androidx.lifecycle.compose.currentStateAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.layout
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import io.github.segno_app.android.artwork.*
import io.github.segno_app.android.playback.retryOrTogglePlayback
import io.github.segno_app.android.playback.currentSeekable
import io.github.segno_app.android.playback.occurrenceId
import io.github.segno_app.android.playback.resolvedSuccessor
import io.github.segno_app.android.playback.CONNECT_ACTIVE
import io.github.segno_app.android.ui.common.GlassIconButton
import io.github.segno_app.android.ui.theme.AccentState
import io.github.segno_app.android.ui.theme.SleeveFade
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import io.github.segno_app.android.ui.common.showNotice
import io.github.segno_app.android.ui.stations.StationShown
import io.github.segno_app.android.ui.stations.stationCommand
import io.github.segno_app.android.ui.stations.stationMessage
import io.github.segno_app.android.ui.stations.stationShown
import kotlin.math.*
import io.github.segno_app.android.ui.common.CapsText
import io.github.segno_app.android.ui.common.ArtFrame
import io.github.segno_app.android.ui.common.detailLinkRole
import io.github.segno_app.android.ui.common.framedArt
import io.github.segno_app.android.ui.common.isTablet
import io.github.segno_app.android.ui.common.morphingFramedArt
import io.github.segno_app.android.ui.theme.SegnoType
import io.github.segno_app.android.ui.theme.Danger
import io.github.segno_app.android.ui.theme.Ink

/** Whether a programmatic track change (next, previous, auto-advance) slides the sleeve: only when the cover changes. */
/**
 * The text a track change crossfades (title, artist, album and the ids its links need). [artistOnly]: the split stage's
 * header names the album, so the line under the title is the artist alone ([creditIsArtistOnly]).
 */
internal data class TrackText(val songId: String?, val title: String, val artist: String, val album: String, val albumId: String?,
    val artistOnly: Boolean = false)

internal fun sleeveAnimates(fromCover: String?, toCover: String?): Boolean = fromCover != toCover

internal fun playbackTime(ms: Long): String = (ms.coerceAtLeast(0) / 1000).let { "%d:%02d".format(it / 60, it % 60) }

/**
 * The Up next card's text: the next song's title; on the last song ([nextTitle] null) the DJ Segno
 * switches to (§7.9.12 `endOfQueue`), only while Connect owns the queue ([connectActive]; offline the phone plays its
 * own queue), else "End of queue". The finished queue keeps `endOfQueue` until the switch resolves (BP-CONN-19), as the Mac
 * holds its last song (`QueueEnd.stationFollows`). Once the station queue is live `endOfQueue` is null, but the holding
 * phone may still sit on the last song while it fetches the station's songs: [stationPlaying] keeps the DJ's name there.
 */
internal fun upNextText(nextTitle: String?, endOfQueue: EndOfQueue?, connectActive: Boolean, stationPlaying: String? = null): String {
    if (nextTitle != null) return nextTitle
    if (!connectActive || (endOfQueue == null && stationPlaying == null)) return "End of queue"
    return (endOfQueue?.name ?: stationPlaying)?.takeIf { it.isNotBlank() }?.let { "DJ · $it" } ?: "DJ"
}

@Composable
internal fun NowPlaying(
    controller: MediaController, revision: Int, fetcher: CoverArtFetcher, accent: AccentState,
    expansion: () -> Float, miniTop: androidx.compose.ui.unit.Dp, gesture: Modifier, onCollapse: () -> Unit, onQueue: () -> Unit,
    onArtist: (albumId: String, songId: String) -> Unit = { _, _ -> },
    /** PF-10a: opens one credited artist; [artistsOf] gives a track's Segno `credit` (several artists: each is tappable). */
    onArtistId: (artistId: String) -> Unit = {},
    artistsOf: suspend (albumId: String, songId: String) -> List<io.github.segno_app.core.model.CreditPiece> = { _, _ -> emptyList() },
    onAlbum: (albumId: String) -> Unit = {},
    scroll: androidx.compose.foundation.ScrollState = rememberScrollState(),
    bottomPadding: androidx.compose.ui.unit.Dp = io.github.segno_app.android.ui.common.navBarBottom(),
    /** NPS-5: open and close over the playing album's own page (spec M3) instead of the mini player; null: the normal transform. */
    inPlace: InPlace? = null,
    /** The measured mini row's left and right edges in root px (its cover is where the cover opens from); null until measured: the dock's unfolded 8 dp insets. */
    miniSpan: ClosedFloatingPointRange<Float>? = null,
    /** Phone landscape (wide-layouts §7): the rail's cover in root px, where the framed cover opens from instead of the mini row. */
    railCover: Rect? = null,
    /** Tablet landscape's Up Next run: where it is, so the player's drag leaves it its own scrolling. */
    upNextScroll: UpNextScroll = remember { UpNextScroll() },
) {
    val metadata = controller.mediaMetadata
    val app = LocalContext.current.applicationContext as io.github.segno_app.android.SegnoApp
    var position by remember(controller) { mutableLongStateOf(0) }
    LaunchedEffect(controller, revision) {
        do { withFrameMillis { position = controller.currentPosition }; } while (controller.isPlaying)
    }
    // Segno Connect: where it plays (the chip, its sheet, the lost-contact caption); the session shows the live queue.
    val live = rememberLiveShown()
    var outputOpen by remember { mutableStateOf(false) }
    val fullyExpanded by remember { derivedStateOf { expansion() == 1f } }
    val detailsShown by remember { derivedStateOf { expansion() > .25f } }
    val duration = controller.duration.coerceAtLeast(0)
    // During a station the transport swaps shuffle/repeat for dislike/Skip album, the station's
    // tag ends the Up next pill or, on tablet landscape, the format row, and their snackbars show here (Now Playing covers
    // the shell's).
    val station = remember(controller, revision) { controller.stationShown(app.stations::name) }
    // Connect owns the queue; offline the phone plays its own and the live view (its name, its endOfQueue) is not this queue.
    val connectActive = controller.sessionExtras.getBoolean(CONNECT_ACTIVE)
    val reachable by app.reachability.state.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    fun occurrence() = controller.currentMediaItem?.occurrenceId()
    /** The dislike's notice while it shows: Undo stays for 4 s or until the next track change ([DislikeNotice]). */
    var dislikeNotice by remember { mutableStateOf<DislikeNotice?>(null) }
    val occurrenceNow = remember(controller, revision) { occurrence() }
    LaunchedEffect(occurrenceNow, dislikeNotice) {
        val notice = dislikeNotice ?: return@LaunchedEffect
        val next = notice.after(occurrenceNow)
        if (next == null) { snackbar.currentSnackbarData?.dismiss(); dislikeNotice = null } else if (next != notice) dislikeNotice = next
    }
    fun stationAction(action: String) {
        scope.launch {
            val tapped = occurrence()
            val result = controller.stationCommand(action)
            val message = stationMessage(result) ?: return@launch
            snackbar.currentSnackbarData?.dismiss()
            if (result is io.github.segno_app.core.sync.StationResult.Disliked) {
                dislikeNotice = DislikeNotice(tapped)
                val choice = withTimeoutOrNull(DISLIKE_UNDO_MS) { snackbar.showSnackbar(message, "Undo", duration = SnackbarDuration.Indefinite) }
                if (choice == null) snackbar.currentSnackbarData?.dismiss()
                // A second dislike meanwhile has its own notice: leave that one.
                if (dislikeNotice?.disliked == tapped) dislikeNotice = null
                if (choice == SnackbarResult.ActionPerformed) controller.stationCommand(io.github.segno_app.android.playback.UNDO_DISLIKE, android.os.Bundle().apply {
                    putString(io.github.segno_app.android.playback.StationCommands.ARG_STATION, result.station)
                    putString(io.github.segno_app.android.playback.StationCommands.ARG_ALBUM, result.album)
                })
            } else snackbar.showNotice(message)
        }
    }
    // The long-lived UpNextScroll must not keep a closed player's layout.
    DisposableEffect(upNextScroll) { onDispose { upNextScroll.frame = null } }
    BoxWithConstraints(Modifier.fillMaxSize().then(gesture).onGloballyPositioned { upNextScroll.frame = it }.semantics { paneTitle = "Now Playing"; isTraversalGroup = true }.testTag("nowPlaying")) {
        // The overlay clips this full window content during the transform.
        val windowHeight = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp.dp
        val safe = io.github.segno_app.android.ui.common.pageSafeSides()
        // Wide-layouts §6: on a wide window the cover is framed (phone landscape beside the controls, tablet landscape the split
        // stage, tablet portrait above portrait's controls); phone portrait keeps today's full-bleed sleeve.
        val wide = wideNowPlaying(maxWidth, maxHeight)
        val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
        val width = wide?.cover ?: maxWidth
        val sleeve = wide?.cover ?: if (windowHeight < 760.dp) minOf(width, (windowHeight - 448.dp).coerceAtLeast(104.dp)) else width
        val pageHeight = maxHeight
        // The cover's rect in root px (the player fills the window); mirrored in RTL.
        val coverRect = with(androidx.compose.ui.platform.LocalDensity.current) {
            val left = wide?.let { if (rtl) maxWidth - it.coverStart - it.cover else it.coverStart } ?: 0.dp
            Rect(left.toPx(), (wide?.coverTop ?: 0.dp).toPx(), (left + width).toPx(), ((wide?.coverTop ?: 0.dp) + sleeve).toPx())
        }
        if (inPlace != null) inPlace.coverEnd = coverRect
        // In place on a short window (the open sleeve is a centre crop, shorter than wide), the sleeve stays laid out square
        // like the album's while it moves, and a clip window closes from the square onto the centre crop: the picture is
        // never stretched. Fully open it is the normal crop again. (Phone portrait only: a framed cover is never cropped.)
        val square = wide == null && inPlace != null && !fullyExpanded
        val crop = if (square) (width - sleeve).coerceAtLeast(0.dp) else 0.dp
        /** Wide (A11Y): the top row, the cover, the controls, then the Up Next run, whatever their places on screen. */
        fun order(index: Float) = if (wide == null) Modifier else Modifier.semantics { isTraversalGroup = true; traversalIndex = index }
        /** The mini player's cover in root px (MiniPlayer's constants, mirrored in RTL). */
        fun androidx.compose.ui.unit.Density.miniCover(): Rect {
            val span = miniSpan ?: 8.dp.toPx()..(maxWidth - 8.dp).toPx()
            return miniCoverRect(span, miniTop.toPx(), rtl, MiniCoverInset.toPx(), MiniCoverSize.toPx())
        }
        /**
         * Where the framed cover opens from and closes onto: the album page's framed cover in place (NPS-5, 3a publishes it),
         * else the mini player's cover. Read in graphics lambdas only (the progress and the mini row's place).
         */
        fun androidx.compose.ui.unit.Density.morph(): CoverMorph {
            val p = expansion()
            if (inPlace != null) return coverMorph(inPlace.sleeve, ArtFrame.Radius.toPx(), coverRect, ArtFrame.Radius.toPx(), p)
            if (railCover != null) return coverMorph(railCover, ArtFrame.ThumbRadius.toPx(), coverRect, ArtFrame.Radius.toPx(), p)
            return coverMorph(miniCover(), MiniCoverRadius.toPx(), coverRect, ArtFrame.Radius.toPx(), p)
        }
        Box(Modifier.then(if (wide == null) Modifier else Modifier.padding(start = wide.coverStart, top = wide.coverTop))
            .width(width).height(if (square) width else sleeve)
            .graphicsLayer {
                transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0f)
                if (wide != null) {
                    // Framed: the layer only moves and scales (no clip, so the frame's shadow shows); the frame below rounds it.
                    // In place it stays opaque: the album page hides its own cover meanwhile (a crossfade would show two covers
                    // at two rects).
                    val m = morph()
                    scaleX = m.scale; scaleY = m.scale; translationX = m.translationX; translationY = m.translationY
                } else if (inPlace != null) {
                    // From the album page's sleeve: uniform scale (none when both are full width), the crop closing in.
                    val p = expansion()
                    val source = inPlace.sleeve
                    scaleX = (source.width + (width.toPx() - source.width) * p) / width.toPx(); scaleY = scaleX
                    val cut = crop.toPx() / 2 * p
                    translationX = source.left * (1 - p)
                    translationY = source.top * (1 - p) - cut * scaleY
                    shape = androidx.compose.foundation.shape.GenericShape { box, _ -> addRect(Rect(0f, cut, box.width, box.height - cut)) }
                    clip = true
                    // The same picture at the same rect crossfades with the album page's sleeve over p 0–0.3.
                    alpha = (p / .3f).coerceIn(0f, 1f)
                } else {
                    // From the mini player's cover (its rect and corner) to the full-bleed sleeve (laid out at 0, 0, no corner).
                    // The corner is in the layer's own px (before the scale), so the visible one shrinks from the mini's.
                    val m = sleeveMorph(miniCover(), MiniCoverRadius.toPx(), width.toPx(), sleeve.toPx(), expansion())
                    scaleX = m.scaleX; scaleY = m.scaleY; translationX = m.translationX; translationY = m.translationY
                    val radius = androidx.compose.ui.geometry.CornerRadius(m.radiusX, m.radiusY)
                    shape = androidx.compose.foundation.shape.GenericShape { box, _ ->
                        addRoundRect(androidx.compose.ui.geometry.RoundRect(Rect(Offset.Zero, box), radius))
                    }
                    clip = true
                }
            }.then(if (wide == null) Modifier else Modifier.morphingFramedArt(
                // From the source's corner (the mini cover's 8, the album's 12) to the frame's 12, as seen after the scale; the
                // shadow grows in from the shadowless mini cover (the album's cover has the same shadow).
                radius = { morph().radius }, shadow = { if (inPlace != null) 1f else expansion() }))
                .then(order(1f))) {
            val latestRevision = rememberUpdatedState(revision)
            SleevePager(controller, { latestRevision.value }, userScrollEnabled = fullyExpanded, modifier = Modifier.fillMaxSize().testTag("sleevePager")) { page ->
                CoverImage(fetcher, latestRevision.value.let { controller.coverAt(page) }, Modifier.fillMaxSize(), sizeClass = CoverClass.LARGE)
            }
            // Phone portrait: the scrim and the bottom fade follow the visible window (no offset unless in place on a short
            // window). A framed cover sits on the dye, clear of the top row: neither.
            if (wide == null) {
                Box(Modifier.graphicsLayer { translationY = crop.toPx() / 2 * expansion() }.fillMaxWidth().height(104.dp).background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = .42f), Color.Transparent))))
                Box(Modifier.fillMaxSize().graphicsLayer { translationY = -crop.toPx() / 2 * expansion() }) {
                    SleeveFade(accent, edge = { sleeve.toPx() + crop.toPx() * (1 - expansion()) }, height = { pageHeight.toPx() })
                }
            }
        }
        // The details are composed past 25 % and fade/slide in as one column (v0.1.5). In place (spec M3) they rise 24 dp
        // element by element instead, because the play button is on screen from the start and morphs from the album's.
        if (detailsShown || inPlace != null) {
            val column = if (inPlace != null) Modifier else Modifier.graphicsLayer {
                alpha = ((expansion() - .25f) / .75f).coerceIn(0f, 1f); translationY = (160 * (1 - expansion())).dp.toPx()
            }
            val reveal = if (inPlace == null) Modifier else Modifier.graphicsLayer {
                val t = ((expansion() - .25f) / .75f).coerceIn(0f, 1f)
                alpha = t; translationY = 24.dp.toPx() * (1 - t)
            }
            // Above phone landscape's column, whose title runs under both buttons at its end (the others start under the cover).
            val pairedTopRow = wide?.besideTopRow == true
            Row(reveal.zIndex(1f).then(order(0f)).fillMaxWidth().statusBarsPadding().padding(start = safe.start + 12.dp, end = safe.end + 12.dp),
                horizontalArrangement = if (pairedTopRow) Arrangement.spacedBy(8.dp, Alignment.End) else Arrangement.SpaceBetween) {
                GlassIconButton(onCollapse, fill = Color.Black.copy(alpha = .24f)) {
                    Icon(Icons.Default.KeyboardArrowDown, "Collapse player", Modifier.size(28.dp))
                }
                GlassIconButton(onQueue, fill = Color.Black.copy(alpha = .24f)) {
                    Icon(Icons.Default.QueueMusic, "Open queue")
                }
            }
            val waiting = controller.sessionExtras.getBoolean("waiting")
            var overflowing by remember { mutableStateOf(false) }
            val top = sleeve + 12.dp
            val bottom = bottomPadding
            // Wide: the column's box from the geometry (its components keep their 20 dp insets, so it reaches 20 past them).
            val box = if (wide == null) Modifier.fillMaxSize().padding(top = top, bottom = bottom)
                else Modifier.padding(start = wide.columnStart, top = wide.columnTop).width(wide.columnWidth).height(wide.columnHeight)
            val availableHeight = with(androidx.compose.ui.platform.LocalDensity.current) {
                if (wide == null) constraints.maxHeight - (top + bottom).roundToPx() else wide.columnHeight.roundToPx()
            }
            // Tablet landscape: the run beside the stage takes the Up next row's place; the controls stack from the cover down.
            val split = wide?.run != null
            // Its header names the run and holds an album's stars, so they leave the cover's side. Every
            // layout reads the run: a single song (a playlist's, one queued by hand) shows no album stars.
            // A playlist's queue is that playlist, whole (BP-Q-04), only while the session plays it (Connect active: offline the
            // phone plays its own queue, which no playlist loaded, while the live state keeps the last one).
            val playingRun = rememberUpNextRun(controller, revision, if (connectActive) upNextPlaylistName(live.queue) else null)
            val upNext = if (split) playingRun else null
            // In place, the play button flies in from above this column (the album's button sits on the sleeve edge); the
            // scroll container would clip it, so it joins only once the player is open (same offset, no clip meanwhile).
            val scrolls = inPlace == null || fullyExpanded
            Column(box
                // Measure the actual text/banner/controls; scroll only when their minimum height overflows.
                .then(if (scrolls) Modifier.verticalScroll(scroll, enabled = overflowing) else Modifier).layout { measurable, constraints ->
                    val height = maxOf(availableHeight, measurable.minIntrinsicHeight(constraints.maxWidth))
                    overflowing = height > availableHeight
                    val child = measurable.measure(constraints.copy(minHeight = height, maxHeight = height))
                    layout(child.width, minOf(child.height, constraints.maxHeight)) { child.placeRelative(0, if (scrolls) 0 else -scroll.value) }
                }.then(column).then(order(2f))
                ) {
                // A track change crossfades the title and the artist · album line (250 ms, no layout shift); the cover
                // slides (SleevePager) and the waveform grows anew as before. Nothing on the first render or on position.
                val albumId = metadata.extras?.getString("albumId")?.takeIf { it.isNotEmpty() }
                val songId = controller.currentMediaItem?.mediaId?.removePrefix("song/")
                val shownTrack = TrackText(songId, metadata.title?.toString().orEmpty(), metadata.artist?.toString().orEmpty(),
                    metadata.albumTitle?.toString().orEmpty(), albumId, wide.creditIsArtistOnly(upNext))
                // Wide-layouts §8: the artist line at 18 / 24 on tablets.
                val linkRole = detailLinkRole(wide?.shape)
                val quietRole = if (wide?.shape?.isTablet == true) SegnoType.title2QuietWide else SegnoType.title2Quiet
                Crossfade(shownTrack, animationSpec = tween(250), label = "Track text") { t ->
                Column {
                // Phone landscape: the title keeps clear of the collapse and queue buttons above the column's end.
                Box(reveal.padding(start = 20.dp, end = if (pairedTopRow) TopRowClear + 48.dp else 20.dp)) {
                    Text(t.title, Modifier.testTag("nowPlayingTitle"),
                        style = SegnoType.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                // FX-5 item 4: the artist and album names link to their pages (the player collapses first).
                // NPS-1: artist and album share the full width (see ArtistAlbumLayout), one line each; on the split stage the
                // artist keeps its width and the album is cut first (the artist alone below MinimumAlbumCut), and an album
                // run's line is the artist alone.
                val artist = @Composable {
                    ArtistCreditLine(t.albumId, t.songId, accent.text, linkRole, artistsOf, onArtistId) {
                        Text(t.artist, Modifier.testTag("nowPlayingArtist")
                            .clickable(enabled = t.albumId != null && t.songId != null, onClickLabel = "Open artist") { onArtist(t.albumId!!, t.songId!!) },
                            color = accent.text, style = linkRole, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                val line = reveal.padding(start = 20.dp, end = 20.dp, top = 3.dp, bottom = 3.dp).fillMaxWidth()
                if (t.artistOnly || t.album.isBlank()) Box(line) { artist() }
                else ArtistAlbumLayout(line, minAlbum = if (split) MinimumAlbumCut else null) {
                    artist()
                    Text(" · ", color = Ink.secondary, style = quietRole, maxLines = 1)
                    Text(t.album, Modifier.testTag("nowPlayingAlbum")
                        .clickable(enabled = t.albumId != null, onClickLabel = "Open album") { onAlbum(t.albumId!!) },
                        color = Ink.secondary, style = quietRole, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                }
                }
                if (waiting) Box(reveal) { ConnectionBanner(controller.mediaMetadata.title?.toString().orEmpty(),
                    controller.sessionExtras.getLong("retrySeconds")) }
                else Row(reveal.padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 8.dp).fillMaxWidth()
                    // The row keeps the stars' height whenever `ratings` is offered, also without them (the split stage's are
                    // in the Up Next header; a single song shows none): the waveform below never moves. Without `ratings` it
                    // is the chip's height.
                    .then(if (io.github.segno_app.android.ui.menu.LocalMenuWrites.current.ratings) Modifier.heightIn(min = 48.dp) else Modifier),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    // The album stars only when the server offers `ratings`, and only for an album's run.
                    if (!split && io.github.segno_app.android.ui.menu.LocalMenuWrites.current.ratings && showsAlbumStars(playingRun))
                        AlbumRatingControl(metadata.extras, accent.raw)
                    // No current occurrence (the queue's end): the item's own metadata, from the suffix, not streaming.
                    val playing = io.github.segno_app.android.playback.AudioDetailsHub.snapshot()
                        ?: metadata.extras?.let { io.github.segno_app.android.playback.AudioDetailsInput.ofMetadata(it) }
                    val format = playing?.let { io.github.segno_app.android.playback.AudioDetailsFormat.playingFormat(it) } ?: "Unknown"
                    // TalkBack hears "FLAC, 24 bit, 96 kilohertz", not "FLAC 24/96".
                    val spokenFormat = playing?.let { io.github.segno_app.android.playback.AudioDetailsFormat.playingFormatSpoken(it) } ?: format
                    val streaming = playing?.let { io.github.segno_app.android.playback.AudioDetailsFormat.streams(it) } == true
                    // Tablet landscape has no Up next row: the station's tag sits here, truncating (no layout shift):
                    // the chip and the tag share what the stars leave, so a long device name cannot squeeze the tag away.
                    val tagged = split && station.active
                    OutputChip(format, spokenFormat, streaming, live, if (tagged) Modifier.weight(1f, fill = false) else Modifier) { outputOpen = true }
                    if (tagged) StationTag(station.name, Modifier.weight(1f, fill = false))
                    if (outputOpen) OutputSheet(live) { outputOpen = false }
                }
                controller.playerError?.let { error ->
                    val hasNext = controller.resolvedSuccessor() != null
                    Row(reveal.padding(horizontal = 20.dp).fillMaxWidth().testTag("trackError"), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Can't play this track", color = Danger)
                            Text(trackErrorReason(error.errorCode), Modifier.testTag("trackErrorReason"), style = SegnoType.detail, color = Ink.secondary)
                        }
                        if (hasNext) FilledTonalButton(onClick = { controller.seekToNextMediaItem() }, Modifier.testTag("trackSkip")) { Text("Skip") }
                    }
                }
                // Memory-only lookup also avoids a pending frame on cached replay before the extras tick.
                val trackCache = app.trackCache
                val waveform = remember(songId, trackCache, trackCache?.revision, revision) {
                    songId?.let { trackCache?.waveform(it) }
                        ?: if (controller.sessionExtras.getString("waveformSongId") == songId)
                            controller.sessionExtras.getFloatArray("waveform")?.toList() else null
                }
                val seekEnabled = controller.currentSeekable || waveform != null
                // WF-2: the bar's motion only with the activity started and the screen on (BAT-2's signals); Now Playing
                // hidden = this column is not composed at all.
                val started by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateAsState()
                val screenOn by app.quietPlayback.screenOn.collectAsState()
                val onScreen = io.github.segno_app.core.playback.BackgroundWorkPolicy.waveformMotion(
                    started.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED), screenOn)
                Box(reveal.graphicsLayer { this.alpha = if (waiting) .5f else 1f }) {
                    val current = controller.currentMediaItem
                    SeekBar(position, duration, current?.mediaId.orEmpty(), accent, controller::seekTo,
                        seekable = seekEnabled, peaks = waveform, intro = app.waveformIntro, onScreen = onScreen,
                        occurrence = current?.occurrenceId().orEmpty())
                }
                // Hidden from TalkBack: the seek bar already says "Seek, 0:05 of 6:53".
                Row(reveal.fillMaxWidth().padding(horizontal = 20.dp).clearAndSetSemantics { }, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(liveTimeText(live, position), color = Ink.secondary, style = SegnoType.small, maxLines = 1)
                    // The track's length, as the Mac.
                    Text(playbackTime(duration), color = Ink.secondary, style = SegnoType.small, maxLines = 1)
                }
                if (!split) Spacer(Modifier.weight(1f))
                Transport(controller, revision, accent, reveal = reveal, playFrom = inPlace?.play, expansion = expansion,
                    station = station, reachable = reachable.reachable, onStation = ::stationAction, compact = wide?.compact == true)
                if (!split) {
                Spacer(Modifier.weight(.5f))
                // Phone landscape: the same row, smaller (48 high, a 32 cover), so it fits under the transport.
                val small = wide?.compact == true
                val next = remember(controller, revision) { controller.resolvedSuccessor() }
                // While a station snackbar shows, it sits over the pill's slot; the pill is hidden
                // (alpha 0, same space, not clickable) and comes back on dismiss, timeout or Undo.
                val pillHidden = snackbar.currentSnackbarData != null
                Row(reveal.padding(horizontal = 12.dp, vertical = if (small) 4.dp else 12.dp).fillMaxWidth().alpha(if (pillHidden) 0f else 1f)
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color.White.copy(alpha = .07f)).clickable(enabled = !pillHidden, onClick = onQueue)
                    .heightIn(min = if (small) 48.dp else 60.dp).padding(if (small) 8.dp else 10.dp).testTag("upNext"),
                    verticalAlignment = Alignment.CenterVertically) {
                    val thumb = if (small) 32.dp else 40.dp
                    CoverImage(fetcher, next?.mediaMetadata?.extras?.getString("coverArtId"), Modifier.size(thumb).framedArt(thumb), sizeClass = CoverClass.SMALL)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        CapsText("Up next")
                        Text(upNextText(next?.mediaMetadata?.title?.toString(), live.state.snapshot?.endOfQueue, connectActive,
                            station.name.takeIf { station.active }),
                            style = SegnoType.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    // A neutral tag, styled like the format chip, instead of the queue icon.
                    if (station.active) StationTag(station.name)
                    else Icon(Icons.Default.QueueMusic, "Open queue", Modifier.testTag("upNextQueueIcon"))
                }
                }
            }
            // Tablet landscape: the playing run beside the stage, as tall as it, with the stage's reveal.
            if (upNext != null) wide?.run?.let { run ->
                UpNextList(controller, upNext, revision, fetcher, accent, upNextScroll, Modifier.padding(start = run.start, top = run.top)
                    .width(run.width).height(run.height).then(column).then(reveal).then(order(3f)))
            }
        }
        // Wide: over the column's foot (the snackbar pads itself by 12 dp, so its text lines up with the column's), not the cover.
        io.github.segno_app.android.ui.common.SegnoSnackbarHost(snackbar, (if (wide == null) Modifier.align(Alignment.BottomCenter).padding(start = safe.start, end = safe.end)
            else Modifier.align(Alignment.BottomStart).padding(start = wide.columnStart + 8.dp).width(wide.columnWidth - 16.dp))
            .padding(bottom = if (wide == null) bottomPadding else maxOf(bottomPadding, maxHeight - wide.columnBottom)).testTag("nowPlayingSnackbar"))
    }
}

/** B′3: the playing station's name in a neutral tag, styled like the format chip; the name truncates when space is short. */
@Composable
private fun StationTag(name: String?, modifier: Modifier = Modifier) {
    Row(modifier.testTag("stationTag").clip(RoundedCornerShape(8.dp)).background(OutputChipFill)
        .heightIn(min = 26.dp).padding(horizontal = 9.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Icon(io.github.segno_app.android.ui.stations.RadioIcon, null, Modifier.size(14.dp), tint = Ink.secondary)
        Text(name.orEmpty(), style = SegnoType.label, color = Ink.secondary,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 120.dp))
    }
}

/** The dislike's Undo stays this long (or until the next track change). */
internal const val DISLIKE_UNDO_MS = 4_000L

/**
 * The dislike's notice goes at the next track change, but not at the skip the dislike itself makes. Under
 * Segno Connect that skip comes after the dislike's answer, so the first change away from [disliked] (the song playing
 * at the tap) is the skip and the notice stays with the song it started ([skippedTo]).
 */
internal data class DislikeNotice(val disliked: String?, val skippedTo: String? = null) {
    /** The notice once [now] plays; null at a real track change (the notice goes). */
    fun after(now: String?): DislikeNotice? = when {
        skippedTo == null -> if (now == disliked) this else copy(skippedTo = now)
        now == skippedTo -> this
        else -> null
    }
}

/** Shuffle, previous, play/pause, next and repeat at their built sizes. */
@Composable
internal fun Transport(controller: MediaController, revision: Int, accent: AccentState,
    /** NPS-5 in place: the other buttons rise with the details; the play button morphs from the album's [playFrom] (root px). */
    reveal: Modifier, playFrom: Rect?, expansion: () -> Float,
    /** During a station the dislike takes shuffle's place and Skip album repeat's (same size and tint, no labels). */
    station: StationShown, reachable: Boolean, onStation: (String) -> Unit,
    /** Wide-layouts §6, landscape: the 72 dp play squircle and half the vertical padding; else portrait's 84. */
    compact: Boolean) {
    val waiting = controller.sessionExtras.getBoolean("waiting")
    val play = if (compact) 72.dp else 84.dp
    val buffering = rememberBuffering(controller, revision)
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = if (compact) 8.dp else 16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        // Offline (Segno unreachable): no shuffle/repeat toggles and no DJ buttons; their places stay empty.
        if (!reachable) Spacer(reveal.size(48.dp))
        else if (station.active) {
            // Rule 7: unreachable, the place stays empty (above).
            IconButton(onClick = { onStation(io.github.segno_app.android.playback.DISLIKE_ALBUM) },
                modifier = reveal.size(48.dp).testTag("stationDislike")) {
                Icon(Icons.Default.ThumbDown, "Don't play this album on ${station.name}", tint = Ink.secondary)
            }
        } else IconButton(onClick = {
            controller.sendCustomCommand(androidx.media3.session.SessionCommand(
                io.github.segno_app.android.playback.SHUFFLE_REMAINING, android.os.Bundle.EMPTY), android.os.Bundle.EMPTY)
        }, enabled = controller.currentMediaItemIndex + 1 < controller.mediaItemCount, modifier = reveal.size(48.dp).testTag("shuffleRemaining")) {
            Icon(Icons.Default.Shuffle, "Shuffle remaining queue", tint = Ink.secondary)
        }
        IconButton(onClick = { controller.seekToPreviousMediaItem() }, reveal.size(56.dp)) { Icon(Icons.Default.SkipPrevious, "Previous track", Modifier.size(38.dp)) }
        // A squircle while playing (a third of the side), a circle while paused.
    val radius by animateDpAsState(if (controller.isPlaying) play / 3 else play / 2, tween(300), label = "Play shape")
        // Keep the existing seek-buffering footprint; the waiting ring overlays the normal button.
        var playEnd by remember { mutableStateOf(Rect.Zero) }
        Box(Modifier.size(if (buffering && !waiting) play + 6.dp else play)
            .then(if (playFrom == null) Modifier else Modifier.onGloballyPositioned { playEnd = it.boundsInRoot() }.graphicsLayer {
                // Spec M3 `play-button`: opaque from the start, from the album's 64 dp button to its own place and size. The
                // button and its buffering ring move together, about their shared centre (the button's).
                val p = expansion().coerceIn(0f, 1f)
                if (playEnd != Rect.Zero) {
                    translationX = (playFrom.center.x - playEnd.center.x) * (1 - p); translationY = (playFrom.center.y - playEnd.center.y) * (1 - p)
                    scaleX = (playFrom.width + (play.toPx() - playFrom.width) * p) / play.toPx(); scaleY = scaleX
                }
            }), contentAlignment = Alignment.Center) {
            FilledIconButton(onClick = { controller.retryOrTogglePlayback() }, Modifier.size(play)
                .testTag("nowPlayingPlay"),
                shape = RoundedCornerShape(radius), colors = IconButtonDefaults.filledIconButtonColors(containerColor = accent.fill, contentColor = accent.onAccent)) {
                Crossfade(controller.isPlaying && !waiting, animationSpec = tween(200), label = "Play icon") { playing ->
                    Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow, if (playing) "Pause" else "Play", Modifier.size(38.dp))
                }
            }
            if (buffering || waiting) CircularProgressIndicator(Modifier.requiredSize(play + 6.dp).testTag("nowPlayingSpinner"), color = accent.raw, strokeWidth = 3.dp)
        }
        IconButton(onClick = { controller.seekToNextMediaItem() }, reveal.size(56.dp)) {
            Icon(Icons.Default.SkipNext, "Next track", Modifier.size(38.dp))
        }
        if (!reachable) Spacer(reveal.size(48.dp))
        else if (station.active) IconButton(onClick = { onStation(io.github.segno_app.android.playback.SKIP_ALBUM) },
            modifier = reveal.size(48.dp).testTag("stationSkipAlbum")) {
            Icon(Icons.Default.FastForward, "Skip album", tint = Ink.secondary)
        } else ModeButton("Repeat ${when (controller.repeatMode) { Player.REPEAT_MODE_ONE -> "one"; Player.REPEAT_MODE_ALL -> "all"; else -> "off" }}", controller.repeatMode != Player.REPEAT_MODE_OFF, accent,
            if (controller.repeatMode == Player.REPEAT_MODE_ONE) Icons.Default.RepeatOne else Icons.Default.Repeat, reveal) {
            controller.repeatMode = when (controller.repeatMode) { Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL; Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE; else -> Player.REPEAT_MODE_OFF }
        }
    }
}

@Composable
private fun ModeButton(label: String, active: Boolean, accent: AccentState, icon: androidx.compose.ui.graphics.vector.ImageVector,
    modifier: Modifier = Modifier, onClick: () -> Unit) {
    IconButton(onClick, modifier.size(48.dp)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, label, tint = if (active) accent.raw else Ink.secondary)
            if (active) Box(Modifier.padding(top = 3.dp).size(4.dp).background(accent.raw, RoundedCornerShape(50)))
        }
    }
}

/**
 * The seek bar plus BF-1 item 3's hint: an overlay (no layout shift) shown ~2 s only when the disabled bar is tapped or dragged.
 * [occurrence]: the queue occurrence the bar seeks in: a gesture held while it changes is dropped, even for an equal duration.
 */
@Composable
internal fun SeekBar(position: Long, duration: Long, songId: String, accent: AccentState, seek: (Long) -> Unit, seekable: Boolean,
    peaks: List<Float>? = null, intro: WaveformIntro = remember { WaveformIntro() },
    onScreen: Boolean = true, occurrence: String = songId) {
    var hintVisible by remember { mutableStateOf(false) }
    var hintRequest by remember { mutableIntStateOf(0) }
    LaunchedEffect(hintRequest) { if (hintRequest > 0) { hintVisible = true; delay(2000); hintVisible = false } }
    val waveform = peaks.takeIf { seekable }
    var scrub by remember(occurrence) { mutableStateOf<Float?>(null) }
    val latestSeek by rememberUpdatedState(seek)
    val fraction = scrub ?: if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
    val pattern = remember(songId, waveform) { io.github.segno_app.core.waveform.waveformBars(waveform.orEmpty(), 44) }
    // NPS-3 (restored by WF-2): every new track grows its bars from the baseline, cached waveform or not; the same track
    // re-composed (Now Playing reopened) starts fully drawn. One Animatable per track: a skip disposes the previous one
    // with its effect, and a restarted effect (waveform arriving, the screen coming back)
    // continues from the current value, so animations never stack. WF-2: with the screen off nothing runs (no frames);
    // a track that changed meanwhile unfolds once it is shown.
    val arrival = remember(songId) { Animatable(WaveformIntro.initialArrival(waveform != null, intro.hasPlayed(songId))) }
    LaunchedEffect(songId, waveform, onScreen) {
        if (waveform == null) arrival.snapTo(0f)
        else if (onScreen) {
            if (intro.beginIfShown(songId, onScreen)) arrival.snapTo(0f)
            arrival.animateTo(1f, tween(WaveformIntro.DURATION_MS, easing = LinearEasing))
        }
    }
    LaunchedEffect(occurrence, seekable) { scrub = null }
    Box {
        Canvas(Modifier.fillMaxWidth().padding(horizontal = 20.dp).height(48.dp).testTag("seekBar")
            .semantics {
                contentDescription = if (seekable) "Seek, ${playbackTime(position)} of ${playbackTime(duration)}"
                    else "Seek bar disabled until this track is cached, ${playbackTime(position)} of ${playbackTime(duration)}"
                stateDescription = if (!seekable) "Downloading" else if (waveform == null) "Waveform pending" else "Waveform ready"
                progressBarRangeInfo = ProgressBarRangeInfo(position.toFloat().coerceIn(0f, duration.toFloat()), 0f..duration.toFloat(), (duration / 5000).toInt().coerceAtLeast(0))
                if (seekable) setProgress { latestSeek(it.toLong().coerceIn(0, duration)); true } else disabled()
            }.pointerInput(occurrence, duration, seekable) {
                if (seekable) detectTapGestures { point -> if (duration > 0) latestSeek((point.x / size.width * duration).toLong().coerceIn(0, duration)) }
                else detectTapGestures { hintRequest++ }
            }.pointerInput(occurrence, duration, seekable) {
                if (!seekable) detectDragGestures(onDragStart = { hintRequest++ }, onDrag = { change, _ -> change.consume() })
                else
                detectDragGestures(onDragStart = { scrub = (it.x / size.width).coerceIn(0f, 1f) }, onDrag = { change, _ ->
                    change.consume(); scrub = (change.position.x / size.width).coerceIn(0f, 1f)
                }, onDragEnd = { scrub?.let { latestSeek((it * duration).toLong()) }; scrub = null }, onDragCancel = { scrub = null })
            }) {
            val playhead = size.width * fraction
            val step = size.width / 44
            pattern.forEachIndexed { i, height ->
                val placeholder = io.github.segno_app.core.waveform.SeekPlaceholder.height(i)
                val grow = io.github.segno_app.core.waveform.SeekPlaceholder.unfold(i, fraction, arrival.value)
                val realHeight = 8f + 26f * height
                val h = (placeholder + (realHeight - placeholder) * grow).dp.toPx()
                val played = barPlayed(i, fraction)
                val baseAlpha = if (played) .55f + .45f * grow else .20f + .02f * grow
                val color = (if (played) accent.raw else Color.White).copy(alpha = baseAlpha)
                val x = step * i + step / 2
                drawLine(color, Offset(x, (size.height - h) / 2), Offset(x, (size.height + h) / 2),
                    4.dp.toPx(), androidx.compose.ui.graphics.StrokeCap.Round)
            }
            drawLine(Color.White, Offset(playhead, (size.height - 38.dp.toPx()) / 2), Offset(playhead, (size.height + 38.dp.toPx()) / 2), 6.dp.toPx(), androidx.compose.ui.graphics.StrokeCap.Round)
        }
        if (hintVisible && !seekable) Text("Seeking unlocks once this track is cached",
            Modifier.align(Alignment.TopCenter).offset(y = (-6).dp).testTag("seekHint").clip(RoundedCornerShape(8.dp))
                .background(Color.Black.copy(alpha = .78f)).padding(horizontal = 10.dp, vertical = 6.dp),
            style = SegnoType.detail, color = Ink.primary)
    }
}

/** NP-2: a bar counts as played once the playhead passes its centre, so it flips as the head crosses it (not at 0:00 for bar 0). */
internal fun barPlayed(index: Int, fraction: Float) = (index + 0.5f) / 44f <= fraction

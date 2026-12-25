package io.github.segno_app.android.ui.player

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.zIndex
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.media3.session.MediaController
import io.github.segno_app.android.artwork.CoverArtFetcher
import io.github.segno_app.android.ui.common.hiddenWhen
import io.github.segno_app.android.ui.queue.QueueSheet
import io.github.segno_app.android.ui.shell.railSlide
import io.github.segno_app.android.ui.theme.AccentState
import io.github.segno_app.android.ui.theme.drawPageBackdrop
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** How long a restored, expanded player waits for a connected session's queue before collapsing. */
internal const val EmptyQueueGraceMs = 1500L

/**
 * NPS-5: the album page on screen publishes its sleeve and play button here, so Now Playing can open and close in place
 * over the playing album's own page (spec M3's endpoints) instead of growing out of the mini player (M1/M2).
 */
@Stable
internal class AlbumStage {
    /** One composed album page; rects are root px from the page's last layout. */
    class Page(val albumId: String) {
        var sleeve = Rect.Zero
        var play = Rect.Zero
        var scrolled: () -> Boolean = { true }
        /** Jumps the page back to the top (instantly: Now Playing covers it while this runs). */
        var scrollToTop: suspend () -> Unit = {}
    }
    var page by mutableStateOf<Page?>(null); private set
    fun register(page: Page) { this.page = page }
    fun unregister(page: Page) { if (this.page === page) this.page = null }
    /** Read in the page's draw phase: Now Playing's play button stands in for [page]'s own while it is in place. */
    var covering: () -> Boolean = { false }
    fun covers(page: Page) = this.page === page && covering()
    /** The page to open or close onto: the playing album's, with its sleeve fully at the top (not scrolled at all). */
    fun inPlaceFor(playingAlbumId: String?): Page? = page?.takeIf {
        playingAlbumId != null && it.albumId == playingAlbumId && !it.scrolled() &&
            it.sleeve != Rect.Zero && it.play != Rect.Zero && it.sleeve.top > -1f
    }
}

internal val LocalAlbumStage = staticCompositionLocalOf<AlbumStage?> { null }

/**
 * 1 while the page under Now Playing is at rest; in the in-place open it fades to 0 over the same first 30 % of the
 * progress as the page's other text (the page-colour fade below), and back in on close. Page text that sits over the sleeve
 * (the album title block), where that fade deliberately does not paint, reads it, so it never hovers over Now Playing's
 * cover. Read in draw/graphics lambdas only.
 */
internal val LocalPageTextAlpha = staticCompositionLocalOf<() -> Float> { { 1f } }

/** NPS-5: one in-place transition's endpoints on the album page, in root px, fixed when the transition starts. */
internal class InPlace(val page: AlbumStage.Page) {
    val sleeve = page.sleeve
    val play = page.play
    /** Now Playing's open sleeve rect (set by Now Playing). */
    var coverEnd = Rect.Zero
}

/**
 * A player overlay; opening it leaves the library's screen and scroll state composed underneath.
 * Expansion progress is only read in draw/graphics lambdas and derived thresholds, never per frame in composition.
 */
@Composable
internal fun PlayerLayer(
    controller: MediaController?, revision: Int, fetcher: CoverArtFetcher, accent: AccentState, dockTint: Float = .12f,
    /** The rail, or null for the dock: the shell passes the one it decided on ([io.github.segno_app.android.ui.shell.railGeometry]). */
    rail: io.github.segno_app.android.ui.shell.RailGeometry? = io.github.segno_app.android.ui.shell.railGeometry(),
    /**
     * The library's navigation dock (or, with [rail], the rail, whose player part is the mini slot), below Now Playing:
     * [slide] slides the whole dock away as the player opens (v0.1.5); the rail slides out to the start.
     */
    dockLayer: @Composable (mini: @Composable () -> Unit, slide: Modifier) -> Unit = { _, _ -> },
    content: @Composable () -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var queueOpen by rememberSaveable { mutableStateOf(false) }
    val progress = remember { Animatable(if (expanded) 1f else 0f) }
    val visible by remember { derivedStateOf { progress.value > 0f } }
    // v0.1.5 replaces the mini row with a spacer past 20 %.
    val miniGone by remember { derivedStateOf { progress.value >= .2f } }
    val back = remember { Animatable(0f) }
    var backEdge by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val hasItem = controller?.currentMediaItem != null
    // NPS-5: in place over the playing album's page. The endpoints are chosen when a transition starts from rest and kept
    // until the next one, so a reversal, a track change or a scroll mid-flight never jumps; if the page leaves meanwhile
    // (navigation), the transition falls back to the normal one.
    val stage = remember { AlbumStage() }
    var placed by remember { mutableStateOf<InPlace?>(null) }
    val inPlace = placed?.takeIf { it.page === stage.page }
    val controllerNow by rememberUpdatedState(controller)
    val miniSwipe = remember { MiniSwipe() }
    var openings by remember { mutableIntStateOf(0) }
    // NPS-6b: the album link's pending navigation (waiting out the opening and the album page's layout). Any other owner of the
    // player (a close, a gesture, Back, the queue) cancels it, so it never closes the player under them.
    var pendingAlbum by remember { mutableStateOf<Job?>(null) }
    fun cancelPendingAlbum() { pendingAlbum?.cancel(); pendingAlbum = null }
    fun chooseEndpoints() {
        if (progress.isRunning || (progress.value != 0f && progress.value != 1f)) return
        placed = stage.inPlaceFor(controllerNow?.mediaMetadata?.extras?.getString("albumId")?.takeIf { it.isNotEmpty() })?.let(::InPlace)
    }
    stage.covering = { placed?.page?.let { it === stage.page } == true && progress.value > 0f }
    fun expand(value: Boolean, fromGesture: Boolean = false) {
        cancelPendingAlbum()
        chooseEndpoints()
        expanded = value
        scope.launch {
            progress.animateTo(if (value) 1f else 0f, if (fromGesture) spring(1f, 500f) else
                tween(if (value) 450 else 350, easing = if (value) CubicBezierEasing(.05f, .7f, .1f, 1f) else CubicBezierEasing(.2f, 0f, 0f, 1f)))
        }
    }
    /** BF-1 item 4: navigate the screen underneath first (the expanded player covers it), then collapse, so the old screen never flashes. */
    fun collapseThen(action: () -> Unit) {
        cancelPendingAlbum()
        // Chosen before navigating: a page that then leaves falls back to the normal close (see inPlace).
        chooseEndpoints()
        action()
        expanded = false
        scope.launch { progress.animateTo(0f, tween(350, easing = CubicBezierEasing(.2f, 0f, 0f, 1f))) }
    }
    /**
     * NPS-6b: the album link is always the in-place morph (spec M3), whatever page is underneath. The destination is the playing
     * album and its cover is Now Playing's cover, so the morph always fits. The request outlives the 450 ms opening (a tap during
     * it waits for it to finish); the album's page is opened first while Now Playing still covers the screen, a scrolled page of
     * the album is put back to the top, and the close starts once that page has laid out its sleeve and play button (a few frames,
     * capped at 500 ms; then the normal close). The endpoints are chosen at that moment from the then-current playback, so a track
     * change to another album meanwhile gives the normal close onto the requested page. Any other owner of the player cancels it.
     */
    fun collapseToAlbum(albumId: String, open: (String) -> Unit) {
        val playing = controllerNow?.mediaMetadata?.extras?.getString("albumId")?.takeIf { it.isNotEmpty() }
        if (!expanded || albumId != playing) { collapseThen { open(albumId) }; return }
        if (pendingAlbum?.isActive == true) return // a repeated tap
        val job = scope.launch {
            snapshotFlow { progress.value == 1f && !progress.isRunning }.first { it }
            open(albumId)
            val start = withFrameNanos { it }
            var frames = 0
            while (true) {
                // The album page's own Back handler registers after the player's and would take Back from it (PF-7): re-create the
                // player's, once the page has composed, so a Back during the wait is the player's gesture and cancels this request.
                if (++frames == 2) openings++
                val page = stage.page?.takeIf { it.albumId == albumId }
                if (page != null && page.scrolled()) page.scrollToTop()
                else if (stage.inPlaceFor(albumId) != null) break
                if (withFrameNanos { it } - start >= 500_000_000L) break
            }
            pendingAlbum = null
            chooseEndpoints()
            expanded = false
            scope.launch { progress.animateTo(0f, tween(350, easing = CubicBezierEasing(.2f, 0f, 0f, 1f))) }
        }
        pendingAlbum = job
        job.invokeOnCompletion { if (pendingAlbum === job) pendingAlbum = null }
    }
    // A restored expanded player survives the controller connecting (controller null). Once connected, losing the item
    // collapses at once; a session that connects without one gets a short grace for its queue restore, then collapses too.
    var hadItem by remember { mutableStateOf(false) }
    LaunchedEffect(controller, hasItem) {
        if (hasItem) { hadItem = true; return@LaunchedEffect }
        if (controller == null) return@LaunchedEffect
        if (!hadItem) kotlinx.coroutines.delay(EmptyQueueGraceMs)
        if (expanded || progress.value > 0f) { cancelPendingAlbum(); expanded = false; progress.snapTo(0f) }
        hadItem = false
    }
    // PF-7: the player covers whatever screen is underneath, so its Back handler must win over theirs (a
    // filtered Artists list, Licences, ...). Handlers added later take precedence, so the handler is re-created whenever the player
    // opens (not when it closes, which must not cut the closing handler's own animation): it is then the newest one.
    LaunchedEffect(expanded) { if (expanded) openings++ }
    key(openings) {
        PredictiveBackHandler(enabled = expanded && !queueOpen) { events ->
            cancelPendingAlbum() // the gesture owns the player now
            try {
                events.collect { event ->
                    backEdge = event.swipeEdge
                    // The back preview scales the page (v0.1.5).
                    back.snapTo(event.progress)
                }
                expand(false)
                back.animateTo(0f, tween(350))
            } catch (cancelled: CancellationException) {
                scope.launch { back.animateTo(0f, tween(200, easing = CubicBezierEasing(0f, 0f, 0f, 1f))) }
                throw cancelled
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val systemBottom = io.github.segno_app.android.ui.common.navBarBottom()
        // The measured dock slides away and the player starts at the measured mini row.
        var classicDockHeight by remember { mutableStateOf(80.dp + systemBottom) }
        // Keyed on the height and on the rail: after a rotation, or a switch between the rail and the dock, the old
        // row is stale until the mini row is measured again.
        var classicMiniY by remember(maxHeight, rail != null) { mutableStateOf<androidx.compose.ui.unit.Dp?>(null) }
        // Now Playing opens from and closes onto the measured mini row's own edges and its cover: the dock is centred on wide
        // windows (wide-layouts §6), and on phone portrait a folded dock's tab chip pushes the row inward. Measured whenever the
        // row moves, also while the player is open (a rotation or a fold moves it).
        var classicMiniSpan by remember(maxWidth, maxHeight) { mutableStateOf<ClosedFloatingPointRange<Float>?>(null) }
        val shape = io.github.segno_app.android.ui.common.windowShape(maxWidth, maxHeight)
        // Wide-layouts §7: with the rail Now Playing opens from and closes onto the rail's cover; nothing else here moves.
        val wide = shape != io.github.segno_app.android.ui.common.WindowShape.PhonePortrait
        // The queue sheet opens full height in landscape.
        val landscape = shape == io.github.segno_app.android.ui.common.WindowShape.PhoneLandscape || shape == io.github.segno_app.android.ui.common.WindowShape.TabletLandscape
        val upNextScroll = remember { UpNextScroll() }
        val playerHeight = maxHeight
        // Until it is measured: the mini row is the dock's top row, so the dock's own top.
        val miniTop = classicMiniY ?: (maxHeight - classicDockHeight)
        val playerScroll = androidx.compose.foundation.rememberScrollState()
        LaunchedEffect(visible) { if (!visible) playerScroll.scrollTo(0) }
        val miniTopPx = with(density) { miniTop.toPx() }
        // The player reads each event before its children (Initial pass) and decides ownership as the touch slop is
        // crossed. A mostly-vertical drag is consumed there, so the sleeve pager never sees it, even when a fast swipe's
        // first move already exceeds its slop sideways. Clearly horizontal drags, and
        // vertical ones an overflowing details scroll can still take, are left to the children; a child that claimed
        // an event first (its consumption shows on that event after the pass) keeps the drag.
        //
        // MP-1: a clearly horizontal drag on the collapsed mini player (outside the edge margins) is the track swipe. The
        // content follows the finger (MiniSwipe) and release past 56 dp skips: toward the start edge is next, as the sleeve
        // pager pages (right-to-left in LTR, mirrored in RTL). A new swipe may start while the last one settles (see MiniSwipe.begin).
        val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        // The rail's cover, exactly where the rail lays it out (the morph's origin, wide-layouts §7).
        val railCover = rail?.cover(maxWidth, rtl, density)
        fun settleMini(commit: Boolean, dx: Float) {
            val toNext = swipesToNext(dx, rtl)
            val pin = miniSwipe.pin()
            miniSwipe.letGo()
            scope.launch {
                miniSwipe.settle(commit, dx, rtl, reduceMotion = false, /* PF-1: always the normal motion; the parameter stays as MiniSwipeTest's jump seam */
                    stillCurrent = { controllerNow?.let { c -> pin.stillCurrent(c.currentMediaItemIndex, c::occurrenceAt, toNext) } == true },
                    seek = { if (toNext) controllerNow?.seekToNextMediaItem() else controllerNow?.seekToPreviousMediaItem() },
                    reached = { controllerNow?.currentMediaItemIndex == it })
            }
        }
        // Read per gesture, not as a key: a close then never restarts the input on its first frame.
        val expandedNow by rememberUpdatedState(expanded)
        val gesture = Modifier.pointerInput(miniTopPx, rtl) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                // Read at the touch, not before it: awaitEachGesture's block starts right after the last gesture ended.
                val expanded = expandedNow
                // As with detectDragGestures' drag start: the edge margins are judged where the slop is crossed.
                fun skipAllowed(x: Float) = x >= 24.dp.toPx() && x <= size.width - 24.dp.toPx()
                val slop = viewConfiguration.touchSlop
                var dx = 0f; var dy = 0f; var direction = 0
                var ended = false
                try {
                var previous: androidx.compose.ui.input.pointer.PointerInputChange? = null
                while (true) {
                    val event = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (!change.pressed) { ended = true; break }
                    if (direction == 0 && (previous?.isConsumed == true || change.isConsumed)) break
                    previous = change
                    val delta = change.positionChange()
                    dx += delta.x; dy += delta.y
                    if (direction == 0) {
                        val ax = kotlin.math.abs(dx); val ay = kotlin.math.abs(dy)
                        if (maxOf(ax, ay) <= slop) continue
                        direction = when {
                            ay > ax * 1.25f -> when {
                                // The details scroll keeps a drag it can still scroll (large fonts).
                                expanded && dy > 0 && playerScroll.canScrollBackward -> -1
                                expanded && dy < 0 && playerScroll.canScrollForward -> -1
                                // Landscape: so does the Up Next list (at its end, a swipe up opens the queue sheet).
                                expanded && upNextScroll.takes(down.position, dy) -> -1
                                else -> 1
                            }
                            ax > ay * 1.25f -> if (!expanded && controllerNow != null && skipAllowed(change.position.x)) 2 else -1
                            maxOf(ax, ay) > slop * 3 -> -1
                            else -> 0
                        }
                        if (direction < 0) break
                        if (direction == 1) { cancelPendingAlbum(); chooseEndpoints() }
                        if (direction == 2) controllerNow?.let {
                            val current = it.currentMediaItemIndex; val next = it.nextMediaItemIndex; val previous = it.previousMediaItemIndex
                            miniSwipe.begin(current, next, previous, it.occurrenceAt(current), it.occurrenceAt(next), it.occurrenceAt(previous))
                        }
                    }
                    // Once the drag is ours it is consumed in both directions, as v0.1.5's detectDragGestures did: the sleeve
                    // pager then gives up and a mostly-vertical swipe (up: queue, down: close) can never also page or seek.
                    if (direction == 1) {
                        change.consume()
                        if (!expanded || dy > 0) scope.launch { progress.snapTo(((if (expanded) 1f else 0f) - dy / miniTopPx).coerceIn(0f, 1f)) }
                    } else if (direction == 2) { change.consume(); miniSwipe.drag(dx, rtl) }
                }
                if (direction == 1) {
                    if (!ended) scope.launch { progress.animateTo(if (expanded) 1f else 0f, spring(1f, 500f)) }
                    else if (expanded && dy < -48.dp.toPx()) queueOpen = true
                    else {
                        val velocity = dy / ((android.os.SystemClock.uptimeMillis() - down.uptimeMillis).coerceAtLeast(1) / 1000f)
                        expand(if (expanded) progress.value > .65f && velocity < 1000.dp.toPx()
                            else progress.value > .35f || velocity < -1000.dp.toPx(), fromGesture = true)
                    }
                } else if (direction == 2) {
                    val commit = ended && kotlin.math.abs(dx) > 56.dp.toPx()
                    settleMini(commit, dx)
                }
                } finally {
                    // The gesture's coroutine ended without a release (the modifier restarted): never leave a swipe held.
                    if (miniSwipe.holding) settleMini(false, dx)
                }
            }
        }
        val dockSlide = remember(density, rail, rtl) {
            if (rail != null) Modifier.railSlide(rtl) { progress.value }
            else Modifier.onSizeChanged { classicDockHeight = with(density) { it.height.toDp() } }
                .graphicsLayer { translationY = classicDockHeight.toPx() * (progress.value * 2).coerceAtMost(1f) }
        }
        val miniSlot: @Composable () -> Unit = {
            if (hasItem && controller != null) {
                val miniPlayer = @Composable {
                    io.github.segno_app.android.ui.theme.AccentTheme(accent) {
                        // The rail's cover and pause have no swipe and no drag to open (wide-layouts §7).
                        if (rail != null) RailPlayer(controller, revision, fetcher, accent, rail.pause, onOpen = { expand(true) }, onQueue = { cancelPendingAlbum(); queueOpen = true })
                        else MiniPlayer(controller, revision, fetcher, accent, onOpen = { expand(true) }, onQueue = { cancelPendingAlbum(); queueOpen = true }, swipe = miniSwipe)
                    }
                }
                // Keep the gesture owner composed until release, including past 20% expansion.
                if (rail != null) miniPlayer() else Box(Modifier.onGloballyPositioned {
                    if (progress.value == 0f) classicMiniY = with(density) { it.positionInRoot().y.toDp() }
                    it.boundsInRoot().let { bounds -> classicMiniSpan = bounds.left..bounds.right }
                }
                    .then(gesture).graphicsLayer { alpha = (1f - progress.value * 5).coerceIn(0f, 1f) }) {
                    if (miniGone) Spacer(Modifier.fillMaxWidth().height(MiniRowHeight)) else miniPlayer()
                }
            }
        }
        // The player covers the dock too, which slides away beneath it. Hidden while any of the player shows, not only once
        // it is expanded: a close then changes nothing here on its first frame (no close stall).
        // The rail is read after the page (wide-layouts §7), though it sits at the start.
        // The whole subtree leaves TalkBack (hideFromAccessibility alone hides only the Box, Accessibility.kt).
        val covered = visible
        Box(Modifier.fillMaxSize().semantics { if (rail != null) isTraversalGroup = true }.hiddenWhen(covered)) {
            CompositionLocalProvider(LocalAlbumStage provides stage,
                LocalPageTextAlpha provides { if (inPlace != null) 1f - (progress.value / .3f).coerceIn(0f, 1f) else 1f }) { content() }
        }
        Box(Modifier.fillMaxSize().semantics { if (rail != null) { isTraversalGroup = true; traversalIndex = 1f } }.hiddenWhen(covered)) {
            dockLayer(miniSlot, dockSlide)
        }
        val openPlaylist = io.github.segno_app.android.ui.library.LocalOpenPlaylist.current
        val openAlbum = io.github.segno_app.android.ui.library.LocalOpenAlbum.current
        val openTrackArtist = io.github.segno_app.android.ui.library.LocalOpenTrackArtist.current
        val openArtist = io.github.segno_app.android.ui.library.LocalOpenArtist.current
        val trackArtists = io.github.segno_app.android.ui.library.LocalTrackCredit.current
        if (hasItem && controller != null && visible) {
            Box(Modifier.zIndex(1f).fillMaxWidth().height(playerHeight)
                .graphicsLayer {
                    scaleX = 1f - .1f * back.value; scaleY = scaleX
                    // NPS-6b: the normal open and close cross-fade with the mini player over their first 20 % (its alpha is 1 - 5 p),
                    // so the card's last frames over the mini row never hide its title and controls and leave only the cover tile.
                    // In place the card is the whole window from the start and the page underneath fades instead.
                    alpha = if (inPlace != null) 1f else (progress.value / .2f).coerceIn(0f, 1f)
                    translationX = with(density) { 8.dp.toPx() } * back.value * if (backEdge == 0) 1 else -1
                }.drawWithContent {
                    // NPS-5 in place: the window is the container from the start; the page underneath fades out instead.
                    val amount = if (inPlace != null) 1f else progress.value
                    val span = classicMiniSpan
                    // The container grows from the mini row, or on phone landscape from the rail's cover (wide-layouts §7).
                    val from = railCover ?: Rect(span?.start ?: 8.dp.toPx(), miniTopPx, span?.endInclusive ?: (size.width - 8.dp.toPx()), miniTopPx + MiniRowHeight.toPx())
                    val left = from.left * (1 - amount)
                    val right = from.right * (1 - amount) + size.width * amount
                    val top = from.top * (1 - amount)
                    val bottom = from.bottom * (1 - amount) + size.height * amount
                    val radius = ((if (railCover != null) 8 else 24) * (1 - amount) + 28 * back.value).dp.toPx()
                    val path = Path().apply { addRoundRect(RoundRect(left, top, right, bottom, CornerRadius(radius))) }
                    val contentScope = this
                    clipPath(path) {
                        val fade = (progress.value / .3f).coerceIn(0f, 1f)
                        if (inPlace != null && fade < 1f && wide) {
                            // Wide: the album page hides its framed cover while Now Playing's opaque one moves over it, so the
                            // whole page fades.
                            drawRect(accent.page, alpha = fade)
                            drawPageBackdrop(accent, fade, fade)
                        } else if (inPlace != null && fade < 1f) {
                            // The album's text and rows fade out over p 0–0.3. Not under the sleeve: Now Playing's identical
                            // sleeve crossfades with the page's there (a backdrop between them would dip the picture).
                            val cover = androidx.compose.ui.geometry.lerp(inPlace.sleeve, inPlace.coverEnd.takeIf { it != Rect.Zero } ?: inPlace.sleeve, progress.value)
                            clipRect(cover.left, cover.top, cover.right, cover.bottom, androidx.compose.ui.graphics.ClipOp.Difference) {
                                drawRect(accent.page, alpha = fade)
                                drawPageBackdrop(accent, fade, fade)
                            }
                        } else if (inPlace != null) {
                            drawRect(accent.page); drawPageBackdrop(accent)
                        } else {
                            // One Voice: the container starts in the dock's own surface colour.
                            drawRect(io.github.segno_app.android.ui.theme.srgbLerp(accent.tinted(dockTint), accent.page, (amount / .6f).coerceAtMost(1f)))
                            drawPageBackdrop(accent, (amount / .6f).coerceAtMost(1f), amount)
                        }
                        contentScope.drawContent()
                    }
                }) {
                // Now Playing covers the rail (it slides out): its sides are the system's, never the rail's (wide-layouts §7).
                CompositionLocalProvider(io.github.segno_app.android.ui.common.LocalRail provides false) {
                io.github.segno_app.android.ui.theme.AccentTheme(accent) { NowPlaying(controller, revision, fetcher, accent, { progress.value }, miniTop, gesture, scroll = playerScroll,
                    onCollapse = { expand(false) }, onQueue = { cancelPendingAlbum(); queueOpen = true },
                    bottomPadding = systemBottom, inPlace = inPlace, upNextScroll = upNextScroll,
                    miniSpan = classicMiniSpan, railCover = railCover,
                    onArtist = { albumId, songId -> collapseThen { openTrackArtist(albumId, songId) } },
                    onArtistId = { id -> collapseThen { openArtist(id) } }, artistsOf = trackArtists,
                    onAlbum = { albumId -> collapseToAlbum(albumId, openAlbum) }) }
                }
            }
        }
        if (controller != null && queueOpen) Box(Modifier.zIndex(3f)) { CompositionLocalProvider(io.github.segno_app.android.ui.library.LocalOpenPlaylist provides { id ->
            expand(false); openPlaylist(id)
        }, io.github.segno_app.android.ui.library.LocalOpenAlbum provides { id -> expand(false); openAlbum(id) }) { io.github.segno_app.android.ui.theme.AccentTheme(accent) { QueueSheet(controller, revision, fetcher, accent, fullHeight = landscape) { queueOpen = false } } } }
    }
}

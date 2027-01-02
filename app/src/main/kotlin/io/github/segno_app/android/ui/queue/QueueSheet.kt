package io.github.segno_app.android.ui.queue

import androidx.compose.foundation.background
import io.github.segno_app.core.segno.CoverClass
import androidx.compose.foundation.clickable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import kotlinx.coroutines.CoroutineScope
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import io.github.segno_app.android.ui.common.NoticeAction
import io.github.segno_app.android.ui.common.replaceNotice
import io.github.segno_app.android.ui.common.showNotice
import io.github.segno_app.android.ui.common.decorative
import io.github.segno_app.android.ui.common.itemLabel
import io.github.segno_app.android.ui.common.spokenText
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.zIndex
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.media3.session.MediaController
import io.github.segno_app.android.artwork.*
import io.github.segno_app.android.ui.theme.AccentState
import io.github.segno_app.core.library.TrackListPresentation
import io.github.segno_app.android.playback.readReplayGain
import io.github.segno_app.core.playback.QueueEntry
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import java.util.UUID

import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalDensity
import io.github.segno_app.core.library.QueueReorder
import kotlin.math.abs
import io.github.segno_app.android.ui.common.CapsText
import io.github.segno_app.android.ui.theme.Caution
import io.github.segno_app.android.ui.common.ArtFrame
import io.github.segno_app.android.ui.common.SheetSurface
import io.github.segno_app.android.ui.player.playbackTime
import io.github.segno_app.android.ui.common.framedArt
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.res.pluralStringResource
import io.github.segno_app.android.R
import io.github.segno_app.android.ui.theme.SegnoType
import io.github.segno_app.android.ui.theme.Danger
import io.github.segno_app.android.ui.theme.Ink

/** QU-6: every way out of the sheet (back, scrim, TalkBack, header drag) ends here; [action] runs at most once. */
internal class DismissOnce(private val action: () -> Unit) {
    private var done = false
    operator fun invoke() { if (!done) { done = true; action() } }
}

internal const val DismissDistanceDp = 56f
internal const val DismissFlingDpPerSecond = 125f

/** QU-8b: [velocity] is positive downward, in px/s. A fling decides by its direction; a slower release by the travel. */
internal fun shouldDismissQueueSheet(offset: Float, velocity: Float, density: Float) = when {
    velocity > DismissFlingDpPerSecond * density -> true
    velocity < -DismissFlingDpPerSecond * density -> false
    else -> offset > DismissDistanceDp * density
}

/**
 * QU-6: the queue sheet is hidden only by dragging its handle or its "Queue" header. [offset] is the sheet's downward
 * translation; a release past [DismissDistanceDp], or a downward fling faster than [DismissFlingDpPerSecond] (Material's
 * ModalBottomSheet norms, QU-8b), slides it off and dismisses it, any other release springs it back. An upward fling never dismisses. A gesture is accepted or ignored as a whole at its start: one that begins while
 * the sheet animates stays ignored until it ends, even after the animation has finished.
 */
internal class HeaderDismissDrag(private val scope: CoroutineScope, private val screenHeight: () -> Float, private val density: Float) {
    var offset by mutableFloatStateOf(0f); private set
    private var animating = false
    private var accepted = false
    val progress get() = (offset / screenHeight()).coerceIn(0f, 1f)

    fun begin() { accepted = !animating }

    fun drag(delta: Float) { if (accepted && !animating) offset = (offset + delta).coerceAtLeast(0f) }

    fun release(velocity: Float, dismiss: () -> Unit) {
        if (!accepted || animating) { accepted = false; return }
        accepted = false
        animating = true
        scope.launch {
            val hide = shouldDismissQueueSheet(offset, velocity, density)
            val from = offset
            try {
                animate(from, if (hide) screenHeight() else 0f, velocity.coerceAtLeast(0f), spring(stiffness = Spring.StiffnessMediumLow)) { v, _ -> offset = v }
            } finally { animating = false }
            if (hide) dismiss()
        }
    }
}

@Composable
internal fun Modifier.headerDismissDrag(drag: HeaderDismissDrag, dismiss: () -> Unit): Modifier {
    val latestDismiss by rememberUpdatedState(dismiss)
    // Acceptance is decided when the finger goes down (draggable only starts after touch slop, possibly after the animation).
    return pointerInput(drag) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            drag.begin()
            do { val event = awaitPointerEvent(PointerEventPass.Initial) } while (event.changes.any { it.pressed })
        }
    }.draggable(rememberDraggableState { drag.drag(it) }, Orientation.Vertical, onDragStopped = { drag.release(it) { latestDismiss() } })
}

/** PF-7: an album move waiting to be revealed: the header's entry, the queue before and the queue the move should produce. */
internal class PendingReveal(val id: UUID, val original: List<UUID>, val expected: List<UUID>)
internal enum class RevealOutcome { WAITING, LANDED, SUPERSEDED }
internal const val RevealTimeoutMs = 2_000L

/** Still the order before the move: waiting. The expected order: landed. Anything else: another change got in first. */
internal fun revealOutcome(current: List<UUID>, move: PendingReveal) = when (current) {
    move.expected -> RevealOutcome.LANDED
    move.original -> RevealOutcome.WAITING
    else -> RevealOutcome.SUPERSEDED
}

/** True when an item at [offset] with [size] is not fully inside the viewport [start]..[end]. */
internal fun partlyOutside(offset: Int, size: Int, start: Int, end: Int) = offset < start || offset + size > end

/** The share of a row of [size] at [offset] inside the viewport [start]..[end]. */
internal fun visibleShare(offset: Int, size: Int, start: Int, end: Int): Float =
    if (size <= 0) 0f else ((minOf(offset + size, end) - maxOf(offset, start)).coerceAtLeast(0) / size.toFloat())

/**
 * Mac queue-display spec §2.5: the scroll target is the album block, not the row: an album of up to 16 tracks shows from
 * its header (aligned to the bottom when it goes down and fits, else to the top); a longer one keeps about 5 rows below the
 * current track. A standalone row is its own block.
 */
internal suspend fun revealCurrent(list: androidx.compose.foundation.lazy.LazyListState, cells: List<QueueCell>, entries: List<QueueEntry>,
    current: Int, animate: Boolean) {
    val id = entries.getOrNull(current)?.id ?: return
    val row = cells.indexOfFirst { it.key == id.toString() }.takeIf { it >= 0 } ?: return
    val group = TrackListPresentation.queueGroups(entries).firstOrNull { g -> g.entries.any { it.id == id } }
    val header = group?.takeIf { !it.isStandalone }?.let { g -> cells.indexOfFirst { it.key == "header-${g.id}" } }?.takeIf { it >= 0 }
    val info = list.layoutInfo
    val rowPx = info.visibleItemsInfo.firstOrNull()?.size ?: 1
    val viewport = info.viewportEndOffset - info.viewportStartOffset
    val target = when {
        header == null -> row
        group.entries.size <= 16 -> header
        // A long album: the current track with about 5 rows of context below it.
        else -> maxOf(header, row - maxOf(0, viewport / rowPx - 6))
    }
    if (animate) list.animateScrollToItem(target) else list.scrollToItem(target)
}

internal enum class RevealResult { SCROLLED, NOT_NEEDED, SUPERSEDED, TIMED_OUT }

/** The cell key of the header (or standalone track) of the group that contains [id] in [entries]; merged runs of one album share one. */
internal fun revealCellKey(entries: List<QueueEntry>, id: UUID): String? =
    TrackListPresentation.queueGroups(entries).firstOrNull { group -> group.entries.any { it.id == id } }
        ?.let { group -> if (group.isStandalone) group.id.toString() else "header-${group.id}" }

/**
 * PF-7: reveals a moved album once the move has landed and the list has laid out the new order. Supersession (the queue became
 * some other order) is watched through the layout wait, the scroll decision and the scroll itself, which is cancelled when it
 * happens; a move that never lands times out after [timeoutMs]. Everything it reads is snapshot state, so a test can drive it.
 */
internal suspend fun revealMovedAlbum(move: PendingReveal, ids: () -> List<UUID>, layoutReady: () -> Boolean, headerIndex: () -> Int,
    needsScroll: (Int) -> Boolean, scrollTo: suspend (Int) -> Unit, timeoutMs: Long = RevealTimeoutMs): RevealResult {
    withTimeoutOrNull(timeoutMs) {
        snapshotFlow { val outcome = revealOutcome(ids(), move); outcome == RevealOutcome.SUPERSEDED || outcome == RevealOutcome.LANDED && layoutReady() }
            .first { it }
    } ?: return RevealResult.TIMED_OUT
    // The state at the moment of the decision; superseded wins over a layout that happens to match a newer order.
    if (revealOutcome(ids(), move) == RevealOutcome.SUPERSEDED) return RevealResult.SUPERSEDED
    val index = headerIndex()
    if (index < 0 || !needsScroll(index)) return RevealResult.NOT_NEEDED
    return coroutineScope {
        val scroll = launch { scrollTo(index) }
        val watcher = launch { snapshotFlow { revealOutcome(ids(), move) != RevealOutcome.LANDED }.first { it }; scroll.cancel() }
        scroll.join()
        watcher.cancel()
        if (scroll.isCancelled) RevealResult.SUPERSEDED else RevealResult.SCROLLED
    }
}

/**
 * §2.4: the current row's glyph: the speaker here (accent), or the other device's kind glyph (never accent); the second
 * value says whether it wears the accent.
 */
@Composable
internal fun currentRowGlyph(controller: MediaController): Pair<androidx.compose.ui.graphics.vector.ImageVector, Boolean> {
    val liveShown = io.github.segno_app.android.ui.player.rememberLiveShown()
    val glyph = when {
        liveShown.elsewhere != null -> io.github.segno_app.android.ui.player.deviceIcon(liveShown.elsewhereDevice?.kind)
        controller.isPlaying -> Icons.Default.VolumeUp
        else -> Icons.Default.VolumeMute
    }
    return glyph to (liveShown.elsewhere == null)
}

/** The controller's queue [items] as [QueueEntry]s (the queue sheet's and Now Playing's Up Next list's one reading of them). */
internal fun queueEntries(items: List<androidx.media3.common.MediaItem>): List<QueueEntry> = items.mapIndexed { index, item ->
    val m = item.mediaMetadata
    QueueEntry(item.mediaId.removePrefix("song/"), id = m.extras?.getString("queueEntryId")?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            ?: UUID.nameUUIDFromBytes("$index:${item.mediaId}".toByteArray()),
        albumId = m.extras?.getString("albumId"), album = m.albumTitle?.toString().orEmpty(), title = m.title?.toString().orEmpty(),
        artist = m.artist?.toString().orEmpty(), trackNumber = m.trackNumber, discNumber = m.discNumber,
        discSubtitle = m.extras?.getString("discSubtitle"),
        formatName = m.extras?.getString("formatName"), bitRate = m.extras?.takeIf { it.containsKey("bitRate") }?.getInt("bitRate"),
        sizeBytes = m.extras?.takeIf { it.containsKey("sizeBytes") }?.getLong("sizeBytes"),
        year = m.releaseYear, albumArtist = m.albumArtist?.toString(), coverArtId = m.extras?.getString("coverArtId"), durationMs = m.durationMs ?: 0,
        // RG-1: "Keep queue offline" stores these entries' metadata, gain included.
        replayGain = m.extras?.readReplayGain())
}

internal data class QueueCell(val key: String, val entry: QueueEntry, val group: TrackListPresentation.QueueGroup? = null,
    /** A disc header of an album block ([entry] its first track, [discTracks] the disc's tracks); null for every other cell. */
    val disc: Int? = null, val discTracks: List<QueueEntry> = emptyList(),
    /** A track row that is its own block (no album header above it). */
    val standalone: Boolean = false)

/**
 * Mac queue-display spec §2.2: an album block shows disc headers only when it spans more than one disc number, or a track
 * has a disc subtitle (Segno's `disc`/`discSubtitle`; a missing number or 0 is disc 1).
 */
internal fun showsDiscs(tracks: List<QueueEntry>): Boolean =
    tracks.map(::discOf).distinct().size > 1 || tracks.any { !it.discSubtitle.isNullOrBlank() }

/** The entry's disc for the disc headers: a missing number or 0 is disc 1. */
private fun discOf(entry: QueueEntry): Int = (entry.discNumber ?: 1).coerceAtLeast(1)

internal fun queueCells(entries: List<QueueEntry>, expanded: Set<UUID> = emptySet()): List<QueueCell> = buildList {
    TrackListPresentation.queueGroups(entries).forEach { group ->
        if (!group.isStandalone) add(QueueCell("header-${group.id}", group.entries.first(), group))
        val discs = !group.isStandalone && showsDiscs(group.entries)
        if (group.isStandalone || group.entries.any { it.id in expanded }) {
            var disc: Int? = null
            group.entries.forEach { e ->
                val d = discOf(e)
                if (discs && d != disc) {
                    disc = d
                    add(QueueCell("disc-${group.id}-${e.id}", e, disc = d, discTracks = group.entries.dropWhile { it.id != e.id }.takeWhile { discOf(it) == d }))
                }
                // With disc headers the rows carry the plain track number (the header names the disc).
                add(QueueCell(e.id.toString(), e, standalone = group.isStandalone))
            }
        }
    }
}

/** QU-7: a held album leaves the list as it is (no slot, no fold); only a single-track drag previews its new place. */
internal fun queueDragCells(drag: QueueReorder, expanded: Set<UUID>): List<QueueCell> =
    queueCells(if (drag.album) drag.original else drag.preview, expanded)

/** [fullHeight]: landscape Now Playing's layout is active: the sheet reaches the status bar instead of leaving 80 dp. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueSheet(controller: MediaController, revision: Int, fetcher: CoverArtFetcher, accent: AccentState, fullHeight: Boolean = false,
    onDismissRequest: () -> Unit) {
    val latestDismissRequest by rememberUpdatedState(onDismissRequest)
    val onDismiss = remember { DismissOnce { latestDismissRequest() } }
    var saving by remember { mutableStateOf<List<String>?>(null) }
    var savedId by remember { mutableStateOf<String?>(null) }
    val openPlaylist = io.github.segno_app.android.ui.library.LocalOpenPlaylist.current
    saving?.let { ids -> io.github.segno_app.android.ui.library.SavePlaylistDialog(ids, { saving = null }, { id -> saving = null; savedId = id }, liveQueue = true) }
    // "Load for offline": a one-shot read-ahead of the
    // whole queue, its progress from the shared download state.
    val app = androidx.compose.ui.platform.LocalContext.current.applicationContext as io.github.segno_app.android.SegnoApp
    val library by app.offlineLibrary.collectAsState()
    val downloads by (library?.downloads ?: remember { kotlinx.coroutines.flow.MutableStateFlow(io.github.segno_app.core.cache.DownloadState()) }).collectAsState()
    val askNotifications = io.github.segno_app.android.ui.common.rememberNotificationPermissionAsk()
    val items = remember(controller, revision) { List(controller.mediaItemCount, controller::getMediaItemAt) }
    val entries = remember(items) { queueEntries(items) }
    val latestEntries by rememberUpdatedState(entries)
    val current = controller.currentMediaItemIndex.coerceAtLeast(0)
    val list = rememberLazyListState()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    var drag by remember { mutableStateOf<QueueReorder?>(null) }
    var fingerY by remember { mutableFloatStateOf(0f) }
    var grabY by remember { mutableFloatStateOf(0f) }
    var listBounds by remember { mutableStateOf(Rect.Zero) }
    val bounds = remember { mutableStateMapOf<String, Rect>() }
    // Seed once per sheet opening; playback changes must not override manual toggles.
    // Mac queue-display spec §2.2: every album block shows its tracks; only the user's collapse hides them (new albums open).
    var collapsed by remember { mutableStateOf(emptySet<UUID>()) }
    val expanded = remember(entries, collapsed) { entries.mapTo(HashSet()) { it.id } - collapsed }
    val expandedNow by rememberUpdatedState(expanded) // for the drag, whose remembered state and gesture outlive a collapse
    val (glyph, glyphAccent) = currentRowGlyph(controller)
    val originalCells = remember(entries, expanded) { queueCells(entries, expanded) }
    val displayCells = remember(entries, drag, expanded) { drag?.let { queueDragCells(it, expanded) } ?: originalCells }
    val latestCells by rememberUpdatedState(displayCells)
    val latestOriginalCells by rememberUpdatedState(originalCells)
    // QU-7: a held album's target is the album boundary nearest to the finger, recomputed as the finger or the list moves.
    // Queue and cells both come from the drag's own snapshot; the picker rejects a layout that doesn't match them.
    val albumCells by remember { derivedStateOf { drag?.takeIf { it.album }?.let { queueDragCells(it, expandedNow) } } }
    val albumDrop by remember { derivedStateOf {
        val d = drag?.takeIf { it.album }; val cells = albumCells
        if (d == null || cells == null) null else pickAlbumDrop(d.original, cells,
            list.layoutInfo.visibleItemsInfo.map { CellSpan(it.index, it.key, it.offset, it.offset + it.size) }, list.layoutInfo.viewportSize.height, fingerY - listBounds.top)
    } }
    // Another controller replaced, removed or reordered entries during a drag: the held indices are stale, drop the drag.
    LaunchedEffect(entries) { drag?.let { d -> if (d.original.map { it.id } != entries.map { it.id }) drag = null } }
    val albumBlock by remember { derivedStateOf { albumDrop?.block } } // rows recompose only when the block changes
    // QU-5: first visible cell at pickup. A cancelled drag puts the viewport back on it: the anchor pin of a
    // single-track drag may have moved the viewport onto the first non-held cell.
    val pickup = remember { arrayOfNulls<Pair<Any, Int>>(1) }
    // Once per opening, after the viewport exists. Playback updates never re-snap browsing.
    LaunchedEffect(Unit) {
        val height = snapshotFlow { list.layoutInfo.viewportSize.height }.first { it > 0 }
        if (entries.isNotEmpty()) {
            val id = entries[current.coerceAtMost(entries.lastIndex)].id
            val cell = originalCells.indexOfFirst { it.key == id.toString() }
            // On the main thread even if this effect resumed elsewhere (a no-op in the app; under the compose test rule's
            // unconfined dispatcher it resumed on a worker and measured off main).
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) { list.scrollToItem(cell.coerceAtLeast(0), -height / 3) }
        }
    }
    // §2.5 on a track change: never when the previous current row was off screen (the user scrolled away), not when the new
    // row is already in view; else to the album block, animated.
    var shownCurrent by remember { mutableStateOf<UUID?>(null) }
    LaunchedEffect(entries.getOrNull(current)?.id) {
        val id = entries.getOrNull(current)?.id
        val previous = shownCurrent
        shownCurrent = id
        if (id == null || previous == null || previous == id || drag != null) return@LaunchedEffect
        val info = list.layoutInfo
        if (info.visibleItemsInfo.none { it.key == previous.toString() }) return@LaunchedEffect
        val row = info.visibleItemsInfo.firstOrNull { it.key == id.toString() }
        if (row != null && !partlyOutside(row.offset, row.size, info.viewportStartOffset, info.viewportEndOffset)) return@LaunchedEffect
        revealCurrent(list, latestCells, latestEntries, latestEntries.indexOfFirst { it.id == id }, animate = true)
    }
    LaunchedEffect(savedId) {
        savedId?.let { id ->
            if (snackbar.showNotice("Saved as playlist", NoticeAction.Open) == SnackbarResult.ActionPerformed) { onDismiss(); openPlaylist(id) }
            savedId = null
        }
    }
    // QU-9 (PF-6, PF-7): after an album move, scroll the queue so the moved album's header is fully visible. The pending reveal is
    // state keyed on the move: it ends when the move lands (the queue equals the expected order and the list has laid it out),
    // is superseded (the queue became some other order), or times out (rejected move). A later list change never scrolls.
    var pending by remember { mutableStateOf<PendingReveal?>(null) }
    fun commit(d: QueueReorder) {
        // Do not apply stale indices if another controller changed the queue during a gesture.
        if (latestEntries.map { it.id } != d.original.map { it.id } || d.destination == d.range.first) return
        if (d.album) {
            pending = PendingReveal(d.moving.first().id, d.original.map { it.id }, d.preview.map { it.id })
            controller.moveMediaItems(d.range.first, d.range.last + 1, d.destination)
        }
        else controller.moveMediaItem(d.range.first, d.destination)
    }
    LaunchedEffect(pending) {
        val move = pending ?: return@LaunchedEffect
        try {
            revealMovedAlbum(move, { latestEntries.map { it.id } },
                layoutReady = { list.layoutInfo.let { info -> info.visibleItemsInfo.isNotEmpty() && info.totalItemsCount == latestCells.size &&
                    info.visibleItemsInfo.all { latestCells.getOrNull(it.index)?.key == it.key } } },
                headerIndex = { revealCellKey(latestEntries, move.id)?.let { key -> latestCells.indexOfFirst { it.key == key } } ?: -1 },
                needsScroll = { index -> val info = list.layoutInfo; val shown = info.visibleItemsInfo.firstOrNull { it.index == index }
                    shown == null || partlyOutside(shown.offset, shown.size, info.viewportStartOffset, info.viewportEndOffset) },
                scrollTo = { list.animateScrollToItem(it) })
        } finally {
            if (pending === move) pending = null
        }
    }
    fun removeRange(range: IntRange, message: String) {
        if (range.isEmpty() || range.last >= controller.mediaItemCount) return
        val removed = range.map { controller.getMediaItemAt(it) }
        controller.removeMediaItems(range.first, range.last + 1)
        scope.launch {
            if (snackbar.replaceNotice(message, NoticeAction.Undo) == SnackbarResult.ActionPerformed) {
                controller.addMediaItems(range.first.coerceAtMost(controller.mediaItemCount), removed)
            }
        }
    }
    // As the Mac's QueueListCoordinator.newQueue: New queue empties the queue; under Segno Connect that is
    // §2.5 `new`, a new empty live queue, and the old one stays in the Queues list (SegnoPlayer.newQueue).
    fun newQueue(connectActive: Boolean) {
        if (!newQueueEnabled(items.size)) return
        // Under Connect its own command: clearing every row is a plain remove there.
        if (!newQueueOffersUndo(connectActive)) {
            controller.sendCustomCommand(androidx.media3.session.SessionCommand(io.github.segno_app.android.playback.NEW_QUEUE, android.os.Bundle.EMPTY), android.os.Bundle.EMPTY)
            return
        }
        val cleared = ClearedQueue(items, controller.currentMediaItemIndex.coerceAtLeast(0), controller.currentPosition, controller.playWhenReady)
        controller.clearMediaItems()
        scope.launch {
            if (snackbar.replaceNotice("Queue cleared", NoticeAction.Undo) == SnackbarResult.ActionPerformed) {
                cleared.restore(controller::setMediaItems, controller::play)
            }
        }
    }
    fun updateTarget() {
        val d = drag?.takeUnless { it.album } ?: return
        val movingIds = d.moving.map { it.id }.toSet()
        val candidate = latestCells.filter { it.entry.id !in movingIds }.mapNotNull { cell ->
            bounds[cell.key]?.takeIf { it.bottom > listBounds.top && it.top < listBounds.bottom }?.let { cell to it }
        }.minByOrNull { abs(it.second.center.y - fingerY) } ?: return
        val cell = candidate.first
        val at = d.remaining.indexOfFirst { it.id == cell.entry.id }
        val after = fingerY > candidate.second.center.y
        val target = at + if (after && cell.group == null) 1 else 0
        val next = d.at(target)
        if (next.destination == d.destination) return
        // QU-5: LazyColumn keeps its first visible *key* in place. When the held cell is (or passes) that key,
        // moving its slot dragged the viewport along, which re-targeted the slot again: a runaway scroll with
        // the finger outside the edge zones. Pin the first visible cell that is not held instead.
        val held = queueDragCells(d, expandedNow).filter { it.entry.id in movingIds }.map { it.key }.toSet()
        val anchor = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key !in held }
        drag = next
        if (anchor != null) {
            val index = queueDragCells(next, expandedNow).indexOfFirst { it.key == anchor.key }
            if (index >= 0) list.requestScrollToItem(index, -anchor.offset)
        }
    }
    // A stationary finger keeps scrolling: velocity is integrated on frames, not pointer deltas.
    LaunchedEffect(drag != null) {
        if (drag == null) return@LaunchedEffect
        var previous = withFrameNanos { it }
        while (drag != null) {
            val now = withFrameNanos { it }
            val dt = ((now - previous) / 1_000_000_000f).coerceAtMost(.05f)
            previous = now
            val edge = with(density) { 64.dp.toPx() }
            val velocity = when {
                fingerY < listBounds.top + edge -> -((listBounds.top + edge - fingerY) / edge).coerceIn(0f, 1f)
                fingerY > listBounds.bottom - edge -> ((fingerY - listBounds.bottom + edge) / edge).coerceIn(0f, 1f)
                else -> 0f
            }
            if (velocity != 0f && list.scrollBy(velocity * with(density) { 600.dp.toPx() } * dt) != 0f) updateTarget()
        }
    }
    var queueMenu by remember { mutableStateOf(false) }
    val offline = controller.sessionExtras.getBoolean("offline")
    val cachedSongs = controller.sessionExtras.getStringArrayList("cachedSongs").orEmpty().toSet()
    val queueSongs = remember(entries) { entries.map { it.songId }.distinct() }
    val queueOnPhone = queueSongs.count { it in cachedSongs }
    // PF-10c: "All 40 ready offline until Sat": the earliest keep-until of the queue's tracks (CA-3), only once everything is on the phone.
    val queueUntil = remember(queueSongs, queueOnPhone) { if (queueSongs.isNotEmpty() && queueOnPhone >= queueSongs.size) library?.status(null, queueSongs)?.let {
        if (it.untilSpaceRunsLow) "space runs low" else it.availableUntil?.let { wall -> io.github.segno_app.core.cache.DownloadLines.day(wall) } } else null }
    // The counts the lines show are the queue's entries, as in "40 songs" (a duplicate counts twice); the load itself takes distinct tracks.
    val entriesOnPhone = entries.count { it.songId in cachedSongs }
    // QU-6: the sheet's own gestures are off, so no touch or scroll on the body can ever move it in any phase. Only the
    // handle and the "Queue" header drive this offset: they drag the sheet down, and a far or fast release hides it.
    // The live height: a rotation (no recreation since wide layouts) changes it under the open sheet.
    val sheetDrag = remember { HeaderDismissDrag(scope, { view.height.toFloat().coerceAtLeast(1f) }, density.density) }
    ModalBottomSheet(onDismissRequest = { onDismiss() }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        sheetGesturesEnabled = false,
        scrimColor = Color.Black.copy(alpha = .32f * (1f - sheetDrag.progress)),
        containerColor = SheetSurface, contentColor = Ink.primary,
        // PF-6 (QU-8): the handle bar sits inside the one drag area below, together with the gap and the "Queue" header.
        dragHandle = null,
        // M3 only exposes the TalkBack dismiss action together with its drag gestures, which are off here.
        modifier = Modifier.statusBarsPadding().padding(top = if (fullHeight) 0.dp else 80.dp).testTag("queueSheet").semantics { dismiss { onDismiss(); true } }
            .graphicsLayer { translationY = sheetDrag.offset }) {
        // Keep the viewport fixed when an album run becomes a compact drag card.
        // Resizing the modal under the held pointer can cancel the drag or dismiss the sheet.
        Column(Modifier.fillMaxHeight()) {
            // The Queues list opens from Home's top bar; this sheet keeps the queue itself.
            Column(Modifier.fillMaxWidth().weight(1f)) {
                // PF-6 (QU-8), QU-8b: one drag area for dismissing: the whole header block, i.e. the handle bar, the gap under it, the
                // "Queue" header row (title, subtitle, options), the strip down to the list and the notices above the list.
                Column(Modifier.fillMaxWidth().headerDismissDrag(sheetDrag) { onDismiss() }.testTag("queueDragArea")) {
                Box(Modifier.fillMaxWidth()) {
                    Box(Modifier.fillMaxWidth().testTag("queueHandle").decorative(), Alignment.Center) { BottomSheetDefaults.DragHandle() }
                }
                Row(Modifier.fillMaxWidth().background(SheetSurface).padding(horizontal = 20.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Queue", style = SegnoType.appbar, modifier = Modifier.semantics { heading() })
                        val totalMs = entries.sumOf { it.durationMs }
                        val length = io.github.segno_app.core.library.CollectionLength.ofMs(totalMs).orEmpty()
                        // While the queue downloads its header says so, with a 3 dp bar under it.
                        val running = downloads.queue
                        val line = io.github.segno_app.core.cache.DownloadLines.queueHeader(queueSongs.size, queueOnPhone, downloads, entriesOnPhone)
                        // PF-10b: while the queue loads, the length makes room: "40 songs · Caching 26 of 40".
                        val count = pluralStringResource(R.plurals.songs, entries.size, entries.size)
                        Text(listOf(count, if (running != null) "" else length, line).filter { it.isNotEmpty() }.joinToString(" · "),
                            Modifier.testTag("queueHeaderLine").spokenText(itemLabel(count,
                                if (running != null) null else io.github.segno_app.core.library.CollectionLength.spokenMs(totalMs), line)), style = SegnoType.detail,
                            color = if (running != null) MaterialTheme.colorScheme.primary else Ink.secondary)
                        if (running != null) LinearProgressIndicator({ running.onPhone / running.total.coerceAtLeast(1).toFloat() },
                            Modifier.padding(top = 6.dp).fillMaxWidth().height(3.dp).testTag("queueDownloadBar"), color = accent.raw,
                            trackColor = Color.White.copy(alpha = .12f), drawStopIndicator = {}, gapSize = 0.dp)
                    }
                    Box {
                        IconButton(onClick = { queueMenu = true }, Modifier.testTag("queueOptions")) { Icon(Icons.Default.MoreVert, "Queue options") }
                        // The popover: Collapse/Expand all stay (fixed fact), then Save as playlist and
                        // Load for offline, then New queue (neutral; greyed out while the queue is empty).
                        val grouped = TrackListPresentation.queueGroups(entries).any { !it.isStandalone }
                        io.github.segno_app.android.ui.menu.SegnoPopover(queueMenu, { queueMenu = false }) {
                            io.github.segno_app.android.ui.menu.PopoverItem("Collapse all albums", Icons.Default.UnfoldLess, {
                                queueMenu = false
                                collapsed = entries.mapTo(HashSet()) { it.id }
                            }, Modifier.testTag("collapseAllQueue"), enabled = grouped)
                            io.github.segno_app.android.ui.menu.PopoverItem("Expand all albums", Icons.Default.UnfoldMore, {
                                queueMenu = false
                                collapsed = emptySet()
                            }, Modifier.testTag("expandAllQueue"), enabled = grouped)
                            io.github.segno_app.android.ui.menu.PopoverDivider()
                            // Only when the server offers `playlistEdit`.
                            if (io.github.segno_app.android.ui.menu.LocalMenuWrites.current.playlistEdit) io.github.segno_app.android.ui.menu.PopoverItem("Save as playlist", Icons.AutoMirrored.Filled.PlaylistAdd,
                                { queueMenu = false; saving = items.map { it.mediaId.removePrefix("song/") } }, enabled = items.isNotEmpty())
                            val entry = io.github.segno_app.core.cache.DownloadLines.queueEntry(entries.size, entriesOnPhone, downloads, queueUntil, queueSongs.size - queueOnPhone)
                            if (entry.running) io.github.segno_app.android.ui.menu.PopoverProgressItem(entry.label, Icons.Default.Download,
                                downloads.queue?.let { it.onPhone / it.total.coerceAtLeast(1).toFloat() }, entry.line, "Stop caching the queue",
                                { scope.launch { library?.stopQueueDownload() } }, Modifier.testTag("downloadQueue"))
                            else io.github.segno_app.android.ui.menu.PopoverItem(entry.label, Icons.Default.Download, {
                                queueMenu = false
                                val tracks = entries.map(io.github.segno_app.core.cache.KeptTrack::from)
                                askNotifications()
                                // PF-10c: once, how long the loaded tracks stay (the Heard once time).
                                val stays = app.cacheSettings.policy.value.heardOnce.let { if (it.hours == null) null else it.label }
                                val missing = queueSongs.size - queueOnPhone
                                scope.launch {
                                    library?.downloadQueue(tracks)
                                    snackbar.showNotice(io.github.segno_app.core.cache.DownloadLines.queueLoadMessage(missing, stays))
                                }
                            }, Modifier.testTag("downloadQueue"), enabled = entry.enabled && library != null && entries.isNotEmpty(),
                                line = entry.line.takeIf { entries.isNotEmpty() })
                            io.github.segno_app.android.ui.menu.PopoverDivider()
                            io.github.segno_app.android.ui.menu.PopoverItem("New queue", Icons.Default.Add, { queueMenu = false; newQueue(controller.sessionExtras.getBoolean(io.github.segno_app.android.playback.CONNECT_ACTIVE)) },
                                Modifier.testTag("newQueue"), enabled = newQueueEnabled(items.size))
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                // The playback service publishes the hint from the shared download state (QU-8b), like the Offline notice.
                if (controller.sessionExtras.getBoolean(io.github.segno_app.android.playback.QUEUE_WAITS_FOR_WIFI))
                    WaitingForWifiHint(controller.sessionExtras.getString("cacheProgress").orEmpty())
                if (offline) Text(entriesOnPhone.let { n -> "Offline · $n saved ${if (n == 1) "song" else "songs"} will play" }, Modifier.background(SheetSurface).padding(horizontal = 20.dp, vertical = 8.dp), style = SegnoType.detail)
                }
                if (entries.isEmpty()) Text("Queue is empty\nPlay an album or a song to start", Modifier.padding(24.dp))
                Box(Modifier.fillMaxWidth().weight(1f).background(SheetSurface).onGloballyPositioned { listBounds = it.boundsInRoot() }
                    .pointerInput(Unit) {
                        detectDragGesturesAfterLongPress(onDragStart = { point ->
                            val y = point.y + listBounds.top
                            val hit = latestCells.firstOrNull { it.disc == null && bounds[it.key]?.let { b -> y >= b.top && y < b.bottom } == true }
                            if (hit != null) {
                                val at = latestEntries.indexOfFirst { it.id == hit.entry.id }
                                if (at >= 0) {
                                    val range = at until at + (hit.group?.entries?.size ?: 1)
                                    drag = QueueReorder(latestEntries, range, hit.group != null)
                                    pickup[0] = list.layoutInfo.visibleItemsInfo.firstOrNull()?.let { it.key to it.offset }
                                    fingerY = y; grabY = y - (bounds[hit.key]?.top ?: y)
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                }
                            }
                        }, onDrag = { change, amount -> change.consume(); fingerY += amount.y; updateTarget() },
                            onDragEnd = { drag?.let { d -> commit(if (d.album) albumDrop?.let { d.atBoundary(it.boundary) } ?: d else d) }; drag = null },
                            onDragCancel = {
                                drag = null
                                pickup[0]?.let { (key, offset) ->
                                    val index = latestOriginalCells.indexOfFirst { it.key == key }
                                    if (index >= 0) list.requestScrollToItem(index, -offset)
                                }
                            })
                    }) {
                    LazyColumn(state = list, userScrollEnabled = drag == null, modifier = Modifier.testTag("queueList").fillMaxWidth(), contentPadding = PaddingValues(bottom = 24.dp)) {
                        displayCells.forEach { cell ->
                            item(cell.key) {
                                DisposableEffect(cell.key) { onDispose { bounds.remove(cell.key) } }
                                val at = entries.indexOfFirst { it.id == cell.entry.id }
                                val lifted = drag?.let { d -> if (d.album) cell.entry.id in d.moving.map { it.id } else cell.key == d.moving.first().id.toString() } == true
                                // QU-7: a held album stays in place as a ghost; an expanded album under the finger moves as one block.
                                val ghost = lifted && drag?.album == true
                                val washed = !lifted && albumBlock?.let { at in it && it.count() > 1 && entries[it.first].id in expanded } == true
                                val group = cell.group
                                if (cell.disc != null) { DiscHeader(cell.disc, cell.entry.discSubtitle, cell.discTracks, first = cells0First(displayCells, cell)); return@item }
                                val modifier = Modifier.animateItem().background(SheetSurface).onGloballyPositioned { bounds[cell.key] = it.boundsInRoot() }
                                // A11Y-1 U1: the row's one TalkBack stop (the node that names the track) carries its state.
                                val rowSemantics = Modifier.testTag(if (group == null) "queueRow-${cell.entry.id}" else "queueGroup-${cell.entry.id}")
                                    .semantics { if (group != null) heading() else stateDescription = if (at < current) "Played" else if (at == current) "Current track" else "Queued" }
                                QueueSwipe(modifier, drag == null, { removeRange(at until at + (group?.entries?.size ?: 1), if (group == null) "Removed from queue" else "Removed album from queue") }) {
                                    Box(Modifier.background(SheetSurface).then(if (ghost) Modifier.alpha(.35f) else Modifier).drawWithContent {
                                        if (!lifted || ghost) { drawContent(); if (washed) drawRect(Color.White.copy(alpha = .04f)) }
                                        else drawLine(accent.raw, Offset(20.dp.toPx(), 1.dp.toPx()), Offset(size.width - 20.dp.toPx(), 1.dp.toPx()), 2.dp.toPx())
                                    }) {
                                        if (group != null) QueueAlbum(cell.entry, group.entries, fetcher, rowSemantics,
                                            closed = group.entries.none { it.id in expanded },
                                            playing = group.entries.any { it.id == entries.getOrNull(current)?.id }, accent = accent.text,
                                            toggle = { val ids = group.entries.map { it.id }.toSet(); collapsed = if (ids.any { it in expanded }) collapsed + ids else collapsed - ids })
                                        else QueueTrack(cell.entry, at == current, cell.standalone,
                                            fetcher, offline && cell.entry.songId !in cachedSongs, accent, rowSemantics, glyph, glyphAccent) { controller.seekTo(at, 0); controller.play() }
                                    }
                                }
                            }
                        }
                    }
                    albumDrop?.let { AlbumDropMarker(it, list.layoutInfo.viewportSize.height, accent) }
                    // §2.5: "Return to playing" while the current row is under 55 % visible.
                    val currentKey = entries.getOrNull(current)?.id?.toString()
                    val away by remember(currentKey) { derivedStateOf {
                        val info = list.layoutInfo
                        val row = info.visibleItemsInfo.firstOrNull { it.key == currentKey }
                        currentKey != null && (row == null || visibleShare(row.offset, row.size, info.viewportStartOffset, info.viewportEndOffset) < .55f)
                    } }
                    androidx.compose.animation.AnimatedVisibility(away && drag == null, Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 12.dp),
                        enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(140)), exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(140))) {
                        SmallFloatingActionButton(onClick = { scope.launch { revealCurrent(list, displayCells, entries, current, animate = true) } },
                            Modifier.testTag("queueReturnToPlaying"), containerColor = MaterialTheme.colorScheme.surfaceContainerHighest, contentColor = Color.White) {
                            Icon(Icons.Default.MyLocation, "Return to playing track", Modifier.size(18.dp))
                        }
                    }
                    drag?.let { d ->
                        // The lifted card is independent of LazyColumn recycling, so holding at an edge
                        // keeps both the gesture and opaque artwork alive after its source scrolls away.
                        Box(Modifier.zIndex(2f).graphicsLayer {
                            translationY = fingerY - listBounds.top - grabY
                            scaleX = 1.03f; scaleY = 1.03f; shadowElevation = 8.dp.toPx()
                        }.background(SheetSurface).clearAndSetSemantics { testTag = "queueLifted" }) {
                            if (d.album) QueueAlbum(d.moving.first(), d.moving, fetcher,
                                playing = d.moving.any { it.id == entries.getOrNull(current)?.id }, accent = accent.text)
                            else QueueTrack(d.moving.first(), d.moving.first().id == entries.getOrNull(current)?.id,
                                remember(d.original, d.moving) { TrackListPresentation.queueGroups(d.original).first { it.entries.any { e -> e.id == d.moving.first().id } }.isStandalone },
                                fetcher, false, accent) { }
                        }
                    }
                }
            }
            io.github.segno_app.android.ui.common.SegnoSnackbarHost(snackbar, Modifier.fillMaxWidth().testTag("queueSnackbar"))
        }
    }
}

/** Whether [cell] is the first disc header of its album block (3 dp above it, 7 dp above later ones, §2.3). */
private fun cells0First(cells: List<QueueCell>, cell: QueueCell): Boolean {
    val i = cells.indexOf(cell)
    return i > 0 && cells[i - 1].key.startsWith("header-")
}

/** §2.3: "DISC 2" (`caps`), its subtitle (`detail`), and the disc's length on the right (`small`); all secondary. */
@Composable
internal fun DiscHeader(disc: Int, subtitle: String?, tracks: List<QueueEntry>, first: Boolean) {
    val ms = tracks.sumOf { it.durationMs }
    Row(Modifier.fillMaxWidth().background(SheetSurface).padding(start = 20.dp, end = 20.dp, top = if (first) 6.dp else 12.dp, bottom = 4.dp)
        .testTag("queueDisc-$disc").semantics(mergeDescendants = true) { heading() }, verticalAlignment = Alignment.CenterVertically) {
        CapsText("Disc $disc")
        Text(subtitle.orEmpty(), Modifier.padding(start = 6.dp).weight(1f), style = SegnoType.detail, color = Ink.secondary,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        io.github.segno_app.core.library.CollectionLength.ofMs(ms)?.let {
            Text(it, Modifier.spokenText(io.github.segno_app.core.library.CollectionLength.spokenMs(ms).orEmpty()), style = SegnoType.small, color = Ink.secondary)
        }
    }
}

@Composable
private fun QueueAlbum(entry: QueueEntry, tracks: List<QueueEntry>, fetcher: CoverArtFetcher, rowSemantics: Modifier = Modifier, closed: Boolean = true,
    playing: Boolean = false, accent: Color = Color.White, toggle: (() -> Unit)? = null) {
    var pressed by remember { mutableStateOf(false) }
    val latestToggle by rememberUpdatedState(toggle)
    Row(Modifier.fillMaxWidth().background(if (pressed) Color(0xFF34373C) else Color(0xFF1D1F22))
        .then(rowSemantics)
        .semantics(mergeDescendants = true) {
            stateDescription = if (closed) "Collapsed" else "Expanded"
            if (toggle != null) onClick(label = if (closed) "Expand album" else "Collapse album") { latestToggle?.invoke(); true }
        }
        .pointerInput(Unit) {
            // The list owns long-press dragging. Do not install a competing clickable/long-click
            // recognizer here. Reject near-long presses too, even if released before drag starts.
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                pressed = true
                try {
                    val up = waitForUpOrCancellation()
                    if (up != null && QueueTapGuard.isAlbumTap(up.uptimeMillis - down.uptimeMillis, viewConfiguration.longPressTimeoutMillis)) {
                        up.consume()
                        latestToggle?.invoke()
                    }
                } finally { pressed = false }
            }
        }.padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        CoverImage(fetcher, entry.coverArtId, Modifier.size(40.dp).framedArt(40.dp), sizeClass = CoverClass.SMALL)
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(entry.album.ifEmpty { "Unknown Album" }, style = SegnoType.bodyStrong, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val artist = entry.albumArtist ?: entry.artist
            val year = albumYear(tracks)
            val totalMs = tracks.sumOf { it.durationMs }
            val tail = albumSubtitleTail(year, totalMs)
            // Only the artist truncates; year and duration always stay visible.
            Row(Modifier.clearAndSetSemantics {
                contentDescription = albumSubtitleSpoken(artist, year, totalMs)
                text = androidx.compose.ui.text.AnnotatedString(artist + tail)
            }) {
                Text(artist, Modifier.weight(1f, fill = false), style = SegnoType.detail, color = Ink.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(tail, style = SegnoType.detail, color = Ink.secondary, maxLines = 1, softWrap = false)
            }
        }
        // The current track's row carries the glyph (§2.4); a collapsed block says it holds the current track.
        if (playing && closed) Icon(Icons.Default.VolumeUp, "Current album", Modifier.size(18.dp), tint = accent)
        // The header row itself expands (its click and the Expand/Collapse action): the button is for touch.
        if (toggle != null) IconButton(onClick = toggle, Modifier.decorative()) {
            Icon(if (closed) Icons.Default.ExpandMore else Icons.Default.ExpandLess,
                if (closed) "Expand album" else "Collapse album")
        }
    }
}

/** QueueTrack's geometry: its edge inset (Now Playing's Up Next lines its header and disc headings up with it), the number or cover column and the gap before the title. */
internal val QueueTrackEdge = 20.dp
private val TrackLead = 48.dp
private val TrackGap = 12.dp

/**
 * [surface] and [minHeight]: the sheet's opaque rows by default; Now Playing's Up Next list draws them on its backdrop, 48 high.
 * [numberWidth]: an album row's number column (Now Playing: as wide as the run's widest track number), the 12 dp speaker right-aligned in it and never widening it; null for the sheet's 48 dp column.
 * [glyph]: the current row's glyph (Mac queue-display spec §2.4): the speaker here (in the accent), or another device's glyph
 * from its `kind`, which is never accent ([glyphAccent] false).
 */
@Composable
internal fun QueueTrack(entry: QueueEntry, current: Boolean, standalone: Boolean, fetcher: CoverArtFetcher, unavailable: Boolean, accent: AccentState,
    rowSemantics: Modifier = Modifier, glyph: androidx.compose.ui.graphics.vector.ImageVector = Icons.Default.VolumeUp, glyphAccent: Boolean = true,
    surface: Color = SheetSurface, minHeight: Dp = 52.dp, numberWidth: Dp? = null, play: () -> Unit) {
    // Mac queue-display spec §2.3: played and upcoming rows look the same; only the current row is marked. Rows carry the
    // plain track number (a disc header names the disc).
    // Dim contents only: the opaque backing must never fade and reveal the moving backdrop.
    val viewConfiguration = LocalViewConfiguration.current
    val guard = remember(viewConfiguration) { QueueTapGuard { viewConfiguration.longPressTimeoutMillis } }
    val latestPlay by rememberUpdatedState(play)
    // The guard watches the raw pointer events on the Initial pass (before clickable sees the release), so a release
    // that ends a long press never reaches the tap action (seek + play). Taps and drags are unchanged.
    Row(Modifier.fillMaxWidth().background(surface).then(rowSemantics)
        .pointerInput(guard) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                guard.onDown(down.uptimeMillis)
                val up = waitForUpOrCancellation(PointerEventPass.Initial)
                if (up != null) {
                    guard.onUp(up.uptimeMillis)
                    // clickable runs on the Main pass of this same release; forget the press on the Final pass so a
                    // drag-ended long press cannot suppress a later accessibility click.
                    awaitPointerEvent(PointerEventPass.Final)
                }
                guard.onCancel()
            }
        }
        .clickable(onClickLabel = "Play track") { if (guard.shouldRunTap()) latestPlay() }
        .heightIn(min = minHeight).padding(horizontal = QueueTrackEdge, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).alpha(if (unavailable) .45f else 1f), verticalAlignment = Alignment.CenterVertically) {
            if (standalone) Box {
                CoverImage(fetcher, entry.coverArtId, Modifier.size(TrackLead).framedArt(TrackLead), sizeClass = CoverClass.SMALL)
                if (current) Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = .4f), ArtFrame.shape(TrackLead)), contentAlignment = Alignment.Center) {
                    Icon(glyph, "Current track", tint = Color.White)
                }
            } else Box(Modifier.width(numberWidth ?: TrackLead), contentAlignment = Alignment.CenterEnd) {
                // In a narrow column the speaker may hang left of it (unbounded): the titles never move.
                if (current) Icon(glyph, "Current track", (if (numberWidth != null) Modifier.wrapContentWidth(Alignment.End, unbounded = true).size(12.dp)
                    else Modifier.size(18.dp)), tint = if (glyphAccent) accent.text else Ink.secondary)
                else Text(entry.trackNumber?.toString().orEmpty(), color = Ink.tertiary, style = SegnoType.small, textAlign = TextAlign.End, maxLines = 1, softWrap = false)
            }
            Column(Modifier.weight(1f).padding(start = TrackGap)) {
                Text(entry.title, style = SegnoType.body, color = if (current) accent.text else Ink.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                // A plain row names its album too: no album block names it (design spec §10 Rows).
                if (standalone) Text(io.github.segno_app.core.library.artistAlbumLine(entry.artist, entry.album), color = Ink.secondary, style = SegnoType.detail, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (unavailable) Icon(Icons.Default.RadioButtonUnchecked, io.github.segno_app.android.ui.offline.NOT_SAVED, Modifier.size(14.dp), tint = Ink.tertiary)
        // The time drawn and the time said are the same whole seconds ("3:45" is "3 minutes 45 seconds"). An entry without a
        // duration (0) still draws "0:00" and is read as drawn, never as "0 seconds".
        val ms = entry.durationMs.coerceAtLeast(0)
        io.github.segno_app.android.ui.common.TrackDuration(playbackTime(ms), if (unavailable) Ink.quaternary else Ink.tertiary, Modifier.padding(start = 8.dp),
            seconds = (ms / 1000).takeIf { it > 0 })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QueueSwipe(modifier: Modifier, enabled: Boolean, remove: () -> Unit, content: @Composable () -> Unit) {
    val dismiss = rememberSwipeToDismissBoxState(positionalThreshold = { it * .4f })
    val latestRemove by rememberUpdatedState(remove)
    LaunchedEffect(dismiss) {
        snapshotFlow { dismiss.settledValue }.collect { value ->
            if (value == SwipeToDismissBoxValue.EndToStart) {
                dismiss.snapTo(SwipeToDismissBoxValue.Settled)
                latestRemove()
            }
        }
    }
    SwipeToDismissBox(state = dismiss, enableDismissFromStartToEnd = false, enableDismissFromEndToStart = enabled, modifier = modifier,
        backgroundContent = {
            Row(Modifier.fillMaxSize().background(Danger).padding(end = 20.dp), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Delete, null, tint = MaterialTheme.colorScheme.onError); Text("Remove", color = MaterialTheme.colorScheme.onError)
            }
        }) { content() }
}

/**
 * "Load for offline" runs on any network (RC-1b); it only waits with no network at all, with nothing to confirm.
 * Minimal hint until the design studio's UI. Amber: an app-level moment, not accent.
 */
@Composable
internal fun WaitingForWifiHint(progress: String) {
    val amber = Caution
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).background(amber.copy(alpha = .10f), RoundedCornerShape(12.dp))
        .heightIn(min = 48.dp).padding(horizontal = 12.dp).testTag("waitingForWifiHint"), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Default.Pause, null, Modifier.size(18.dp), tint = amber)
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Text(io.github.segno_app.core.cache.DownloadLines.WAITING_FOR_NETWORK, color = amber, style = SegnoType.bodyStrong)
            Text(if (progress.isEmpty()) "Downloads when you're online" else "$progress · downloads when you're online",
                style = SegnoType.detail, color = Ink.secondary)
        }
    }
}

/** New queue is greyed out on an empty queue: there is nothing to start from (Mac `canStartNewQueue`). */
internal fun newQueueEnabled(queueSize: Int): Boolean = queueSize > 0

/**
 * As the Mac: no Undo when the clear goes out as Segno's `new` (Connect active: SegnoPlayer.newQueue sends
 * LiveAction.Clear), where the old queue stays in the Queues list. A local clear (offline, Segno not answering, own
 * music not handed over, no Connect) empties the phone's own queue and nothing keeps it, so it keeps the Undo
 * (decided by what the clear does, not by the network).
 */
internal fun newQueueOffersUndo(connectActive: Boolean): Boolean = !connectActive

/**
 * What New queue removed, for its offline Undo. Also the play intent, as Swift's QueueSnapshot.wasPlaying
 * (PlayerController.swift:404): clearing resets it, so a queue that was playing plays again after Undo.
 */
internal class ClearedQueue<T>(private val items: List<T>, private val index: Int, private val position: Long, private val wasPlaying: Boolean) {
    fun restore(setItems: (List<T>, Int, Long) -> Unit, play: () -> Unit) {
        setItems(items, index.coerceAtMost(items.lastIndex), position)
        if (wasPlaying) play()
    }
}

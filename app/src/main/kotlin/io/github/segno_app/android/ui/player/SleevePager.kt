package io.github.segno_app.android.ui.player

import androidx.compose.animation.core.spring
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerScope
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.pageLeft
import androidx.compose.ui.semantics.pageRight
import androidx.compose.ui.semantics.scrollBy
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.media3.session.MediaController
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs

/** The cover ID the sleeve's page [index] shows; null (no artwork) is the placeholder, so two coverless tracks also match. */
internal fun MediaController.coverAt(index: Int): String? =
    if (index in 0 until mediaItemCount) getMediaItemAt(index).mediaMetadata.extras?.getString("coverArtId") else null

/** Identifies the queue's entries and their order; any edit made while a swipe is held makes that swipe stale. */
private fun MediaController.queueKey(): Int = (0 until mediaItemCount).fold(mediaItemCount) { key, i -> 31 * key + occurrenceAt(i).hashCode() }

private enum class SleeveMotion { Moving, BetweenPages, AtRest }

/** How long the sleeve must stay at rest before the rest counts: several frames; a fling starts within one. */
internal const val REST_SETTLE_MS = 120L

/**
 * SW-1: the Now Playing sleeve pager. [SleeveSync] decides between seeking (a fresh swipe) and following the playing item
 * (everything else). A gesture is armed by an explicit signal only: a drag starting, or one of the pager's accessibility
 * page actions (see [sleeveAccessibility]). Nothing is inferred from the scroll state, which cannot tell an action that
 * interrupts a follow from the follow itself.
 *
 * The MediaController's getters are not observable: every read here first reads [revision], a snapshot state that changes
 * whenever the controller reports a change, so the sleeve is never skipped on a change made elsewhere. The pager keeps
 * the first [revision] it gets: it must read a State (not a captured Int).
 */
@Composable
internal fun SleevePager(
    controller: MediaController, revision: () -> Int, userScrollEnabled: Boolean, modifier: Modifier = Modifier,
    page: @Composable PagerScope.(Int) -> Unit,
) {
    val queue = remember(controller) { ObservedQueue(controller, revision) }
    // FX-8: semantics (and test harnesses) evaluate the page count off the main thread; the MediaController may only be
    // read on it, so the count is read here, in composition, and the lambda returns the latest value.
    val itemCount by rememberUpdatedState(queue.count)
    val pager = rememberPagerState(initialPage = queue.playingIndex.coerceAtLeast(0), pageCount = { itemCount })
    val sync = remember(pager) { SleeveSync(queue.playingIndex, queue.entryAt(queue.playingIndex)) }
    /** A drag is held (its finger is down): the sleeve counts as moving, so no rest is acted on. */
    var dragging by remember { mutableStateOf(false) }
    /** Follow scrolls in flight; a counter, because a new follow can start before a cancelled one has finished. */
    var following by remember { mutableIntStateOf(0) }
    suspend fun follow(target: Int) {
        if (target < 0 || target >= queue.count || pager.currentPage == target) return
        following++
        try {
            // PF-1 item 5: the sleeve only moves when the artwork does. The next track of the same album jumps silently.
            if (sleeveAnimates(queue.coverAt(pager.currentPage), queue.coverAt(target)))
                pager.animateScrollToPage(target, animationSpec = spring(1f, 400f))
            else pager.scrollToPage(target)
        } finally { following-- }
    }
    val playingEntry = queue.entryAt(queue.playingIndex)
    LaunchedEffect(queue.playingIndex, playingEntry) {
        val target = queue.playingIndex
        // A held drag rejects this scroll; the sleeve then catches up when it comes to rest.
        if (sync.indexChanged(target, playingEntry)) follow(target)
    }
    LaunchedEffect(pager, controller) {
        launch {
            pager.interactionSource.interactions.collect {
                when (it) {
                    is DragInteraction.Start -> { dragging = true; sync.scrollStarted(queue.key()) }
                    is DragInteraction.Stop, is DragInteraction.Cancel -> dragging = false
                }
            }
        }
        // The pager updates settledPage while its snap animation still runs, and a fast swipe past halfway leaves a
        // frame between the drag and its fling with no scroll running. So the sleeve is only at rest when nothing
        // scrolls and it sits exactly on a page. Stopped between pages for longer (a cancelled follow), it snaps
        // to the nearest page, which then comes to rest as usual.
        snapshotFlow {
            when {
                pager.isScrollInProgress || following > 0 || dragging -> SleeveMotion.Moving
                abs(pager.currentPageOffsetFraction) > .01f -> SleeveMotion.BetweenPages
                else -> SleeveMotion.AtRest
            }
        }.collectLatest { motion ->
            when (motion) {
                SleeveMotion.Moving -> Unit
                SleeveMotion.BetweenPages -> {
                    delay(300)
                    launch { following++; try { pager.animateScrollToPage(pager.currentPage) } finally { following-- } }
                }
                SleeveMotion.AtRest -> {
                    // The frame between a drag and its fling has no scroll running and may sit within .01 of any page.
                    // Act only once the sleeve stays at rest for a few frames: a fling (or any scroll) starting cancels
                    // this block.
                    delay(REST_SETTLE_MS)
                    val page = pager.settledPage
                    val index = queue.playingIndex
                    when (val rest = sync.atRest(page, queue.entryAt(page), index, queue.entryAt(index), queue.count, queue.key())) {
                        is SleeveSync.Rest.Seek -> controller.seekTo(rest.page, 0)
                        is SleeveSync.Rest.Follow -> launch { follow(rest.index) }
                        SleeveSync.Rest.Stay -> Unit
                    }
                }
            }
        }
    }
    HorizontalPager(pager, beyondViewportPageCount = 1, userScrollEnabled = userScrollEnabled,
        modifier = modifier.then(sleeveAccessibility(pager, userScrollEnabled) { sync.scrollStarted(queue.key()) }), pageContent = page)
}

/**
 * The pager's accessibility page actions, declared explicitly so each one arms a gesture before it scrolls. The pager
 * declares the same actions itself, but they scroll without any signal that the sleeve could tell from a follow, and an
 * action that interrupts a follow replaces its animation without the scroll ever stopping. These take precedence over the
 * pager's own (the outer modifier wins) and scroll the same way.
 */
@Composable
internal fun sleeveAccessibility(pager: PagerState, enabled: Boolean, armed: () -> Unit): Modifier {
    val scope = rememberCoroutineScope()
    val reversed = LocalLayoutDirection.current == LayoutDirection.Rtl
    val latestArmed by rememberUpdatedState(armed)
    fun toward(direction: Int): Boolean {
        val target = pager.currentPage + direction
        if (direction == 0 || target < 0 || target >= pager.pageCount) return false
        latestArmed()
        scope.launch { pager.animateScrollToPage(target) }
        return true
    }
    return if (!enabled) Modifier else Modifier.semantics {
        pageLeft { toward(if (reversed) 1 else -1) }
        pageRight { toward(if (reversed) -1 else 1) }
        scrollBy { x, _ -> toward((if (reversed) -x else x).let { if (it > 0f) 1 else if (it < 0f) -1 else 0 }) }
    }
}

/** [SleevePager]'s reads of the controller, each through [revision] first (see there). */
private class ObservedQueue(private val controller: MediaController, private val revision: () -> Int) {
    val playingIndex get() = revision().let { controller.currentMediaItemIndex }
    val count get() = revision().let { controller.mediaItemCount }
    fun entryAt(index: Int) = revision().let { controller.occurrenceAt(index) }
    fun coverAt(index: Int) = revision().let { controller.coverAt(index) }
    fun key() = revision().let { controller.queueKey() }
}

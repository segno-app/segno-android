package io.github.segno_app.android.ui.player

import androidx.compose.animation.Crossfade
import io.github.segno_app.core.segno.CoverClass
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.combinedClickable
import kotlinx.coroutines.delay
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.media3.session.MediaController
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import io.github.segno_app.android.artwork.*
import io.github.segno_app.android.playback.retryOrTogglePlayback
import io.github.segno_app.android.ui.theme.AccentState
import io.github.segno_app.android.ui.common.ArtFrame
import io.github.segno_app.android.ui.common.framedArt
import io.github.segno_app.android.ui.theme.SegnoType

/** The mini player's cover edge; Now Playing's expand morph starts from it. */
internal val MiniCoverSize = 40.dp
/** The cover's corner ([framedArt] at [MiniCoverSize]). */
internal val MiniCoverRadius = ArtFrame.radius(MiniCoverSize)
/** The cover's inset from the row's start edge and (centred in the [MiniRowHeight] row) from its top. */
internal val MiniCoverInset = 8.dp
internal val MiniRowHeight = MiniCoverSize + MiniCoverInset * 2

@Composable
internal fun MiniPlayer(controller: MediaController, revision: Int, fetcher: CoverArtFetcher, accent: AccentState,
    onOpen: () -> Unit, onQueue: () -> Unit,
    /** MP-1: the horizontal swipe's state; its track info and cover follow the finger. */
    swipe: MiniSwipe) {
    val metadata = controller.mediaMetadata
    val title = metadata.title?.toString().orEmpty()
    val artist = metadata.artist?.toString().orEmpty()
    val waiting = controller.sessionExtras.getBoolean("waiting")
    val progress = rememberPlaybackProgress(controller, revision)
    // A11Y-1 M1: the label names the thing ("Open player" is the double-tap's label, not part of it).
    Surface(Modifier.openPlayer(title, artist, onOpen, onQueue).fillMaxWidth().testTag("miniPlayer"),
        shape = RoundedCornerShape(16.dp), color = Color.Transparent) {
        Box {
            Row(Modifier.heightIn(min = MiniRowHeight).padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                // Segno Connect: another device plays it: the artist line starts with the device ("💻 Mac · Orchard Street Trio").
                val live = rememberLiveShown()
                val now = rememberLiveNow(active = live.elsewhere != null)
                MiniTrackStrip(controller, metadata, swipe, fetcher, accent, waiting, Modifier.weight(1f),
                    // Lost contact wins: the last known state is shown, not as live. §7.9.3: what the device does
                    // and since when ("Paused on Mac · 5 minutes ago").
                    livePrefix = live.elsewhere?.let { if (live.state.stale) "$it · last seen"
                        else live.lastPlayerWords(now) ?: if (live.playingElsewhere) it else "$it · paused" },
                    liveIcon = live.elsewhere?.let { deviceIcon(live.elsewhereDevice?.kind) })
                PlayPause(controller, revision, accent, waiting)
                IconButton(onClick = { controller.seekToNextMediaItem() }, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Default.SkipNext, "Next track")
                }
            }
            ProgressLine(progress, accent, Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 14.dp).height(2.5.dp))
        }
    }
}

/**
 * Wide-layouts §7: the rail's player part (phone landscape), the mini player's pieces stacked: the cover (44, r 8) with its 2 dp
 * progress line, then play/pause unless [pause] is false (a safe band under 372 dp). Tap the cover: Now Playing, which
 * grows from it; long-press: the queue. No next button and no swipe (cover and pause only).
 */
@Composable
internal fun RailPlayer(controller: MediaController, revision: Int, fetcher: CoverArtFetcher, accent: AccentState, pause: Boolean,
    onOpen: () -> Unit, onQueue: () -> Unit) {
    val metadata = controller.mediaMetadata
    val progress = rememberPlaybackProgress(controller, revision)
    // RailGeometry.cover computes the cover's rect from these sizes, in this order: keep them in step.
    // A 52 dp touch target (cover, gap and progress line), the 44 dp cover at its top: the cover stays where it is.
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.size(52.dp).clip(RoundedCornerShape(8.dp))
            .openPlayer(metadata.title?.toString().orEmpty(), metadata.artist?.toString().orEmpty(), onOpen, onQueue),
            horizontalAlignment = Alignment.CenterHorizontally) {
            CoverImage(fetcher, metadata.extras?.getString("coverArtId"), Modifier.size(44.dp).testTag("railCover").framedArt(44.dp),
                sizeClass = CoverClass.SMALL)
            ProgressLine(progress, accent, Modifier.padding(top = 3.dp, bottom = 3.dp).width(44.dp).height(2.dp))
        }
        if (pause) PlayPause(controller, revision, accent, controller.sessionExtras.getBoolean("waiting"), Modifier.padding(bottom = 4.dp))
    }
}

/** Tap opens Now Playing, long-press the queue; read as "Now playing: <title> by <artist>" (A11Y-1 M1). */
private fun Modifier.openPlayer(title: String, artist: String, onOpen: () -> Unit, onQueue: () -> Unit) =
    combinedClickable(onClick = onOpen, onClickLabel = "Open player", onLongClick = onQueue, onLongClickLabel = "Open queue")
        .semantics { contentDescription = "Now playing: $title by $artist" }

/** The playing track's progress, 0–1, ticking once a second while it plays. */
@Composable
private fun rememberPlaybackProgress(controller: MediaController, revision: Int): State<Float> {
    val progress = remember { mutableFloatStateOf(0f) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(controller, revision, lifecycle) {
        // BAT-1b: only while the activity is started (a stopped activity, e.g. with the screen off, keeps its composition).
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) {
                io.github.segno_app.android.diag.BatteryLog.count(io.github.segno_app.android.diag.BatteryIds.UI_PROGRESS_TICK)
                progress.floatValue = if (controller.duration > 0) (controller.currentPosition.toFloat() / controller.duration).coerceIn(0f, 1f) else 0f
                if (!controller.isPlaying) break
                delay(1000)
            }
        }
    }
    return progress
}

/** The progress line: a 12 % white track and the accent's fill. Read in draw, so the tick redraws without recomposing. */
@Composable
private fun ProgressLine(progress: State<Float>, accent: AccentState, modifier: Modifier) = Canvas(modifier) {
    drawLine(Color.White.copy(alpha = .12f), Offset.Zero, Offset(size.width, 0f), size.height)
    drawLine(accent.raw, Offset.Zero, Offset(size.width * progress.value, 0f), size.height)
}

/**
 * The play buttons' spinner (mini player and Now Playing): buffering for longer than 300 ms. Keyed on the buffering state
 * itself: an unrelated update ([revision]: session extras, other player events) neither restarts the wait nor
 * hides a spinner already shown.
 */
@Composable
internal fun rememberBuffering(controller: MediaController, revision: Int): Boolean {
    val now = remember(controller, revision) { controller.playbackState == Player.STATE_BUFFERING }
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(controller, now) { shown = false; if (now) { delay(300); shown = true } }
    return shown && now
}

/** Play/pause (48 dp, 28 dp glyph), with the spinner while buffering longer than 300 ms or waiting for the connection. */
@Composable
private fun PlayPause(controller: MediaController, revision: Int, accent: AccentState, waiting: Boolean, modifier: Modifier = Modifier) {
    val buffering = rememberBuffering(controller, revision)
    Box(modifier, contentAlignment = Alignment.Center) {
        IconButton(onClick = { controller.retryOrTogglePlayback() }, modifier = Modifier.size(48.dp).testTag("miniPlayerPlay")) {
            Crossfade(controller.isPlaying && !waiting, animationSpec = tween(150), label = "Mini play icon") { active ->
                Icon(if (active) Icons.Default.Pause else Icons.Default.PlayArrow, if (active) "Pause" else "Play", Modifier.size(28.dp))
            }
        }
        if (buffering || waiting) CircularProgressIndicator(Modifier.size(36.dp).testTag("miniPlayerSpinner"), color = accent.raw, strokeWidth = 2.dp)
    }
}

private fun MediaController.metadataAt(index: Int): MediaMetadata? =
    if (index in 0 until mediaItemCount) getMediaItemAt(index).mediaMetadata else null

/**
 * MP-1: the cover and the track's text. During a [MiniSwipe] the pinned current track follows the finger and the next and
 * previous tracks wait one strip width away on their own sides (mirrored in RTL), clipped to the strip. At rest only the
 * current track is composed. The offsets are read in graphics layers, so a drag never recomposes.
 */
@Composable
private fun MiniTrackStrip(controller: MediaController, live: MediaMetadata, swipe: MiniSwipe, fetcher: CoverArtFetcher,
    accent: AccentState, waiting: Boolean, modifier: Modifier, livePrefix: String? = null,
    liveIcon: androidx.compose.ui.graphics.vector.ImageVector? = null) {
    val side = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1f else 1f
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val held = if (swipe.active) swipe else null
    // P3: the neighbours' covers are fetched while the mini player shows, so a cold one does not fade in mid-slide.
    val neighbourCovers = listOf(controller.nextMediaItemIndex, controller.previousMediaItemIndex)
        .mapNotNull { controller.metadataAt(it)?.extras?.getString("coverArtId") }
    LaunchedEffect(fetcher, neighbourCovers) {
        for (id in neighbourCovers) {
            val art = CoverArt(id, CoverClass.SMALL)
            if (fetcher.cached(art) == null) try { fetcher.bitmap(art) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }
        }
    }
    Box(modifier.clipToBounds().onSizeChanged { swipe.width = it.width.toFloat() }) {
        if (held != null) {
            controller.metadataAt(held.next)?.let {
                MiniTrack(it, it.artist?.toString().orEmpty(), quiet, fetcher, "miniTitleNext",
                    Modifier.clearAndSetSemantics {}.graphicsLayer { translationX = held.offset + side * size.width })
            }
            controller.metadataAt(held.previous)?.let {
                MiniTrack(it, it.artist?.toString().orEmpty(), quiet, fetcher, "miniTitlePrevious",
                    Modifier.clearAndSetSemantics {}.graphicsLayer { translationX = held.offset - side * size.width })
            }
        }
        // The pinned track; its waiting and error states show only while it is also the one the player plays.
        val shown = held?.let { controller.metadataAt(it.current) } ?: live
        val playing = held == null || held.current == controller.currentMediaItemIndex
        val subtitle = if (!playing) shown.artist?.toString().orEmpty()
            else if (waiting) "Waiting for connection" else if (controller.playerError != null) "Can't play this track" else shown.artist?.toString().orEmpty()
        val withDevice = livePrefix != null && playing && !waiting
        val liveSubtitle = if (withDevice) "$livePrefix · $subtitle" else subtitle
        MiniTrack(shown, liveSubtitle, if (playing && waiting) accent.text else quiet, fetcher, "miniTitle",
            Modifier.graphicsLayer { translationX = swipe.offset }, if (withDevice) liveIcon else null)
    }
}

/** One track's cover, title and subtitle (the artist, or the playing track's waiting/error state). */
@Composable
private fun MiniTrack(metadata: MediaMetadata, subtitle: String, subtitleColor: Color, fetcher: CoverArtFetcher, titleTag: String, modifier: Modifier,
    subtitleIcon: androidx.compose.ui.graphics.vector.ImageVector? = null) {
    Row(modifier.fillMaxWidth().padding(start = MiniCoverInset), verticalAlignment = Alignment.CenterVertically) {
        CoverImage(fetcher, metadata.extras?.getString("coverArtId"), Modifier.size(MiniCoverSize).framedArt(MiniCoverSize), sizeClass = CoverClass.SMALL)
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(metadata.title?.toString().orEmpty(), style = SegnoType.body, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag(titleTag))
            Row(verticalAlignment = Alignment.CenterVertically) {
                subtitleIcon?.let { Icon(it, null, Modifier.padding(end = 3.dp).size(12.dp), tint = subtitleColor) }
                Text(subtitle, style = SegnoType.detail, color = subtitleColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

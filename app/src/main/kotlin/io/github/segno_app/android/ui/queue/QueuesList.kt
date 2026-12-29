package io.github.segno_app.android.ui.queue

import io.github.segno_app.android.ui.common.sheetRow
import android.os.Bundle
import io.github.segno_app.core.segno.CoverClass
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import io.github.segno_app.android.SegnoApp
import io.github.segno_app.android.artwork.CoverArtFetcher
import io.github.segno_app.android.artwork.CoverImage
import io.github.segno_app.android.playback.ARG_QUEUE_ID
import io.github.segno_app.android.playback.EXTRA_QUEUE_OPENED
import io.github.segno_app.android.playback.OPEN_QUEUE
import io.github.segno_app.android.playback.READ_QUEUES
import io.github.segno_app.android.ui.common.replaceNotice
import io.github.segno_app.core.queues.QueueRow
import io.github.segno_app.core.queues.QueueWords
import io.github.segno_app.core.queues.RowTap
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import io.github.segno_app.android.ui.theme.SegnoType
import io.github.segno_app.android.ui.theme.Ink
import io.github.segno_app.android.ui.theme.LocalSegnoAccent

// Spec §10: the Queues list (its own sheet from Home), and the server's now it shares
// with the output chip. No take-over from the list; a queue another device plays is not tappable.

// Material 3 roles on the playing album's scheme (AccentTheme around the sheet).
// The one sheet style (ui/common/SheetStyle.kt): neutral, the album accent only on "Playing on …" and the check.
private val Outline = Color.White.copy(alpha = .09f)

/** Before the server answered (or without a Segno device yet) no Queues list shows. */
internal fun SegnoApp.queuesShown(): Boolean = sessions.connected?.let { it.deviceId != null && it.server != null } == true

/** This install's Segno device id ("this phone" is the id, never the name). */
private fun SegnoApp.segnoDeviceId(): String? = sessions.connected?.deviceId

/**
 * The server's now (the last read's `Segno-Server-Time` plus the time since): read at once (and again with each Queues
 * read), then every 30 s only while [active] and the activity is started (Battery: no ticker with the screen off). Before
 * any read: null, or the phone's clock with [phoneClock].
 */
@Composable
internal fun rememberServerNow(active: Boolean, phoneClock: Boolean = false): Long? {
    val app = LocalContext.current.applicationContext as SegnoApp
    val snapshot by app.queueList.snapshot.collectAsState()
    fun read() = app.queueList.serverNowMs() ?: if (phoneClock) System.currentTimeMillis() else null
    var now by remember { mutableStateOf(read()) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(active, snapshot, lifecycle) {
        now = read()
        if (!active) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            // The wait is on the wall clock, off the composition's dispatcher: the ticker is about real minutes, and it must
            // not keep a Compose test's clock busy (a delay in the composition's context is a pending task of the test clock).
            while (true) { now = read(); kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { delay(30_000) } }
        }
    }
    return now
}

/** Sends a queue session command and waits until the service has done it; the result's extras (null: no answer). */
internal suspend fun MediaController.queueCommand(action: String, args: Bundle): Bundle? {
    val future = sendCustomCommand(SessionCommand(action, Bundle.EMPTY), args)
    return suspendCancellableCoroutine { continuation ->
        future.addListener({ continuation.resume(runCatching { future.get().extras }.getOrNull()) }, Runnable::run)
        continuation.invokeOnCancellation { future.cancel(false) }
    }
}

/** The list's wake read; returns once the service has read (≤ 2 s). */
private suspend fun MediaController.readQueues() {
    queueCommand(READ_QUEUES, Bundle.EMPTY)
}

/**
 * The list (in [QueuesSheet]). Opening it is a wake (one read); [online] turns false when that read got no
 * answer (S5). A tap sends `OPEN_QUEUE` and waits for it (spinner); done, [onOpened] flips the sheet back to the queue;
 * failed, [onMessage] says so and nothing changes. A queue another device plays is not offered.
 */
@Composable
internal fun QueuesList(controller: MediaController, revision: Int, fetcher: CoverArtFetcher,
    onOpened: () -> Unit, onMessage: (String) -> Unit, modifier: Modifier = Modifier) {
    val app = LocalContext.current.applicationContext as SegnoApp
    val snapshot by app.queueList.snapshot.collectAsState()
    val answers by app.queueList.answers.collectAsState()
    // Online until the opening read came back without an answer; an answer arriving later (a late read) turns it back.
    var answersAtOpen by remember { mutableStateOf<Int?>(null) }
    var readDone by remember { mutableStateOf(false) }
    LaunchedEffect(controller) {
        answersAtOpen = app.queueList.answers.value
        controller.readQueues()
        readDone = true
    }
    val online = !readDone || answersAtOpen == null || answers != answersAtOpen
    val now = rememberServerNow(active = true)
    val deviceId = app.segnoDeviceId().orEmpty()
    // Connect: the current row is the live queue (whoever plays it); offline the queue this phone plays.
    val live by app.connect.store.state.collectAsState()
    val currentId = live.queue?.id
    // The controller is no state; [revision] (each player event) is what brings its isPlaying here.
    val isPlaying = remember(controller, revision) { controller.isPlaying }
    // "Playing on this phone" only while this phone holds the live queue (a viewer's player also says it plays).
    val playingHere = isPlaying && live.activePlayer?.deviceId.let { it == null || it == deviceId }
    val lastPlayer = live.snapshot?.lastPlayer
    val activePlayer = live.activePlayer
    val rows = remember(snapshot, deviceId, currentId, playingHere, online, now, lastPlayer, activePlayer) {
        snapshot?.let { QueueWords.rows(it, deviceId, currentId, playingHere, online, now ?: it.serverTimeMs ?: 0, lastPlayer, activePlayer) }.orEmpty()
    }
    var opening by remember { mutableStateOf<String?>(null) }
    // While it opens the list stays as tapped (order, the old queue's check); only the tapped row spins.
    var frozen by remember { mutableStateOf<List<QueueRow>?>(null) }
    val scope = rememberCoroutineScope()
    fun open(row: QueueRow) {
        when (row.tap) {
            RowTap.NEEDS_SERVER -> { onMessage(QueueWords.NEEDS_SERVER); return }
            // §1.4: the live queue's row is Play (when it isn't playing).
            RowTap.NOTHING -> { if (row.current && !controller.isPlaying) controller.play(); return }
            RowTap.OPEN -> Unit
        }
        if (!online) { onMessage(QueueWords.NEEDS_SERVER); return }
        if (opening != null) return
        opening = row.queueId; frozen = rows
        scope.launch {
            val result = controller.queueCommand(OPEN_QUEUE, Bundle().apply {
                putString(ARG_QUEUE_ID, row.queueId) })
            opening = null; frozen = null
            if (result?.getBoolean(EXTRA_QUEUE_OPENED) == true) onOpened() else onMessage(QueueWords.COULD_NOT_OPEN)
        }
    }
    Column(modifier.fillMaxSize().testTag("queuesList")) {
        io.github.segno_app.android.ui.common.SheetTitle("Queues", "Last played first".takeIf { online })
        if (!online) {
            val header = QueueWords.offlineHeader(snapshot?.serverTimeMs, now ?: snapshot?.serverTimeMs ?: 0)
            Row(Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 4.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp))
                .background(io.github.segno_app.android.ui.theme.SurfaceHigh).border(1.dp, Outline, RoundedCornerShape(16.dp)).padding(horizontal = 14.dp, vertical = 12.dp)
                .testTag("queuesOffline"), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Filled.CloudOff, null, Modifier.size(20.dp), tint = Ink.secondary)
                Column {
                    Text(header.title, style = SegnoType.bodyStrong)
                    Text(header.body, style = SegnoType.detail, color = Ink.secondary, modifier = Modifier.padding(top = 2.dp))
                }
            }
        }
        val listState = rememberLazyListState()
        val shown = frozen ?: rows
        // A lazy list keeps its first row's key in view, so the rows the opening read adds on top
        // (newer queues; last played first) came in above it, out of sight. At the top, the list stays at the top.
        remember(shown) {
            androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
                if (listState.firstVisibleItemIndex == 0) listState.requestScrollToItem(0, listState.firstVisibleItemScrollOffset)
            }
        }
        // Every row has the same content width (the list's, less the row's 8 + 12 dp padding each side):
        // the strip's fit is measured once here, not in a subcomposition per row.
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val fit = QueueWords.stripFit((maxWidth - 40.dp).value, LocalDensity.current.fontScale)
            LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(bottom = 24.dp)) {
                items(shown, key = { it.queueId }) { row ->
                    val kind = row.holderDeviceId?.let { id -> live.snapshot?.devices?.firstOrNull { it.deviceId == id }?.kind }
                    QueueListRow(row, opening == row.queueId, fetcher, kind, fit) { open(row) }
                }
                // As the Mac's canStartNewQueue: greyed out and sending nothing on an empty live queue.
                val canStart = newQueueEnabled(live.queue?.items.orEmpty().size)
                if (online) item("new") { NewQueueRow(canStart) { if (canStart) { app.connect.run(replaces = true) { it.newQueue() }; onOpened() } } }
            }
        }
    }
}

/**
 * The compact row (the Mac's, adapted for touch): 64 dp, the title (+ the live queue's check) over
 * "48 songs · Mac · 2 hours ago", the covers on the right edge. The whole row is the one tap; the covers are pictures.
 */
@Composable
private fun QueueListRow(row: QueueRow, busy: Boolean, fetcher: CoverArtFetcher, holderKind: String?, fit: Int, onTap: () -> Unit) {
    // Mac queue-display spec §1.5: a finished queue is the one row at 50 %; offline rows (S5) dim their text and strip.
    // The live queue, playing or paused: a rounded row on the album's wash with its title in `text`, the check in the
    // album's `raw`.
    Row(Modifier.fillMaxWidth().testTag("queueRow-${row.queueId}")
        .sheetRow(row.current).background(if (busy) Color.White.copy(alpha = .04f) else Color.Transparent)
        .clickable(onClickLabel = if (row.current) "Play" else "Play it", onClick = onTap)
        .alpha(if (row.finished) .5f else 1f)
        .heightIn(min = 64.dp).padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.fillMaxWidth().alpha(if (row.dimmed && row.tap == RowTap.NEEDS_SERVER) .42f else 1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(row.title, Modifier.weight(1f), style = SegnoType.item, color = io.github.segno_app.android.ui.common.sheetRowInk(row.current, Ink.primary),
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        // The live queue's check: a stand-alone glyph in the accent's `raw` (design language §3).
                        if (row.current && !busy) Icon(Icons.Filled.Check, "Current queue", Modifier.size(20.dp).testTag("queueRowCheck-${row.queueId}"),
                            tint = LocalSegnoAccent.current.raw)
                        if (busy) CircularProgressIndicator(Modifier.size(16.dp).testTag("queueRowSpinner-${row.queueId}"), color = Ink.primary, strokeWidth = 2.dp,
                            trackColor = Color.White.copy(alpha = .16f))
                    }
                    Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (row.playingElsewhereOn != null) Icon(io.github.segno_app.android.ui.player.deviceIcon(holderKind), null, Modifier.padding(end = 3.dp).size(13.dp), tint = Ink.secondary)
                        Text(detailText(row, LocalSegnoAccent.current.text), style = SegnoType.detail, color = Ink.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (row.strip.isNotEmpty()) CoverStrip(row, fetcher, fit, Modifier.padding(start = QueueWords.TEXT_GAP_DP.dp))
            }
        }
    }
}

/**
 * Mac queue-display spec §1: one cover per album run in play order, 26 dp tiles 4 dp apart, played runs at 38 %, the
 * resume cover ringed (primary, never accent; not on a finished queue). Not a scroller: a fixed window of at most
 * [places] whole covers ([QueueWords.stripWindow]: one before the resume cover, the rest after), recomputed only when
 * the data or the width changes. No cut cover and no fade; decorative, no semantics and no tap.
 */
@Composable
private fun CoverStrip(row: QueueRow, fetcher: CoverArtFetcher, places: Int, modifier: Modifier) {
    val covers = row.strip
    val window = remember(covers, row.finished, places) {
        QueueWords.stripWindow(covers.size, covers.indexOfFirst { it.resume }.coerceAtLeast(0), row.finished, places)
    }
    val ring = covers.size > 1 && !row.finished
    val ringColor = Ink.primary.copy(alpha = .85f)
    Row(modifier.clearAndSetSemantics {}, horizontalArrangement = Arrangement.spacedBy(QueueWords.COVER_GAP_DP.dp),
        verticalAlignment = Alignment.CenterVertically) {
        for (n in window.start until window.end) {
            val cover = covers[n]
            // The ring is drawn 1.5 dp outside its cover, inside the row's padding.
            val ringed = cover.resume && ring
            Box(Modifier.size(QueueWords.COVER_DP.dp)
                .drawWithContent {
                    drawContent()
                    if (ringed) {
                        val out = 1.5.dp.toPx(); val stroke = 1.5.dp.toPx()
                        drawRoundRect(ringColor, androidx.compose.ui.geometry.Offset(-out + stroke / 2, -out + stroke / 2),
                            androidx.compose.ui.geometry.Size(size.width + 2 * out - stroke, size.height + 2 * out - stroke),
                            androidx.compose.ui.geometry.CornerRadius(5.5.dp.toPx()), style = androidx.compose.ui.graphics.drawscope.Stroke(stroke))
                    }
                }
                .alpha(if (cover.played && !row.finished) .38f else 1f).clip(RoundedCornerShape(4.dp))) {
                if (cover.coverId != null) CoverImage(fetcher, cover.coverId, Modifier.fillMaxSize(), sizeClass = CoverClass.SMALL)
                else Box(Modifier.fillMaxSize().background(Color.White.copy(alpha = .08f)), Alignment.Center) {
                    Icon(Icons.Filled.MusicNote, null, Modifier.size(12.dp), tint = Ink.tertiary)
                }
            }
        }
    }
}

/** §1.5: "Playing on Galaxy S25" in the artwork accent, the rest secondary. */
private fun detailText(row: QueueRow, accent: Color): AnnotatedString = buildAnnotatedString {
    val place = row.playingElsewhereOn
    val at = place?.let { row.detail.indexOf(it) }?.takeIf { it >= 0 }
    if (place == null || at == null) { append(row.detail); return@buildAnnotatedString }
    append(row.detail.substring(0, at))
    withStyle(SpanStyle(color = accent)) { append(place) }
    append(row.detail.substring(at + place.length))
}

/** §1.5: the last row, "New Queue": an empty live queue (`/live/command {new}`). */
@Composable
private fun NewQueueRow(enabled: Boolean, onTap: () -> Unit) {
    Row(Modifier.fillMaxWidth().testTag("queueNewRow").sheetRow(false).clickable(enabled = enabled, onClickLabel = "New queue", onClick = onTap)
        .heightIn(min = 64.dp).padding(horizontal = 12.dp).alpha(if (enabled) 1f else .5f), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Filled.Add, null, Modifier.size(24.dp), tint = Ink.secondary)
        Column(Modifier.padding(start = 20.dp)) {
            Text("New queue", style = SegnoType.item, color = Ink.primary)
            Text("Starts empty", style = SegnoType.detail, color = Ink.secondary)
        }
    }
}

/**
 * The Queues list opened from Home's top bar, in a sheet of its own (the Now Playing queue sheet no
 * longer carries it). Back or an opened queue close it.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun QueuesSheet(controller: MediaController, revision: Int, fetcher: CoverArtFetcher, onDismiss: () -> Unit) {
    val snackbar = remember { androidx.compose.material3.SnackbarHostState() }
    val scope = rememberCoroutineScope()
    androidx.compose.material3.ModalBottomSheet(onDismissRequest = onDismiss,
        sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = io.github.segno_app.android.ui.common.SheetSurface, contentColor = Ink.primary,
        modifier = Modifier.statusBarsPadding().padding(top = 80.dp).testTag("queuesSheet")) {
        Box(Modifier.fillMaxHeight()) {
            QueuesList(controller, revision, fetcher, onOpened = onDismiss,
                onMessage = { message -> scope.launch { snackbar.replaceNotice(message) } },
                modifier = Modifier.navigationBarsPadding())
            io.github.segno_app.android.ui.common.SegnoSnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding())
        }
    }
}

/** Home's Queues button, styled as the DJ button beside it. */
@Composable
internal fun QueuesButton(onClick: () -> Unit) {
    IconButton(onClick = onClick, Modifier.testTag("homeQueues")) { Icon(Icons.Filled.Layers, "Queues") }
}

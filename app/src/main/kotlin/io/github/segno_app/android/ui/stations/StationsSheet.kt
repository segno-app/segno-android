package io.github.segno_app.android.ui.stations

import io.github.segno_app.android.ui.common.sheetRow
import io.github.segno_app.android.ui.common.sheetRowInk
import android.os.Bundle
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Spa
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.session.MediaController
import io.github.segno_app.android.playback.START_STATION
import io.github.segno_app.android.playback.StationCommands
import io.github.segno_app.android.ui.common.showNotice
import io.github.segno_app.android.ui.queue.queueCommand
import io.github.segno_app.core.model.Station
import io.github.segno_app.core.sync.StationResult
import kotlinx.coroutines.launch
import io.github.segno_app.android.ui.theme.SegnoType
import io.github.segno_app.android.ui.theme.Ink
import io.github.segno_app.android.ui.theme.LocalSegnoAccent


/** What the UI shows of the station feeding the queue, from the session extras (card part B). */
data class StationShown(val id: String?, val name: String?) {
    val active: Boolean get() = id != null
}

/** The station extras of [MediaController.getSessionExtras]; a copy saved without one has no name: [names], else the id. */
fun MediaController.stationShown(names: (String) -> String? = { null }): StationShown {
    val extras = sessionExtras
    val id = extras.getString(StationCommands.EXTRA_STATION)
    return StationShown(id, id?.let { extras.getString(StationCommands.EXTRA_STATION_NAME) ?: names(it) ?: it })
}

/** Sends a station session command and waits for its [StationResult] (null: the service did not answer one). */
suspend fun MediaController.stationCommand(action: String, args: Bundle = Bundle.EMPTY): StationResult? =
    queueCommand(action, args)?.let(StationCommands::fromBundle)

/** The card's snackbar lines (part B "Snackbars"); null: nothing to say (a done Skip album shows nothing, as on the Mac). */
fun stationMessage(result: StationResult?): String? = when (result) {
    is StationResult.NothingToPlay -> "Nothing to play on ${result.name} right now"
    is StationResult.CouldNotStart -> "Could not start ${result.name}"
    StationResult.CouldNotSkip -> "Could not skip album"
    is StationResult.Disliked -> "“${result.albumName}” won't play on ${result.stationName}"
    is StationResult.CouldNotDislike -> "Could not dislike ${result.albumName}"
    else -> null
}

/** §10.1 icon keywords to Material symbols; anything else is the radio (as the model reads it). */
fun stationIcon(keyword: String): ImageVector = when (keyword) {
    "sparkle" -> Icons.Filled.AutoAwesome
    "heart" -> Icons.Filled.Favorite
    "leaf" -> Icons.Filled.Spa
    "bolt" -> Icons.Filled.Bolt
    else -> RadioIcon
}

/** Home's radio button, the pill and Now Playing's tag share this symbol (B′3). */
val RadioIcon: ImageVector get() = Icons.Filled.Sensors

// The one sheet style (ui/common/SheetStyle.kt); the album accent (AccentTheme around the sheet) only on
// the check and the spinner.

/**
 * The §5.6 sheet: "Stations", the server's rows in its order, a check on the running one. A tap
 * keeps the sheet open with a spinner on the row until the station's queue is installed, then closes it. The list is
 * read when the sheet opens ([refresh]); a failed read keeps the last list, with none the sheet says so. Unreachable:
 * rows greyed with "Needs the server".
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StationsSheet(controller: MediaController?, stations: List<Station>?, refresh: suspend () -> Boolean, reachable: Boolean,
    running: StationShown, onDismiss: () -> Unit) {
    val accent = LocalSegnoAccent.current.raw
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var readFailed by remember { mutableStateOf(false) }
    var starting by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { readFailed = !refresh() }
    fun start(station: Station) {
        val player = controller ?: return
        if (starting != null) return
        if (running.id == station.id && player.isPlaying) { onDismiss(); return }
        // Choosing a DJ starts a fresh queue on Segno (or keeps the live queue if that station is already playing).
        starting = station.id
        scope.launch {
            val result = player.stationCommand(START_STATION, Bundle().apply {
                putString(StationCommands.ARG_STATION, station.id); putString(StationCommands.ARG_NAME, station.name) })
            starting = null
            when (result) {
                is StationResult.Started -> onDismiss()
                else -> snackbar.showNotice(stationMessage(result) ?: "Could not start ${station.name}")
            }
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = io.github.segno_app.android.ui.common.SheetSurface, contentColor = Ink.primary, modifier = Modifier.testTag("stationsSheet")) {
        Box(Modifier.fillMaxWidth()) {
            // Scrolls: in phone landscape (412 dp tall) five DJs no longer fit.
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 24.dp)) {
                io.github.segno_app.android.ui.common.SheetTitle("DJs", "Segno picks one album at a time")
                when {
                    stations != null -> stations.forEach { station ->
                        StationRow(station, on = running.id == station.id, spinning = starting == station.id,
                            reachable = reachable) { start(station) }
                    }
                    !reachable -> Text("Needs the server", Modifier.padding(20.dp).testTag("stationsNeedServer"), style = SegnoType.body, color = Ink.secondary)
                    readFailed -> Text("Couldn't load the DJs", Modifier.padding(20.dp).testTag("stationsFailed"), style = SegnoType.body, color = Ink.secondary)
                    else -> Box(Modifier.fillMaxWidth().padding(24.dp), Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(24.dp), color = accent, strokeWidth = 2.dp)
                    }
                }
            }
            io.github.segno_app.android.ui.common.SegnoSnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().testTag("stationsSnackbar"))
        }
    }
}

@Composable
private fun StationRow(station: Station, on: Boolean, spinning: Boolean, reachable: Boolean, onClick: () -> Unit) {
    val accent = LocalSegnoAccent.current.raw
    Row(Modifier.fillMaxWidth().testTag("stationRow-${station.id}").semantics { selected = on }
        .sheetRow(on).clickable(enabled = reachable, onClickLabel = "Play DJ", onClick = onClick)
        .alpha(if (reachable) 1f else .42f).heightIn(min = 64.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
        Icon(stationIcon(station.icon), null, Modifier.size(24.dp), tint = sheetRowInk(on, Ink.secondary))
        Column(Modifier.weight(1f)) {
            Text(station.name, style = SegnoType.item, color = sheetRowInk(on, Ink.primary), maxLines = 1)
            // §10.1 BP-DJ-02: Segno's one-line summary; a server without one shows the name alone.
            if (station.summary.isNotEmpty()) Text(station.summary, style = SegnoType.detail, color = Ink.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        // The right column: always the album count on top; the second line is the state: the playing DJ's 20 dp check,
        // or the spinner while it starts. No per-row device hint (BP-CONN-34): the output chip says where the audio is.
        if (!reachable) Text("Needs the server", style = SegnoType.body, color = Ink.tertiary)
        else {
            Column(horizontalAlignment = Alignment.End) {
                Text(albumCount(station.albumCount), style = SegnoType.small, color = Ink.tertiary, maxLines = 1)
                when {
                    spinning -> CircularProgressIndicator(Modifier.padding(top = 2.dp).size(16.dp).testTag("stationSpinner-${station.id}"), color = accent,
                        strokeWidth = 2.dp, trackColor = Color.White.copy(alpha = .16f))
                    on -> Icon(Icons.Filled.Check, "Playing", Modifier.size(20.dp).testTag("stationCheck-${station.id}"), tint = accent)
                }
            }
        }
    }
}

internal fun albumCount(n: Int): String = if (n == 1) "1 album" else "${java.text.NumberFormat.getIntegerInstance(java.util.Locale.US).format(n)} albums"

/** B′4: Home's radio button (the gear's style); while a station feeds the queue a pill with its name. */
@Composable
fun StationButton(name: String?, onClick: () -> Unit) {
    if (name == null) {
        IconButton(onClick = onClick, Modifier.testTag("homeStations")) { Icon(RadioIcon, "DJs") }
        return
    }
    // The pill: the accent's wash with its icon and name in `text` (design language §3).
    val accent = LocalSegnoAccent.current
    Box(Modifier.heightIn(min = 48.dp).padding(end = 4.dp), Alignment.Center) {
        Row(Modifier.testTag("stationPill").heightIn(min = 40.dp).clip(RoundedCornerShape(20.dp)).background(accent.wash)
            .clickable(onClickLabel = "DJs", onClick = onClick).padding(start = 10.dp, end = 14.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(RadioIcon, null, Modifier.size(20.dp), tint = accent.text)
            Text(name, style = SegnoType.bodyStrong, color = accent.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 160.dp))
        }
    }
}

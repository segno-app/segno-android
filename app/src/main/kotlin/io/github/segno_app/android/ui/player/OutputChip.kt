package io.github.segno_app.android.ui.player

import io.github.segno_app.android.ui.common.sheetRow
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.DesktopWindows
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.DirectionsCar
import androidx.compose.material.icons.outlined.Laptop
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.TabletAndroid
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.segno_app.android.SegnoApp
import io.github.segno_app.android.session.DeviceClientName
import io.github.segno_app.core.segno.DeviceHeader
import io.github.segno_app.core.connect.LiveDevice
import io.github.segno_app.core.connect.LiveState
import io.github.segno_app.core.queues.QueueWords
import io.github.segno_app.android.ui.theme.SegnoType
import io.github.segno_app.android.ui.theme.Ink
import io.github.segno_app.android.ui.theme.LocalSegnoAccent

// Segno Connect: where the music plays, in the same slots as before (no layout change between modes). The chip names the other device ("Mac ⌄", neutral, no accent);
// the sheet "Play on" lists the players, a tap moves the music. No "Live"; a Mac-style state dot before another device's icon.

/** The live state, and whether another device is what Now Playing shows (this device is a viewer). */
class LiveShown(val state: LiveState, val deviceId: String?, val pendingTransfer: String? = null) {
    val queue get() = state.queue
    val holderName: String? get() = state.activePlayer?.deviceName?.takeIf { state.activePlayer?.deviceId != deviceId }
    private val elsewhereId: String? get() = state.activePlayer?.deviceId?.takeIf { it != deviceId }
        ?: state.snapshot?.playTarget?.takeIf { !it.here && it.deviceId != deviceId }?.deviceId
    /** The device the live queue is with (holding it, or the play target after a pause), when it is not this device. */
    val elsewhere: String? get() = holderName ?: state.snapshot?.playTarget?.takeIf { !it.here && it.deviceId != deviceId }?.deviceName
    val elsewhereDevice: LiveDevice? get() = elsewhereId?.let { id -> state.snapshot?.devices?.firstOrNull { it.deviceId == id } }
    val playingElsewhere: Boolean get() = deviceId != null && state.playingElsewhere(deviceId)
    /**
     * §7.9.3 `lastPlayer` for the device shown ([elsewhere]): "Playing on Mac", "Paused on Mac · 5 minutes ago",
     * "Mac lost connection · …" (display only); null when Segno names another device or no state.
     */
    fun lastPlayerWords(nowMs: Long): String? = state.snapshot?.lastPlayer?.takeIf { it.deviceId == elsewhereId }
        ?.let { QueueWords.lastPlayerLine(it, deviceId.orEmpty(), nowMs) }
}

/**
 * The server's now for "5 minutes ago" (the Queues read's clock, else the phone's), ticking every 30 s only while
 * [active] and the activity is started (no ticker with the screen off).
 */
@Composable
internal fun rememberLiveNow(active: Boolean): Long =
    io.github.segno_app.android.ui.queue.rememberServerNow(active, phoneClock = true)!! // never null with the phone's clock

@Composable
internal fun rememberLiveShown(): LiveShown {
    val app = LocalContext.current.applicationContext as SegnoApp
    val state by app.connect.store.state.collectAsState()
    val pending by app.connect.pendingTransfer.collectAsState()
    return LiveShown(state, app.connect.deviceId, pending)
}

/** A device's line icon by its Segno `kind` (Segno decides it; unknown is `other`). */
internal fun deviceIcon(kind: String?): ImageVector = when (kind) {
    "phone" -> Icons.Outlined.PhoneAndroid
    "tablet" -> Icons.Outlined.TabletAndroid
    "laptop" -> Icons.Outlined.Laptop
    "desktop" -> Icons.Outlined.DesktopWindows
    "car" -> Icons.Outlined.DirectionsCar
    "web" -> Icons.Outlined.Language
    else -> Icons.Outlined.Devices
}

/** The chip's words: the playing file's format here (no network word), or the other device's name. */
internal fun outputWords(live: LiveShown, format: String): String = live.elsewhere ?: format

/** The cloud after the format: only on this device and only while the song streams (it marks the exception). */
internal fun outputCloud(live: LiveShown, streaming: Boolean): Boolean = streaming && live.elsewhere == null

/** The time slot's left text: the position, or "Mac · last seen at 1:41" once contact is lost. */
internal fun liveTimeText(live: LiveShown, position: Long): String =
    live.elsewhere?.takeIf { live.state.stale }?.let { "$it · last seen at ${playbackTime(position)}" } ?: playbackTime(position)

/** The chip's text: `label` at a smaller step, as the design language allows in this chip (§5.4), so it keeps its footprint. */
private val ChipText = SegnoType.label.copy(fontSize = 12.sp, lineHeight = 16.sp)

/**
 * The output chip in the stars row: the playing file's format, plus a cloud while it streams; another device's icon and
 * name when it has the music.
 */
@Composable
internal fun OutputChip(format: String, spokenFormat: String, streaming: Boolean, live: LiveShown, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val text = outputWords(live, format)
    val other = live.elsewhere != null
    val now = rememberLiveNow(active = other)
    val dot = outputDot(live)
    val tint = OutputChipInk
    Row(modifier.testTag("statusChip").clip(RoundedCornerShape(8.dp)).background(OutputChipFill)
        .clickable(onClickLabel = "Play on", onClick = onClick)
        .semantics { contentDescription = if (other) live.lastPlayerWords(now) ?: "Playing on $text" else spokenFormat }
        .heightIn(min = 32.dp).padding(start = if (dot != null) 10.dp else 8.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (dot != null) OutputDotView(dot)
        Icon(if (other) deviceIcon(live.elsewhereDevice?.kind) else deviceIcon(DeviceHeader.ownKind), null, Modifier.size(13.dp), tint = tint)
        Text(text, style = ChipText, color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis,
            // Measured after the fixed parts: a long name truncates, the dot, icon and chevron (or spinner) keep their slots.
            modifier = Modifier.weight(1f, fill = false).widthIn(max = 190.dp))
        if (outputCloud(live, streaming)) Icon(Icons.Outlined.Cloud, null, Modifier.size(13.dp).testTag("streamingCloud"), tint = tint)
        if (live.pendingTransfer != null) CircularProgressIndicator(Modifier.size(11.dp).testTag("transferSpinner"), color = tint, strokeWidth = 1.5.dp)
        else Icon(Icons.Default.ExpandMore, null, Modifier.size(13.dp), tint = tint)
    }
}

/** The chip's fill and its icon and text colour: neutral in both states, white 75 % on white 8 %, no accent. */
internal val OutputChipFill = Color.White.copy(alpha = .08f)
internal val OutputChipInk = Color.White.copy(alpha = .75f)

/** The dot before another device's icon (the Mac's `CapsuleDevicePill.dot`). */
internal enum class OutputDot { Playing, Paused, Offline }

/** None while this device has the music; offline (Segno lists the device offline, or contact is lost) wins over playing. */
internal fun outputDot(live: LiveShown): OutputDot? = when {
    live.elsewhere == null -> null
    live.state.stale || live.elsewhereDevice?.online == false -> OutputDot.Offline
    live.playingElsewhere -> OutputDot.Playing
    else -> OutputDot.Paused
}

/** 6 dp, 6 dp before the device icon; decorative (the chip's words say it): `raw` with a soft glow, grey, or a hollow ring. */
@Composable
private fun OutputDotView(dot: OutputDot) {
    val raw = LocalSegnoAccent.current.raw
    val size = Modifier.padding(end = 2.dp).size(6.dp)
    Box(when (dot) {
        OutputDot.Playing -> size.dropShadow(CircleShape, Shadow(radius = 3.dp, color = raw.copy(alpha = .7f))).background(raw, CircleShape)
        OutputDot.Paused -> size.background(Color.White.copy(alpha = .38f), CircleShape)
        OutputDot.Offline -> size.border(1.5.dp, Color.White.copy(alpha = .36f), CircleShape)
    })
}

/**
 * "Play on" (§2.7): this device first, then every other online player (`canPlay`) in Segno's order; the one that plays
 * has a check. A tap is `live/transfer` (this device: `play_here`) and closes the sheet; the chip spins until Segno's
 * live view confirms. Neutral throughout: no accent, no explanations.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OutputSheet(live: LiveShown, onDismiss: () -> Unit) {
    val app = LocalContext.current.applicationContext as SegnoApp
    val me = live.deviceId
    val devices = playOnDevices(live)
    val current = live.state.activePlayer?.deviceId ?: live.state.snapshot?.playTarget?.takeIf { !it.here }?.deviceId
    // The one sheet style (ui/common/SheetStyle.kt); only the title, no cover or track line.
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = io.github.segno_app.android.ui.common.SheetSurface,
        contentColor = Ink.primary) {
        Column(Modifier.fillMaxWidth().padding(bottom = 24.dp).testTag("outputSheet")) {
            io.github.segno_app.android.ui.common.SheetTitle("Play on")
            for (d in devices) {
                val self = d.deviceId == me
                DeviceRow(d, self, current == d.deviceId, live.pendingTransfer == d.deviceId) {
                    if (current != d.deviceId) app.connect.transfer(d)
                    onDismiss()
                }
            }
        }
    }
}

/**
 * The sheet's rows (connect spec §2.16): this device first, listed or not (Segno may not list it yet), then the other
 * online players in Segno's order (`devices`: most recently seen first, api-v1 §7.9.3), never re-sorted here. The own
 * row's icon is the kind it reports ([DeviceHeader.ownKind]), never Segno's (`car` while Android Auto projects).
 */
internal fun playOnDevices(live: LiveShown): List<LiveDevice> {
    val me = live.deviceId
    val all = live.state.snapshot?.devices.orEmpty()
    val own = me?.let { id -> all.firstOrNull { it.deviceId == id }?.copy(kind = DeviceHeader.ownKind)
        ?: LiveDevice(id, DeviceHeader.ownLabel(), "android", online = true, canPlay = true, kind = DeviceHeader.ownKind) }
    return listOfNotNull(own) + all.filter { it.deviceId != me && it.online && it.canPlay }
}

@Composable
private fun DeviceRow(d: LiveDevice, self: Boolean, current: Boolean, pending: Boolean, onPick: () -> Unit) {
    val sub = when { self -> DeviceClientName.get(); d.isHolder -> "Playing"; else -> "Online" }
    // The current player: a rounded row on the album's wash with its icon and name in `text`, the check in `raw`.
    Row(Modifier.fillMaxWidth().sheetRow(current).clickable(onClick = onPick)
        .heightIn(min = 64.dp).padding(horizontal = 12.dp).testTag("outputDevice"), verticalAlignment = Alignment.CenterVertically) {
        Icon(deviceIcon(d.kind), null, Modifier.size(24.dp), tint = io.github.segno_app.android.ui.common.sheetRowInk(current, Ink.secondary))
        Column(Modifier.weight(1f).padding(start = 20.dp)) {
            Text(if (self) DeviceHeader.ownLabel() else d.deviceName, style = SegnoType.item, color = io.github.segno_app.android.ui.common.sheetRowInk(current, Ink.primary),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sub, style = SegnoType.detail, color = Ink.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        when {
            pending -> CircularProgressIndicator(Modifier.size(18.dp), color = LocalSegnoAccent.current.raw, strokeWidth = 2.dp)
            current -> Icon(Icons.Default.Check, "Playing", Modifier.size(22.dp).testTag("outputCurrent"), tint = LocalSegnoAccent.current.raw)
        }
    }
}

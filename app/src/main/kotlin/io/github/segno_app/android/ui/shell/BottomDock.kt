package io.github.segno_app.android.ui.shell

import androidx.compose.animation.core.*
import androidx.compose.animation.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import io.github.segno_app.android.ui.theme.AccentState
import io.github.segno_app.android.ui.theme.SegnoType
import io.github.segno_app.android.ui.theme.Ink

/** The dock stack's height, plus the offline line's slot while it shows (OF-1c-a; animated, so readers recompose, not the tree). */
val LocalDockPadding = compositionLocalOf { 0.dp }

internal val labels = listOf("Home", "Albums", "Artists", "Playlists", "Search")
internal val icons = listOf(Icons.Default.Home, Icons.Default.Album, Icons.Default.Person, Icons.Default.QueueMusic, Icons.Default.Search)
private val dockMotion = tween<Float>(400, easing = CubicBezierEasing(.05f, .7f, .1f, 1f))

/** Directional accumulation resets on reversal: tiny scroll jitter cannot fold the navigation. */
class DockScrollPolicy {
    var collapsed = false
        private set
    private var distance = 0f
    fun expand() { collapsed = false; distance = 0f }
    fun fold() { collapsed = true; distance = 0f }
    fun scroll(dy: Float, allowed: Boolean) {
        if (!allowed) { expand(); return }
        if (dy == 0f) return
        if (distance * dy < 0) distance = 0f
        distance += dy
        if (distance <= -24f) { collapsed = true; distance = 0f }
        if (distance >= 8f) expand()
    }
    /** After a tab is picked or changed: a short window folds again, unless a keyboard user is moving through the row. */
    fun settle(short: Boolean, navigating: Boolean) { if (short && !navigating) fold() else expand() }
}

/** [keyboard]: the window is in keyboard input mode. Focus outlives a switch to touch, so focus alone never holds the dock open. */
@Stable
class DockState(private val keyboard: () -> Boolean = { false }) {
    private val policy = DockScrollPolicy()
    var collapsed by mutableStateOf(false)
        private set
    var focused by mutableStateOf(false)
        private set
    /** Under 480 dp of height: the dock rests folded. */
    var short = false
        internal set
    var modifier: Modifier = Modifier
        internal set
    private val navigating get() = focused && keyboard()
    fun expand() { policy.expand(); collapsed = false }
    fun fold() { policy.fold(); collapsed = true }
    fun scroll(dy: Float, allowed: Boolean) { policy.scroll(dy, allowed && !navigating); collapsed = policy.collapsed }
    fun settle() { policy.settle(short, navigating); collapsed = policy.collapsed }
    /** The navigation row gained or lost focus: a keyboard user arriving opens the dock (leftover focus in touch mode does not). */
    fun focusChanged(hasFocus: Boolean) { focused = hasFocus; if (navigating) expand() }
}

/**
 * The dock opens expanded on every tab, or folded (tab chip and mini player) when [short]: under 480 dp of height (phone
 * landscape, wide layouts) it would cover the page's top block. Folded from the first frame and again after every tab
 * tap, the current tab included; never while a keyboard user is in the navigation row (as when scrolling).
 */
@Composable
fun rememberDockState(tab: Int, hasItem: Boolean, short: Boolean = false): DockState {
    val inputMode = LocalInputModeManager.current
    val state = remember { DockState { inputMode.inputMode == InputMode.Keyboard }.apply { if (short) fold() } }
    state.short = short
    val density = LocalDensity.current
    LaunchedEffect(tab, hasItem, short) { state.settle() }
    val connection = remember(state, density, hasItem) { object : NestedScrollConnection {
        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            if (source == NestedScrollSource.UserInput) {
                state.scroll(with(density) { consumed.y.toDp().value }, hasItem)
                if (available.y > 0) state.expand() // The list has reached its top.
            }
            return Offset.Zero
        }
    } }
    state.modifier = Modifier.nestedScroll(connection)
    return state
}

/** How far the dock is folded (0 open, 1 folded: the 52 dp navigation row is gone); the offline line follows it down. */
@Composable
fun dockFold(state: DockState, hasItem: Boolean): State<Float> =
    animateFloatAsState(if (hasItem && state.collapsed) 1f else 0f, dockMotion, label = "Dock fold")

/** Wide layouts: the dock is min(window − 16, this) wide, centred. */
val DockMaxWidth = 600.dp

/** The height the folded dock gives up: its navigation row. */
val FoldedRowHeight = 52.dp

@Composable
fun expandedStack(hasItem: Boolean) =
    (if (hasItem) 112.dp else 56.dp) + io.github.segno_app.android.ui.common.navBarBottom()

/**
 * The dock's and the rail's capsule (wide-layouts §7): radius 24, a 6 % hairline, elevation 10, in [color]: the playing album's
 * backdrop colour ([AccentState.tinted]: 0.12, the courtesy guard 0.05, each × Segno's
 * `backdrop.strength`), also while paused.
 */
@Composable
internal fun DockSurface(color: Color, modifier: Modifier, content: @Composable () -> Unit) = Surface(modifier, RoundedCornerShape(24.dp),
    color, shadowElevation = 10.dp, border = androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = .06f)), content = content)

/**
 * The selected tab's wash, 40 dp high: Segno's wash (`raw` at `washOpacity`, design language §3), 8 % more while the active
 * tab is pressed (the capsule brightens). Its icon and label are `text`.
 */
internal fun Modifier.selectedWash(accent: AccentState, press: DockPress) = clip(RoundedCornerShape(20.dp)).drawBehind {
    drawRect(accent.wash.copy(alpha = (accent.wash.alpha + if (press.onActive) .08f * press.glow.value else 0f).coerceAtMost(1f)))
}

/** FX-11: the folded dock's tab chip is neutral (white 9 % circle, grey icon) so the progress line stays the only accent. */
internal val FoldedChipFill = Color.White.copy(alpha = .09f)

/** Pressing the chip lifts its neutral face (white +6 %), so the chip stays accent-free (FX-11) like the capsule brightening. */
@Composable
private fun FoldedChipFace(tab: Int, press: DockPress) {
    Surface(shape = RoundedCornerShape(20.dp), color = FoldedChipFill, modifier = Modifier.size(40.dp).testTag("dockChipFace")) {
        Box(Modifier.drawBehind { drawRect(Color.White.copy(alpha = .06f * press.glow.value)) }, contentAlignment = Alignment.Center) {
            Icon(icons[tab], null, tint = Ink.secondary)
        }
    }
}

/**
 * The dock's press feedback instead of the M3 ripple, whose unclipped grey rectangle clashed with the capsule.
 * A press glows in 90 ms; release or cancel holds 60 ms and fades out in 150 ms, never before the fade-in finished, so a quick
 * tap still shows. The glow is driven only by press interactions (animator scale 0 snaps it, nothing can stay lit).
 */
@Stable
internal class DockPress {
    val source = MutableInteractionSource()
    val glow = Animatable(0f)
    /** The press began on the already active tab: the capsule brightens instead of a disc appearing. */
    var onActive by mutableStateOf(false)
}

@Composable
internal fun rememberDockPress(active: () -> Boolean = { false }): DockPress {
    val press = remember { DockPress() }
    val isActive by rememberUpdatedState(active)
    LaunchedEffect(press) {
        var fadeIn: Job? = null
        press.source.interactions.collect { interaction ->
            when (interaction) {
                is PressInteraction.Press -> { press.onActive = isActive(); fadeIn = launch { press.glow.animateTo(1f, tween(90)) } }
                is PressInteraction.Release, is PressInteraction.Cancel -> { val own = fadeIn; launch {
                    own?.join()
                    if (fadeIn === own) press.glow.animateTo(0f, tween(150, delayMillis = 60)) // a newer press owns the glow
                } }
            }
        }
    }
    return press
}

/** Keyboard/switch-access focus (TalkBack draws its own box): a 2 dp accent ring fading in 150 ms; touch never focuses. */
@Composable
internal fun focusRing(press: DockPress): State<Float> {
    val focused by press.source.collectIsFocusedAsState()
    return animateFloatAsState(if (focused) 1f else 0f, tween(150), label = "Dock focus ring")
}

/** Draws the 40 dp press disc ([disc]) and the focus ring in the capsule's shape: [width] × 40 dp, radius 20, centred. */
internal fun Modifier.dockFeedback(press: DockPress, ring: State<Float>, color: Color, disc: Boolean, width: Dp = 40.dp) = drawBehind {
    val h = 40.dp.toPx()
    val glow = press.glow.value
    if (disc && glow > 0f && !press.onActive) drawCircle(color.copy(alpha = .10f * glow), h / 2)
    val r = ring.value
    if (r > 0f) {
        val stroke = 2.dp.toPx()
        val w = width.toPx().coerceAtMost(size.width)
        drawRoundRect(color.copy(alpha = r), Offset((size.width - w + stroke) / 2, (size.height - h + stroke) / 2),
            Size(w - stroke, h - stroke), CornerRadius((h - stroke) / 2), style = Stroke(stroke))
    }
}

@Composable
fun BottomDock(tab: Int, select: (Int) -> Unit, state: DockState, hasItem: Boolean,
    playback: AccentState, modifier: Modifier = Modifier, dockTint: Float = .12f, mini: @Composable () -> Unit) {
    val fold by dockFold(state, hasItem)
    val queued by animateFloatAsState(if (hasItem) 1f else 0f,
        tween(if (hasItem) 400 else 300, easing = CubicBezierEasing(.05f, .7f, .1f, 1f)), label = "Dock queue")
    val tint by animateFloatAsState(dockTint, tween(450), label = "Dock courtesy")
    val dock = playback.tinted(tint)
    Column(modifier.fillMaxWidth().drawBehind {
        val height = 240.dp.toPx()
        drawRect(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color.Transparent, Color(0xE008090A)), -height, size.height),
            topLeft = Offset(0f, -height), size = androidx.compose.ui.geometry.Size(size.width, size.height + height))
    }.navigationBarsPadding().padding(bottom = 4.dp)
        .testTag("dockB")) {
        DockSurface(dock, Modifier.padding(horizontal = 8.dp).widthIn(max = DockMaxWidth).fillMaxWidth().align(Alignment.CenterHorizontally)) {
            Column {
                val chipPress = rememberDockPress()
                val chipRing = focusRing(chipPress)
                if (queued > 0f) Row(Modifier.height(56.dp * queued).clip(RoundedCornerShape(24.dp)), verticalAlignment = Alignment.CenterVertically) {
                    if (fold > 0f) Box(Modifier.width(48.dp * fold).height(56.dp).graphicsLayer { alpha = fold }
                        .clickable(chipPress.source, indication = null, onClickLabel = "Show navigation") { state.expand() }
                        .dockFeedback(chipPress, chipRing, Ink.secondary, disc = false).testTag("dockChip")
                        .semantics { contentDescription = "${labels[tab]}. Show navigation" }, contentAlignment = Alignment.Center) {
                        FoldedChipFace(tab, chipPress)
                    }
                    Box(Modifier.weight(1f).graphicsLayer { alpha = queued; translationY = (1f - queued) * -10.dp.toPx() }) { mini() }
                }
                Box(Modifier.height(FoldedRowHeight * (1f - fold)).clip(RoundedCornerShape(24.dp)).graphicsLayer {
                    alpha = (1f - fold * 2).coerceAtLeast(0f); translationY = fold * 14.dp.toPx()
                // hideFromAccessibility hides only its own node; clearAndSetSemantics drops the five tabs as well.
                }.then(if (fold > .5f) Modifier.clearAndSetSemantics { hideFromAccessibility() } else Modifier)) {
                    NavigationRow(tab, select, playback, state)
                }
            }
        }
    }
}

@Composable
private fun NavigationRow(tab: Int, select: (Int) -> Unit, accent: AccentState, state: DockState) {
    // A fold (touch mode) leaves no focus behind in the hidden row: arrow keys would walk tabs nobody can see.
    val focusManager = LocalFocusManager.current
    LaunchedEffect(state.collapsed, state.focused) { if (state.collapsed && state.focused) focusManager.clearFocus() }
    BoxWithConstraints(Modifier.fillMaxWidth().height(52.dp).selectableGroup().onFocusChanged { state.focusChanged(it.hasFocus) }) {
        val inactive = if (maxWidth < 328.dp) 48.dp else 52.dp
        val measurer = androidx.compose.ui.text.rememberTextMeasurer()
        val labelWidth = with(LocalDensity.current) { measurer.measure(labels[tab], SegnoType.label).size.width.toDp() }
        val desired = labelWidth + 53.dp
        val showLabel = maxWidth >= desired + inactive * 4
        val targetWidth = if (showLabel) desired else 48.dp
        val active by animateDpAsState(targetWidth, tween(300), label = "Pill width")
        val gap = ((maxWidth - inactive * 4 - targetWidth) / 6).coerceAtLeast(0.dp)
        val x by animateDpAsState(gap + (inactive + gap) * tab, tween(300, easing = CubicBezierEasing(.2f, 0f, 0f, 1f)), label = "Tab pill")
        val presses = List(labels.size) { index -> rememberDockPress { index == tab } }
        Box(Modifier.offset(x, 6.dp).width(active).height(40.dp).selectedWash(accent, presses[tab]))
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            labels.forEachIndexed { index, label ->
                val itemWidth by animateDpAsState(if (index == tab) targetWidth else inactive, tween(300), label = "Tab width")
                val press = presses[index]
                Row(Modifier.width(itemWidth).height(48.dp)
                    .selectable(index == tab, press.source, indication = null, role = Role.Tab, onClick = { select(index); state.settle() })
                    .dockFeedback(press, focusRing(press), accent.text, disc = true, width = if (index == tab) itemWidth else 40.dp)
                    .semantics { contentDescription = label }.testTag("navLabel-$index"),
                    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    Icon(icons[index], null, Modifier.size(24.dp), tint = if (index == tab) accent.text else Ink.secondaryOpaque)
                    AnimatedVisibility(index == tab && showLabel, enter = fadeIn(tween(150, delayMillis = 150)), exit = fadeOut(tween(100))) {
                        Text(label, Modifier.padding(start = 5.dp).clearAndSetSemantics {}, style = SegnoType.label, color = accent.text, maxLines = 1)
                    }
                }
            }
        }
    }
}

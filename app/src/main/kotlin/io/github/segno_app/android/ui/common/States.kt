package io.github.segno_app.android.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import io.github.segno_app.android.ui.theme.SegnoType
import io.github.segno_app.android.ui.theme.Ink
import io.github.segno_app.android.ui.theme.SurfaceHigh
import io.github.segno_app.android.ui.theme.LocalSegnoAccent

/**
 * Empty and error screens: a block centred at 40 % of the window height with a 48 dp icon, an `item` title,
 * a one-line `detail` body, an optional tonal action (Retry for errors) and [secondary] below it (the offer block's Retry).
 */
@Composable
fun StateBlock(icon: ImageVector, title: String, body: String? = null, action: String? = null,
    onAction: () -> Unit = {}, modifier: Modifier = Modifier, compact: Boolean = false, tag: String = "stateBlock",
    actionTag: String = "stateAction", secondary: @Composable ColumnScope.() -> Unit = {}) {
    val height = if (compact) Modifier.padding(vertical = 24.dp) else Modifier.height(LocalWindowInfo.current.containerDpSize.height * 0.6f)
    Box(modifier.fillMaxWidth().then(height).testTag(tag), contentAlignment = Alignment.Center) {
        Column(Modifier.padding(horizontal = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, null, Modifier.size(48.dp), tint = Ink.tertiary)
            Text(title, Modifier.padding(top = 12.dp).semantics { heading() }, style = SegnoType.item, textAlign = TextAlign.Center)
            if (body != null) Text(body, Modifier.padding(top = 4.dp), style = SegnoType.detail, color = Ink.secondary, textAlign = TextAlign.Center)
            if (action != null) FilledTonalButton(onClick = onAction, Modifier.padding(top = 16.dp).testTag(actionTag)) { Text(action) }
            secondary()
        }
    }
}

/** Static (no shimmer) placeholder square or bar. */
@Composable
fun Skeleton(modifier: Modifier, radius: Dp) {
    Box(modifier.clip(RoundedCornerShape(radius)).background(SurfaceHigh).testTag("skeleton"))
}

/** Two 10 dp text bars at 60 % / 40 % width. */
@Composable
fun SkeletonText(modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Skeleton(Modifier.fillMaxWidth(.6f).height(10.dp), 3.dp)
        Skeleton(Modifier.fillMaxWidth(.4f).height(10.dp), 3.dp)
    }
}

/** 2 dp indeterminate line that appears only if loading takes longer than 400 ms. */
@Composable
fun DelayedProgress(active: Boolean, modifier: Modifier = Modifier) {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(active) { visible = false; if (active) { delay(400); visible = true } }
    if (active && visible) LinearProgressIndicator(modifier.fillMaxWidth().height(2.dp).testTag("delayedProgress"),
        color = LocalSegnoAccent.current.raw, trackColor = Color.White.copy(alpha = .08f))
}

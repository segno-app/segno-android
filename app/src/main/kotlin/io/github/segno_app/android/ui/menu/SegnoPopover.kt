package io.github.segno_app.android.ui.menu

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.segno_app.android.ui.theme.SegnoType
import io.github.segno_app.android.ui.theme.Ink
import io.github.segno_app.android.ui.theme.LocalSegnoAccent

/**
 * The one popover component for app chrome menus (Queue ⋮):
 * one accent-tinted container (radius 18, 248 dp), 48 dp rows with a 20 dp icon, hairline groups. A running action
 * gets a 64 dp row with a bar and a stop button ([PopoverProgressItem]).
 */
@Composable
internal fun SegnoPopover(expanded: Boolean, onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit) {
    DropdownMenu(expanded, onDismiss, Modifier.width(248.dp).testTag("popover"), shape = RoundedCornerShape(18.dp),
        containerColor = MaterialTheme.colorScheme.surfaceTint, border = BorderStroke(1.dp, Color.White.copy(alpha = .08f)),
        tonalElevation = 0.dp, shadowElevation = 8.dp, content = content)
}

@Composable
internal fun PopoverItem(label: String, icon: ImageVector, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    line: String? = null) {
    Row(modifier.fillMaxWidth().heightIn(min = if (line == null) 48.dp else 64.dp)
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(20.dp).alpha(if (enabled) 1f else .5f), tint = Ink.secondary)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f).alpha(if (enabled) 1f else .5f)) {
            Text(label, style = SegnoType.row, color = Ink.primary)
            if (line != null) Text(line, style = SegnoType.detail, color = Ink.secondary)
        }
    }
}

@Composable
internal fun PopoverDivider() = HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), thickness = 1.dp,
    color = Color.White.copy(alpha = .09f))

/** The running download row: accent label, a 3 dp bar (or a second line), and × to stop it. */
@Composable
internal fun PopoverProgressItem(label: String, icon: ImageVector, progress: Float?, line: String?, stopLabel: String, onStop: () -> Unit,
    modifier: Modifier = Modifier) {
    val accent = MaterialTheme.colorScheme.primary
    Row(modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(20.dp), tint = accent)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(label, style = SegnoType.row, color = accent, fontWeight = FontWeight.SemiBold)
            if (line != null && line.isNotEmpty()) Text(line, style = SegnoType.detail, color = Ink.secondary)
            else if (progress != null) LinearProgressIndicator({ progress }, Modifier.padding(top = 6.dp).fillMaxWidth().height(3.dp),
                color = LocalSegnoAccent.current.raw, trackColor = Color.White.copy(alpha = .12f), drawStopIndicator = {}, gapSize = 0.dp)
        }
        IconButton(onClick = onStop, Modifier.testTag("popoverStop")) { Icon(Icons.Filled.Close, stopLabel, tint = Ink.secondary) }
    }
}

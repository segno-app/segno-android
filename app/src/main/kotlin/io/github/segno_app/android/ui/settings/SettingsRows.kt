package io.github.segno_app.android.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import io.github.segno_app.android.ui.common.CapsText
import io.github.segno_app.android.ui.theme.SegnoType
import io.github.segno_app.android.ui.theme.Ink

// Grouped Settings tokens, shared by Settings, About and the preview-only developer rows.
/** Dimmed text that still has to be read (the account's "http://"): at least 4.5:1 on the card. */
internal val SettingsTextDim = Ink.primary.copy(alpha = .54f)
internal val SettingsCardColor = Color(0xFF16191D).copy(alpha = .9f)
private val Hairline = Color.White.copy(alpha = .06f)

/** The one heading style of the grouped Settings (a section label above a card): `caps`. */
@Composable
internal fun SettingsGroupLabel(text: String, top: Int = 16) {
    CapsText(text, Modifier.padding(start = 24.dp, end = 24.dp, top = top.dp, bottom = 6.dp).semantics { heading() })
}

/** A rounded card of rows; rows are separated by [SettingsRowDivider]. */
@Composable
internal fun SettingsCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(SettingsCardColor), content = content)
}

@Composable
internal fun SettingsRowDivider() = HorizontalDivider(thickness = 1.dp, color = Hairline)

/** The leading icon tile of a settings row; also used by the Songs cached ahead slider row (RA-1) so titles line up. */
@Composable
internal fun SettingsIconTile(icon: ImageVector) =
    Box(Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).background(io.github.segno_app.android.ui.theme.SurfaceHighest), Alignment.Center) {
        Icon(icon, null, Modifier.size(20.dp), tint = Ink.primary)
    }

/**
 * One row: a leading icon tile, a title with a subtitle, and a trailing part (switch, chevron, buttons).
 * [onClick] makes the whole row tappable; [chevron] marks a row that opens a page.
 */
@Composable
internal fun SettingsRow(
    title: AnnotatedString, modifier: Modifier = Modifier, icon: ImageVector, subtitle: String,
    onClick: (() -> Unit)? = null, chevron: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick)
            // A row that only shows information (the account) is read as one item, title and subtitle together.
            else Modifier.semantics(mergeDescendants = true) {})
        .heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        SettingsIconTile(icon)
        Column(Modifier.weight(1f)) {
            Text(title, style = SegnoType.item, color = Ink.primary)
            Text(subtitle, style = SegnoType.detail, color = Ink.secondary)
        }
        trailing?.invoke()
        if (chevron) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Ink.tertiary)
    }
}

@Composable
internal fun SettingsRow(
    title: String, modifier: Modifier = Modifier, icon: ImageVector, subtitle: String,
    onClick: (() -> Unit)? = null, chevron: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
) = SettingsRow(AnnotatedString(title), modifier, icon, subtitle, onClick, chevron, trailing)

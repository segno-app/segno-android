package io.github.segno_app.android.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.segno_app.android.ui.theme.SegnoType
import io.github.segno_app.android.ui.theme.Ink
import io.github.segno_app.android.ui.theme.LocalSegnoAccent

/*
 * One bottom-sheet style: the album context menu is the reference. A neutral
 * surface, a 21 sp header with a muted line, plain 24 dp icons in the muted text colour (no tiles), and the selected row
 * as a rounded tonal row in the album's container colour with a check in the album primary. The album accent only on
 * active or tappable things (Resume, "Playing on …", checks); everything else neutral.
 */

/** The album menu's sheet colour. */
val SheetSurface = io.github.segno_app.android.ui.theme.SurfaceLow

/** Title in `appbar`, the optional line under it in `body`, secondary. */
@Composable
fun SheetTitle(title: String, line: String? = null, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 12.dp)) {
        Text(title, Modifier.semantics { heading() }, style = SegnoType.appbar, color = Ink.primary)
        if (line != null) Text(line, Modifier.padding(top = 2.dp), style = SegnoType.body, color = Ink.secondary)
    }
}

/**
 * A sheet row's frame, before its `clickable`: inset 8 dp and rounded 16 dp, so the selected row shows on the album's wash
 * (design language §3: `raw` at `washOpacity`, AccentTheme around the sheet); its label and icon are then `text`
 * ([sheetRowInk]). The row's content then pads 12 dp (20 dp from the edge).
 */
@Composable
fun Modifier.sheetRow(selected: Boolean): Modifier = padding(horizontal = 8.dp).clip(RoundedCornerShape(16.dp))
    .background(if (selected) LocalSegnoAccent.current.wash else Color.Transparent)

/** A sheet row's label and icon: the accent's `text` on the selected row's wash, else [otherwise]. */
@Composable
fun sheetRowInk(selected: Boolean, otherwise: Color): Color = if (selected) LocalSegnoAccent.current.text else otherwise

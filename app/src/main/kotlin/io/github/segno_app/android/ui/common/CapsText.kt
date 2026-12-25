package io.github.segno_app.android.ui.common

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import io.github.segno_app.android.ui.theme.SegnoType
import io.github.segno_app.android.ui.theme.Ink

/**
 * A `caps` section heading (design language §1: ALL CAPS on every size). Only the drawing is uppercase:
 * the node's text semantics are [text] in its own case, set on the modifier so they replace the drawn text on the same
 * node (one value, as in [TrackDuration]); TalkBack reads it once and tests match it. [modifier]'s own semantics
 * (heading, test tag) and the text's layout action are kept.
 */
@Composable
fun CapsText(text: String, modifier: Modifier = Modifier, color: Color = Ink.secondary) {
    Text(text.uppercase(), modifier.semantics { this.text = AnnotatedString(text) }, color = color,
        style = SegnoType.caps, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

package io.github.segno_app.android.ui.common

import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import io.github.segno_app.android.ui.player.playbackTime
import io.github.segno_app.android.ui.theme.SegnoType

/**
 * A row's duration in `small` (design language §1). Reserve the same trailing column even for missing durations; a longer text widens it. The reserve is 48 sp, but
 * Android's non-linear font scaling grows 48 sp less than the text (at 2.0, "0:02" was cut to "0:0"), so it is a
 * minimum, never a cap. A11Y-1 X4: [seconds] makes TalkBack say "3 minutes 46 seconds" instead of "3:46" ([spokenDuration]);
 * [said] replaces those words (the album's resume row, wide-layouts §2).
 */
@Composable
internal fun TrackDuration(text: String, color: Color, modifier: Modifier = Modifier, seconds: Long? = null, said: String? = null) {
    val width = with(LocalDensity.current) { 48.sp.toDp() }
    val spoken = said ?: spokenDuration(seconds)?.takeIf { text.isNotEmpty() }
    // The spoken words replace the drawn text in semantics (the text layout stays available to tests).
    Text(text, modifier.widthIn(min = width).then(if (spoken != null) Modifier.spokenText(spoken) else Modifier), color = color, maxLines = 1, textAlign = TextAlign.End,
        style = SegnoType.small)
}

/** A track's duration of [seconds] as "3:46" ([playbackTime]), said as "3 minutes 46 seconds"; nothing when it is unknown. */
@Composable
internal fun TrackDuration(seconds: Long?, color: Color, modifier: Modifier = Modifier) =
    TrackDuration(seconds?.let { playbackTime(it * 1000) }.orEmpty(), color, modifier, seconds = seconds)

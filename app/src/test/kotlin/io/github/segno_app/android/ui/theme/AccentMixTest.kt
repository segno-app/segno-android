package io.github.segno_app.android.ui.theme

import androidx.compose.ui.graphics.Color
import io.github.segno_app.core.accent.AccentKind
import io.github.segno_app.core.accent.AccentPalette
import io.github.segno_app.core.accent.ArtworkColor
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * BP-ACC-03: between a coloured cover (white glyph) and a grey one (dark glyph on near-white) the glyph is not
 * faded against its fill, which would make it vanish mid-way; it steps to the new Segno value when the fill is halfway.
 * Segno v0.32.0 golden rows #C74A47 chromatic and #5D5D5D neutral.
 */
class AccentMixTest {
    private fun hex(value: String) = ArtworkColor.parse(value)!!
    private val red = AccentState.of(AccentPalette(AccentKind.chromatic, hex("#C74A47"), hex("#C8635E"), hex("#EC928B"),
        hex("#FFFFFF"), .16, hex("#B25350"), 1.0))
    private val grey = AccentState.of(AccentPalette(AccentKind.neutral, hex("#5D5D5D"), hex("#D7D7D7"), hex("#B4B4B4"),
        hex("#272727"), .16, hex("#999999"), .5))

    @Test fun onAccentStepsAtHalfwayWhileTheFillFades() {
        assertEquals(Color.White, red.onAccent)
        for (f in listOf(0f, .25f, .49f)) assertEquals("at $f", red.onAccent, red.mix(grey, f).onAccent)
        for (f in listOf(.5f, .75f, 1f)) assertEquals("at $f", grey.onAccent, red.mix(grey, f).onAccent)
        assertEquals(srgbLerp(red.fill, grey.fill, .3f), red.mix(grey, .3f).fill)
    }
}

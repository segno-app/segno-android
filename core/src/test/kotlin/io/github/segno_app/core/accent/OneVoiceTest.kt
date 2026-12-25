package io.github.segno_app.core.accent

import org.junit.Assert.*
import org.junit.Test

class OneVoiceTest {
    private fun color(hex: String) = ArtworkColor.parse(hex)!!
    /** A palette whose `raw` is [raw]; the courtesy guard reads nothing else. */
    private fun palette(raw: String) = AccentPalette.brand.copy(kind = AccentKind.chromatic, raw = color(raw))

    /** The One Voice courtesy goldens (hue wrap and the 45° boundary). */
    @Test fun courtesyMatchesConceptGoldensIncludingHueWrapAndBoundary() {
        javaClass.getResourceAsStream("/one-voice/roles.csv")!!.bufferedReader().useLines { lines ->
            lines.filterNot { it.startsWith("# ") }.forEach { line ->
                val (play, view, clash) = line.split(',')
                assertEquals(line, if (clash.toBoolean()) .05f else .12f, OneVoice.dockTint(palette(play), palette(view)), 0f)
            }
        }
    }

    @Test fun theClientsOpacitiesAndAnAbsentAlbum() {
        assertEquals(.12f, OneVoice.dockTint(palette("#C8635E"), null), 0f)
        assertEquals(.12f, OneVoice.dockTint(palette("#C8635E"), palette("#C8635E")), 0f)
        assertEquals(listOf(.24f, .28f, .30f, .12f, .14f),
            listOf(OneVoice.PageDye, OneVoice.PlayerDye, OneVoice.HomeGlow, OneVoice.HomeArtwork, OneVoice.PlayerGlow))
    }
}

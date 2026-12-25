package io.github.segno_app.android.ui.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color
import io.github.segno_app.core.accent.AccentKind
import io.github.segno_app.core.accent.AccentPalette
import io.github.segno_app.core.accent.ArtworkColor
import java.io.File
import org.junit.Assert.*
import org.junit.Test

/**
 * FX-5 item 1 addendum: Material component defaults follow the resolver's accent. Nothing picks up brand gold or
 * Material's default lavender implicitly. No UI slot is explicitly brand gold.
 */
class ThemeLeakTest {
    private val material = darkColorScheme()
    private fun hex(value: String) = ArtworkColor.parse(value)!!
    private val green = AccentState.of(AccentPalette(AccentKind.chromatic, hex("#2E8F3A"), hex("#389E42"), hex("#7FD083"),
        hex("#FFFFFF"), .16, hex("#2F8538"), 1.0))
    private val sources = File("src/main/kotlin").walkTopDown().filter { it.extension == "kt" }
        .associate { it.relativeTo(File("src/main/kotlin/io/github/segno_app/android/ui")).path to it.readText() }

    @Test fun everyAccentSlotComesFromTheAccentNeverBrandOrMaterialDefaults() {
        val scheme = segnoColorScheme(green)
        val slots = mapOf("primary" to scheme.primary, "onPrimary" to scheme.onPrimary, "primaryContainer" to scheme.primaryContainer,
            "secondary" to scheme.secondary, "secondaryContainer" to scheme.secondaryContainer, "tertiary" to scheme.tertiary,
            "tertiaryContainer" to scheme.tertiaryContainer, "surfaceTint" to scheme.surfaceTint, "inversePrimary" to scheme.inversePrimary)
        val defaults = with(material) { setOf(primary, onPrimary, primaryContainer, secondary, secondaryContainer, tertiary,
            tertiaryContainer, surfaceTint, inversePrimary) }
        slots.forEach { (name, color) ->
            assertNotEquals("$name is brand gold", androidx.compose.ui.graphics.Color(0xFFD19433), color)
            assertFalse("$name is a Material default", color in defaults)
        }
        assertEquals(green.text, scheme.primary); assertEquals(green.wash, scheme.secondaryContainer)
        assertEquals(green.text, scheme.inversePrimary)
        // BP-ACC-03: the filled-control pair is `fill` with `onAccent`; content on a `text` fill stays dark (white is `onAccent`).
        assertEquals(hex("#2E8F3A").composeColor(), green.fill)
        assertEquals(green.fill, scheme.primaryContainer); assertEquals(green.onAccent, scheme.onPrimaryContainer)
        assertEquals(Color.Black.copy(alpha = .82f), scheme.onPrimary)
        assertEquals(green.text, scheme.tertiary); assertEquals(green.surface, scheme.surfaceTint)
    }

    @Test fun neutralSurfacesAreTheSpecGreysNotMaterialLavender() {
        val scheme = segnoColorScheme(green)
        with(material) {
            for ((name, pair) in mapOf("surfaceVariant" to (scheme.surfaceVariant to surfaceVariant),
                "surfaceContainer" to (scheme.surfaceContainer to surfaceContainer),
                "surfaceContainerHigh" to (scheme.surfaceContainerHigh to surfaceContainerHigh),
                "surfaceContainerHighest" to (scheme.surfaceContainerHighest to surfaceContainerHighest),
                "outline" to (scheme.outline to outline), "outlineVariant" to (scheme.outlineVariant to outlineVariant)))
                assertNotEquals("$name keeps the Material default", pair.second, pair.first)
        }
    }

    @Test fun withoutASessionTheSchemeIsTheBrandFallbackNotGold() {
        val scheme = segnoColorScheme(AccentState.of(AccentPalette.brand))
        assertNotEquals(androidx.compose.ui.graphics.Color(0xFFD19433), scheme.primary)
        assertEquals(AccentState.of(AccentPalette.brand).text, scheme.primary)
    }

    @Test fun noBrandGoldIsReachableThroughUiCode() {
        assertTrue(sources.size > 20)
        // A colour scheme or MaterialTheme is only built in the theme package (nothing reintroduces Material defaults).
        sources.filterKeys { !it.startsWith("theme/") }.forEach { (path, text) ->
            assertFalse("$path builds a colour scheme", Regex("""\b(dark|light)ColorScheme\(""").containsMatchIn(text))
            assertFalse("$path builds a MaterialTheme", Regex("""\bMaterialTheme\(""").containsMatchIn(text))
        }
        assertTrue("Gold UI literal removed", sources.filterValues { it.contains("0xFFD19433", ignoreCase = true) }.isEmpty())
        assertTrue("BrandTheme removed", sources.filterValues { it.contains("BrandTheme") }.isEmpty())
        // The library shell and the player layer put every screen under the resolver's accent.
        assertTrue(sources.getValue("LibraryShell.kt").contains("AccentTheme(pageAccent)"))
        // Mini player, Now Playing and queue sheet.
        assertEquals(3, Regex("""AccentTheme\(accent\)""").findAll(sources.getValue("player/PlayerLayer.kt")).count())
    }
}

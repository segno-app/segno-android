package io.github.segno_app.core.segno

import io.github.segno_app.core.accent.AccentKind
import io.github.segno_app.core.accent.AccentPalette
import io.github.segno_app.core.accent.ArtworkColor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/**
 * §6.7: the one place a Segno `accent` object becomes an [AccentPalette] (version 2, BP-ACC-02 and -03). [accent] is the
 * object's JSON text as the index stores it (`idx_albums.accent`, …; null or `null` when the server sent none); [coverId]
 * is the cover of the object that carries it. Null means "no accent": the caller shows the brand fallback. An object
 * without a valid palette (a `version: 1` object, briefly after a Segno upgrade) counts as no accent (a `brand` one as
 * the brand).
 */
object SegnoAccent {
    const val ALGORITHM = "segno-artwork-accent"

    fun parse(accent: String?, coverId: String?): AccentPalette? {
        if (accent == null || coverId == null) return null
        val obj = try { Json.parseToJsonElement(accent) as? JsonObject } catch (_: Exception) { null } ?: return null
        // Any `version` is accepted (Segno is the source); only the algorithm must match.
        if (obj.text("algorithm") != ALGORITHM || obj.text("coverId") != coverId) return null
        return palette(obj)
    }

    /**
     * `GET /server` `accents` (§3.6, §6.7): its `fallback`, the brand colour's palette for objects without a cover. A server
     * that lists no `accents` (or no valid fallback) gets [AccentPalette.brand], the same values.
     */
    fun fallback(accents: ServerInfo.AccentsInfo?): AccentPalette =
        (accents?.fallback as? JsonObject)?.takeIf { it.text("algorithm") == ALGORITHM }?.let(::palette) ?: AccentPalette.brand

    /**
     * The palette of [obj], as the Mac reads it (`SegnoAccentWire.palette`): a kind the app does not know, or none, is painted
     * like a chromatic one; without a valid served palette (a `version: 1` object, a missing or invalid colour or strength)
     * a `brand` object is still the brand and anything else is no accent. `washOpacity` (which the Mac does not read) is
     * taken when valid, else Segno's constant .16 ([AccentPalette.brand]); it never rejects a palette.
     */
    private fun palette(obj: JsonObject): AccentPalette? {
        val kind = AccentKind.entries.firstOrNull { it.name == obj.text("kind") } ?: AccentKind.chromatic
        return served(obj, kind) ?: AccentPalette.brand.takeIf { kind == AccentKind.brand }
    }

    private fun served(obj: JsonObject, kind: AccentKind): AccentPalette? {
        val backdrop = obj["backdrop"] as? JsonObject ?: return null
        return AccentPalette(kind,
            color = obj.color("color") ?: return null,
            raw = obj.color("raw") ?: return null,
            text = obj.color("text") ?: return null,
            onAccent = obj.color("onAccent") ?: return null,
            washOpacity = obj.fraction("washOpacity") ?: AccentPalette.brand.washOpacity,
            backdrop = backdrop.color("color") ?: return null,
            backdropStrength = backdrop.fraction("strength") ?: return null)
    }

    private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.color(name: String) = text(name)?.let(ArtworkColor::parse)
    /** A number in 0…1 (an opacity or a strength factor). */
    private fun JsonObject.fraction(name: String): Double? =
        (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.takeIf { it in 0.0..1.0 }
}

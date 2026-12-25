package io.github.segno_app.core.segno

import io.github.segno_app.core.accent.AccentKind
import io.github.segno_app.core.accent.AccentPalette
import io.github.segno_app.core.accent.ArtworkColor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * §6.7 "Palette", version 2, BP-ACC-02 and -03: [SegnoAccent.parse], the one place a Segno `accent` object becomes an
 * [AccentPalette], and [SegnoAccent.fallback], `GET /server` `accents.fallback`. Every rejection is null (the caller
 * shows the brand fallback). Synthetic cover ids.
 */
class SegnoAccentTest {
    /** The §6.7 example object. */
    private val example = """{ "algorithm": "segno-artwork-accent", "version": 2, "coverId": "cv_1", "kind": "chromatic",
        "color": "#C74A47", "rgb": [0.7803921568627451, 0.2901960784313726, 0.2784313725490196],
        "raw": "#C8635E", "text": "#EC928B", "onAccent": "#FFFFFF", "washOpacity": 0.16,
        "backdrop": { "color": "#B25350", "strength": 1.0 } }"""

    private fun hex(value: String) = ArtworkColor.parse(value)!!

    private fun accent(
        coverId: String? = "cv_1", kind: String? = "chromatic", color: String? = "\"#C74A47\"", raw: String? = "\"#C8635E\"",
        text: String? = "\"#EC928B\"", onAccent: String? = "\"#FFFFFF\"", wash: String? = "0.16", backdrop: String? = """{"color":"#B25350","strength":0.6}""",
        algorithm: String? = "segno-artwork-accent", version: Int = 2,
    ): String = listOfNotNull(
        algorithm?.let { """"algorithm":"$it"""" }, """"version":$version""", coverId?.let { """"coverId":"$it"""" },
        kind?.let { """"kind":"$it"""" }, color?.let { """"color":$it""" }, """"rgb":[0.78,0.29,0.28]""",
        raw?.let { """"raw":$it""" }, text?.let { """"text":$it""" }, onAccent?.let { """"onAccent":$it""" },
        wash?.let { """"washOpacity":$it""" }, backdrop?.let { """"backdrop":$it""" },
    ).joinToString(",", "{", "}")

    @Test fun theContractExampleGivesItsWholePalette() {
        assertEquals(AccentPalette(AccentKind.chromatic, hex("#C74A47"), hex("#C8635E"), hex("#EC928B"), hex("#FFFFFF"), .16,
            hex("#B25350"), 1.0), SegnoAccent.parse(example, "cv_1"))
    }

    /**
     * BP-ACC-03: a filled control is `color` on a coloured cover and `raw` on a grey one, with `onAccent` on it. Golden rows
     * of Segno v0.32.0's `palette_test.go`: #C74A47 chromatic, #E8D44A light chromatic (Segno's dark glyph, painted on
     * `color`; a `PaletteOf` input only, the selector clamps `color` to OKLab L ≤ 0.62), #5D5D5D neutral, #595E67 tintedNeutral, #2B7A82 brand.
     */
    @Test fun theFillIsColorOnColouredCoversAndRawOnGreyOnes() {
        val chromatic = SegnoAccent.parse(example, "cv_1")!!
        assertEquals(listOf("#C74A47", "#FFFFFF"), listOf(chromatic.fill.hex, chromatic.onAccent.hex))
        val grey = SegnoAccent.parse(accent(kind = "neutral", color = "\"#5D5D5D\"", raw = "\"#D7D7D7\"", text = "\"#B4B4B4\"",
            onAccent = "\"#272727\"", backdrop = """{"color":"#999999","strength":0.5}"""), "cv_1")!!
        assertEquals(listOf("#D7D7D7", "#272727"), listOf(grey.fill.hex, grey.onAccent.hex))
        val light = SegnoAccent.parse(accent(color = "\"#E8D44A\"", raw = "\"#B0A02E\"", text = "\"#BDB059\"",
            onAccent = "\"#201D08\"", backdrop = """{"color":"#B2A650","strength":1.0}"""), "cv_1")!!
        assertEquals(listOf("#E8D44A", "#201D08"), listOf(light.fill.hex, light.onAccent.hex))
        val tinted = SegnoAccent.parse(accent(kind = "tintedNeutral", color = "\"#595E67\"", raw = "\"#D2D8E2\"",
            text = "\"#AFB4BF\"", onAccent = "\"#262729\"", backdrop = """{"color":"#848C99","strength":0.7}"""), "cv_1")!!
        assertEquals(listOf("#D2D8E2", "#262729"), listOf(tinted.fill.hex, tinted.onAccent.hex))
        val unknown = SegnoAccent.parse(accent(kind = "vivid", color = "\"#356381\"", raw = "\"#5E8CAC\""), "cv_1")!!
        assertEquals("an unknown kind fills like a chromatic one", "#356381", unknown.fill.hex)
        val brand = SegnoAccent.parse(accent(kind = "brand", color = "\"#2B7A82\"", raw = "\"#47949C\""), "cv_1")!!
        assertEquals("#2B7A82", brand.fill.hex)
        assertEquals("the built-in brand kind fills with its colour", "#2B7A82", AccentPalette.brand.fill.hex)
    }

    @Test fun everyFieldIsTakenAsServed() {
        val parsed = SegnoAccent.parse(accent(kind = "tintedNeutral", wash = "0.2"), "cv_1")!!
        assertEquals(AccentKind.tintedNeutral, parsed.kind)
        assertEquals(.2, parsed.washOpacity, 0.0)
        assertEquals(.6, parsed.backdropStrength, 0.0)
        assertEquals("#B25350", parsed.backdrop.hex)
    }

    /** §6.7: `brand` objects carry the brand colour's palette; it is kept as served. */
    @Test fun aBrandObjectKeepsKindBrandAndItsPalette() {
        val parsed = SegnoAccent.parse(accent(kind = "brand", color = "\"#2B7A82\"", raw = "\"#47949C\"", text = "\"#68BEC7\"",
            backdrop = """{"color":"#3A7B82","strength":1}"""), "cv_1")
        assertEquals(AccentPalette.brand, parsed)
    }

    /** As the Mac's `SegnoAccentWire`: a version 1 object is no accent, a version 1 `brand` object is still the brand. */
    @Test fun aVersionOneObjectWithoutThePaletteIsNoAccentUnlessItIsTheBrand() {
        val v1 = """{"algorithm":"segno-artwork-accent","version":1,"coverId":"cv_1","kind":"chromatic","color":"#C84A52",
            "rgb":[0.78,0.29,0.32]}"""
        assertNull(SegnoAccent.parse(v1, "cv_1"))
        assertEquals(AccentPalette.brand, SegnoAccent.parse(v1.replace("chromatic", "brand"), "cv_1"))
        assertEquals("a brand object with a broken palette", AccentPalette.brand,
            SegnoAccent.parse(accent(kind = "brand", raw = null), "cv_1"))
    }

    @Test fun aMissingOrNullAccentIsNull() {
        assertNull(SegnoAccent.parse(null, "cv_1"))
        assertNull(SegnoAccent.parse("null", "cv_1"))
        assertNull(SegnoAccent.parse("""{"algorithm":"segno-artwork-accent",""", "cv_1"))
    }

    @Test fun anotherAlgorithmOrNoneIsNull() {
        assertNull(SegnoAccent.parse(accent(algorithm = "other-accent"), "cv_1"))
        assertNull(SegnoAccent.parse(accent(algorithm = null), "cv_1"))
    }

    @Test fun anAccentOfAnotherCoverIsNull() {
        assertNull(SegnoAccent.parse(accent(coverId = "cv_2"), "cv_1"))
        assertNull("no coverId in the object", SegnoAccent.parse(accent(coverId = null), "cv_1"))
        assertNull("the object has no cover", SegnoAccent.parse(accent(), null))
    }

    /** As the Mac's `SegnoAccentWire`: a kind the app does not know (a later Segno), or none, paints like a chromatic one. */
    @Test fun anUnknownOrMissingKindPaintsAsChromaticWithItsPalette() {
        val chromatic = SegnoAccent.parse(accent(), "cv_1")
        assertEquals(AccentKind.chromatic, chromatic?.kind)
        assertEquals(chromatic, SegnoAccent.parse(accent(kind = "vivid"), "cv_1"))
        assertEquals(chromatic, SegnoAccent.parse(accent(kind = null), "cv_1"))
        assertNull("an unknown kind without a palette is no accent", SegnoAccent.parse(accent(kind = "vivid", raw = null), "cv_1"))
    }

    /** The Mac does not read `washOpacity`: a missing or invalid one takes Segno's .16 and never rejects the palette. */
    @Test fun aMissingOrInvalidWashOpacityIsSegnosConstant() {
        for (wash in listOf(null, "1.5", "-0.1", "\"0.16\"")) {
            assertEquals("wash $wash", .16, SegnoAccent.parse(accent(wash = wash), "cv_1")?.washOpacity ?: -1.0, 0.0)
        }
    }

    @Test fun aMissingOrMalformedPaletteFieldIsNull() {
        val broken = mapOf(
            "raw missing" to accent(raw = null), "raw short" to accent(raw = "\"#C8635\""), "raw not hex" to accent(raw = "\"#C8635G\""),
            "raw signed" to accent(raw = "\"#-1635E\""), "raw a number" to accent(raw = "13132638"),
            "text missing" to accent(text = null), "text no #" to accent(text = "\"EC928B0\""),
            "color missing" to accent(color = null), "color not hex" to accent(color = "\"#C74A4\""),
            "onAccent missing" to accent(onAccent = null), "onAccent null" to accent(onAccent = "null"),
            "backdrop missing" to accent(backdrop = null), "backdrop a string" to accent(backdrop = "\"#B25350\""),
            "backdrop colour missing" to accent(backdrop = """{"strength":1.0}"""),
            "strength missing" to accent(backdrop = """{"color":"#B25350"}"""),
            "strength above 1" to accent(backdrop = """{"color":"#B25350","strength":1.2}"""),
        )
        for ((case, json) in broken) assertNull(case, SegnoAccent.parse(json, "cv_1"))
    }

    @Test fun theServersFallbackIsItsBrandPalette() {
        val fallback = Json.parseToJsonElement(accent(coverId = null, kind = "brand", raw = "\"#123456\""))
        val palette = SegnoAccent.fallback(ServerInfo.AccentsInfo(fallback))
        assertEquals(AccentKind.brand, palette.kind)
        assertEquals("#123456", palette.raw.hex)
        assertEquals(.6, palette.backdropStrength, 0.0)
    }

    @Test fun withoutAUsableServerFallbackTheBrandConstantsAreUsed() {
        assertEquals("no accents", AccentPalette.brand, SegnoAccent.fallback(null))
        assertEquals("no fallback", AccentPalette.brand, SegnoAccent.fallback(ServerInfo.AccentsInfo()))
        assertEquals("null fallback", AccentPalette.brand,
            SegnoAccent.fallback(ServerInfo.AccentsInfo(JsonNull)))
        assertEquals("a version 1 fallback", AccentPalette.brand, SegnoAccent.fallback(ServerInfo.AccentsInfo(
            Json.parseToJsonElement("""{"algorithm":"segno-artwork-accent","version":1,"kind":"brand","color":"#2B7A82"}"""))))
        assertEquals("another algorithm", AccentPalette.brand, SegnoAccent.fallback(ServerInfo.AccentsInfo(
            Json.parseToJsonElement(accent(coverId = null, kind = "brand", algorithm = "other")))))
    }

    @Test fun theBrandConstantsAreSegnosBrandRow() {
        with(AccentPalette.brand) {
            assertEquals(listOf("#2B7A82", "#47949C", "#68BEC7", "#FFFFFF", "#3A7B82"),
                listOf(color.hex, raw.hex, text.hex, onAccent.hex, backdrop.hex))
            assertEquals(.16, washOpacity, 0.0)
            assertEquals(1.0, backdropStrength, 0.0)
        }
    }
}

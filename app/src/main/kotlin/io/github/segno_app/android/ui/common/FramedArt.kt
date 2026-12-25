package io.github.segno_app.android.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.DropShadowScope
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import io.github.segno_app.android.artwork.CoverTile

/**
 * Wide-layouts §1: one frame for album art, artist photos and uploaded playlist pictures.
 * Radius 12 for art of 64 dp and more, 8 for thumbnails below; a 1 dp hairline at white 9 % drawn inside the clip (a
 * near-black cover keeps its edge on the dark page). Phone portrait's full-bleed sleeves are not framed.
 */
object ArtFrame {
    private val Threshold = 64.dp
    val Radius = 12.dp
    val ThumbRadius = 8.dp
    private val Large = RoundedCornerShape(Radius)
    private val Thumb = RoundedCornerShape(ThumbRadius)
    val Hairline = Color.White.copy(alpha = .09f)

    /** The corner radius of art drawn [edge] wide. */
    fun radius(edge: Dp): Dp = if (edge >= Threshold) Radius else ThumbRadius
    fun shape(edge: Dp): Shape = if (edge >= Threshold) Large else Thumb
}

/** Wide-layouts §1 shadow by kind: [Tile] (grid tiles, row thumbnails) has only the small contact shadow; [Framed] (the big art of a page) adds the lift. */
enum class FrameShadow { Tile, Framed }

/** y 1 / blur 3 / black 40 %. */
private val Contact = Shadow(radius = 3.dp, color = Color.Black.copy(alpha = .40f), offset = DpOffset(0.dp, 1.dp))
/** y 10 / blur 28 / black 55 %. */
private val Lift = Shadow(radius = 28.dp, color = Color.Black.copy(alpha = .55f), offset = DpOffset(0.dp, 10.dp))

/** Frames art drawn [edge] wide (wide-layouts §1): shadow behind, the clip, then the hairline over the picture. */
fun Modifier.framedArt(edge: Dp, shadow: FrameShadow = FrameShadow.Tile): Modifier {
    val shape = ArtFrame.shape(edge)
    return (if (shadow == FrameShadow.Framed) dropShadow(shape, Lift) else this)
        .dropShadow(shape, Contact).clip(shape).border(1.dp, ArtFrame.Hairline, shape)
}

/**
 * [framedArt] (the [FrameShadow.Framed] kind) for art that grows out of a smaller cover (Now Playing opening): the clip and
 * the hairline follow [radius] (px in this element's own space), so the hairline never leaves a corner the clip has rounded
 * further, and the shadow is at [shadow] (0–1). Both are read while drawing. At rest ([radius] 12 dp, [shadow] 1) it draws
 * what [framedArt] draws.
 */
fun Modifier.morphingFramedArt(radius: Density.() -> Float, shadow: () -> Float): Modifier {
    val shape = RoundedCornerShape(ArtFrame.Radius)
    fun DropShadowScope.from(s: Shadow) {
        this.radius = s.radius.toPx(); color = s.color; offset = Offset(s.offset.x.toPx(), s.offset.y.toPx()); alpha = shadow()
    }
    return dropShadow(shape) { from(Lift) }.dropShadow(shape) { from(Contact) }
        .graphicsLayer { this.shape = RoundedCornerShape(radius()); clip = true }
        .drawWithContent {
            drawContent()
            val w = 1.dp.toPx()
            drawRoundRect(ArtFrame.Hairline, Offset(w / 2, w / 2), Size(size.width - w, size.height - w),
                CornerRadius((radius() - w / 2).coerceAtLeast(0f)), Stroke(w))
        }
}

/**
 * A playlist picture (wide-layouts §1): Segno's generated picture (Cover `generated: true`, ids `pg_…` as a
 * fallback; transparent Shelf / Fan with their own shadows) keeps its square, straight on the page: no clip, frame or
 * shadow. An uploaded one is framed as album art, on the neutral tile. Same size either way.
 */
fun Modifier.framedPlaylistArt(coverId: String?, generated: Boolean, edge: Dp, shadow: FrameShadow = FrameShadow.Tile): Modifier =
    if (generated || coverId?.startsWith("pg_") == true) this else framedArt(edge, shadow).background(CoverTile)

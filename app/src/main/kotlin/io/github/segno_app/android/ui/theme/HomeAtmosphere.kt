package io.github.segno_app.android.ui.theme

import android.graphics.RenderEffect
import io.github.segno_app.core.segno.CoverClass
import android.graphics.Shader
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import io.github.segno_app.android.artwork.CoverArt
import io.github.segno_app.android.artwork.CoverArtFetcher
import io.github.segno_app.core.accent.OneVoice

/**
 * A static low-resolution cover plus one corner light; no full-window colour wash. Sized by [BackdropGeometry], so a
 * phone in landscape gets the tablet's heights.
 */
@Composable
internal fun HomeAtmosphere(fetcher: CoverArtFetcher, coverId: String?, accent: AccentState, alpha: Float) {
    BoxWithConstraints(Modifier.fillMaxSize().background(Base).graphicsLayer { this.alpha = alpha }) {
        val geometry = BackdropGeometry(maxWidth, maxHeight)
        Crossfade(coverId, animationSpec = tween(450), label = "Home artwork") { id ->
            val bitmap by produceState<android.graphics.Bitmap?>(null, fetcher, id) {
                value = if (id == null) null else try { fetcher.bitmap(CoverArt(id, CoverClass.SMALL)) }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
            }
            bitmap?.let { image ->
                // Placed where the geometry says, never centred by Compose when it is wider or taller than the window.
                Image(image.asImageBitmap(), null, Modifier.wrapContentSize(Alignment.TopStart, unbounded = true)
                    .offset(x = geometry.homeCoverX, y = geometry.homeCoverY)
                    .requiredSize(geometry.homeCoverWidth, geometry.homeCoverHeight).graphicsLayer {
                        this.alpha = OneVoice.HomeArtwork
                        renderEffect = RenderEffect.createBlurEffect(44.dp.toPx(), 44.dp.toPx(), Shader.TileMode.CLAMP).asComposeRenderEffect()
                    }.drawWithContent {
                        drawContent()
                        drawRect(Brush.verticalGradient(0f to Color.Transparent, .45f to Base.copy(alpha = .4f), 1f to Base))
                    }, contentScale = ContentScale.Crop,
                    colorFilter = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(.6f) }))
            }
        }
        CornerGlow(accent.backdrop.copy(alpha = accent.homeGlow), geometry)
    }
}

/** Home's one corner light: [glow] at the top left, then the darkening to [Base] by [BackdropGeometry.fadeEnd]. */
@Composable
internal fun CornerGlow(glow: Color, geometry: BackdropGeometry) {
    androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
        drawTopOval(geometry.homeGlowCenterX, geometry.homeGlowRadiusX, geometry.homeGlowRadiusY, geometry.tall, 1f,
            0f to glow, 1f to Color.Transparent)
        val end = geometry.fadeEnd.toPx()
        drawRect(Brush.verticalGradient(0f to Color.Transparent, geometry.fadeMiddle.toPx() / end to Base.copy(alpha = .35f), 1f to Base,
            endY = end))
    }
}

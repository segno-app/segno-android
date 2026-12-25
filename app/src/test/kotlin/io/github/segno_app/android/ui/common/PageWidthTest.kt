package io.github.segno_app.android.ui.common

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

/** docs/wide-layouts.md width buckets; a 412 dp phone in portrait keeps today's page. */
class PageWidthTest {
    @Test fun marginIs16UnderAPageOf600And24From600() {
        assertEquals(16.dp, pageMargin(412.dp))
        assertEquals(16.dp, pageMargin(599.dp))
        assertEquals(24.dp, pageMargin(600.dp))
        assertEquals(24.dp, pageMargin(1280.dp))
    }

    @Test fun besideTheRailContentStarts88FromTheEdgeNot104() {
        val rail = pageSides(PageSides(0.dp, 0.dp), rail = true) + pageMargins(pageMargin(915.dp), rail = true)
        assertEquals(PageSides(88.dp, 24.dp), rail)
        val dock = pageSides(PageSides(0.dp, 0.dp), rail = false) + pageMargins(pageMargin(915.dp), rail = false)
        assertEquals("the dock fallback: 24 at both sides", PageSides(24.dp, 24.dp), dock)
        assertEquals("a cutout at the start adds to both", PageSides(120.dp, 24.dp),
            pageSides(PageSides(32.dp, 0.dp), rail = true) + pageMargins(24.dp, rail = true))
        assertEquals("phone portrait", PageSides(16.dp, 16.dp), PageSides(0.dp, 0.dp) + pageMargins(pageMargin(412.dp), rail = false))
    }

    @Test fun columnInsetCentresAt720AndIsZeroOnAPhone() {
        assertEquals(0.dp, pageColumnInset(412.dp))
        assertEquals(0.dp, pageColumnInset(720.dp))
        assertEquals(97.5.dp, pageColumnInset(915.dp))
        assertEquals(280.dp, pageColumnInset(1280.dp))
    }

    @Test fun windowShapesFollowTheWideLayoutsTable() {
        assertEquals(WindowShape.PhonePortrait, windowShape(412.dp, 915.dp))
        assertEquals(WindowShape.PhonePortrait, windowShape(599.dp, 400.dp))
        assertEquals(WindowShape.PhoneLandscape, windowShape(915.dp, 412.dp))
        assertEquals(WindowShape.PhoneLandscape, windowShape(600.dp, 479.dp))
        assertEquals(WindowShape.TabletLandscape, windowShape(1280.dp, 800.dp))
        assertEquals(WindowShape.TabletPortrait, windowShape(800.dp, 1280.dp))
    }

    /** A near-square tablet window is landscape held either way (the Pixel Fold's inner screen). */
    @Test fun nearSquareWindowsAreTabletLandscapeEitherWay() {
        assertEquals(WindowShape.TabletLandscape, windowShape(851.dp, 883.dp))
        assertEquals(WindowShape.TabletLandscape, windowShape(883.dp, 851.dp))
        assertEquals(WindowShape.TabletLandscape, windowShape(600.dp, 600.dp))
        assertEquals("long side 1.15 × the short one", WindowShape.TabletLandscape, windowShape(600.dp, 690.dp))
        assertEquals("just over", WindowShape.TabletPortrait, windowShape(600.dp, 691.dp))
        assertEquals("a tablet in portrait", WindowShape.TabletPortrait, windowShape(800.dp, 1280.dp))
    }

    @Test fun artFrameRadiusIs12From64And8Below() {
        assertEquals(8.dp, ArtFrame.radius(40.dp))
        assertEquals(8.dp, ArtFrame.radius(63.dp))
        assertEquals(12.dp, ArtFrame.radius(64.dp))
        assertEquals(12.dp, ArtFrame.radius(112.dp))
    }
}

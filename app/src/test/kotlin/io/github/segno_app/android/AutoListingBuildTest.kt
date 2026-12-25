package io.github.segno_app.android

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The qaAuto gate never hides the owner's app (io.github.segno_app.android) from Android Auto, even when its id is passed as
 * segno.qaApplicationId.
 */
class AutoListingBuildTest {
    @Test fun productionIdIsAlwaysAnAutoMediaSource() {
        if (BuildConfig.APPLICATION_ID == "io.github.segno_app.android")
            assertTrue("${BuildConfig.APPLICATION_ID} must stay listed", BuildConfig.AUTO_LISTED)
        else assertTrue("Test builds are listed only with -Psegno.qaAuto=true", BuildConfig.AUTO_LISTED == (System.getProperty("segnoQaAuto") == "true"))
    }
}

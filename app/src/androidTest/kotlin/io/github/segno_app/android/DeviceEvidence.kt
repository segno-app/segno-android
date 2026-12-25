package io.github.segno_app.android

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.test.assertCountEquals
import java.io.File

/** Optional, bounded host handshake captures stable synthetic UI with adb screencap. */
internal fun deviceSnapshot(context: Context, name: String) {
    if (InstrumentationRegistry.getArguments().getString("g3Capture") == "true") {
        File(context.filesDir, "$name-ready").writeText("ready")
        val ack = File(context.filesDir, "$name-ack")
        var acknowledged = false
        for (attempt in 0 until 100) {
            if (ack.exists()) { acknowledged = true; break }
            Thread.sleep(100)
        }
        check(acknowledged) { "Screenshot capture timed out" }
    }
    File(context.getExternalFilesDir(null), name).outputStream().use {
        InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
    }
}

/**
 * PF-10a: an album or playlist page shows no download chip. The old "offlineProgress" tag is gone from the app, so asserting its
 * absence could never fail; this checks what a chip would show (download state or a kept date) and the old switch.
 */
internal fun androidx.compose.ui.test.junit4.ComposeTestRule.assertNoDownloadChip() {
    for (prefix in listOf("Downloading", "Queued", "Waiting for Wi-Fi", "Kept until", "Preferred until", "Kept offline", "Prefer offline"))
        onAllNodes(androidx.compose.ui.test.hasText(prefix, substring = true) or androidx.compose.ui.test.hasContentDescription(prefix, substring = true), useUnmergedTree = true)
            .assertCountEquals(0)
    onAllNodes(androidx.compose.ui.test.hasTestTag("offlineProgress") or androidx.compose.ui.test.hasTestTag("keepOfflineSwitch")).assertCountEquals(0)
}

/**
 * No kept icon anywhere: none of the removed marks (the phone icon `keptMark`, the "Kept offline" pin)
 * and no "Kept on this phone" TalkBack state on any node on screen.
 */
internal fun androidx.compose.ui.test.junit4.ComposeTestRule.assertNoKeptIcon() {
    val keptState = androidx.compose.ui.test.SemanticsMatcher("kept state") {
        it.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.StateDescription) { null }
            ?.contains("Kept on this phone") == true
    }
    onAllNodes(androidx.compose.ui.test.hasTestTag("keptMark") or keptState or
        androidx.compose.ui.test.hasContentDescription("Kept offline", substring = true), useUnmergedTree = true).assertCountEquals(0)
}

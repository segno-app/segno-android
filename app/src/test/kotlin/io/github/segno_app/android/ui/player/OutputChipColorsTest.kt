package io.github.segno_app.android.ui.player

import androidx.compose.ui.graphics.Color
import io.github.segno_app.core.connect.ActivePlayer
import io.github.segno_app.core.connect.LiveDevice
import io.github.segno_app.core.connect.LiveSnapshot
import io.github.segno_app.core.connect.LiveState
import io.github.segno_app.core.connect.PlayTarget
import io.github.segno_app.core.queues.SegnoQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The output chip is neutral in both states (white 75 % on white 8 %, no accent); the Mac's
 * dot before another device's icon (accent while it plays, grey while paused, a ring when offline), none here.
 */
class OutputChipColorsTest {
    private fun macPlaying(state: String, online: Boolean = true, lostAtMs: Long? = null) = LiveShown(
        LiveState(
            LiveSnapshot(
                queue = SegnoQueue("q", version = 1, state = state),
                activePlayer = ActivePlayer(deviceId = "mac", deviceName = "Mac"),
                devices = listOf(LiveDevice("mac", "Mac", online = online, canPlay = true)),
            ),
            lostAtMs = lostAtMs,
        ),
        "me",
    )

    @Test fun theChipIsNeutral() {
        assertEquals(Color.White.copy(alpha = .08f), OutputChipFill)
        assertEquals(Color.White.copy(alpha = .75f), OutputChipInk)
    }

    @Test fun noDotWhileThisDeviceHasTheMusic() {
        assertNull(outputDot(LiveShown(LiveState(LiveSnapshot()), "me")))
        assertNull(
            "this device is the active player",
            outputDot(
                LiveShown(
                    LiveState(
                        LiveSnapshot(
                            queue = SegnoQueue("q", version = 1, state = LiveState.PLAYING),
                            activePlayer = ActivePlayer(deviceId = "me", deviceName = "Pixel"),
                        )
                    ),
                    "me",
                )
            ),
        )
    }

    @Test fun anotherDevicesDotFollowsItsState() {
        assertEquals(OutputDot.Playing, outputDot(macPlaying(LiveState.PLAYING)))
        assertEquals(OutputDot.Paused, outputDot(macPlaying("paused")))
        assertEquals(
            OutputDot.Paused,
            outputDot(LiveShown(LiveState(LiveSnapshot(playTarget = PlayTarget("mac", "Mac", PlayTarget.LAST_PLAYER))), "me")),
        )
    }

    @Test fun offlineOrLostContactWinsOverPlaying() {
        assertEquals(OutputDot.Offline, outputDot(macPlaying(LiveState.PLAYING, online = false)))
        assertEquals(OutputDot.Offline, outputDot(macPlaying(LiveState.PLAYING, lostAtMs = 1)))
    }
}

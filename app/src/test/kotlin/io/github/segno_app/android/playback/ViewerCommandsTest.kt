package io.github.segno_app.android.playback

import android.view.KeyEvent
import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** main20: a viewer turns transport commands into live commands, so only the app's UI and a car host may send them. */
class ViewerCommandsTest {
    @Test fun aSystemPauseWhileViewingIsRefused() {
        assertFalse(ViewerCommands.allows(viewing = true, ownApp = false, carHost = false, Player.COMMAND_PLAY_PAUSE))
        assertFalse(ViewerCommands.allows(viewing = true, ownApp = false, carHost = false, Player.COMMAND_SEEK_TO_NEXT))
        assertFalse(ViewerCommands.allows(viewing = true, ownApp = false, carHost = false, Player.COMMAND_STOP))
    }

    @Test fun theAppAndTheCarStillControlTheOtherDevice() {
        assertTrue(ViewerCommands.allows(viewing = true, ownApp = true, carHost = false, Player.COMMAND_PLAY_PAUSE))
        assertTrue(ViewerCommands.allows(viewing = true, ownApp = false, carHost = true, Player.COMMAND_PLAY_PAUSE))
    }

    @Test fun asTheHolderEveryControllerActsLocally() {
        assertTrue(ViewerCommands.allows(viewing = false, ownApp = false, carHost = false, Player.COMMAND_PLAY_PAUSE))
    }

    @Test fun nonTransportCommandsAreNotGated() {
        assertTrue(ViewerCommands.allows(viewing = true, ownApp = false, carHost = false, Player.COMMAND_GET_CURRENT_MEDIA_ITEM))
    }

    private val long = 60_000L
    private fun key(viewing: Boolean, keyCode: Int, sincePlayedMs: Long = long) =
        ViewerCommands.mediaKey(viewing, keyCode, sincePlayedMs)

    // A headset or Bluetooth Play while viewing plays here (the toggle too: nothing plays here).
    @Test fun aHeadsetPlayWhileViewingPlaysHere() {
        assertEquals(ViewerCommands.Key.PLAY_HERE, key(viewing = true, KeyEvent.KEYCODE_MEDIA_PLAY))
        assertEquals(ViewerCommands.Key.PLAY_HERE, key(viewing = true, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        assertEquals(ViewerCommands.Key.PLAY_HERE, key(viewing = true, KeyEvent.KEYCODE_HEADSETHOOK))
    }

    @Test fun aHeadsetPauseWhileViewingStaysRefused() {
        assertEquals(ViewerCommands.Key.MEDIA3, key(viewing = true, KeyEvent.KEYCODE_MEDIA_PAUSE))
        assertEquals(ViewerCommands.Key.MEDIA3, key(viewing = true, KeyEvent.KEYCODE_MEDIA_NEXT))
        assertEquals(ViewerCommands.Key.MEDIA3, key(viewing = true, KeyEvent.KEYCODE_MEDIA_STOP, sincePlayedMs = 0))
        // The pause then reaches the player through Media3's notification controller: not the app's own UI.
        assertFalse(ViewerCommands.allows(viewing = true, ownApp = false, carHost = false, Player.COMMAND_PLAY_PAUSE))
    }

    @Test fun asTheHolderMediaKeysKeepMedia3sHandling() {
        assertEquals(ViewerCommands.Key.MEDIA3, key(viewing = false, KeyEvent.KEYCODE_MEDIA_PLAY))
        assertEquals(ViewerCommands.Key.MEDIA3, key(viewing = false, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
    }

    // A double press must not pause (as the new holder) or restart what the first press started.
    @Test fun aSecondPressWithinASecondOfAPlayHereIsIgnored() {
        assertEquals(ViewerCommands.Key.IGNORE, key(viewing = true, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, sincePlayedMs = 400))
        assertEquals(ViewerCommands.Key.IGNORE, key(viewing = false, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, sincePlayedMs = 999))
        assertEquals(ViewerCommands.Key.PLAY_HERE, key(viewing = true, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, sincePlayedMs = 1_000))
        assertEquals(ViewerCommands.Key.MEDIA3, key(viewing = false, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, sincePlayedMs = 1_000))
    }

    // A cold key's Play reaches the resumption through another controller; the key's own time marks it.
    @Test fun aPlayShortlyAfterAPlayKeyCountsAsAMediaKey() {
        assertTrue(ViewerCommands.isMediaKey(notificationController = true, sincePlayKeyMs = long))
        assertTrue(ViewerCommands.isMediaKey(notificationController = false, sincePlayKeyMs = 350))
        assertTrue(ViewerCommands.isMediaKey(notificationController = false, sincePlayKeyMs = 1_999))
        assertFalse(ViewerCommands.isMediaKey(notificationController = false, sincePlayKeyMs = 2_000))
        assertTrue(ViewerCommands.isPlayKey(KeyEvent.KEYCODE_HEADSETHOOK))
        assertFalse(ViewerCommands.isPlayKey(KeyEvent.KEYCODE_MEDIA_PAUSE))
    }

    // Cold Play (the app not running, Segno reachable): the car and a headset/Bluetooth key go here; the app's own Play and
    // other controllers keep Segno's Play rule.
    @Test fun aColdHeadsetOrCarPlayGoesHere() {
        assertTrue(ViewerCommands.coldPlayHere(carHost = false, mediaKey = true))
        assertTrue(ViewerCommands.coldPlayHere(carHost = true, mediaKey = false))
        assertFalse(ViewerCommands.coldPlayHere(carHost = false, mediaKey = false))
    }
}

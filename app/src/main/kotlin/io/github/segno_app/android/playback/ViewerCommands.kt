package io.github.segno_app.android.playback

import android.view.KeyEvent
import androidx.media3.common.Player

/**
 * While this phone only views another device's playback, its media session still shows
 * that playback, and every transport command on it becomes a live command for the other device. A phone stopped by a
 * takeover (screen off) sent `/live/command pause` 1.9 s later and paused the Mac: a command from outside the app that
 * nobody pressed. A viewer has no notification and no lock-screen player (spec §3), so only this app's own UI and a car
 * host (Android Auto, pressed by the user) may control the other device; media keys (headset, Bluetooth, the system's
 * dispatch), system media controls, watches and other controllers are refused while viewing. As the holder every
 * controller acts locally, as before.
 *
 * A headset or Bluetooth Play while viewing plays here ([mediaKey]): `play` with
 * `target: "here"`; the play-pause toggle counts as Play, since nothing plays here. A media key's Pause stays refused.
 */
object ViewerCommands {
    private val transport = setOf(
        Player.COMMAND_PLAY_PAUSE, Player.COMMAND_STOP, Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
        Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
        Player.COMMAND_SEEK_TO_MEDIA_ITEM, Player.COMMAND_SEEK_TO_DEFAULT_POSITION, Player.COMMAND_SEEK_BACK,
        Player.COMMAND_SEEK_FORWARD,
    )

    fun allows(viewing: Boolean, ownApp: Boolean, carHost: Boolean, playerCommand: Int): Boolean =
        !viewing || ownApp || carHost || playerCommand !in transport

    private val playKeys = setOf(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK)

    fun isPlayKey(keyCode: Int): Boolean = keyCode in playKeys

    /** What [AutoLibraryCallback.onMediaButtonEvent] does with a media key. */
    enum class Key { MEDIA3, PLAY_HERE, IGNORE }

    /** A second press this soon after one played here is ignored (else the holder's toggle pauses it). */
    const val REPEAT_MS = 1_000L
    /** A Play this soon after a play key came from that key (Media3's toggle waits ~300 ms for a double tap). */
    const val KEY_WINDOW_MS = 2_000L

    /**
     * A media key (headset, Bluetooth/AVRCP, the system's dispatch). While viewing a play key plays here; a Pause and the
     * other keys go on to Media3 (refused in [allows]). [sincePlayedMs]: since a press last played here. A
     * Bluetooth device's own Play on connect is not held back (no workaround for now).
     */
    fun mediaKey(viewing: Boolean, keyCode: Int, sincePlayedMs: Long): Key = when {
        keyCode !in playKeys -> Key.MEDIA3
        sincePlayedMs < REPEAT_MS -> Key.IGNORE
        viewing -> Key.PLAY_HERE
        else -> Key.MEDIA3
    }

    /**
     * A Play came from a media key: through Media3's notification controller (a warm key, the notification,
     * System UI's resume card), or within [KEY_WINDOW_MS] of a play key (a cold key reaches the resumption through
     * another controller).
     */
    fun isMediaKey(notificationController: Boolean, sincePlayKeyMs: Long): Boolean =
        notificationController || sincePlayKeyMs < KEY_WINDOW_MS

    /**
     * A Play to a cold service (the app not running, Segno reachable): the car and a headset/Bluetooth key take the music
     * here (`target: "here"`); the app's own Play and other controllers keep Segno's Play rule.
     */
    fun coldPlayHere(carHost: Boolean, mediaKey: Boolean): Boolean = carHost || mediaKey
}

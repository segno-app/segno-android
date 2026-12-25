package io.github.segno_app.android.ui.player

import io.github.segno_app.core.connect.LiveDevice
import io.github.segno_app.core.connect.LiveSnapshot
import io.github.segno_app.core.connect.LiveState
import io.github.segno_app.core.segno.DeviceHeader
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Connect spec §2.16 "An app's own row" (Segno 5621769): in Play on the own row comes first, then the others in Segno's
 * order (`devices`: most recently seen first, api-v1 §7.9.3); the own row is "This phone" or "This tablet" by the kind
 * the app reports, its icon the kind it reports. pre6 on the Pixel Tablet: sorted by last seen, the tablet's own row came last.
 */
class PlayOnDevicesTest {
    @After fun reset() { DeviceHeader.kind = null; DeviceHeader.inCar = false }

    private fun device(id: String, online: Boolean = true, canPlay: Boolean = true, kind: String = "laptop") =
        LiveDevice(id, "Name $id", "macos", online = online, canPlay = canPlay, kind = kind)

    private fun rows(me: String?, vararg devices: LiveDevice) =
        playOnDevices(LiveShown(LiveState(LiveSnapshot(devices = devices.toList())), me))

    @Test fun theOwnRowFirstThenSegnosOrderUnsorted() {
        // Segno's order (mac, me, mini) back as me, mac, mini: the own row moves up, the others keep their order.
        val list = rows("me", device("mac"), device("me", kind = "tablet"), device("mini"))
        assertEquals(listOf("me", "mac", "mini"), list.map { it.deviceId })
    }

    @Test fun theOwnRowFirstWhenSegnoDoesNotListItYet() {
        DeviceHeader.kind = "tablet"
        val list = rows("me", device("mac"), device("mini"))
        assertEquals(listOf("me", "mac", "mini"), list.map { it.deviceId })
        assertEquals("This tablet", list.first().deviceName)
        assertEquals("tablet", list.first().kind)
    }

    @Test fun othersOnlyWhenOnlinePlayers() {
        val list = rows("me", device("off", online = false), device("web", canPlay = false), device("mac"), device("me"))
        assertEquals(listOf("me", "mac"), list.map { it.deviceId })
    }

    /** Segno may list this device offline or not (yet) a player; its own row still comes first. */
    @Test fun theOwnRowStaysFirstWhenSegnoListsItOfflineOrNotAPlayer() {
        assertEquals(listOf("me", "mac"), rows("me", device("mac"), device("me", online = false)).map { it.deviceId })
        assertEquals(listOf("me", "mac"), rows("me", device("mac"), device("me", canPlay = false)).map { it.deviceId })
    }

    /** The own row's icon is the kind it reports, not Segno's (`car` while Android Auto projects, or a derived `phone`). */
    @Test fun theOwnRowsKindIsTheReportedBaseKind() {
        DeviceHeader.kind = "tablet"
        DeviceHeader.inCar = true
        assertEquals("tablet", rows("me", device("mac"), device("me", kind = "car")).first().kind)
        assertEquals("tablet", rows("me", device("me", kind = "phone")).first().kind)
        assertEquals("others keep Segno's kind", "laptop", rows("me", device("mac"), device("me")).last().kind)
    }

    @Test fun noOwnRowWithoutADeviceId() {
        assertEquals(listOf("mac"), rows(null, device("mac")).map { it.deviceId })
    }
}

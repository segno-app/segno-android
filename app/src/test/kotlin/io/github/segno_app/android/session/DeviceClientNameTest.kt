package io.github.segno_app.android.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * §3.1: `device.name` is the device name the user set (`Settings.Global.DEVICE_NAME`), else the model, else
 * "Android"; without the old app-name prefix (display only, may repeat).
 */
class DeviceClientNameTest {
    @Test fun theConfiguredDeviceNameWithoutAPrefix() {
        val a = DeviceClientName.of(deviceName = "Anna's phone", model = "Pixel 9")
        val b = DeviceClientName.of(deviceName = "Ben's phone", model = "Pixel 9")
        assertNotEquals(a, b)
        assertEquals("Anna's phone", a)
        assertEquals("Pixel 8 (kitchen)", DeviceClientName.of(deviceName = "  Pixel 8 (kitchen) ", model = "Pixel 8"))
    }

    @Test fun withoutADeviceNameTheModelThenAndroid() {
        assertEquals("Pixel 9", DeviceClientName.of(deviceName = "  ", model = "Pixel 9"))
        assertEquals("Pixel 9", DeviceClientName.of(deviceName = null, model = "Pixel 9"))
        assertEquals("Android", DeviceClientName.of(deviceName = null, model = null))
    }

    /** api-v1 §7.9.17: a tablet from 600 dp on the shortest side; a foldable is a phone, unfolded too. */
    @Test fun aTabletFrom600DpUnlessItFolds() {
        assertEquals("a foldable unfolded", "phone", DeviceClientName.kind(hasHinge = true, smallestWidthDp = 700))
        assertEquals("tablet", DeviceClientName.kind(hasHinge = false, smallestWidthDp = 700))
        assertEquals("tablet", DeviceClientName.kind(hasHinge = false, smallestWidthDp = 600))
        assertEquals("phone", DeviceClientName.kind(hasHinge = false, smallestWidthDp = 599))
    }
}

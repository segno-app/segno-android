package io.github.segno_app.core.segno

import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceHeaderTest {
    @Test fun formatsTheSpecExample() {
        val base = DeviceHeader.value("6f1c", "Alice’s MacBook Pro", "MacBookPro18,3", "2.4.0", appName = "Segno for Mac",
            platform = "macos", app = "segno-macos")
        assertEquals("installId=6f1c; name=Alice%E2%80%99s%20MacBook%20Pro; platform=macos; model=MacBookPro18%2C3; app=segno-macos; " +
            "appName=Segno%20for%20Mac; appVersion=2.4.0; kind=laptop; player=1", DeviceHeader.complete(base, "laptop", player = true))
    }

    @Test fun leavesOutEmptyAndOverlongValues() {
        assertEquals("installId=i; name=Pixel%208; platform=android; app=segno-android; appName=Segno%20for%20Android; appVersion=1.2.0",
            DeviceHeader.value("i", "Pixel 8", " ", "1.2.0"))
        val long = DeviceHeader.value("i", "x".repeat(129), null, "1")
        assertEquals("installId=i; platform=android; app=segno-android; appName=Segno%20for%20Android; appVersion=1", long)
    }

    @Test fun aScriptIsNoPlayer() {
        assertEquals("installId=i; kind=other; player=0", DeviceHeader.complete("installId=i", "other", player = false))
    }

    @Test fun carWhileAutoRunsElseTheOwnKindAlwaysWithPlayer() {
        try {
            DeviceHeader.base = "installId=i"
            assertEquals("a kind is always sent: phone until set", "installId=i; kind=phone; player=1", DeviceHeader.header)
            DeviceHeader.kind = "tablet"
            assertEquals("installId=i; kind=tablet; player=1", DeviceHeader.header)
            DeviceHeader.inCar = true
            assertEquals("installId=i; kind=car; player=1", DeviceHeader.header)
        } finally { DeviceHeader.base = null; DeviceHeader.kind = null; DeviceHeader.inCar = false }
    }

    /** Connect spec §2.16: "This" plus the word for the own kind; in the car the base word, never "car". */
    @Test fun ownLabelByTheBaseKind() {
        try {
            assertEquals("no kind yet: a phone", "This phone", DeviceHeader.ownLabel())
            DeviceHeader.kind = "phone"
            assertEquals("This phone", DeviceHeader.ownLabel())
            assertEquals("this phone", DeviceHeader.ownLabel(capital = false))
            DeviceHeader.kind = "tablet"
            assertEquals("This tablet", DeviceHeader.ownLabel())
            assertEquals("this tablet", DeviceHeader.ownLabel(capital = false))
            DeviceHeader.inCar = true
            assertEquals("in the car it keeps its word", "This tablet", DeviceHeader.ownLabel())
        } finally { DeviceHeader.kind = null; DeviceHeader.inCar = false }
    }
}

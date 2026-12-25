package io.github.segno_app.android

import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume

/**
 * The only place device tests may change device-wide settings (animation scales, airplane mode, Wi-Fi/mobile data,
 * font scale, rotation, locale, display size ...). Device tests never change system settings on the primary emulator
 * (emulator-5556, the owner's Android Auto phone; docs/rules/devices.md).
 *
 *  - Opt-in: every change needs `-e segnoAllowSystemSettings true`, which runners pass only for the test device roles
 *    (secondary/tertiary/quaternary; `tools/common/system_settings.py`). Without it a test that needs a change is skipped with a message.
 *  - Refused outright unless the runner names a test role (`-e segnoTargetRole secondary|tertiary|quaternary`): `primary`, no role, or the
 *    serial emulator-5556 are refused, flag or not. (The AVD name is no help: the test emulators are copies of Segno_Auto_Phone.)
 *  - Every change records the old value on first touch; `restoreAll()` (call it in `finally`) puts it back.
 *
 * `tools/common/tests/test_system_settings_guard.py` fails if any other androidTest file spells such a change.
 */
object SystemSettings {
    const val ALLOW_ARG = "segnoAllowSystemSettings"
    const val SERIAL_ARG = "segnoTargetSerial"
    const val ROLE_ARG = "segnoTargetRole"
    private val protectedSerials = setOf("emulator-5556")
    private val testRoles = setOf("secondary", "tertiary", "quaternary")

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)).use { String(it.readBytes()) }

    /**
     * Null when this run is on a test device role (not primary, not the protected serial), otherwise why not. Also gates
     * changes to other apps' state on test emulators (LG-2: Gboard), which need no settings flag.
     */
    fun deviceRefusal(): String? {
        val args = InstrumentationRegistry.getArguments()
        val role = args.getString(ROLE_ARG)
        if (role == "primary") return "refusing to change system settings on the primary device role (the owner's Android Auto phone)"
        val serial = args.getString(SERIAL_ARG)
        if (serial in protectedSerials) return "refusing to change system settings on $serial (the owner's Android Auto phone)"
        if (role !in testRoles) return "refusing to change system settings without a test device role (-e $ROLE_ARG secondary|tertiary|quaternary, set by the device runner)"
        return null
    }

    /** Null when this run may change system settings, otherwise why not. */
    fun refusal(): String? {
        deviceRefusal()?.let { return it }
        val args = InstrumentationRegistry.getArguments()
        if (args.getString(ALLOW_ARG) != "true") return "this test changes system settings; run it on a test device role (secondary/tertiary/quaternary) with -e $ALLOW_ARG true"
        return null
    }

    /** Skips the calling test (JUnit assumption) unless system settings may be changed. Call it first in such a test. */
    fun assumeAllowed(what: String) {
        val reason = refusal()
        Assume.assumeTrue("$what: $reason", reason == null)
    }

    /** Every mutating shell command goes through here, so the gate cannot be bypassed by a new helper. */
    private fun mutate(command: String): String {
        val reason = refusal()
        check(reason == null) { "$reason" }
        return shell(command)
    }

    /** Record/restore bookkeeping (JVM-tested in SettingsLedgerTest): reads are free, every write is gated by [mutate]. */
    private val ledger = SettingsLedger(read = ::shell, write = ::mutate)

    /** Sets `settings put <namespace> <key> <value>`, remembering the first old value (or its absence) for [restoreAll]. */
    fun put(namespace: String, key: String, value: String) = ledger.put(namespace, key, value)

    fun setAirplaneMode(enabled: Boolean) = ledger.setAirplaneMode(enabled)

    /** Display size override `WxH` in px (recorded and restored like the other settings). */
    fun setDisplaySize(size: String) = ledger.setDisplaySize(size)

    /** Wi-Fi and mobile data together, as the radios a test cuts to simulate an outage. */
    fun setRadios(enabled: Boolean) = ledger.setRadios(enabled)

    /**
     * Puts every setting this process changed back to its recorded value (absent stays absent), verified by reading it back.
     * Does nothing when nothing was changed. A restoration that fails stays recorded and the call throws, so the teardown fails.
     */
    fun restoreAll() = ledger.restoreAll()
}

/**
 * The same device checks as [SystemSettings.deviceRefusal] (test role, never primary or the protected serial) for helpers
 * that change another app's state on a test emulator but no system setting (LG-2: Gboard). A top-level name, so such a
 * helper is not counted as a settings-changing test by the guard (tools/common/tests/test_system_settings_guard.py).
 */
internal fun testDeviceRefusal(): String? = SystemSettings.deviceRefusal()

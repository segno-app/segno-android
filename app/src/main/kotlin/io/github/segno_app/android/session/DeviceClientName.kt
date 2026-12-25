package io.github.segno_app.android.session

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings

/**
 * The one device name the app reports (Segno Connect: what the output menu and the live captions show): the name the user
 * set (`Settings.Global.DEVICE_NAME`), else the model, else "Android". No app prefix ("Segno on …"): the app, its name
 * and version go in `Segno-Device` (api-v1 §7.9.17), which [init] builds once per process (the app's onCreate) with this
 * install's own id (a UUID made once, kept in preferences); every Segno request, the sign-in included, then carries it.
 */
object DeviceClientName {
    @Volatile private var name: String? = null

    fun init(context: Context) {
        val configured = runCatching { Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()
        val resolved = of(configured, Build.MODEL)
        name = resolved
        val prefs = context.getSharedPreferences("device", Context.MODE_PRIVATE)
        val installId = prefs.getString(INSTALL_ID, null) ?: java.util.UUID.randomUUID().toString().also {
            prefs.edit().putString(INSTALL_ID, it).apply() }
        io.github.segno_app.core.segno.DeviceHeader.base =
            io.github.segno_app.core.segno.DeviceHeader.value(installId, resolved, Build.MODEL, io.github.segno_app.android.BuildConfig.VERSION_NAME)
        io.github.segno_app.core.segno.DeviceHeader.kind = kind(context.packageManager.hasSystemFeature(PackageManager.FEATURE_SENSOR_HINGE_ANGLE),
            context.resources.configuration.smallestScreenWidthDp)
    }

    /**
     * The device kind this app reports in `Segno-Device` (api-v1 §7.9.17): a tablet from 600 dp on its shortest side,
     * else a phone. A foldable ([hasHinge]) is always a phone, unfolded too; decided once per process, so the word
     * never changes while the app runs.
     */
    internal fun kind(hasHinge: Boolean, smallestWidthDp: Int): String = if (!hasHinge && smallestWidthDp >= 600) "tablet" else "phone"

    private const val INSTALL_ID = "installId"

    fun get(): String = name ?: of(null, Build.MODEL)

    internal fun of(deviceName: String?, model: String?): String =
        deviceName?.trim()?.takeIf { it.isNotEmpty() } ?: model?.trim()?.takeIf { it.isNotEmpty() } ?: "Android"
}

package io.github.segno_app.android.session

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import io.github.segno_app.core.segno.DeviceHeader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Segno device kinds: while Android Auto projects, this phone reports `kind=car` (and its own kind again after).
 * The same signal androidx.car.app's CarConnection reads (Android Auto's `androidx.car.app.connection` provider and its
 * update broadcast), without the library. On a change, [onChange] sends one request at once (Segno keeps the latest
 * reported kind).
 */
class CarConnectionWatch(private val context: Context, private val scope: CoroutineScope, private val onChange: () -> Unit) {
    fun start() {
        context.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) = check()
        }, IntentFilter(ACTION), Context.RECEIVER_EXPORTED)
        check()
    }

    private fun check() {
        scope.launch(Dispatchers.IO) {
            val connected = runCatching {
                context.contentResolver.query(URI, arrayOf(COLUMN), null, null, null)?.use { c ->
                    c.moveToFirst() && c.getInt(c.getColumnIndexOrThrow(COLUMN)) != NOT_CONNECTED
                }
            }.getOrNull() ?: false
            if (connected != DeviceHeader.inCar) {
                DeviceHeader.inCar = connected
                onChange()
            }
        }
    }

    private companion object {
        val URI: Uri = Uri.parse("content://androidx.car.app.connection")
        const val COLUMN = "CarConnectionState"
        const val ACTION = "androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"
        const val NOT_CONNECTED = 0
    }
}

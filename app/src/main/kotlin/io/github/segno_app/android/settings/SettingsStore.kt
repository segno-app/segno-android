package io.github.segno_app.android.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The switches of the Settings page (requirements 3a: "Only complete albums"; 3b: "Switch Tailscale on"), in the app
 * settings DataStore (DB-4).
 * Reads and writes run off the main thread. The defaults (Off) hold until a saved choice is read; an explicit toggle
 * never loses to that read. [scope] must be a main-thread scope.
 */
class SettingsStore internal constructor(private val store: DataStore<Preferences>, private val scope: CoroutineScope) {
    constructor(context: Context, scope: CoroutineScope) : this(context.applicationContext.appSettings, scope)

    /** Requirements §3a: offline, hide the albums with tracks missing on this phone. Off by default. */
    private val completeOnly = MutableStateFlow(false)
    private var completeOnlyTouched = false
    val completeAlbumsOnly: StateFlow<Boolean> = completeOnly.asStateFlow()

    /** Requirements §3b: the app may switch Tailscale on and off. Off by default: a VPN concerns the whole phone. */
    private val tailscale = MutableStateFlow(false)
    private var tailscaleTouched = false
    val switchTailscale: StateFlow<Boolean> = tailscale.asStateFlow()

    private val loaded = CompletableDeferred<Unit>()

    /** [switchTailscale] once the saved choice is read: a cold start asks before that. */
    suspend fun maySwitchTailscale(): Boolean { loaded.await(); return tailscale.value }

    init {
        scope.launch {
            val saved = store.readOrDefaults()
            if (!completeOnlyTouched) completeOnly.value = saved[SettingsKeys.COMPLETE_ALBUMS_ONLY] ?: false
            if (!tailscaleTouched) tailscale.value = saved[SettingsKeys.SWITCH_TAILSCALE] ?: false
            loaded.complete(Unit)
        }
    }

    fun setCompleteAlbumsOnly(enabled: Boolean) {
        completeOnlyTouched = true
        completeOnly.value = enabled
        scope.launch { store.save { it[SettingsKeys.COMPLETE_ALBUMS_ONLY] = completeOnly.value } }
    }

    fun setSwitchTailscale(enabled: Boolean) {
        tailscaleTouched = true
        tailscale.value = enabled
        scope.launch { store.save { it[SettingsKeys.SWITCH_TAILSCALE] = tailscale.value } }
    }
}

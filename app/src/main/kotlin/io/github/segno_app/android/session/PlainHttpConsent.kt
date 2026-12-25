package io.github.segno_app.android.session

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import io.github.segno_app.android.settings.SettingsKeys
import io.github.segno_app.android.settings.appSettings
import io.github.segno_app.android.settings.readOrDefaults
import io.github.segno_app.android.settings.save
import io.github.segno_app.core.net.ServerUrl
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * LG-3 (spec §12.1): the plain-http servers the user agreed to sign in to without encryption ("Sign in anyway"), as
 * `host:port` of an `http://` address (no user info or path). The sign-in screen asks once per server; an agreement
 * is stored only when that sign-in succeeds. It is its own set in the app settings, never part of the five recent
 * servers: evicting a recent entry or signing out keeps it; only forgetting that server (× in the recents) removes it.
 * A settings file that cannot be read reads as no agreements, so the screen asks again.
 */
class PlainHttpConsent internal constructor(private val store: DataStore<Preferences>, scope: CoroutineScope) {
    constructor(context: Context, scope: CoroutineScope) : this(context.applicationContext.appSettings, scope)

    private val keys = MutableStateFlow<Set<String>>(emptySet())
    private val loaded = CompletableDeferred<Unit>()

    init {
        scope.launch {
            keys.value = store.readOrDefaults()[SettingsKeys.PLAIN_HTTP_CONSENT].orEmpty()
            loaded.complete(Unit)
        }
    }

    /** Did the user agree to sign in to the http [url] without encryption? */
    suspend fun contains(url: String): Boolean {
        val key = key(url) ?: return false
        loaded.await()
        return key in keys.value
    }

    /** A sign-in to the http [url] succeeded after the user agreed; https and other addresses are ignored. */
    suspend fun agree(url: String) {
        val key = key(url) ?: return
        change { it + key }
    }

    /**
     * The user forgot [url] (× in the recent servers): the next sign-in asks again. An http [url] revokes that
     * `host:port`; an https [url] (an http sign-in that upgraded to https is recorded as an https recent) revokes every
     * port of that host. Runs to the end even when the caller is cancelled.
     */
    suspend fun forget(url: String) = withContext(NonCancellable) {
        val parsed = runCatching { ServerUrl.normalizeServerURL(url.trim()) }.getOrNull()?.toHttpUrlOrNull() ?: return@withContext
        val host = parsed.host.trimEnd('.')
        change { all -> if (parsed.isHttps) all.filterNot { it.substringBeforeLast(':') == host }.toSet() else all - "$host:${parsed.port}" }
    }

    private suspend fun change(block: (Set<String>) -> Set<String>) {
        loaded.await()
        keys.update(block)
        // The latest set when the write runs, so overlapping changes cannot persist a stale one.
        store.save { it[SettingsKeys.PLAIN_HTTP_CONSENT] = keys.value }
    }

    companion object {
        /** `host:port` of [url] when it is a plain `http://` address without user info; otherwise null. */
        fun key(url: String): String? {
            val trimmed = url.trim()
            if (!trimmed.startsWith("http://", ignoreCase = true)) return null
            val parsed = runCatching { ServerUrl.normalizeServerURL(trimmed) }.getOrNull()?.toHttpUrlOrNull() ?: return null
            if (parsed.isHttps || parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
            return parsed.host.trimEnd('.') + ":" + parsed.port
        }

        /** True for an address that would sign in over plain http. */
        fun isPlainHttp(url: String): Boolean = url.trim().startsWith("http://", ignoreCase = true)
    }
}

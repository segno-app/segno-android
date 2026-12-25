package io.github.segno_app.android.cache

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import io.github.segno_app.android.settings.SettingsKeys
import io.github.segno_app.core.cache.CachePolicy
import io.github.segno_app.core.cache.Lifetime
import io.github.segno_app.core.cache.StoragePreset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** CA-3 §10 "CacheSettings": defaults, unknown keys, bad order, and Songs cached ahead independent (a real DataStore). */
class CacheSettingsTest {
    @get:Rule val folder = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @After fun close() = scope.cancel()

    private val store: DataStore<Preferences> by lazy {
        PreferenceDataStoreFactory.create(scope = scope) { java.io.File(folder.root, "settings.preferences_pb") }
    }

    private fun stored(vararg values: Pair<String, Any>) = store.also { s ->
        runBlocking { s.edit { prefs -> values.forEach { (k, v) -> if (v is Int) prefs[SettingsKeys.cacheInt(k)] = v else prefs[SettingsKeys.cacheString(k)] = v.toString() } } }
    }

    /** What is stored under the cache keys, by name. */
    private fun keys(): Map<String, Any> = runBlocking { store.data.first() }.asMap().mapKeys { it.key.name.removePrefix("trackCache.") }

    @Test fun noKeysReadAsTheDefault() {
        val settings = CacheSettings(store)
        assertEquals(CachePolicy.DEFAULT, settings.policy.value)
        assertEquals(4, settings.tracksAhead)
    }

    @Test fun unknownKeysReadAsTheDefault() {
        assertEquals(CachePolicy.DEFAULT, CacheSettings(stored(CacheSettings.KEPT to "forever", CacheSettings.HEARD_ONCE to "2d",
            CacheSettings.KEEP_FREE_GB to 7)).policy.value)
    }

    @Test fun aBadOrderIsNormalized() {
        assertEquals(CachePolicy(Lifetime.MONTH, Lifetime.MONTH, Lifetime.MONTH), CacheSettings(stored(
            CacheSettings.KEPT to "1w", CacheSettings.HEARD_ONCE to "1m", CacheSettings.HEARD_AGAIN to "3d")).policy.value)
    }

    /** PF-10c: Custom is a stored choice, so Custom times equal to a preset's stay Custom until a preset is picked. */
    @Test fun customChosenIsStoredAndKeepsCustomEvenWithPresetTimes() {
        val settings = CacheSettings(store)
        assertEquals(false, settings.customChosen.value)
        assertEquals(StoragePreset.BALANCED, settings.policy.value.selection(settings.customChosen.value))
        settings.setCustomChosen(true)
        assertEquals(mapOf(CacheSettings.CUSTOM_CHOSEN to 1), keys())
        assertEquals(null, settings.policy.value.selection(settings.customChosen.value))
        assertEquals("a new settings object reads the flag", true, CacheSettings(store).customChosen.value)
        settings.setCustomChosen(false)
        assertEquals(StoragePreset.BALANCED, CacheSettings(store).policy.value.selection(CacheSettings(store).customChosen.value))
    }

    @Test fun savedValuesAreKeysAndTracksAheadIsIndependent() = runBlocking {
        val settings = CacheSettings(store)
        settings.setTracksAhead(7)
        val custom = CachePolicy(Lifetime.THREE_MONTHS, Lifetime.THREE_DAYS, Lifetime.TWO_WEEKS, 10 * CachePolicy.GB)
        settings.setPolicy(custom)
        assertEquals(mapOf(CacheSettings.TRACKS_AHEAD to 7, CacheSettings.KEPT to "3m", CacheSettings.HEARD_ONCE to "3d",
            CacheSettings.HEARD_AGAIN to "2w", CacheSettings.KEEP_FREE_GB to 10), keys())
        assertEquals(custom, settings.policy.value)
        assertEquals(custom, CacheSettings(store).policy.value)
        assertEquals(7, settings.tracksAhead)
        assertEquals(7, CacheSettings(store).loadTracksAhead())
    }

    /** Playback reads Songs cached ahead from memory: the default until loaded, then the stored value and its changes. */
    @Test fun tracksAheadIsInMemoryLoadedOnceAndUpdatedOnChange() = runBlocking {
        val real = stored(CacheSettings.TRACKS_AHEAD to 6)
        var reads = 0
        val counted = object : DataStore<Preferences> by real {
            override val data: Flow<Preferences> get() = real.data.onStart { reads++ }
        }
        val settings = CacheSettings(counted)
        assertEquals("the default before the first load", 4, settings.tracksAhead)
        assertEquals(0, reads)
        assertEquals(6, settings.loadTracksAhead())
        assertEquals(6, settings.tracksAhead); assertEquals(6, settings.tracksAhead)
        assertEquals("then from memory", 1, reads)
        settings.setTracksAhead(9)
        assertEquals(9, settings.tracksAhead)
        assertEquals(1, reads)
    }

    /** A Songs cached ahead write that fails leaves the value in memory as it was. */
    @Test fun aFailedTracksAheadWriteKeepsTheValueInMemory() = runBlocking {
        val real = stored(CacheSettings.TRACKS_AHEAD to 6)
        val failing = object : DataStore<Preferences> by real {
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences = throw java.io.IOException("disk full")
        }
        val settings = CacheSettings(failing)
        assertEquals(6, settings.loadTracksAhead())
        assertFalse(settings.setTracksAhead(9))
        assertEquals("not the value that was never saved", 6, settings.tracksAhead)
    }
}

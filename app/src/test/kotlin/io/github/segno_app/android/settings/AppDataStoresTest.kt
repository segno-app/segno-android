package io.github.segno_app.android.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import io.github.segno_app.android.artwork.PlaybackAccentStore
import io.github.segno_app.android.cache.CacheSettings
import io.github.segno_app.android.ui.common.NotificationPermission
import io.github.segno_app.android.ui.library.AlbumSort
import io.github.segno_app.android.ui.library.LibraryPreferences
import io.github.segno_app.core.accent.AccentKind
import io.github.segno_app.core.accent.AccentPalette
import io.github.segno_app.core.accent.ArtworkColor
import io.github.segno_app.core.accent.PlaybackAccentMemory
import io.github.segno_app.core.cache.CachePolicy
import io.github.segno_app.core.cache.Lifetime
import io.github.segno_app.core.library.PlaylistSort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * DB-4: each settings owner on a real Preferences DataStore file. An empty store reads as the defaults; every value
 * round-trips through a new store on the same file (a restart). No import from SharedPreferences.
 */
class AppDataStoresTest {
    @get:Rule val folder = TemporaryFolder()
    private val scopes = mutableListOf<CoroutineScope>()

    /** A new store (and scope) on [name]'s file, as after a process restart. */
    private fun open(name: String = "settings"): Pair<DataStore<Preferences>, CoroutineScope> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
        return PreferenceDataStoreFactory.create(scope = scope) { java.io.File(folder.root, "$name.preferences_pb") } to scope
    }

    /** Closes the previous store (one active DataStore per file), then opens the file again. */
    private fun restart(name: String = "settings"): Pair<DataStore<Preferences>, CoroutineScope> {
        scopes.forEach { it.cancel() }; scopes.clear()
        runBlocking { delay(50) } // the cancelled store releases the file
        return open(name)
    }

    @After fun close() { scopes.forEach { it.cancel() } }

    private suspend fun eventually(condition: () -> Boolean) = withTimeout(5_000) { while (!condition()) delay(10) }

    @Test fun settingsStoreDefaultsThenRoundTrips() = runBlocking {
        val (store, scope) = open()
        val first = SettingsStore(store, scope)
        delay(200)
        assertFalse(first.completeAlbumsOnly.value)
        first.setCompleteAlbumsOnly(true)
        eventually { runBlocking { store.readOrDefaults()[SettingsKeys.COMPLETE_ALBUMS_ONLY] } == true }
        val (again, againScope) = restart()
        val second = SettingsStore(again, againScope)
        eventually { second.completeAlbumsOnly.value }
    }

    @Test fun anExplicitToggleWinsOverTheFirstRead() = runBlocking {
        val (store, scope) = open()
        val settings = SettingsStore(store, scope)
        settings.setCompleteAlbumsOnly(true) // before the saved (empty) value is read
        delay(200)
        assertTrue(settings.completeAlbumsOnly.value)
    }

    @Test fun cacheSettingsDefaultsThenRoundTrip() = runBlocking {
        val (store, _) = open()
        val empty = CacheSettings(store)
        assertEquals(CachePolicy.DEFAULT, empty.policy.value)
        assertEquals(4, empty.tracksAhead)
        assertFalse(empty.customChosen.value)
        val custom = CachePolicy(Lifetime.MONTH, Lifetime.MONTH, Lifetime.MONTH)
        empty.setPolicy(custom, customChosen = true)
        empty.setTracksAhead(7)
        val (again, _) = restart()
        val reread = CacheSettings(again)
        assertEquals(custom.normalized(), reread.policy.value)
        assertTrue(reread.customChosen.value)
        assertEquals(7, reread.loadTracksAhead())
        assertEquals(7, reread.tracksAhead)
    }

    @Test fun libraryPreferencesDefaultsThenRoundTrip() = runBlocking {
        val (store, scope) = open()
        val library = LibraryPreferences(store, scope)
        assertEquals(LibraryPreferences.Saved(false, AlbumSort.ADDED, false, PlaylistSort.NAME), library.read())
        library.setArtistNewestFirst(true)
        library.setAlbumSort(AlbumSort.entries.last())
        library.setAlbumsDense(true)
        library.setPlaylistSort(PlaylistSort.entries.last())
        val expected = LibraryPreferences.Saved(true, AlbumSort.entries.last(), true, PlaylistSort.entries.last())
        eventually { runBlocking { library.read() } == expected }
        val (again, againScope) = restart()
        assertEquals(expected, LibraryPreferences(again, againScope).read())
    }

    @Test fun unknownSortNamesReadAsTheDefaults() = runBlocking {
        val (store, scope) = open()
        store.save { it[SettingsKeys.ALBUM_SORT] = "RETIRED"; it[SettingsKeys.PLAYLIST_SORT] = "RETIRED" }
        val saved = LibraryPreferences(store, scope).read()
        assertEquals(AlbumSort.ADDED, saved.albumSort)
        assertEquals(PlaylistSort.NAME, saved.playlistSort)
        // A saved sort that does not exist opens on the default.
        for (retired in listOf("FREQUENT", "RANDOM")) {
            store.save { it[SettingsKeys.ALBUM_SORT] = retired }
            assertEquals(retired, AlbumSort.ADDED, LibraryPreferences(store, scope).read().albumSort)
        }
    }

    @Test fun downloadNotificationsAreAskedOnceAcrossRestarts() = runBlocking {
        val (store, _) = open()
        assertTrue("the first download asks", NotificationPermission.takeOnce(store))
        assertFalse("never twice", NotificationPermission.takeOnce(store))
        val (again, _) = restart()
        assertFalse("not after a restart either", NotificationPermission.takeOnce(again))
    }

    @Test fun playbackAccentIsEmptyThenRoundTripsExactlyAndClears() = runBlocking {
        val (store, scope) = open("playback-accent")
        val accent = PlaybackAccentStore(store, scope)
        assertNull(accent.read())
        // Segno's 8-bit colours, and opacities that do not survive a decimal round-trip: the same palette must come back.
        fun hex(value: String) = ArtworkColor.parse(value)!!
        val memory = PlaybackAccentMemory("album:a1", "cover-1", AccentPalette(AccentKind.tintedNeutral, hex("#6A6258"),
            hex("#8A7F70"), hex("#C9BBA8"), hex("#0B0D0F"), 0.1 + 0.06, hex("#6E665C"), 0.1 + 0.2))
        accent.write("0123456789abcdef", memory)
        eventually { runBlocking { accent.read() } != null }
        val (again, againScope) = restart("playback-accent")
        val reread = PlaybackAccentStore(again, againScope)
        assertEquals(memory, reread.readFor("0123456789abcdef"))
        assertNull("another account's colour is not used", reread.readFor("fedcba9876543210"))
        eventually { runBlocking { reread.read() } == null } // and forgotten
        reread.write("0123456789abcdef", memory)
        eventually { runBlocking { reread.read() } != null }
        reread.clear()
        eventually { runBlocking { reread.read() } == null }
    }

    /** A record without `color` (BP-ACC-03) restores nothing. */
    @Test fun aPlaybackAccentWithoutColorRestoresNothing() = runBlocking {
        val (store, scope) = open("playback-accent")
        store.save {
            it[AccentKeys.ACCOUNT] = "0123456789abcdef"; it[AccentKeys.IDENTITY] = "album:a1"; it[AccentKeys.COVER] = "cover-1"
            it[AccentKeys.KIND] = "chromatic"; it[AccentKeys.RAW] = "#C8635E"; it[AccentKeys.TEXT] = "#EC928B"
            it[AccentKeys.ON_ACCENT] = "#0B0D0F"; it[AccentKeys.WASH] = .16; it[AccentKeys.BACKDROP] = "#B25350"
            it[AccentKeys.STRENGTH] = 1.0
        }
        assertNull(PlaybackAccentStore(store, scope).read())
    }

    /** A record of the shape before the palette (colour channels only) restores nothing, and the next write leaves none of its keys. */
    @Test fun anOldFormatPlaybackAccentRestoresNothingAndIsReplacedWhole() = runBlocking {
        val (store, scope) = open("playback-accent")
        val red = androidx.datastore.preferences.core.longPreferencesKey("red")
        store.save {
            it[AccentKeys.ACCOUNT] = "0123456789abcdef"; it[AccentKeys.IDENTITY] = "album:a1"; it[AccentKeys.COVER] = "cover-1"
            it[AccentKeys.KIND] = "chromatic"; it[red] = 0x3FD0000000000000L
        }
        val accent = PlaybackAccentStore(store, scope)
        assertNull(accent.read())
        accent.write("0123456789abcdef", PlaybackAccentMemory("album:a1", "cover-1", AccentPalette.brand))
        eventually { runBlocking { accent.read() } != null }
        assertNull("the old channel keys are gone", store.readOrDefaults()[red])
    }
}

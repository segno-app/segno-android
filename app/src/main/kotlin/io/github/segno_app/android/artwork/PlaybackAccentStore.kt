package io.github.segno_app.android.artwork

import android.content.Context
import io.github.segno_app.android.settings.save
import io.github.segno_app.android.settings.readOrDefaults
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import io.github.segno_app.android.settings.AccentKeys
import io.github.segno_app.android.settings.playbackAccentData
import io.github.segno_app.core.accent.AccentKind
import io.github.segno_app.core.accent.AccentPalette
import io.github.segno_app.core.accent.AccountPlaybackAccent
import io.github.segno_app.core.accent.ArtworkColor
import io.github.segno_app.core.accent.PlaybackAccentMemory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * PF-9b: the last committed playback colour (one record: subject identity, cover id, Segno's palette), so the first frame after a cold
 * start has it (AccentResolver.restore). Ids only, no names or URLs, plus the hashed account key (Session.accountKey) it
 * belongs to: it is used only for that account. DB-4: its own single-record DataStore, opened and read on IO as soon as the app starts
 * ([preload]), so the cold-start read is answered from memory. Forgotten on sign-out and on an account change.
 */
class PlaybackAccentStore internal constructor(private val store: DataStore<Preferences>, private val scope: CoroutineScope) {
    constructor(context: Context, scope: CoroutineScope) : this(context.applicationContext.playbackAccentData, scope)

    /** One record, one writer at a time, in call order: a sign-out's clear never races an earlier write. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val io = Dispatchers.IO.limitedParallelism(1)

    /** Opens the store and reads the record on IO now, so the first frame's [read] finds it in memory. */
    fun preload() { scope.launch(Dispatchers.IO) { store.readOrDefaults() } }

    suspend fun read(): AccountPlaybackAccent? = withContext(io) {
        val p = store.readOrDefaults()
        val account = p[AccentKeys.ACCOUNT] ?: return@withContext null
        val identity = p[AccentKeys.IDENTITY] ?: return@withContext null
        val cover = p[AccentKeys.COVER] ?: return@withContext null
        val kind = p[AccentKeys.KIND]?.let { name -> AccentKind.entries.firstOrNull { it.name == name } } ?: return@withContext null
        // A record that lacks any of these restores nothing.
        fun color(key: Preferences.Key<String>) = p[key]?.let(ArtworkColor::parse)
        fun fraction(key: Preferences.Key<Double>) = p[key]?.takeIf { it in 0.0..1.0 }
        val palette = AccentPalette(kind, color(AccentKeys.COLOR) ?: return@withContext null,
            color(AccentKeys.RAW) ?: return@withContext null, color(AccentKeys.TEXT) ?: return@withContext null,
            color(AccentKeys.ON_ACCENT) ?: return@withContext null, fraction(AccentKeys.WASH) ?: return@withContext null,
            color(AccentKeys.BACKDROP) ?: return@withContext null, fraction(AccentKeys.STRENGTH) ?: return@withContext null)
        AccountPlaybackAccent(account, PlaybackAccentMemory(identity, cover, palette))
    }

    /** The kept colour for [accountKey] only; an entry of another account (or when nobody is stored) is forgotten, not kept for later. */
    suspend fun readFor(accountKey: String?): PlaybackAccentMemory? {
        val kept = read() ?: return null
        return kept.forAccount(accountKey) ?: run { clear(); null }
    }

    fun write(accountKey: String, memory: PlaybackAccentMemory) {
        scope.launch(io) {
            store.save {
                // One record: a record of the old shape (colour channels) leaves no keys behind.
                it.clear()
                it[AccentKeys.ACCOUNT] = accountKey; it[AccentKeys.IDENTITY] = memory.identity; it[AccentKeys.COVER] = memory.coverId
                val palette = memory.palette
                it[AccentKeys.KIND] = palette.kind.name; it[AccentKeys.COLOR] = palette.color.hex
                // Segno's 8-bit colours, so the restored palette equals the served one and nothing re-animates.
                it[AccentKeys.RAW] = palette.raw.hex; it[AccentKeys.TEXT] = palette.text.hex; it[AccentKeys.ON_ACCENT] = palette.onAccent.hex
                it[AccentKeys.WASH] = palette.washOpacity
                it[AccentKeys.BACKDROP] = palette.backdrop.hex; it[AccentKeys.STRENGTH] = palette.backdropStrength
            }
        }
    }

    fun clear() { scope.launch(io) { store.save { it.clear() } } }
}

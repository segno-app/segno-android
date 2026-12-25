package io.github.segno_app.android.playback

import android.content.Context
import io.github.segno_app.android.SegnoApp
import io.github.segno_app.android.session.Session
import io.github.segno_app.core.sync.LocalQueueStore
import io.github.segno_app.core.sync.OwnQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** AA-3: where one account's local queue copy lives (app-private, not backed up; keyed like the music cache). */
internal object OwnQueueFiles {
    // One store instance per account until sign-out, so that retiring it fences every writer that still holds it.
    private val stores = java.util.concurrent.ConcurrentHashMap<File, LocalQueueStore>()
    private fun file(context: Context, accountKey: String) = File(context.noBackupFilesDir, "queue/$accountKey.json")

    fun store(context: Context, session: Session): LocalQueueStore {
        val file = file(context, session.accountKey)
        return stores.getOrPut(file) { LocalQueueStore(file) }
    }

    /** ADR-015 §4: [session]'s saved copy without the songs a complete index no longer has; null: none. */
    suspend fun saved(app: SegnoApp, session: Session): OwnQueue? {
        val copy = withContext(Dispatchers.IO) { store(app, session).read() } ?: return null
        return copy.toOwnQueue(app.presentSongs(session.accountKey, copy.entries.map { it.songId }))
    }

    /** Sign-out of this account ([Session.accountKey]), whatever the playback service has seen: no copy, and no late write recreates it. */
    fun forget(context: Context, accountKey: String) {
        val file = file(context, accountKey)
        (stores.remove(file) ?: LocalQueueStore(file)).retire()
    }
}

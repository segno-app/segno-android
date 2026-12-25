package io.github.segno_app.android.ui.player

import android.os.Bundle
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.segno_app.android.ui.library.LocalLibrarySession
import io.github.segno_app.android.ui.library.RatingControl
import kotlinx.coroutines.CancellationException

/**
 * PF-2 item 4: the stars on Now Playing are the album's rating. The queue item carries it when the album was known
 * where the queue was built; otherwise (search, playlists) it comes from the index.
 *
 * ADR-015 §9: the album's rating in the index ([read] is `IndexDao.albumRating`, called off
 * the main thread), never a server read. The index wins whenever it knows the album, an un-rated 0
 * included (the queue item's [known] can be a stale snapshot); [known] only for an album the index does not know or a
 * failed read; else 0.
 */
internal suspend fun albumRatingOf(albumId: String, known: Int?, read: suspend (String) -> Int?): Int =
    (try { read(albumId) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }) ?: known ?: 0

@Composable
internal fun AlbumRatingControl(extras: Bundle?, tint: Color) {
    val albumId = extras?.getString("albumId")?.takeIf { it.isNotEmpty() } ?: return
    AlbumRatingControl(albumId, extras.takeIf { it.containsKey("albumRating") }?.getInt("albumRating"), tint)
}

/** The stars of [albumId]; [known]: the queue item's rating of it, if any. */
@Composable
internal fun AlbumRatingControl(albumId: String, known: Int?, tint: Color, starSize: Dp = 18.dp) {
    val session = LocalLibrarySession.current
    val app = LocalContext.current.applicationContext as? io.github.segno_app.android.SegnoApp
    // Connect §2.10: read live (the pushed value, else the index), never only the queue item's snapshot.
    val revision by (app?.ratingsRevision ?: kotlinx.coroutines.flow.MutableStateFlow(0)).collectAsState()
    val fetched by produceState<Int?>(app?.liveRatings?.get(albumId), albumId, known, session?.accountKey, revision) {
        app?.liveRatings?.get(albumId)?.let { value = it; return@produceState }
        if (session != null && app != null) {
            val store = app.libraryStore(session.accountKey)
            // LibraryStore.use runs the query on IO.
            value = albumRatingOf(albumId, known) { id -> store.use(null) { it.index().albumRating(id) } }
        }
    }
    Box(Modifier.testTag("npsRating")) { RatingControl(albumId, fetched ?: known ?: 0, tint, starSize = starSize) }
}

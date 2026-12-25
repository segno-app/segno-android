package io.github.segno_app.core.segno

import io.github.segno_app.core.model.Album
import io.github.segno_app.core.model.AlbumResume
import kotlinx.serialization.Serializable

// BP-CONN-28: the §8 ResumePoint as the client reads it, from the feed's `resume` items, `resume.updated` and an Album's
// `resume` (live REST answers). Unknown members (`heardMs`, `updatedBy`, `target`, …) are ignored.

@Serializable
data class ResumePoint(
    val kind: String = "album",
    val targetId: String = "",
    val songId: String,
    val index: Int,
    val positionMs: Long = 0,
    val songDurationMs: Long = 0,
    val updatedAt: String? = null,
) {
    val album: AlbumResume get() = AlbumResume(songId, index, positionMs, songDurationMs)
}

/** One album on the Continue Listening shelf (§8): resume at [resumeSongId], the [index]th of the album's songs, at 0:00. */
data class AlbumResumeItem(val album: Album, val resumeSongId: String, val index: Int)

/** Continue Listening's size : the newest 20 points of the index (BP-CONN-28). */
const val ALBUM_RESUME_SHELF_LIMIT = 20

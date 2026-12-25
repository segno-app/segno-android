package io.github.segno_app.android.playback

import android.os.Bundle
import io.github.segno_app.core.sync.StationResult

/**
 * The arguments of the station session commands ([START_STATION], [SKIP_ALBUM], [DISLIKE_ALBUM],
 * [UNDO_DISLIKE]), the session extras that describe the station, and the [StationResult] a command answers with in its
 * `SessionResult.extras` ([toBundle]/[fromBundle]), from which the UI picks its snackbar.
 */
object StationCommands {
    /** Command arguments: [START_STATION] (id, name), [UNDO_DISLIKE] (station, album). */
    const val ARG_STATION = "station"
    const val ARG_NAME = "name"
    const val ARG_ALBUM = "album"

    /** Session extras: the station feeding the queue (absent on a plain queue) and its name when known. */
    const val EXTRA_STATION = "station"
    const val EXTRA_STATION_NAME = "stationName"

    // The result's keys: its kind, and the command arguments' names ([ARG_STATION], [ARG_NAME], [ARG_ALBUM]) for its fields.
    private const val KIND = "stationResult"
    private const val ALBUM_NAME = "albumName"

    fun toBundle(result: StationResult): Bundle = Bundle().apply {
        // Literal names, not class names: R8 renames classes in release builds.
        putString(KIND, when (result) {
            is StationResult.Started -> "Started"
            is StationResult.NothingToPlay -> "NothingToPlay"
            is StationResult.CouldNotStart -> "CouldNotStart"
            StationResult.Skipped -> "Skipped"
            StationResult.CouldNotSkip -> "CouldNotSkip"
            is StationResult.Disliked -> "Disliked"
            is StationResult.CouldNotDislike -> "CouldNotDislike"
            StationResult.Undone -> "Undone"
            StationResult.Unavailable -> "Unavailable"
        })
        when (result) {
            is StationResult.Started -> { putString(ARG_STATION, result.station); putString(ARG_NAME, result.name) }
            is StationResult.NothingToPlay -> putString(ARG_NAME, result.name)
            is StationResult.CouldNotStart -> putString(ARG_NAME, result.name)
            is StationResult.Disliked -> { putString(ARG_STATION, result.station); putString(ARG_NAME, result.stationName)
                putString(ARG_ALBUM, result.album); putString(ALBUM_NAME, result.albumName) }
            is StationResult.CouldNotDislike -> putString(ALBUM_NAME, result.albumName)
            else -> Unit
        }
    }

    fun fromBundle(bundle: Bundle?): StationResult? {
        val b = bundle ?: return null
        fun s(key: String) = b.getString(key).orEmpty()
        return when (b.getString(KIND)) {
            "Started" -> StationResult.Started(s(ARG_STATION), s(ARG_NAME))
            "NothingToPlay" -> StationResult.NothingToPlay(s(ARG_NAME))
            "CouldNotStart" -> StationResult.CouldNotStart(s(ARG_NAME))
            "Skipped" -> StationResult.Skipped
            "CouldNotSkip" -> StationResult.CouldNotSkip
            "Disliked" -> StationResult.Disliked(s(ARG_STATION), s(ARG_NAME), s(ARG_ALBUM), s(ALBUM_NAME))
            "CouldNotDislike" -> StationResult.CouldNotDislike(s(ALBUM_NAME))
            "Undone" -> StationResult.Undone
            "Unavailable" -> StationResult.Unavailable
            else -> null
        }
    }
}

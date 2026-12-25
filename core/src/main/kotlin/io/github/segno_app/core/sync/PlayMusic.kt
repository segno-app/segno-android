package io.github.segno_app.core.sync

/**
 * §10, §10.1: what "Play music" plays (a voice request that names nothing, Play on an empty
 * player): resume the local queue, else start the Liked station, else nothing. Segno picks the albums (AGENTS.md
 * "Segno owns derived data"); the app builds no list of its own. Also holds [isGeneric] (what counts as "names nothing").
 */
object PlayMusic {
    /** The station "Play music" starts (§10.1). */
    const val LIKED_STATION = "liked"
    /** Its name as §10.1 lists it, for a Liked start that has no stations list at hand ("Play music", rule 10). */
    const val LIKED_NAME = "Liked"

    /** `MediaStore.EXTRA_MEDIA_FOCUS`, and its "anything" value. */
    const val EXTRA_MEDIA_FOCUS = "android.intent.extra.focus"
    const val FOCUS_ANY = "vnd.android.cursor.item/*"
    private val GENERIC_QUERIES = setOf("music", "some music", "songs", "some songs", "something", "anything")

    /**
     * AA-8 (V-F4): a voice request that names nothing ("play music on Segno" may arrive as "" or "music", or with the
     * "any" focus) is "Play music", not a title search for the word "music".
     */
    fun isGeneric(query: String?, focus: String?): Boolean =
        focus == FOCUS_ANY || query.isNullOrBlank() ||
            query.trim().trimEnd('.', '!', '?').lowercase(java.util.Locale.ROOT) in GENERIC_QUERIES

    sealed interface Choice {
        /** Rule 1: the local queue, at its saved position. */
        data class Resume(val queue: OwnQueue) : Choice
        /** Rule 2: start the Liked station (through Connect, `loadStation`). */
        object LikedStation : Choice
        /** Rule 3: nothing plays; [offline] picks "Nothing to play offline" over "Nothing to play right now". */
        data class NothingToPlay(val offline: Boolean) : Choice
    }

    /**
     * The start rule: [queue] (the player's, else the filtered local copy) → resume; else the server's features are
     * [known] and it is [reachable] and the request is [forPlayback] → the Liked station; else nothing.
     */
    fun choose(queue: OwnQueue?, known: Boolean, reachable: Boolean, forPlayback: Boolean): Choice = when {
        queue != null && queue.entries.isNotEmpty() -> Choice.Resume(queue)
        // Every `next` answer counts as served (§10.1): the card-only resumption request never asks.
        forPlayback && reachable && known -> Choice.LikedStation
        else -> Choice.NothingToPlay(offline = !reachable)
    }

    /** Stations are offered (Home's radio button, the car's station rows) when the server's features are [known] and it answers. */
    fun stationsOffered(known: Boolean, reachable: Boolean): Boolean = reachable && known
}

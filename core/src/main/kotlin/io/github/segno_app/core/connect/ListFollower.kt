package io.github.segno_app.core.connect

import io.github.segno_app.core.queues.SegnoQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * As the holder, follow a newer list of the held queue (own edits, Skip album, Dislike) like the Mac does:
 * read it and keep the current song playing ([HolderSession.adoptItems]). One read at a time; a list that
 * came in meanwhile ([latest]) is checked once it is done.
 *
 * A read that brings no newer list (no answer, no session, Segno still on an older version) is not tried again for that
 * version: it used to start itself again at once, forever on the main thread. A later announced
 * version, a reconnect ([connectionBack], as the Mac reads again) or the holder's next write (its `version_conflict`
 * adopts Segno's list) repair it. Once the holder session has ended there is nothing to follow.
 */
class ListFollower(private val scope: CoroutineScope, private val session: HolderSession, private val latest: () -> SegnoQueue?) {
    private var reading = false
    /** The queue and version whose read brought nothing newer. */
    private var missed: Pair<String, Long>? = null

    fun follow(q: SegnoQueue) {
        if (reading || !session.holding || q.id != session.queueId) return
        if (q.version <= (session.version ?: -1) || q.items == null || q.items == session.items) return
        if (missed == (q.id to q.version)) return
        reading = true
        scope.launch {
            try { session.adoptItems(q.version) } finally { reading = false }
            if ((session.version ?: -1) < q.version) missed = q.id to q.version
            latest()?.let(::follow)
        }
    }

    /** The socket reopened or the network came back: a list whose read failed is read again. */
    fun connectionBack() {
        missed = null
        latest()?.let(::follow)
    }
}

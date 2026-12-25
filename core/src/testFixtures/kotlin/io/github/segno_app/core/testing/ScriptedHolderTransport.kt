package io.github.segno_app.core.testing

import io.github.segno_app.core.connect.HolderTransport
import io.github.segno_app.core.queues.QueueWithSongs
import io.github.segno_app.core.segno.SegnoClient
import kotlinx.serialization.json.JsonObject

/**
 * A holder's transport for app tests (which do not see kotlinx.serialization): every playback write is answered `200`
 * with the next version, and a queue read answers [read].
 */
class ScriptedHolderTransport(private val read: (String) -> QueueWithSongs?) : HolderTransport {
    override suspend fun playback(queueId: String, body: JsonObject, leaseId: String, version: Long?, commandId: String?, error: String?) =
        SegnoClient.ConnectAnswer(200, """{"version": ${(version ?: 0) + 1}}""", null)
    override suspend fun queue(id: String): QueueWithSongs? = read(id)
}

package io.github.segno_app.core.sync

import io.github.segno_app.core.model.Station
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The Stations sheet: the last `GET /autodj/stations` answer, read when the sheet opens. A failed read
 * keeps the last list; null until one read succeeded (the sheet then says so). Another [refresh] key (another session)
 * forgets the old list first. Confined to the caller's (main) thread.
 */
class StationList {
    private val mutable = MutableStateFlow<List<Station>?>(null)
    val stations: StateFlow<List<Station>?> = mutable.asStateFlow()
    private var key: Any? = null

    /** Reads the list for the session [key]; true when the read succeeded. */
    suspend fun refresh(key: Any, read: suspend () -> List<Station>): Boolean {
        if (key != this.key) { this.key = key; mutable.value = null }
        return try {
            val list = read()
            if (key == this.key) mutable.value = list
            true
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { false }
    }

    /** The name of [id] in the last list, else null. */
    fun name(id: String): String? = mutable.value?.firstOrNull { it.id == id }?.name
}

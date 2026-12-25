package io.github.segno_app.android.ui.album

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.segno_app.core.segno.IndexReader
import io.github.segno_app.core.model.AlbumPage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** [page] is the album from the library index; [loading] until the first snapshot has completed; [failed]: not in the index, or the first sync failed. */
data class AlbumState(val page: AlbumPage? = null, val loading: Boolean = true, val failed: Boolean = false,
    /** Index answers so far (OF-1c-b's way back waits for the next one). */
    val answers: Int = 0)

/** ADR-014 §4: the album page reads the index and redraws after every sync write; [refresh] asks for a sync. */
class AlbumViewModel(id: String, index: IndexReader, private val requestSync: () -> Unit) : ViewModel() {
    private val mutable = MutableStateFlow(AlbumState())
    val state = mutable.asStateFlow()
    /** The last read had a completed index (see [refresh]). */
    private var current = false
    init {
        viewModelScope.launch {
            combine(index.gate, index.album(id)) { gate, page -> gate to page }.collect { (gate, page) ->
                current = gate.complete
                mutable.value = AlbumState(page, loading = page == null && gate.loading, failed = page == null && !gate.loading,
                    answers = mutable.value.answers + if (gate.complete) 1 else 0)
            }
        }
    }
    /** With a completed index the reload counts as an answer (a `304` sync re-emits nothing). */
    fun refresh() {
        requestSync()
        if (current) mutable.value = mutable.value.copy(answers = mutable.value.answers + 1)
    }
}

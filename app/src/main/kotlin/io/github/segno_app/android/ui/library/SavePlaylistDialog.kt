package io.github.segno_app.android.ui.library

import androidx.compose.foundation.layout.Column
import io.github.segno_app.android.ui.common.NoticeAction
import io.github.segno_app.android.ui.common.showNotice
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import io.github.segno_app.android.SegnoApp
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.*
import java.time.LocalDate
import io.github.segno_app.android.ui.theme.LocalSegnoAccent

/** The caller supplies an immutable snapshot of the entire queue, including earlier occurrences. */
@Composable
internal fun SavePlaylistDialog(songIds: List<String>, dismiss: () -> Unit, saved: (String) -> Unit,
    title: String = "Save as playlist", initialName: String? = null,
    /** Connect §2.15: the live queue itself (`live/save-as-playlist {name}`), not a snapshot of its song ids. */
    liveQueue: Boolean = false) {
    val session = LocalLibrarySession.current ?: return
    val app = LocalContext.current.applicationContext as SegnoApp
    val sessions = app.sessions
    var name by rememberSaveable { mutableStateOf(initialName ?: "Queue ${LocalDate.now()}") }
    var busy by remember { mutableStateOf(false) }
    // §2.8: one Idempotency-Key per user action, the same on its retries; a changed name is a new action (the
    // server answers the same key with another body `invalid_request`).
    var attempt by rememberSaveable { mutableStateOf<Pair<String, String>?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    fun save() {
        if (busy) return
        busy = true
        val sent = name.trim()
        val key = attempt?.takeIf { it.first == sent }?.second ?: java.util.UUID.randomUUID().toString()
        attempt = sent to key
        scope.launch {
            var failed = false
            try {
                val live = app.connect.commands?.takeIf { liveQueue && app.reachability.state.value.reachable }
                if (live != null) {
                    val id = live.saveAsPlaylist(sent)
                    if (id == null) failed = sessions.isCurrent(session.token)
                    else { app.librarySync.trigger(); if (sessions.isCurrent(session.token)) saved(id) }
                } else {
                    val result = app.indexWrites(session).createPlaylist(sent, songIds, key)
                    ensureActive()
                    if (sessions.isCurrent(session.token) && result is io.github.segno_app.core.segno.PlaylistWrite.Done) saved(result.playlistId)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if ((e as? io.github.segno_app.core.segno.SegnoError.Problem)?.unauthorized == true) sessions.segnoUnauthorized(session.token)
                else failed = sessions.isCurrent(session.token)
            }
            finally { busy = false }
            if (failed && snackbar.showNotice("Couldn't save the playlist", NoticeAction.Retry, indefinite = true) == SnackbarResult.ActionPerformed) save()
        }
    }
    AlertDialog(onDismissRequest = { if (!busy) dismiss() }, title = { Text(title) },
        text = { Column {
            OutlinedTextField(name, { name = it }, label = { Text("Playlist name") }, enabled = !busy, singleLine = true)
            if (busy) LinearProgressIndicator(color = LocalSegnoAccent.current.raw)
            io.github.segno_app.android.ui.common.SegnoSnackbarHost(snackbar)
        } },
        confirmButton = { TextButton(enabled = name.isNotBlank() && !busy && songIds.isNotEmpty(), onClick = ::save) { Text("Save") } },
        dismissButton = { TextButton(enabled = !busy, onClick = dismiss) { Text("Cancel") } })
}

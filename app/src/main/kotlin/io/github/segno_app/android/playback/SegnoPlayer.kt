package io.github.segno_app.android.playback

import android.os.Looper
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import io.github.segno_app.core.connect.TrackCause
import io.github.segno_app.core.playback.*
import io.github.segno_app.core.sync.StationRules
import kotlinx.coroutines.*

/** The live queue as the viewer's session shows it: items resolved from the index, the place from the live state. */
class LiveDisplay(val items: List<MediaItem>, val currentIndex: Int, val playing: Boolean, val repeat: String, val positionMs: () -> Long)

/** Media3's start of a new list: an unset index ([C.INDEX_UNSET]) is the first item, an unset position ([C.TIME_UNSET]) 0:00. */
internal fun mediaItemsStart(startIndex: Int, startPositionMs: Long): Pair<Int, Long> =
    (startIndex.takeIf { it != C.INDEX_UNSET } ?: 0) to (startPositionMs.takeIf { it != C.TIME_UNSET }?.coerceAtLeast(0) ?: 0)

/**
 * Connect §2.5, Play something: a live `load` of [songIds] from [startIndex] at [startPositionMs] (wide-layouts §2: Continue's
 * saved point); its [offline] start, when Segno gives no answer, plays the same place here.
 */
internal fun liveLoad(songIds: List<String>, startIndex: Int, startPositionMs: Long, name: String?, playlistId: String? = null,
    offline: (index: Int, positionMs: Long) -> Unit): LiveAction.Load {
    val (start, position) = mediaItemsStart(startIndex, startPositionMs)
    return LiveAction.Load(songIds, start, name, position, { offline(start, position) }, playlistId)
}

/** The `positionMs` a [LiveAction.Load] sends (§7.9 `load` `positionMs?`): only for a start inside the song, else none. */
internal val LiveAction.Load.sentPositionMs: Long? get() = positionMs.takeIf { it > 0 }

/** A control on the session player while Connect is active (indices are the shown list's). */
sealed interface LiveAction {
    data object Play : LiveAction
    data object Pause : LiveAction
    data object Next : LiveAction
    data object Previous : LiveAction
    data class Seek(val positionMs: Long) : LiveAction
    data class Jump(val index: Int, val positionMs: Long) : LiveAction
    /**
     * [positionMs]: where the song at [index] starts (wide-layouts §2: Continue at the album's saved point; 0 for every other
     * start). [offline]: plays the same songs locally when the holder gets no answer from Segno.
     * [playlistId]: the songs are that whole playlist in its order, loaded as `load {playlistId}` (§7.9, as the Mac), so
     * the queue carries the playlist's name.
     */
    data class Load(val songIds: List<String>, val index: Int, val name: String?, val positionMs: Long = 0,
        val offline: (() -> Unit)? = null, val playlistId: String? = null) : LiveAction
    /** [entryIds]: the AL-3 Undo's ids of the added items ([QueueInsertions.insert]); empty for an untracked add. */
    data class Add(val songIds: List<String>, val at: Int, val entryIds: List<String> = emptyList()) : LiveAction
    data class Remove(val indices: List<Int>) : LiveAction
    data class Move(val from: Int, val at: Int) : LiveAction
    /** An album drag (rows [from] until [to], the first at [at] afterwards), as one group `move` (BP-CONN-24). */
    data class MoveBlock(val from: Int, val to: Int, val at: Int) : LiveAction
    data object Clear : LiveAction
    data class Repeat(val mode: String) : LiveAction
}

private const val START_PLAY_WINDOW_MS = 1_500L

/** Extras key on the first item of a start: the queue's name for Segno (a playlist's, sent when it loads as songs). */
const val LOAD_NAME = "segnoLoadName"
/** Extras key on the first item of a start: the playlist the items are, whole and in order ([LiveAction.Load.playlistId]). */
const val LOAD_PLAYLIST = "segnoLoadPlaylist"


/** Only this full-queue player is exposed to MediaSession. Stream locations stay below the seam. */
@UnstableApi
class SegnoPlayer(
    val controller: PlaybackController,
    private val resolveEntry: (MediaItem) -> QueueEntry,
    /** Cover bytes for the current item's session metadata (null: the item keeps only its artwork URI). */
    artworkLoader: (suspend (String) -> ByteArray?)? = null,
    /** False for items from an ended session; such a request is dropped as a whole (it raced a sign-out). */
    private val admit: (MediaItem) -> Boolean = { true },
    /** BAT-2: queue offsets whose session covers are held ([io.github.segno_app.core.playback.BackgroundWorkPolicy.sessionCoverOffsets]). */
    private val coverOffsets: (PlaybackState) -> List<Int> = { listOf(0, 1, -1) },
    /** Whether the controller honours a seek in the current item ([currentItemSeekable]); cheap, read on Main. */
    private val seekable: (PlaybackState) -> Boolean = { true },
    /** A station feeds the queue, so Repeat is not switched on ([StationRules.allows], BP-CONN-40). */
    private val stationFeeds: () -> Boolean = { false },
    /** Segno Connect (API §7.9): null for a player without it (tests, previews). */
    private val connect: io.github.segno_app.android.connect.ConnectPlayback? = null,
    /** Connect §2.10: the album rating Segno pushed last, which wins over the queue item's snapshot. */
    private val liveRating: (String) -> Int? = { null },
) : SimpleBasePlayer(Looper.getMainLooper()) {
    /** Connect state changed (live view, holder): publish again. */
    fun refreshLive() = invalidateState()
    private fun viewer(): LiveDisplay? = connect?.viewer()
    /** Connect owns the queue: starts, edits, Clear, repeat and shuffle go to Segno, whoever plays. */
    private fun connected() = connect?.active() == true
    private fun holding() = connect?.holding() == true
    /** Holds a lease and plays it: its own skips and seeks act here. Paused here there is no lease (§7.9.4). */
    private fun leased() = connect?.leased() == true
    private fun send(action: LiveAction) { connect?.send(action) }
    /** The list controllers see: the live queue's while viewing (the engine is empty then, or holds an old own queue). */
    private var swallowPlayUntil = 0L

    private fun allows(edit: StationRules.Edit) = StationRules.allows(edit, stationFeeds())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var automatic = false
    private val advanceTracker = AdvanceTracker(controller.state.value)
    private val artworkData = artworkLoader?.let { CurrentArtworkData(scope, it) { invalidateState() } }

    /** Nonstandard playback data travels in session extras, whose changes are observable. */
    internal val successorEntryId: String? get() = controller.successorEntry?.id?.toString()

    init {
        scope.launch {
            controller.state.collect { state ->
                automatic = advanceTracker.observe(state)
                artworkData?.track(neighbourCovers(state))
                invalidateState()
                automatic = false
            }
        }
    }

    /**
     * Items of the last published queue. getState runs on Main for every state change and maps the whole queue;
     * rebuilding (and re-signing the artwork URI of) every item kept Main busy with a few hundred tracks. An
     * item is reused while its entry is unchanged and its artwork URI is still the one to publish.
     */
    private var queueItems = HashMap<QueueEntry, MediaItem>()
    private fun queueItem(entry: QueueEntry, built: HashMap<QueueEntry, MediaItem>): MediaItem {
        val cached = queueItems[entry]?.takeIf { it.mediaMetadata.artworkUri == entry.coverArtId?.let { id -> io.github.segno_app.android.artwork.ArtworkContentProvider.uri(id) } }
        return (cached ?: mediaItem(entry)).also { built[entry] = it }
    }

    private var publishedSeekable = true
    /** Cache or capability knowledge changed without a controller state change: republish if the seek capability moved. */
    fun refreshSeekCapability() { if (seekable(controller.state.value) != publishedSeekable) invalidateState() }

    override fun getState(): State {
        io.github.segno_app.android.diag.BatteryLog.count(io.github.segno_app.android.diag.BatteryIds.SESSION_STATE)
        viewer()?.let { return viewerState(it) }
        val state = controller.state.value
        val currentSeekable = seekable(state).also { publishedSeekable = it }
        val current = shownIndex(state)
        val built = HashMap<QueueEntry, MediaItem>(state.queue.size)
        val playlist = state.queue.mapIndexed { index, entry ->
            val item = queueItem(entry, built)
            MediaItemData.Builder(entry.id).setMediaItem(item)
                .apply { if (artworkData != null && index == current) setMediaMetadata(currentMetadata(item.mediaMetadata, entry)) }
                // The current item's length is the engine's once known (NPS-2b), so the playhead ends with the audio.
                .setDurationUs((if (index == state.currentIndex) state.displayDurationMs else entry.durationMs).let { if (it > 0) it * 1000 else C.TIME_UNSET })
                .setIsSeekable(index != state.currentIndex || currentSeekable).build()
        }
        val playbackState = playbackStateFor(state, playlistEmpty = playlist.isEmpty())
        val builder = State.Builder()
            .setAvailableCommands(Player.Commands.Builder().addAll(*sessionCommands(currentSeekable).toIntArray()).build())
            .setShuffleModeEnabled(false)
            .setRepeatMode(when (state.repeatMode) {
                RepeatMode.OFF -> Player.REPEAT_MODE_OFF
                RepeatMode.ALL -> Player.REPEAT_MODE_ALL
                RepeatMode.ONE -> Player.REPEAT_MODE_ONE
            })
            .setPlaylist(playlist.also { queueItems = built })
            .setCurrentMediaItemIndex(current)
            .setPlayWhenReady(state.isPlaying, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(playbackState)
            .setIsLoading(loadingFor(playbackState, state.isBuffering))
            .setContentPositionMs { if (state.status == "Finished") state.queue.lastOrNull()?.durationMs ?: 0 else controller.positionMs }
        state.failure?.takeIf { playbackState == Player.STATE_IDLE }?.let { builder.setPlayerError(PlaybackException("Can't play this track", null,
            when (it) {
                PlaybackFailure.NotFound -> PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND
                PlaybackFailure.Decode -> PlaybackException.ERROR_CODE_DECODING_FAILED
                PlaybackFailure.Unauthorized, is PlaybackFailure.Http -> PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
                else -> PlaybackException.ERROR_CODE_IO_UNSPECIFIED
            })) }
        if (automatic) builder.setPositionDiscontinuity(Player.DISCONTINUITY_REASON_AUTO_TRANSITION, 0)
        return builder.build()
    }

    /**
     * Segno Connect viewer: the live queue another device plays, published from the live state with the engine empty
     * (no audio, no buffering, no prefetch). Controllers extrapolate the position while it plays, at their own rates.
     */
    private var livePlaylistOf: List<MediaItem>? = null
    private var livePlaylist: List<MediaItemData> = emptyList()
    private fun viewerState(live: LiveDisplay): State {
        // Built once per item list (one per queue version), not on every getState (Main; AA-2: a few hundred items).
        if (livePlaylistOf !== live.items) {
            livePlaylist = live.items.mapIndexed { i, item ->
                MediaItemData.Builder("live-$i-${item.mediaId}").setMediaItem(item)
                    .setDurationUs(item.mediaMetadata.durationMs?.takeIf { it > 0 }?.times(1000) ?: C.TIME_UNSET).setIsSeekable(true).build()
            }
            livePlaylistOf = live.items
        }
        val playlist = livePlaylist
        val current = live.currentIndex.coerceIn(0, (playlist.size - 1).coerceAtLeast(0))
        return State.Builder()
            .setAvailableCommands(Player.Commands.Builder().addAll(*sessionCommands(true).toIntArray()).build())
            .setRepeatMode(when (live.repeat) { "all" -> Player.REPEAT_MODE_ALL; "one" -> Player.REPEAT_MODE_ONE; else -> Player.REPEAT_MODE_OFF })
            .setShuffleModeEnabled(false)
            .setPlaylist(playlist)
            .setCurrentMediaItemIndex(if (playlist.isEmpty()) C.INDEX_UNSET else current)
            .setPlayWhenReady(live.playing, Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE)
            .setPlaybackState(if (playlist.isEmpty()) Player.STATE_IDLE else Player.STATE_READY)
            .setContentPositionMs { live.positionMs() }
            .build()
    }

    /**
     * What controllers that never connect through the library callback (SystemUI, Android Auto's now-playing)
     * read as the current metadata: the cover as bytes and no artwork URI, which they could not open anyway.
     * The queue items themselves keep the URI for hosts that hold a grant.
     */
    private fun currentMetadata(base: MediaMetadata, entry: QueueEntry): MediaMetadata {
        val bytes = artworkData?.bytes(entry.coverArtId)
        val builder = base.buildUpon().setArtworkUri(null)
        entry.albumId?.let(liveRating)?.let { rating ->
            builder.setExtras(android.os.Bundle(base.extras ?: android.os.Bundle()).apply { putInt("albumRating", rating) }) }
        return MetadataGuard.guard(
            if (bytes != null) builder.setArtworkData(bytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER).build() else builder.build())
    }

    /** The item the session shows as current, also while nothing is prepared (index 0) or the queue has finished (last item). */
    private fun shownIndex(state: PlaybackState): Int =
        state.currentIndex ?: if (state.queue.isEmpty()) C.INDEX_UNSET else if (state.status == "Finished") state.queue.lastIndex else 0

    private fun neighbourCovers(state: PlaybackState): List<String> {
        val index = shownIndex(state).takeIf { it != C.INDEX_UNSET } ?: return emptyList()
        // BAT-2: screen off and playing, only the current cover (one fetch per track, at the track change, from the
        // disk cache when possible); the neighbours are fetched again once the screen is on.
        return coverOffsets(state).mapNotNull { state.queue.getOrNull(index + it)?.coverArtId }.distinct()
    }

    private fun done(block: () -> Unit): ListenableFuture<*> {
        block()
        return Futures.immediateVoidFuture()
    }
    override fun handleSetPlayWhenReady(playWhenReady: Boolean) = done {
        PlaybackDiagnostics.onPlayWhenReadyHandled(playWhenReady) // records the request only; reads no player state
        // A start's own Play (setMediaItems + prepare + play): the load already plays it where Play goes.
        if (connected() && playWhenReady && android.os.SystemClock.elapsedRealtime() < swallowPlayUntil) { swallowPlayUntil = 0; return@done }
        if (connected() && playWhenReady) { if (!controller.isPlaying) send(LiveAction.Play); return@done }
        if (connected() && !holding()) { send(LiveAction.Pause); return@done }
        if (playWhenReady) {
            // Media3 keeps the ended timeline visible; Play explicitly restarts the retained queue.
            if (controller.status == "Finished") controller.play(0) else controller.play()
        } else controller.pause()
    }
    override fun handleSetRepeatMode(repeatMode: Int) = done {
        if (repeatMode != Player.REPEAT_MODE_OFF && !allows(StationRules.Edit.REPEAT_ON)) return@done
        if (connected()) { send(LiveAction.Repeat(when (repeatMode) { Player.REPEAT_MODE_ALL -> "all"; Player.REPEAT_MODE_ONE -> "one"; else -> "off" })); return@done }
        controller.setRepeatMode(when (repeatMode) {
            Player.REPEAT_MODE_ALL -> RepeatMode.ALL
            Player.REPEAT_MODE_ONE -> RepeatMode.ONE
            else -> RepeatMode.OFF
        })
    }
    // A viewer's engine stays unloaded (an own queue it still holds is not buffered).
    override fun handlePrepare() = done { if (viewer() == null) controller.prepare() }
    override fun handleStop() = done { controller.stop() }
    override fun handleRelease() = done { scope.cancel(); controller.release() }
    override fun handleSetMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long) = done {
        if (!mediaItems.all(admit)) return@done
        // AA-3: a voice request for the queue we already play must not rebuild it (no re-buffer, no jump); also the queue
        // a Connect car start already put here (handed back unchanged). Under Connect unconditionally:
        // the live queue may have moved meanwhile (a station refill, a stop), and no car caller that keeps the queue wants
        // a `load {songIds}` (a new plain queue on Segno) instead.
        val keep = mediaItems.firstOrNull()?.mediaMetadata?.extras?.getBoolean(AutoLibraryCallback.KEEP_QUEUE) == true
        if (keep && (connected() || mediaItems.map { it.mediaId } == controller.queue.map { "song/${it.songId}" })) return@done
        // Connect §2.5: Play something is always a load into a new live queue; Segno plays it where Play goes.
        if (connected()) {
            val extras = mediaItems.firstOrNull()?.mediaMetadata?.extras
            send(liveLoad(mediaItems.map { it.mediaId.removePrefix("song/") }, startIndex, startPositionMs,
                extras?.getString(LOAD_NAME), extras?.getString(LOAD_PLAYLIST)) { start, position ->
                controller.replaceQueue(resolveUniqueEntries(mediaItems, emptySet()), start, position, true) })
            swallowPlayUntil = android.os.SystemClock.elapsedRealtime() + START_PLAY_WINDOW_MS
            return@done
        }
        val (start, position) = mediaItemsStart(startIndex, startPositionMs)
        controller.replaceQueue(resolveUniqueEntries(mediaItems, emptySet()), start, position, controller.playWhenReady)
    }
    override fun handleAddMediaItems(index: Int, mediaItems: List<MediaItem>) = done {
        if (!mediaItems.all(admit)) return@done
        if (connected()) { send(LiveAction.Add(mediaItems.map { it.mediaId.removePrefix("song/") }, index, mediaItems.mapNotNull(QueueInsertions::entryId))); return@done }
        controller.insert(resolveUniqueEntries(mediaItems, controller.queue.map { it.id }.toSet()), controller.queue.getOrNull(index)?.id)
    }
    // Requests from another media controller may reuse metadata. Each occurrence still needs its own ID.
    private fun resolveUniqueEntries(items: List<MediaItem>, occupied: Set<java.util.UUID>): List<QueueEntry> {
        val used = occupied.toMutableSet()
        return items.map { item ->
            var entry = resolveEntry(item)
            while (!used.add(entry.id)) entry = entry.copy(id = java.util.UUID.randomUUID())
            entry
        }
    }
    override fun handleMoveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int) = done {
        if (connected()) { send(if (toIndex - fromIndex == 1) LiveAction.Move(fromIndex, newIndex) else LiveAction.MoveBlock(fromIndex, toIndex, newIndex)); return@done }
        val moving = controller.queue.subList(fromIndex, toIndex).map { it.id }
        val remaining = controller.queue.filterNot { it.id in moving }
        controller.move(moving, remaining.getOrNull(newIndex)?.id)
    }
    override fun handleRemoveMediaItems(fromIndex: Int, toIndex: Int) = done {
        // Against the shown list (a viewer's first row is not the whole queue).
        val connected = connected()
        // Under Connect every removal is `/live/edit remove`, the last song's too: the
        // same queue becomes empty and the swipe's Undo puts it back. New queue is its own command ([newQueue]).
        if (connected) { send(LiveAction.Remove((fromIndex until toIndex).toList())); return@done }
        controller.remove(controller.queue.subList(fromIndex, toIndex).map { it.id })
    }
    /**
     * New queue under Connect (QueueSheet's menu, [NEW_QUEUE]): §7.9 `new`, a new empty live queue; the old one stays in
     * the Queues list. Not connected by now: nothing (the menu offers the local clear with its Undo then).
     */
    fun newQueue() {
        if (connected()) send(LiveAction.Clear)
    }
    /**
     * AL-3 Undo ([QueueInsertions.undo]): a hand edit, never New queue. Under Connect Segno's items carry no entry ids, so
     * Connect undoes it from what the add's answer said it added; offline the entries [ids] still queued go.
     */
    fun undoInsert(ids: Set<String>) {
        if (connected()) { connect?.undoInsert(ids); return }
        controller.queue.filter { it.id.toString() in ids }.map { it.id }.takeIf { it.isNotEmpty() }?.let(controller::remove)
    }

    /** A move here; under Connect its track write carries [cause] when the item really changed (§7.6). */
    private fun moveByHand(cause: String, move: () -> Unit) {
        val c = connect ?: return move()
        val from = controller.currentIndex
        // A load that waits for the network has not changed the index yet, but will.
        c.byHand(cause) { move(); controller.currentIndex != from || controller.state.value.waiting != null }
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int) = done {
        PlaybackDiagnostics.onSeekHandled(mediaItemIndex, positionMs)
        // Viewing, or paused here without a lease (§7.9.4): the move is a command, as from any controller.
        if (connected() && !leased()) {
            val pos = positionMs.takeIf { it != C.TIME_UNSET } ?: 0
            send(when (seekCommand) {
                Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> LiveAction.Previous
                Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> LiveAction.Next
                else -> if (mediaItemIndex == (viewer()?.currentIndex ?: controller.currentIndex)) LiveAction.Seek(pos) else LiveAction.Jump(mediaItemIndex, pos)
            })
            return@done
        }
        // The holder moves here (a track write with its cause tells Segno, §7.6); its Play waits for that write (ConnectPlayback).
        when (seekCommand) {
            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> moveByHand(TrackCause.PREVIOUS) { controller.previous() }
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> moveByHand(TrackCause.NEXT) { controller.next() }
            else -> moveByHand(TrackCause.JUMP) { controller.seek(mediaItemIndex, positionMs.takeIf { it != C.TIME_UNSET } ?: 0) }
        }
    }

    companion object {
        fun mediaItem(entry: QueueEntry): MediaItem = MediaItem.Builder().setMediaId("song/${entry.songId}")
            .setMediaMetadata(MediaMetadata.Builder().setTitle(entry.title).setArtist(entry.artist)
                .setExtras(android.os.Bundle().apply { putString("coverArtId", entry.coverArtId); putString("albumId", entry.albumId)
                    putString("queueEntryId", entry.id.toString())
                    entry.albumRating?.let { putInt("albumRating", it) }
                    putString("formatName", entry.formatName)
                    entry.bitRate?.let { putInt("bitRate", it) }
                    entry.bitDepth?.let { putInt("bitDepth", it) }
                    entry.sampleRate?.let { putInt("sampleRate", it) }
                    putString("albumContinuationId", entry.albumContinuationId)
                    entry.discSubtitle?.let { putString("discSubtitle", it) }
                    putBoolean("cached", entry.source is TrackSource.CachedFile)
                    putReplayGain(entry.replayGain) })
                .setArtworkUri(entry.coverArtId?.let { io.github.segno_app.android.artwork.ArtworkContentProvider.uri(it) })
                .setAlbumTitle(entry.album).setAlbumArtist(entry.albumArtist).setReleaseYear(entry.year).setTrackNumber(entry.trackNumber).setDiscNumber(entry.discNumber)
                .setDurationMs(entry.durationMs.takeIf { it > 0 }).setIsPlayable(true).setIsBrowsable(false).build().let(MetadataGuard::guard))
            .build()
    }
}

/**
 * The shared [SeekPolicy] as the controller applies it (PlaybackController.seek ignores a positive seek in
 * an uncached transcode the server cannot start at `offsetMs`), so every session client sees the same capability as
 * the phone's seek bar. [completeInCache] must be a cheap lookup (it runs on Main for every state change).
 */
internal fun currentItemSeekable(state: io.github.segno_app.core.playback.PlaybackState, completeInCache: (String) -> Boolean, transcodeSeeks: Boolean): Boolean {
    val source = state.currentOccurrence?.item?.source
    return SeekPolicy.isSeekable(source, source is TrackSource.Remote && completeInCache(source.songId), transcodeSeeks)
}

/** The commands the session offers; seeking inside the current item only when it is [currentSeekable]. */
internal fun sessionCommands(currentSeekable: Boolean): List<Int> = listOfNotNull(
    Player.COMMAND_SET_REPEAT_MODE,
    Player.COMMAND_PLAY_PAUSE, Player.COMMAND_PREPARE, Player.COMMAND_STOP,
    Player.COMMAND_SEEK_TO_MEDIA_ITEM,
    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
    Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_PREVIOUS,
    Player.COMMAND_CHANGE_MEDIA_ITEMS, Player.COMMAND_SET_MEDIA_ITEM,
    Player.COMMAND_GET_TIMELINE, Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
    Player.COMMAND_GET_METADATA, Player.COMMAND_RELEASE,
    Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM.takeIf { currentSeekable },
)

/**
 * The Media3 state for the controller's [state]. `State.Builder` requires an empty playlist to be IDLE or ENDED and an
 * error to come with IDLE, so `waiting` never overrides either, however the engine's flags line up.
 */
internal fun playbackStateFor(state: io.github.segno_app.core.playback.PlaybackState, playlistEmpty: Boolean) = when {
    playlistEmpty -> Player.STATE_IDLE
    state.waiting != null -> Player.STATE_BUFFERING
    state.failure != null -> Player.STATE_IDLE
    state.status == "Finished" -> Player.STATE_ENDED
    !state.isPrepared -> Player.STATE_IDLE
    state.isBuffering -> Player.STATE_BUFFERING
    else -> Player.STATE_READY
}

/**
 * Media3 rejects a state that is loading while idle or ended (`SimpleBasePlayer.State.Builder.build`). The engine's
 * buffering flag can outlive a stop or a failure (stopping while it waits for the network), so it only counts as
 * loading while the player is buffering or ready.
 */
internal fun loadingFor(playbackState: Int, buffering: Boolean) =
    buffering && playbackState != Player.STATE_IDLE && playbackState != Player.STATE_ENDED

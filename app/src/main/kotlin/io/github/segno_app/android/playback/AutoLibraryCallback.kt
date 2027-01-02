package io.github.segno_app.android.playback

import android.content.Intent
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionError
import android.os.Bundle
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import io.github.segno_app.android.SegnoApp
import io.github.segno_app.android.artwork.ArtworkContentProvider
import io.github.segno_app.android.session.Session
import io.github.segno_app.android.session.SessionState
import io.github.segno_app.android.session.SessionEnded
import io.github.segno_app.android.session.request
import io.github.segno_app.core.library.LibraryNode
import io.github.segno_app.core.library.CarFallback
import io.github.segno_app.core.library.CarReloads
import io.github.segno_app.core.library.CarReloads.atMostEvery
import io.github.segno_app.core.library.LibraryTree
import io.github.segno_app.core.model.LibraryError
import io.github.segno_app.core.segno.SegnoError
import io.github.segno_app.core.sync.OwnQueue
import io.github.segno_app.core.sync.PlayMusic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Android Auto browse tree and playback entry points (architecture §13). Browsing needs a signed-in session;
 * the tree itself lives in `:core` so structure and paging are JVM-tested.
 */
@UnstableApi
open class AutoLibraryCallback(
    private val app: SegnoApp,
    private val scope: CoroutineScope,
    /** The player's queue when it has one (read on Main): step 1 of the empty voice request before the local copy. */
    private val playerQueue: () -> OwnQueue? = { null },
    /**
     * Called on Main right before a start request hands the player a new queue: the server save waits for playback (AA-3).
     * Returns the token the request tags its items with. The arguments are the station feeding that queue
     * and its name, else null.
     */
    private val onStartQueue: (station: String?, name: String?) -> Long? = { _, _ -> null },
    /** The session's queue keeper, whose first lookup a start request waits for; null: none yet. */
    private val keeper: () -> io.github.segno_app.core.sync.QueueSync? = { null },
    /** The player plays (read on Main): the Queues tab's current row says "Playing on this phone", as on the phone. */
    private val playingHere: () -> Boolean = { false },
    /** The player's state changes; on each the Queues tab checks whether the current queue changed. */
    private val playerTicks: Flow<Any?> = kotlinx.coroutines.flow.emptyFlow(),
    /** Connect: this phone only views another device's playback (read on Main); see [ViewerCommands]. */
    private val viewing: () -> Boolean = { false },
    /** Connect: another device plays the live queue (read on Main): no resume card here then (spec §3). */
    private val othersPlay: () -> Boolean = { false },
    /** Connect owns the queue (read on Main): what the station row's rule 1 reads ([carLive]); null: not under Connect. */
    private val connectLive: () -> CarConnect? = { null },
) : MediaLibrarySession.Callback {
    companion object {
        /** Queue-item extra naming the session that resolved an Auto request; the player drops it once that session ended. */
        const val SESSION_TAG = "autoSessionToken"
        /** Root hint a media browser client may send with its page size (MediaBrowserCompat.EXTRA_PAGE_SIZE). */
        const val PAGE_SIZE_HINT = "android.media.browse.extra.PAGE_SIZE"
        /** A cold start by Auto can ask before the stored login has been restored. */
        private const val RESTORE_WAIT_MS = 2_000L
        /** No session (signed out, or the token was refused): the sign-in happens on the phone. */
        // "phone": only a phone projects Android Auto.
        internal const val CAR_NOT_CONNECTED = "Sign in on your phone"
        private const val SEARCH_COUNT_LIMIT = LibraryTree.MAX_PAGE_SIZE
        /** The only non-tree ids the player resolves (`PlaybackDependencies.resolveEntry`). */
        private const val SONG_PREFIX = "song/"
        /** Item extra: the player already holds exactly this queue, so setting it must not rebuild it (AA-3 voice step 1). */
        const val KEEP_QUEUE = "autoKeepQueue"
        /** Item extra: the token of the start request that installs the queue (`QueueEntry.startToken`); the coordinator recognises the install by it (AA-3). */
        const val START_TOKEN = "autoStartToken"
        /** Item extra (§10.1): the station that feeds the queue being started; read by [start]. */
        const val STATION = "autoStation"
        /** Item extra: that station's name, for the keeper's [io.github.segno_app.core.sync.QueueSync.stationName]. */
        const val STATION_NAME = "autoStationName"
        /** Resumption may only show a card: it gives up (cleanly) when the start takes longer than this. */
        private const val RESUMPTION_TIMEOUT_MS = 10_000L
        /** What a station start on resumption leaves of [RESUMPTION_TIMEOUT_MS] for building the items. */
        private const val RESUMPTION_ITEMS_MS = 1_000L
        private const val TAILSCALE_BUDGET_MS = 4_000L
        /** AA-5: bursts of tree changes (a flaky link, a download batch) reach the car as one reload. */
        private const val RELOAD_COALESCE_MS = 500L
        /** A car opening the root asks for a fresh verdict when the last one is older than this. */
        private const val CAR_REFRESH_MS = 30_000L
        /** How long the Queues tab waits for its wake read before it shows the last one (the phone list's 2 s). */
        private const val QUEUES_READ_MS = 2_000L

    }

    /**
     * ADR-015 §9: a request from a car host (Android Auto, the DHU or AAOS,
     * [ControllerTrust.isCarHost]) that [ControllerTrust] accepted keeps [SegnoApp.carBrowsing] true for its window.
     * Reachability counts it as attended, so a dead zone switches the car to the phone's music. Not `onDisconnected`:
     * the legacy browser bridge never sends one.
     */
    private fun carRequest(controller: MediaSession.ControllerInfo) {
        if (isCar(controller)) {
            app.carBrowsing.request(); app.connect.carCommand()
        }
    }

    /** Only trusted controllers may connect; each gets a read grant on the (non-exported) artwork provider. */
    override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
        if (!ControllerTrust.accepts(controller.uid, android.os.Process.myUid(), controller.isTrusted,
                controller.isPackageNameVerified, ControllerTrust.approvedSigner(app.packageManager, controller.packageName))) return MediaSession.ConnectionResult.reject()
        if (controller.uid != android.os.Process.myUid()) runCatching {
            app.grantUriPermission(controller.packageName, ArtworkContentProvider.BASE_URI,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
        }
        carRequest(controller)
        // Authenticated above, so full session, library and player commands. (super.onConnect returns Media3's
        // "not implemented" sentinel, which subclasses could not extend and which gives non-Media3-trusted hosts read access only.)
        return MediaSession.ConnectionResult.AcceptedResultBuilder(session).build()
    }

    private suspend fun connected(): Session? {
        val state = withTimeoutOrNull(RESTORE_WAIT_MS) {
            // Off Main's critical path: a cold start may ask before the stored login is restored (still Restoring, LG-5).
            app.sessions.state.first { it !is SessionState.Restoring && it !is SessionState.Connecting }
        }
        return (state as? SessionState.Connected)?.session
    }

    private fun <T : Any> signIn() = LibraryResult.ofError<T>(SessionError(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED, CAR_NOT_CONNECTED))

    private suspend fun <T : Any> libraryCall(block: suspend (LibraryTree, Session) -> LibraryResult<T>): LibraryResult<T> {
        val session = connected() ?: return signIn<T>()
        try {
            // AA-6: browsing and search follow "Complete albums only" on the phone tree; playback (withTree) does not.
            return served(session, app.settings.completeAlbumsOnly.value) { tree -> block(tree, session) }
        } catch (_: SessionEnded) {
            return signIn<T>()
        } catch (e: CancellationException) {
            throw e
        } catch (e: SegnoError.Problem) {
            // ADR-015 §9: a revoked token (car search's `/search`) ends the session; anything else is an I/O error.
            if (e.status != 401) return LibraryResult.ofError<T>(SessionError.ERROR_IO)
            app.sessions.segnoUnauthorized(session.token)
            return signIn<T>()
        } catch (_: LibraryError.NotFound) {
            return LibraryResult.ofError<T>(SessionError.ERROR_BAD_VALUE)
        } catch (_: Exception) {
            return LibraryResult.ofError<T>(SessionError.ERROR_IO)
        }
    }

    private fun items(nodes: List<LibraryNode>, params: LibraryParams?): LibraryResult<ImmutableList<MediaItem>> =
        LibraryResult.ofItemList(nodes.map(AutoMediaItems::browse), params)

    /** Largest list the connected hosts show. Starts at the conservative default; a root hint can only lower it. */
    @Volatile private var listLimit = LibraryTree.DEFAULT_LIMIT

    /**
     * The car's lists change without a sign-in change: the server's reachability switches the tree (at most once per
     * [CarReloads.SWITCH_GAP_MS], so a flaky link doesn't keep reloading), "Complete albums only" changes, the index tree's
     * refresh mark moves (ADR-014 S8: `complete` turned true, or a snapshot's sweep) while the car reads the index, or a
     * pass over the phone's content changed the phone's lists while the car reads them (also when only the on-phone
     * tracks moved an album or playlist across "complete", [CarReloads.phoneLists]; or the kept sets changed). One flow per
     * subscription.
     */
    private fun treeChanged(): Flow<Unit> {
        val switches = app.reachability.state.map(CarFallback::browsePhone).distinctUntilChanged().drop(1).map { }
        var kept = keptKeys()
        var lists: Map<String, Boolean>? = null
        val phone = app.phoneRuns.drop(1).onStart { lists = phoneLists() }.filter {
            val now = keptKeys()
            val keptChanged = now != kept
            kept = now
            val onPhone = CarFallback.browsePhone(app.reachability.state.value)
            // Read only while the car reads the phone; a baseline from before is still the right comparison.
            val listsChanged = onPhone && phoneLists().let { current -> (current != null && current != lists).also { if (current != null) lists = current } }
            onPhone && (keptChanged || listsChanged)
        }.map { }
        val index = indexChanged { it.treeMark }
        return merge(switches.atMostEvery(CarReloads.SWITCH_GAP_MS), app.settings.completeAlbumsOnly.drop(1).map { }, phone, index)
    }

    /**
     * A change of [mark] in the current session's index (not its first value), while the car reads Segno's index rather
     * than the phone's own copy.
     */
    private fun <T> indexChanged(mark: (io.github.segno_app.core.segno.IndexReader) -> Flow<T>): Flow<Unit> {
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        return app.sessions.state.map { (it as? SessionState.Connected)?.session }.distinctUntilChanged { a, b -> a?.token == b?.token }
            .flatMapLatest { session ->
                if (session == null) kotlinx.coroutines.flow.emptyFlow()
                else mark(io.github.segno_app.core.segno.IndexReader(app.libraryStore(session.accountKey))).distinctUntilChanged().drop(1)
            }
            .filter { !CarFallback.browsePhone(app.reachability.state.value) }.map { }
    }

    /**
     * BP-CONN-28: Continue and Recently Played reload when what they show moved in the index
     * (ordinary feed pages, live resume events), which [treeChanged] only notices after a new snapshot. A stale Continue
     * tile would start at the old place and move the point back on Segno.
     */
    private fun shelfChanged(parentId: String): Flow<Unit> = when (parentId) {
        LibraryTree.CONTINUE -> indexChanged { r -> r.carShelves(LibraryTree.DEFAULT_LIMIT).map { it.continueListening } }
        LibraryTree.RECENT -> indexChanged { r -> r.carShelves(LibraryTree.DEFAULT_LIMIT).map { it.recentlyPlayed } }
        else -> kotlinx.coroutines.flow.emptyFlow()
    }

    private val listsLock = Mutex()
    private var listsAt: Triple<Any, Int, Map<String, Boolean>>? = null

    /** [CarReloads.phoneLists] of the signed-in account, read once per phone pass for all subscriptions. */
    private suspend fun phoneLists(): Map<String, Boolean>? {
        val session = app.sessions.connected ?: return null
        val run = app.phoneRuns.value
        return listsLock.withLock {
            listsAt?.takeIf { it.first == session.token && it.second == run }?.third ?: withContext(Dispatchers.IO) {
                val store = app.libraryStore(session.accountKey)
                val records = app.offlineLibrary.value?.cache?.records().orEmpty()
                CarReloads.phoneLists(io.github.segno_app.core.library.OfflineCatalogue(store), records.mapTo(HashSet()) { it.songId })
            }.also { listsAt = Triple(session.token, run, it) }
        }
    }

    private fun keptKeys() = app.offlineLibrary.value?.items?.value?.mapTo(HashSet()) { it.key }

    /**
     * ADR-014 §4, §5: online the car reads the whole index; it asks the server nothing to browse. Search asks
     * `GET /search` (the server ranks), with the index's FTS when it fails or is slow.
     */
    private fun indexTree(session: Session): LibraryTree = LibraryTree(indexSource(session), listLimit)

    /**
     * The index's tree source for [session]. Its `/search` answers are kept per session ([searchAnswers]), so a
     * tapped result not in the index yet plays from the answer; that asks the library sync for a run.
     */
    private fun indexSource(session: Session) =
        io.github.segno_app.core.library.IndexTreeSource(app.libraryStore(session.accountKey), search = { query, artists, albums, songs ->
            session.segno.search(query, artistLimit = artists, albumLimit = albums, songLimit = songs)
        }, answers = searchAnswers(session), onUnindexed = { app.librarySync.trigger() },
            // BP-CONN-28: the Continue shelf is the index's points, once the server's features are known.
            resumeListed = session.knownFeatures != null,
            // The DJs tab's rows, online only; their names for the start.
            readStations = {
                if (!PlayMusic.stationsOffered(session.knownFeatures != null, app.reachability.state.value.reachable)) emptyList()
                else (withTimeoutOrNull(CarFallback.LIVE_TIMEOUT_MS) { session.segno.autodjStations() } ?: throw java.io.IOException("No answer"))
                    .also { list -> carStationNames = list.associate { it.id to it.name } }
            }, readQueues = { carQueues(session) })

    /**
     * The Queues tab is the phone's Queues list ([io.github.segno_app.core.queues.QueueWords.rows]): a wake read first (the
     * car connect's, so at most one per 30 s), then the last read's rows; nothing before a first read.
     */
    private suspend fun carQueues(session: Session): List<io.github.segno_app.core.queues.QueueRow> {
        withTimeoutOrNull(QUEUES_READ_MS) { app.connect.readQueues() }
        val snapshot = app.queueList.snapshot.value ?: return emptyList()
        val live = app.connect.store.state.value
        return io.github.segno_app.core.queues.QueueWords.rows(snapshot, session.deviceId.orEmpty(), app.connect.liveQueueId(), playingHere(),
            app.reachability.state.value.reachable, app.queueList.serverNowMs() ?: snapshot.serverTimeMs ?: 0,
            live.snapshot?.lastPlayer, live.activePlayer)
    }

    /** The names of the stations the car was last shown (a row's play request carries only its id). */
    @Volatile private var carStationNames: Map<String, String> = emptyMap()

    private var answersFor: Pair<java.util.UUID, io.github.segno_app.core.library.CarSearchAnswers>? = null

    private fun searchAnswers(session: Session) = synchronized(this) {
        answersFor?.takeIf { it.first == session.token }?.second
            ?: io.github.segno_app.core.library.CarSearchAnswers().also { answersFor = session.token to it }
    }

    /**
     * AA-4: one car request on the index's tree, or while the server can't be reached on the phone's music
     * ([CarFallback.browsePhone]; the phone's offline views' rules: only what's on the phone).
     */
    private suspend fun <T> served(session: Session, completeOnly: Boolean = false, block: suspend (LibraryTree) -> T): T =
        app.sessions.request(session) {
            block(if (CarFallback.browsePhone(app.reachability.state.value)) phoneTree(session, completeOnly) else indexTree(session))
        }

    private suspend fun phoneTree(session: Session, completeOnly: Boolean): LibraryTree = LibraryTree(phoneSource(session, completeOnly), listLimit)

    /** AA-6: [completeOnly] only for the car's lists and search; taps and titled voice requests use every album on the phone. */
    private suspend fun phoneSource(session: Session, completeOnly: Boolean = false) = withContext(Dispatchers.IO) {
        val store = app.libraryStore(session.accountKey)
        val records = app.offlineLibrary.value?.cache?.records().orEmpty()
        val covers = app.offlineLibrary.value?.cache?.covers
        // AA-4c: a playlist without a stored cover shows its first song's stored cover (PlaylistCover), as on the phone.
        io.github.segno_app.core.library.PhoneTreeSource(io.github.segno_app.core.library.OfflineCatalogue(store) { covers?.stored(it) == true },
            records.mapTo(HashSet()) { it.songId }, records.mapNotNull { r -> r.lastPlayedAt?.let { r.songId to it } }.toMap(), completeOnly)
    }

    private fun readLimitHint(params: LibraryParams?) {
        val hint = params?.extras?.getInt(PAGE_SIZE_HINT, 0) ?: 0
        if (hint >= LibraryTree.MIN_LIMIT) listLimit = minOf(listLimit, hint)
    }

    override fun onGetLibraryRoot(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?): ListenableFuture<LibraryResult<MediaItem>> {
        readLimitHint(params)
        carRequest(browser)
        // ADR-015 §9: a fresh verdict for the car. Launched in the app scope and never awaited: the legacy bridge
        // blocks Main on the future below.
        // BP-CONN-28: and a catch-up of the index, so Continue and Recently Played show today's points (a `304`
        // when nothing changed).
        app.scope.launch { runCatching { app.reachability.refresh(CAR_REFRESH_MS) }; app.librarySync.trigger() }
        return getRoot()
    }

    private fun getRoot() =
        // The legacy bridge blocks Main waiting for this future. Never suspend or dispatch here.
        Futures.immediateFuture(LibraryResult.ofItem(AutoMediaItems.browse(LibraryTree.root),
            LibraryParams.Builder().setExtras(AutoMediaItems.contentStyle(
                androidx.media3.session.MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)).build()))

    override fun onSubscribe(session: MediaLibrarySession, browser: MediaSession.ControllerInfo,
        parentId: String, params: LibraryParams?): ListenableFuture<LibraryResult<Void>> {
        carRequest(browser)
        subscriptions.remove(browser to parentId)?.cancel()
        subscriptions[browser to parentId] = scope.launch {
            // The subscribe itself loads the children; afterwards reload on restoration/sign-in and invalidate
            // old-account children on sign-out or account switch.
            launch {
                app.sessions.state.drop(1).collect { state ->
                    session.notifyChildrenChanged(browser, parentId,
                        if (state is SessionState.Connected) Int.MAX_VALUE else 0, params)
                }
            }
            // AA-5: and whenever the tree itself changed (source switch, Complete albums only, kept items).
            @OptIn(kotlinx.coroutines.FlowPreview::class)
            // The Queues tab also when the phone's queue list or the current queue changed.
            val changes = when (parentId) {
                LibraryTree.QUEUES -> merge(treeChanged(), CarReloads.queuesChanged(app.queueList.snapshot, playerTicks) { app.connect.liveQueueId() to playingHere() })
                LibraryTree.CONTINUE, LibraryTree.RECENT -> merge(treeChanged(), shelfChanged(parentId))
                else -> treeChanged()
            }
            changes.debounce(RELOAD_COALESCE_MS).collect {
                if (app.sessions.state.value is SessionState.Connected) session.notifyChildrenChanged(browser, parentId, Int.MAX_VALUE, params)
            }
        }
        return Futures.immediateFuture(LibraryResult.ofVoid())
    }

    private val subscriptions = mutableMapOf<Pair<MediaSession.ControllerInfo, String>, kotlinx.coroutines.Job>()

    override fun onUnsubscribe(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String): ListenableFuture<LibraryResult<Void>> {
        subscriptions.remove(browser to parentId)?.cancel()
        return Futures.immediateFuture(LibraryResult.ofVoid())
    }

    override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
        subscriptions.keys.filter { it.first == controller }.forEach { subscriptions.remove(it)?.cancel() }
        super.onDisconnected(session, controller)
    }

    override fun onGetItem(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String) =
        scope.future { carRequest(browser); libraryCall { tree, _ ->
            tree.item(mediaId)?.let { LibraryResult.ofItem(AutoMediaItems.browse(it), null) }
                ?: LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
        } }

    override fun onGetChildren(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String,
        page: Int, pageSize: Int, params: LibraryParams?) =
        scope.future { carRequest(browser); libraryCall { tree, _ ->
            tree.children(parentId, page, pageSize)?.let { items(it, params) } ?: LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
        } }

    override fun onSearch(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?) =
        scope.future { carRequest(browser); libraryCall { tree, active ->
            val count = tree.search(query, 0, SEARCH_COUNT_LIMIT).size
            if (!app.sessions.isCurrent(active.token)) throw SessionEnded()
            session.notifySearchResultChanged(browser, query, count, params)
            LibraryResult.ofVoid()
        } }

    override fun onGetSearchResult(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String,
        page: Int, pageSize: Int, params: LibraryParams?) =
        scope.future { carRequest(browser); libraryCall { tree, _ -> items(tree.search(query, page, pageSize), params) } }

    /** Browse items become queues: a track plays its container from that track, an album or playlist from the top. */
    override fun onSetMediaItems(session: MediaSession, controller: MediaSession.ControllerInfo,
        mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        carRequest(controller)
        val id = mediaItems.singleOrNull()?.mediaId
        // Voice ("play X on Segno"): Media3 passes playFromSearch as one item with an empty id and the query. The first
        // album or track match plays from its container; no match is refused (nothing changes). AA-3: "play music on
        // Segno" without a title plays "Play music" ([PlayMusic]).
        val voice = mediaItems.singleOrNull()?.takeIf { it.mediaId.isEmpty() && it.requestMetadata.mediaUri == null }
        val query = voice?.requestMetadata?.searchQuery
        // "music", an empty query or the "any" focus name nothing: "Play music", not a title search.
        if (voice != null && PlayMusic.isGeneric(query, voice.requestMetadata.extras?.getString(PlayMusic.EXTRA_MEDIA_FOCUS)))
            return told(session, controller, carFuture(controller) { start(resumption = false) })
        if (query != null) return told(session, controller, request = carFuture(controller) {
            withTree { tree, active ->
                val request = tree.search(query, 0, SEARCH_COUNT_LIMIT).asSequence().firstNotNullOfOrNull { tree.playback(it.id) }
                    ?: throw NothingToPlay("Couldn't find $query")
                tagged(request, active)
            }
        })
        // A DJs tab row starts that station (part A's start, Segno's fallback); a failure is
        // told as "Nothing to play right now".
        id?.let(LibraryTree::stationOf)?.let { station -> return told(session, controller, carFuture(controller) { stationRow(station) }) }
        // A Queues tab row opens that queue here, as the phone's list does; it fails as "Could not open the queue".
        id?.let(LibraryTree::queueOf)?.let { queue -> return told(session, controller, carFuture(controller) { queueRow(queue) }) }
        if (id == null || !LibraryTree.isTreeId(id)) return super.onSetMediaItems(session, controller, mediaItems, startIndex, startPositionMs)
        return carFuture(controller) {
            withTree { tree, active ->
                val request = tree.playback(id) ?: throw IllegalArgumentException("Nothing to play")
                tagged(request, active)
            }
        }
    }

    /**
     * A car request's items, with the car marked again as they are handed back: Media3 sets them on the player
     * (the Connect `load`) right after, and a slow search or station call must not outlast the car window (2 s).
     */
    private fun <T> carFuture(controller: MediaSession.ControllerInfo, block: suspend () -> T): ListenableFuture<T> =
        scope.future { block().also { carRequest(controller) } }

    /** A voice request that cannot play says why (Media3's legacy bridge drops the failure itself, AA-8 V-F3). */
    private class NothingToPlay(message: String) : IllegalArgumentException(message)

    private fun <T> told(session: MediaSession, controller: MediaSession.ControllerInfo, request: ListenableFuture<T>): ListenableFuture<T> {
        Futures.addCallback(request, object : com.google.common.util.concurrent.FutureCallback<T> {
            override fun onSuccess(result: T) = Unit
            override fun onFailure(t: Throwable) {
                if (t is java.util.concurrent.CancellationException) return
                // ADR-015 §9: a revoked token on a voice search ends the session.
                if ((t as? SegnoError.Problem)?.status == 401) app.sessions.connected?.token
                    ?.let { token -> app.scope.launch { app.sessions.segnoUnauthorized(token) } }
                session.sendError(controller, when {
                    t is NotSignedIn || (t as? SegnoError.Problem)?.status == 401 ->
                        SessionError(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED, CAR_NOT_CONNECTED)
                    t is NothingToPlay -> SessionError(SessionError.ERROR_NOT_SUPPORTED, t.message.orEmpty())
                    else -> SessionError(SessionError.ERROR_IO, "Nothing to play right now")
                })
            }
        }, app.mainExecutor)
        return request
    }

    private class NotSignedIn : IllegalStateException("Not signed in")

    override fun onAddMediaItems(session: MediaSession, controller: MediaSession.ControllerInfo,
        mediaItems: List<MediaItem>): ListenableFuture<List<MediaItem>> {
        // Folders ("albums", "home/newest"), an empty voice query or a foreign id: refuse instead of handing the player
        // an item it cannot resolve (only `song/` ids and tree ids can be queued).
        if (mediaItems.any { !LibraryTree.isTreeId(it.mediaId) && !it.mediaId.startsWith(SONG_PREFIX) })
            return Futures.immediateFailedFuture(IllegalArgumentException("Not playable"))
        if (mediaItems.none { LibraryTree.isTreeId(it.mediaId) }) return Futures.immediateFuture(mediaItems.map(::stripped))
        return scope.future {
            withTree { tree, active -> mediaItems.flatMap { item ->
                if (!LibraryTree.isTreeId(item.mediaId)) listOf(stripped(item))
                else tagged(tree.playback(item.mediaId) ?: throw IllegalArgumentException("Nothing to play"), active).mediaItems
            } }
        }
    }

    /**
     * Android's playback resumption (the resume card at car start or Bluetooth connect, Play on an empty
     * player): "Play music" ([startItems]). The card-only request ([isForPlayback] false) never starts the station.
     */
    override fun onPlaybackResumption(mediaSession: MediaSession, controller: MediaSession.ControllerInfo,
        isForPlayback: Boolean): ListenableFuture<MediaSession.MediaItemsWithStartPosition> =
        // Connect: a Play to a cold service (Bluetooth, headset, the car on connect) is `live/command play`, the car's and
        // a media key's with `target: "here"`; a `play_here` answer starts the holder. Never the phone's
        // saved local copy.
        if (isForPlayback && connectResume(mediaSession, controller)) Futures.immediateFailedFuture(UnsupportedOperationException("Played through Segno Connect"))
        // Connect spec §3: while another device plays, this phone shows no media card (as no notification).
        else if (!isForPlayback && othersPlay()) Futures.immediateFailedFuture(UnsupportedOperationException("Playing elsewhere"))
        // isForPlayback = false only asks for the notification metadata: nothing is installed, so nothing is armed.
        else scope.future { start(resumption = true, arm = isForPlayback, car = isCar(controller),
            here = ViewerCommands.coldPlayHere(isCar(controller), isMediaKey(mediaSession, controller))) }

    /**
     * True when Connect took this resumption (a signed-in device): the play went to Segno. Not while Segno is
     * out of reach (offline is a fallback: the phone's own queue plays, handed over at reconnect); a Play that finds no
     * answer plays the own queue too, and an empty live queue starts Liked ([io.github.segno_app.android.connect.ConnectPlayback.resume]).
     */
    private fun connectResume(session: MediaSession, controller: MediaSession.ControllerInfo): Boolean {
        if (app.connect.commands == null || app.connect.deviceId == null) return false
        if (!app.reachability.state.value.reachable) return false
        val resume = app.connect.resumePlay ?: return false
        val car = isCar(controller)
        if (car) app.connect.carCommand()
        resume(ViewerCommands.coldPlayHere(car, isMediaKey(session, controller)))
        return true
    }

    private fun isCar(controller: MediaSession.ControllerInfo) =
        controller.uid != android.os.Process.myUid() && ControllerTrust.isCarHost(controller.packageName)

    /** The last first key-down of a play key, and the last press that played here (Main). */
    private var playKeyAtMs = 0L
    private var playedAtMs = 0L

    /**
     * A media key (headset, Bluetooth, the system's dispatch) or the notification's own buttons: both reach the session
     * through Media3's media notification controller (they cannot be told apart cheaply, so the notification's Play and
     * System UI's resume card count as a headset Play). A cold key reaches the resumption through another
     * controller, so a Play shortly after a play key counts too ([ViewerCommands.isMediaKey]).
     */
    private fun isMediaKey(session: MediaSession, controller: MediaSession.ControllerInfo) =
        ViewerCommands.isMediaKey(session.isMediaNotificationController(controller),
            android.os.SystemClock.elapsedRealtime() - playKeyAtMs)

    /**
     * While this phone only views another device, a headset or Bluetooth Play (also the play-pause
     * toggle: nothing plays here) plays here (`play`, `target: "here"`), with Connect's offline fallback and 8 s bound
     * ([io.github.segno_app.android.connect.ConnectPlayback.resume]). A Pause and the other keys go on to Media3 and are refused in
     * [onPlayerCommandRequest]. As the holder Media3 handles every key, as before. Ignored ([ViewerCommands.mediaKey]):
     * a second press within 1 s of one that played here.
     */
    override fun onMediaButtonEvent(session: MediaSession, controllerInfo: MediaSession.ControllerInfo, intent: Intent): Boolean {
        val key = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, android.view.KeyEvent::class.java) ?: return false
        val now = android.os.SystemClock.elapsedRealtime()
        val press = key.action == android.view.KeyEvent.ACTION_DOWN && key.repeatCount == 0
        val decision = ViewerCommands.mediaKey(viewing(), key.keyCode, now - playedAtMs)
        // Before the viewer check: a cold key's Play reaches onPlaybackResumption without this controller.
        if (press && ViewerCommands.isPlayKey(key.keyCode) && decision != ViewerCommands.Key.IGNORE) playKeyAtMs = now
        if (decision == ViewerCommands.Key.MEDIA3) return false
        if (decision == ViewerCommands.Key.IGNORE) {
            if (press) app.connect.log("viewer: media key ${key.keyCode} ignored")
            return true
        }
        val play = app.connect.resumePlay ?: return false
        // One Play per press: the key-up and auto-repeats are taken too, so Media3 does not toggle on them.
        if (press) {
            app.connect.log("viewer: media key ${key.keyCode} plays here")
            playedAtMs = now
            play(true)
        }
        return true
    }

    /**
     * Connect: any player command from a car host marks the car ("a play started in the car means the car"). While this
     * phone only views another device, transport commands from outside the app are refused ([ViewerCommands]);
     * a media key's Play is taken earlier and plays here ([onMediaButtonEvent]).
     */
    override fun onPlayerCommandRequest(session: MediaSession, controller: MediaSession.ControllerInfo, playerCommand: Int): Int {
        // Media keys (headset, Bluetooth, `cmd media_session dispatch`) and the notification's buttons reach the player
        // through Media3's media notification controller, which runs with this app's UID: not the app's own UI.
        val ownApp = controller.uid == android.os.Process.myUid() && !session.isMediaNotificationController(controller)
        val car = isCar(controller)
        if (car) app.connect.carCommand()
        if (!ViewerCommands.allows(viewing(), ownApp, car, playerCommand)) {
            app.connect.log("viewer: ignored player command $playerCommand from ${controller.packageName}")
            return androidx.media3.session.SessionResult.RESULT_ERROR_PERMISSION_DENIED
        }
        return super.onPlayerCommandRequest(session, controller, playerCommand)
    }

    /** [car]: the request came from a car host; [here]: Connect's Play goes `here` (the car, a media key). */
    private suspend fun start(resumption: Boolean, arm: Boolean = true, car: Boolean = true, here: Boolean = car): MediaSession.MediaItemsWithStartPosition {
        // Resumption may only show a card: the whole request (sign-in wait, local copy, station calls, item construction)
        // gives up cleanly after the timeout; nothing changes and nothing is saved.
        val result = if (resumption) android.os.SystemClock.elapsedRealtime().let { now ->
            withTimeoutOrNull(RESUMPTION_TIMEOUT_MS) { startItems(arm, now + RESUMPTION_TIMEOUT_MS - RESUMPTION_ITEMS_MS, car, here) }
                ?: throw IllegalStateException("Resumption timed out")
        } else startItems(arm)
        return armed(result, arm)
    }

    /**
     * A car station row: the station's first two albums, held back by the AA-3 gate like "Play music". The row of
     * the station that already feeds the queue does not start it again (rule 1; [carStationRow]).
     */
    private suspend fun stationRow(station: String): MediaSession.MediaItemsWithStartPosition {
        val active = connected() ?: throw NotSignedIn()
        // Away with the tunnel off, Tailscale first; once per tap, before the first network call of this
        // path (the read or the load; none for a Keep from a fresh view or without Connect).
        var tunnel = false
        suspend fun ensureTunnel() { if (!tunnel) { tunnel = true; withTimeoutOrNull(TAILSCALE_BUDGET_MS) { app.tailscale.ensure() } } }
        // A live view that is not fresh (socket closed with the screen off, catching up, contact lost, or
        // not the queue this phone holds) is read again (`GET /live`, bounded as the other car calls) before it decides.
        val live = connectLive()?.let { c ->
            if (liveFresh(c.state, c.heldQueueId)) carLive(c, null)
            else {
                ensureTunnel()
                val read = app.connect.commands?.let { commands -> withTimeoutOrNull(CarFallback.LIVE_TIMEOUT_MS) { commands.live() } }
                carLive(connectLive() ?: c, read)
            }
        }
        val own = playerQueue()
        return when (val row = carStationRow(station, live, own != null, own?.station)) {
            CarStationRow.Keep -> checkNotNull(own).let { queue ->
                tagged(queue.entries.map(SegnoPlayer::mediaItem), queue.currentIndex, queue.positionMs, active, keepQueue = true,
                    station = station, stationName = queue.stationName)
            }
            CarStationRow.Start -> {
                val name = carStationNames[station] ?: app.stations.name(station) ?: station
                ensureTunnel()
                armed(app.sessions.request(active) { stationItems(active, station, name) }, arm = true)
            }
        }
    }

    /**
     * A car Queues row: `OPEN_QUEUE` on the link (it installs the queue and plays it), then that queue handed back
     * unchanged ([KEEP_QUEUE]) so the player does not rebuild it. Not opened (another device took it, no answer): an error.
     */
    private suspend fun queueRow(queueId: String): MediaSession.MediaItemsWithStartPosition {
        val active = connected() ?: throw NotSignedIn()
        // Connect §2.5: the car's pick is `switch` with `target: "here"` (a play started in the car means the car).
        val commands = app.connect.commands ?: throw NothingToPlay(io.github.segno_app.core.queues.QueueWords.COULD_NOT_OPEN)
        app.connect.carCommand()
        // Away with the tunnel off.
        withTimeoutOrNull(TAILSCALE_BUDGET_MS) { app.tailscale.ensure() }
        // Bounded as the station load, so a dead link does not hold the command lock for the HTTP timeout.
        val beforeSeq = app.connect.machine?.currentInstallSeq() ?: 0L
        val deadline = android.os.SystemClock.elapsedRealtime() + CarFallback.LIVE_TIMEOUT_MS
        val outcome = withTimeoutOrNull(CarFallback.LIVE_TIMEOUT_MS) { app.connect.serial.withLock { commands.switch(queueId, here = true) } }
            ?: throw NothingToPlay(io.github.segno_app.core.queues.QueueWords.COULD_NOT_OPEN)
        if (outcome !is io.github.segno_app.core.connect.Outcome.Applied) {
            throw NothingToPlay(io.github.segno_app.core.queues.QueueWords.COULD_NOT_OPEN)
        }
        val remaining = (deadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(1L)
        val installed = app.connect.machine?.awaitInstalled(outcome.queue?.id ?: queueId, beforeSeq, remaining) ?: false
        if (!installed) throw NothingToPlay(io.github.segno_app.core.queues.QueueWords.COULD_NOT_OPEN)
        val queue = playerQueue() ?: throw NothingToPlay(io.github.segno_app.core.queues.QueueWords.COULD_NOT_OPEN)
        return tagged(queue.entries.map(SegnoPlayer::mediaItem), queue.currentIndex, queue.positionMs, active, keepQueue = true,
            station = queue.station, stationName = queue.stationName)
    }

    private fun armed(result: MediaSession.MediaItemsWithStartPosition, arm: Boolean): MediaSession.MediaItemsWithStartPosition {
        // A new queue in the player is saved (local copy) only once it plays; the queue the player already has is not touched.
        val first = result.mediaItems.firstOrNull()?.mediaMetadata?.extras
        val token = if (io.github.segno_app.core.sync.startRequestArmsGate(arm, first?.getBoolean(KEEP_QUEUE) == true)) onStartQueue(first?.getString(STATION), first?.getString(STATION_NAME)) else null
        if (token == null) return result
        val items = result.mediaItems.map { item ->
            item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(
                android.os.Bundle(item.mediaMetadata.extras).apply { putLong(START_TOKEN, token) }).build()).build()
        }
        return MediaSession.MediaItemsWithStartPosition(items, result.startIndex, result.startPositionMs)
    }

    /**
     * §10.1: "Play music" by [PlayMusic.choose]. The local queue (the player's, else the saved copy)
     * resumes everywhere, online and offline, by voice from the car or the phone and on resumption, and asks the server
     * nothing. Without one, a real request starts the Liked station when the server lists `autodj`; otherwise nothing
     * plays. No list of the app's own as a stand-in, also not from the phone's music.
     */
    private suspend fun startItems(arm: Boolean, stationEndsAt: Long? = null, car: Boolean = true, here: Boolean = car): MediaSession.MediaItemsWithStartPosition {
        val session = connected() ?: throw NotSignedIn()
        var reachable = app.reachability.state.value.reachable
        var noAnswer = false
        // Segno Connect §2.5: "Play music" in the car is the live queue here (`play`, `target: "here"`); an empty live
        // queue starts the Liked station here. Offline the phone's own copy, as before.
        val commands = app.connect.commands
        if (arm && reachable && commands != null) {
            // A cold Bluetooth or headset resumption is not the car (no car window), but plays here too.
            if (car) app.connect.carCommand()
            // Away with the tunnel off, Tailscale first (bounded: the resumption has 10 s in all).
            withTimeoutOrNull(TAILSCALE_BUDGET_MS) { app.tailscale.ensure() }
            // Bounded well inside the resumption's own timeout, so the no-answer fallback below still runs.
            val within = stationEndsAt?.let { minOf(CarFallback.LIVE_TIMEOUT_MS, it - android.os.SystemClock.elapsedRealtime() - RESUMPTION_ITEMS_MS) }
                ?: CarFallback.LIVE_TIMEOUT_MS
            val beforeSeq = app.connect.machine?.currentInstallSeq() ?: 0L
            val deadline = android.os.SystemClock.elapsedRealtime() + within.coerceAtLeast(1)
            val outcome = withTimeoutOrNull(within.coerceAtLeast(1)) { app.connect.serial.withLock { commands.play(here = here) } }
                ?: io.github.segno_app.core.connect.Outcome.Failed(0, null)
            if (outcome is io.github.segno_app.core.connect.Outcome.Failed && outcome.code == "empty_queue")
                return stationItems(session, PlayMusic.LIKED_STATION, PlayMusic.LIKED_NAME, stationEndsAt, here = here, car = car)
            // No answer from Segno: the phone's own queue, as offline (offline is a fallback).
            if (io.github.segno_app.core.connect.playsLocallyWithoutAnswer(outcome)) { reachable = false; noAnswer = true }
            else {
                if (outcome !is io.github.segno_app.core.connect.Outcome.Applied) throw nothing(offline = false)
                val targetQueueId = outcome.queue?.id ?: app.connect.liveQueueId() ?: throw nothing(offline = false)
                val remaining = (deadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(1L)
                val installed = app.connect.machine?.awaitInstalled(targetQueueId, beforeSeq, remaining) ?: false
                if (!installed) throw nothing(offline = false)
                val queue = playerQueue() ?: throw nothing(offline = false)
                return tagged(queue.entries.map(SegnoPlayer::mediaItem), queue.currentIndex, queue.positionMs, session, keepQueue = true)
            }
        }
        return when (val choice = PlayMusic.choose(ownQueue(session), session.knownFeatures != null, reachable, forPlayback = arm)) {
            is PlayMusic.Choice.Resume -> choice.queue.let { queue ->
                // The player already holds this queue: hand it back unchanged and keep it as it is.
                val keep = playerQueue()?.entries?.map { it.songId } == queue.entries.map { it.songId }
                // Segno did not answer: these items play here as the phone's own (no `load` back to Segno).
                if (noAnswer && !keep) app.connect.ownStart?.invoke()
                tagged(queue.entries.map(SegnoPlayer::mediaItem), queue.currentIndex, queue.positionMs, session, keep, queue.station, queue.stationName)
            }
            PlayMusic.Choice.LikedStation -> app.sessions.request(session) {
                stationItems(session, PlayMusic.LIKED_STATION, PlayMusic.LIKED_NAME, stationEndsAt) }
            is PlayMusic.Choice.NothingToPlay -> throw nothing(choice.offline)
        }
    }

    /**
     * ADR-015 §4: the player's queue, else the saved copy without the songs a complete index no longer has.
     * After the keeper's first lookup, so on a stopped service the copy is restored through the keeper
     * (and the queue link) and handed back unchanged: Play then goes through rule 4, no second server queue.
     */
    private suspend fun ownQueue(active: Session): OwnQueue? {
        val saved: suspend () -> OwnQueue? = { OwnQueueFiles.saved(app, active) }
        val keeper = keeper()
        return if (keeper != null) keeper.resumeQueue(playerQueue, saved) else playerQueue() ?: saved()
    }

    /**
     * §10.1, Segno Connect §2.5: Segno starts [station] into the live queue (`loadStation`, no client fallback),
     * and the queue it installs here is the car's request, marked with [station] and [name]. The call ends within
     * [CarFallback.LIVE_TIMEOUT_MS], or by [endsAt] (elapsed realtime) on resumption; no answer, or any outcome other than
     * playing here, plays nothing ("Nothing to play right now"). A `401` still ends the session. The car's station rows
     * (part C) start through here too.
     */
    internal suspend fun stationItems(active: Session, station: String, name: String, endsAt: Long? = null,
        here: Boolean = true, car: Boolean = here): MediaSession.MediaItemsWithStartPosition {
        // Segno Connect §2.5: Segno starts the station into the live queue; from the car always here (`target: "here"`).
        val commands = app.connect.commands ?: throw nothing(offline = true)
        if (car) app.connect.carCommand()
        val within = endsAt?.let { it - android.os.SystemClock.elapsedRealtime() } ?: CarFallback.LIVE_TIMEOUT_MS
        val beforeSeq = app.connect.machine?.currentInstallSeq() ?: 0L
        val deadline = android.os.SystemClock.elapsedRealtime() + within.coerceAtLeast(1)
        val outcome = withTimeoutOrNull(within.coerceAtLeast(1)) { app.connect.serial.withLock { commands.loadStation(station, here = here) } }
            ?: throw nothing(offline = false)
        if (outcome is io.github.segno_app.core.connect.Outcome.Failed && outcome.status == 401) app.sessions.segnoUnauthorized(active.token)
        if (outcome !is io.github.segno_app.core.connect.Outcome.Applied) throw nothing(offline = false)
        val targetQueueId = outcome.queue?.id ?: app.connect.liveQueueId() ?: throw nothing(offline = false)
        val remaining = (deadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(1L)
        val installed = app.connect.machine?.awaitInstalled(targetQueueId, beforeSeq, remaining) ?: false
        if (!installed) throw nothing(offline = false)
        val queue = playerQueue() ?: throw nothing(offline = false)
        return tagged(queue.entries.map(SegnoPlayer::mediaItem), queue.currentIndex, queue.positionMs, active, keepQueue = true,
            station = station, stationName = name)
    }

    private fun nothing(offline: Boolean) = NothingToPlay(if (offline) "Nothing to play offline" else "Nothing to play right now")

    /** AA-4: a tree request (play from a list, voice search) reads the tree browsing reads. */
    private suspend fun <T> withTree(block: suspend (LibraryTree, Session) -> T): T {
        val session = connected() ?: throw NotSignedIn()
        return served(session) { tree -> block(tree, session) }
    }

    private fun tagged(request: io.github.segno_app.core.library.PlaybackRequest, active: Session): MediaSession.MediaItemsWithStartPosition {
        return tagged(AutoMediaItems.queue(request), request.startIndex, request.startPositionMs, active)
    }

    private fun tagged(queue: List<MediaItem>, startIndex: Int, startPositionMs: Long, active: Session,
        keepQueue: Boolean = false, station: String? = null, stationName: String? = null): MediaSession.MediaItemsWithStartPosition {
        if (!app.sessions.isCurrent(active.token)) throw SessionEnded()
        val items = queue.map { item ->
            item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(
                android.os.Bundle(item.mediaMetadata.extras).apply {
                    putString(SESSION_TAG, active.token.toString())
                    if (keepQueue) putBoolean(KEEP_QUEUE, true)
                    station?.let { putString(STATION, it) }
                    stationName?.takeIf { station != null }?.let { putString(STATION_NAME, it) }
                }
            ).build()).build()
        }
        return MediaSession.MediaItemsWithStartPosition(items, startIndex, startPositionMs)
    }

    // Resolution into QueueEntries happens in SegnoPlayer; these items intentionally have no URI.
    private fun stripped(item: MediaItem) = MediaItem.Builder().setMediaId(item.mediaId).setMediaMetadata(item.mediaMetadata).build()
}

/**
 * Connect as the car's station row finds it (read on Main): the live view [state] and the queue this phone's holder
 * session holds ([heldQueueId], null: none).
 */
data class CarConnect(val state: io.github.segno_app.core.connect.LiveState, val heldQueueId: String?)

/**
 * The live queue as the station row decides on it: its id, its station (§10.1), whether this phone holds it, and whether
 * the view is [fresh] (false: an old view kept because `GET /live` found no answer).
 */
internal data class CarLive(val queueId: String?, val station: String?, val holding: Boolean, val fresh: Boolean = true)

/**
 * The live view decides on its own only when it is fresh: read on this connection, not catching up,
 * contact held, and naming the queue this phone holds (when it holds one).
 */
internal fun liveFresh(state: io.github.segno_app.core.connect.LiveState, heldQueueId: String?): Boolean =
    state.connected && !state.catchingUp && !state.stale && (heldQueueId == null || heldQueueId == state.queue?.id)

/**
 * [c]'s view when fresh; otherwise [read] (a fresh `GET /live`); without one the old view, marked not fresh, holding when
 * this phone holds the queue it names, playing or paused (Keep's Play then resumes here with no answer, the
 * offline fallback, instead of a `load` into a dead zone or a refill of the held station).
 */
internal fun carLive(c: CarConnect, read: io.github.segno_app.core.connect.LiveSnapshot?): CarLive {
    val fresh = liveFresh(c.state, c.heldQueueId)
    val q = if (fresh || read == null) c.state.queue else read.queue
    val held = c.heldQueueId != null && c.heldQueueId == q?.id
    return CarLive(q?.id, q?.station, held, fresh = fresh || read != null)
}

/** What a car station row does ([carStationRow]). */
internal sealed interface CarStationRow {
    /** The player already plays the station's queue: handed back unchanged ([AutoLibraryCallback.KEEP_QUEUE]). */
    data object Keep : CarStationRow
    /**
     * Anything else: `load {stationId}` here under Connect, which continues that DJ's queue where it stands, also one
     * another device plays or left (§7.9.5, §10.1, BP-CONN-34).
     */
    data object Start : CarStationRow
}

/**
 * Rule 1 of the car's station row: pressing the station this player already plays keeps it, no new load and no refill.
 * Under Connect ([live] non-null) that is the live queue's station while this phone holds it, an old view's too (no
 * answer in a dead zone: Play resumes it here); everything else is `load {stationId}`, which continues the DJ where it
 * stands (BP-CONN-34). Without Connect, the player's own queue's [localStation]. [hasOwn]: the player has a queue to
 * hand back.
 */
internal fun carStationRow(station: String, live: CarLive?, hasOwn: Boolean, localStation: String?): CarStationRow = when {
    live == null -> if (hasOwn && localStation == station) CarStationRow.Keep else CarStationRow.Start
    live.station == station && live.queueId != null && live.holding && hasOwn -> CarStationRow.Keep
    else -> CarStationRow.Start
}

/**
 * [block] in this scope as a Media3 future: its value, its exception (a [SessionEnded] as "Session ended"), cancelled
 * with it; cancelling the future cancels [block].
 */
internal fun <T> CoroutineScope.future(block: suspend () -> T): ListenableFuture<T> {
    val result = SettableFuture.create<T>()
    val job = launch {
        try { result.set(block()) }
        catch (_: SessionEnded) { result.setException(IllegalStateException("Session ended")) }
        catch (e: CancellationException) { result.cancel(false); throw e }
        catch (e: Throwable) { result.setException(e) }
    }
    result.addListener({ if (result.isCancelled) job.cancel() }, MoreExecutors.directExecutor())
    // A scope that is already cancelled never runs the body: the future must still complete.
    job.invokeOnCompletion { if (!result.isDone) result.cancel(false) }
    return result
}

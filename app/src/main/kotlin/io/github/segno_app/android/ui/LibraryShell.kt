package io.github.segno_app.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import io.github.segno_app.android.ui.common.NoticeAction
import io.github.segno_app.android.ui.common.replaceNotice
import io.github.segno_app.android.ui.common.showNotice
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.platform.LocalContext
import io.github.segno_app.android.ui.queue.queuesShown
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.media3.common.*
import androidx.media3.session.MediaController
import io.github.segno_app.android.artwork.*
import io.github.segno_app.android.playback.togglePlayback
import io.github.segno_app.android.playback.PlaybackConnection
import io.github.segno_app.android.ui.stations.stationShown
import io.github.segno_app.android.session.Session
import io.github.segno_app.android.ui.album.*
import io.github.segno_app.android.ui.home.*
import io.github.segno_app.android.ui.player.PlayerLayer
import io.github.segno_app.android.ui.theme.rememberAccentState
import io.github.segno_app.core.model.*
import io.github.segno_app.core.library.PlaylistSort
import io.github.segno_app.android.settings.appSettings
import io.github.segno_app.android.ui.library.*
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import androidx.compose.animation.AnimatedContent
import io.github.segno_app.android.ui.shell.NavigationClock
import io.github.segno_app.android.ui.shell.PageMotion
import io.github.segno_app.android.ui.shell.RevealedPage
import io.github.segno_app.android.ui.shell.stamp

@Composable
fun LibraryShell(session: Session,
    /** MS-1: App info → Manage space; opens Settings → Music storage, then [musicStorageOpened] clears the request. */
    openMusicStorage: Boolean = false, musicStorageOpened: () -> Unit = {},
    banner: @Composable () -> Unit = {}) = ScreenModels(session.token) {
    LibraryContent(session, banner, openMusicStorage, musicStorageOpened)
}

/** A store is cleared as soon as its screen leaves composition, cancelling viewModelScope. */
@Composable
internal fun ScreenModels(identity: Any, content: @Composable () -> Unit) {
    val owner = remember(identity) { object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() } }
    DisposableEffect(owner) { onDispose { owner.viewModelStore.clear() } }
    CompositionLocalProvider(LocalViewModelStoreOwner provides owner, content = content)
}

/**
 * MO-1: the page the shell shows. Each value is one page of the shell's fade-through; [key] also keys its saved state
 * (scroll positions), so two pages composed at once during a transition never share one.
 */
internal sealed interface ShellScreen {
    val tab: Int
    val key: String
    /** Pages without a backdrop of their own sit on Home's calm backdrop (BG-1, BG-2). */
    val calm: Boolean get() = this !is AlbumPage && this !is ArtistPage
    data class Root(override val tab: Int) : ShellScreen { override val key get() = "$tab-root" }
    data class Settings(override val tab: Int) : ShellScreen { override val key get() = "$tab-settings" }
    data class PlaylistPage(override val tab: Int, val id: String) : ShellScreen { override val key get() = "$tab-playlist-$id" }
    data class AlbumPage(override val tab: Int, val id: String) : ShellScreen { override val key get() = "$tab-album-$id" }
    data class ArtistPage(override val tab: Int, val id: String) : ShellScreen { override val key get() = "$tab-artist-$id" }
}

/** What drives the playback accent: the queue item's artwork identity (macOS `artworkThemeIdentity`) and its cover. */
internal data class PlaybackSubject(val identity: String?, val coverId: String?)

/**
 * Whether [songs] are the playlist [page]'s whole list in its own order, so they start as `load {playlistId}` and Segno's
 * index of the tapped song is theirs: not a shuffle, and not a page that lacks songs the index doesn't know (fewer than
 * the playlist's count).
 */
internal fun startsAsPlaylist(songs: List<Song>, page: PlaylistPage): Boolean =
    songs.map { it.id } == page.songs.map { it.id } && (page.playlist.songCount ?: songs.size) == songs.size

/** Never depends on play/pause or position: a paused track keeps its accent (FX-5 item 1). */
internal fun playbackSubject(mediaId: String?, albumId: String?, coverId: String?): PlaybackSubject =
    PlaybackSubject(if (mediaId == null) null else albumId?.takeIf { it.isNotEmpty() }?.let { "album:$it" }
        ?: coverId?.let { "cover:$it" } ?: mediaId, coverId?.takeIf { mediaId != null })

private fun playbackSubject(item: MediaItem?): PlaybackSubject? = item?.mediaMetadata?.extras.let { extras ->
    // An item whose metadata has not loaded yet has no cover to judge: keep the previous accent instead of a sticky fallback.
    if (item != null && extras == null) null
    else playbackSubject(item?.mediaId, extras?.getString("albumId"), extras?.getString("coverArtId"))
}

@Composable
private fun LibraryContent(session: Session, banner: @Composable () -> Unit, openMusicStorage: Boolean, musicStorageOpened: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as io.github.segno_app.android.SegnoApp
    val scope = rememberCoroutineScope()
    val sessions = app.sessions
    // OF-1b: "a network at all" from the shared state (instant, as the system's active network was).
    val isOnline = remember { { app.reachability.hasNetwork } }
    // OF-1c-a: OF-1b's one state for the offline line, the offer and the pages' blocks.
    val reachabilityState = app.reachability.state.collectAsState()
    val offlineViews = remember { io.github.segno_app.android.ui.offline.OfflineViewsState(reachabilityState) { app.reachability.chooseOffline() } }
    // Moving between two pages that can't load holds the offer block, so the line doesn't bounce.
    LaunchedEffect(offlineViews) { offlineViews.holdOfferBlocks() }
    // OF-1g: "Back online · updating" stays long enough to read.
    LaunchedEffect(offlineViews) { offlineViews.holdBackOnline() }
    // The account's library.db (also its library index, see [index]).
    val library = remember(session.token) { app.libraryStore(session.accountKey) }
    // OF-1c-b: offline (automatic or chosen) every view shows what's on the phone, from the catalogue and the cache.
    val phoneLibrary = remember(library) {
        // AA-4c: playlist covers from the artwork store only (PlaylistCover).
        io.github.segno_app.android.ui.offline.PhoneLibrary(io.github.segno_app.core.library.OfflineCatalogue(library) { id ->
            app.offlineLibrary.value?.cache?.covers?.stored(id) == true }) {
            app.offlineLibrary.value?.cache?.records().orEmpty()
        }
    }
    val phoneMode = offlineViews.phone
    // "Only complete albums": read by the phone's views only, so it applies offline and never to the live lists.
    val completeOnly by app.settings.completeAlbumsOnly.collectAsState()
    LaunchedEffect(phoneMode, phoneLibrary, completeOnly) {
        if (phoneMode) app.phoneRuns.collectLatest { phoneLibrary.reload(completeOnly) }
    }
    // Read at the time of an action (menus and callbacks remembered before the state changed).
    val phoneModeNow = rememberUpdatedState(phoneMode)
    // The actions follow what the views show (a view keeps the phone's content on the way back).
    val phoneShown = offlineViews.shown
    fun phoneActionsNow() = io.github.segno_app.android.ui.offline.phoneActions(phoneModeNow.value, phoneShown)
    val menuSnackbar = remember { SnackbarHostState() }
    val phoneNotice: (String) -> Unit = remember(menuSnackbar) { { message ->
        scope.launch { menuSnackbar.replaceNotice(message) }
    } }
    /** The cache's own index (in memory): what plays offline right now. */
    fun hereNow(songId: String) = app.offlineLibrary.value?.cache?.contains(songId) == true
    /**
     * Offline, Play and Shuffle take the tracks on the phone only, in the view's order, and say so when
     * some were left out ("Playing the 7 saved songs"); with none here, "Not saved offline" and nothing changes.
     * Online everything as before.
     */
    fun <T> pickForPlay(items: List<T>, start: Int, id: (T) -> String): io.github.segno_app.android.ui.offline.PhonePick<T>? {
        if (!phoneActionsNow()) return io.github.segno_app.android.ui.offline.PhonePick(items, start, 0)
        val pick = io.github.segno_app.android.ui.offline.pickOnPhone(items, start) { hereNow(id(it)) }
        if (pick.items.isEmpty()) { if (items.isNotEmpty()) phoneNotice(io.github.segno_app.android.ui.offline.NOT_SAVED); return null }
        if (pick.leftOut > 0) phoneNotice(io.github.segno_app.android.ui.offline.playingSaved(pick.items.size))
        return pick
    }
    /** As [pickForPlay] for Add to queue and Play next: silent, the caller's confirmation says how many ([queuedSaved]). */
    fun phoneOnly(songs: List<Song>): List<Song> = if (!phoneActionsNow()) songs else songs.filter { hereNow(it.id) }
    // ADR-014 §4: every library screen reads the account's index (library.db, idx_*); a refresh asks for a sync.
    val index = remember(library) { io.github.segno_app.core.segno.IndexReader(library, app.librarySync.failed) }
    val requestSync: () -> Unit = remember { { app.librarySync.trigger() } }
    // Account namespaces stay isolated, but changing login spelling must not erase kept music.
    val fetcher = remember(session.token) { CoverArtFetcher(context, session) }
    // §6.7: Segno's accent of each cover, from the index (no derivation, no network); `features.accents` gates it.
    val accents = remember(fetcher, index) { AccentRepository(enabled = { session.knownFeatures?.accents == true }, lookup = index::accent) }
    // A stopped Activity can keep its composition while another Activity replaces/detaches the loader.
    // Rebind on resume even when this composition and playback identity have not changed.
    var resumeRevision by remember { mutableIntStateOf(0) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(accents, lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                // MO-1: the session's memory cache is read at the tap (AccentRepository.cached), on every attach and rebind.
                // §6.7: the server's brand palette once `GET /server` answered (a rebind on the next resume brings a late one).
                app.accents.attach(accents, accents::cached, session.token, io.github.segno_app.core.segno.SegnoAccent.fallback(session.server?.accents)) { cover ->
                    accents.accent(cover)
                }
                resumeRevision++
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); app.accents.detach(accents) }
    }
    val home: HomeViewModel = viewModel(key = "home-${session.token}", factory = viewModelFactory { initializer { HomeViewModel(index, requestSync, app.networkRecovered,
        app.connect.store.state.map { it.playingAlbumId }) } })
    val homeState by home.state.collectAsState()
    // MO-1: every navigation write stamps this clock in the event handler, so a page's 150 ms deadline starts at the tap.
    val navClock = remember { NavigationClock() }
    var albumId by navClock.stamp(rememberSaveable(session.token) { mutableStateOf<String?>(null) })
    var playlistId by navClock.stamp(rememberSaveable(session.token) { mutableStateOf<String?>(null) })
    var artistId by navClock.stamp(rememberSaveable(session.token) { mutableStateOf<String?>(null) })
    val savedScreens = rememberSaveableStateHolder()
    var newest by remember { mutableStateOf(false) }
    // DB-4: app-wide, in the settings DataStore; writes run in the app scope.
    val libraryPreferences = remember { io.github.segno_app.android.ui.library.LibraryPreferences(app.appSettings, app.scope) }
    var albumSortName by rememberSaveable { mutableStateOf<String?>(null) }
    var albumsDense by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var playlistSortName by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        val loaded = libraryPreferences.read()
        newest = loaded.artistNewestFirst
        // The Albums sort and density persist app-wide.
        if (albumSortName == null) albumSortName = loaded.albumSort.name
        if (albumsDense == null) albumsDense = loaded.albumsDense
        // PL-3: the Playlists sort persists app-wide like albumSort.
        if (playlistSortName == null) playlistSortName = loaded.playlistSort.name
    }
    fun selectAlbumSort(sort: AlbumSort) { albumSortName = sort.name; libraryPreferences.setAlbumSort(sort) }
    fun selectPlaylistSort(sort: PlaylistSort) { playlistSortName = sort.name; libraryPreferences.setPlaylistSort(sort) }
    fun setAlbumsDense(dense: Boolean) { albumsDense = dense; libraryPreferences.setAlbumsDense(dense) }
    val artists: LibraryViewModel = viewModel(key = "artists", factory = viewModelFactory { initializer { LibraryViewModel(session, sessions, index, requestSync, app.networkRecovered, isOnline) } })
    val search: LibraryViewModel = viewModel(key = "search", factory = viewModelFactory { initializer { LibraryViewModel(session, sessions, index, requestSync, app.networkRecovered, isOnline) } })
    val actions: LibraryActions = viewModel(factory = viewModelFactory { initializer { LibraryActions(session, sessions, { id, rating -> app.indexWrites(session).rateAlbum(id, rating) }, { id, rating -> app.liveRatings[id] = rating; app.ratingsRevision.value++ }) } })
    val albums: CollectionViewModel = viewModel(key = "albums", factory = viewModelFactory { initializer { CollectionViewModel(index, requestSync) } })
    val playlists: CollectionViewModel = viewModel(key = "playlists", factory = viewModelFactory { initializer { CollectionViewModel(index, requestSync) } })
    val albumsState by albums.state.collectAsState()
    val playlistsState by playlists.state.collectAsState()
    val artistsState by artists.state.collectAsState()
    val searchState by search.state.collectAsState()
    // RL-1: the view models are per session, so a re-login (new token, shell still composed) must ask them to load again.
    LaunchedEffect(session.token) { artists.artists() }
    var preparationJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var preparing by remember { mutableStateOf(false) }
    var preparationFailed by remember { mutableStateOf(false) }
    var tab by navClock.stamp(rememberSaveable { mutableStateOf(0) })
    val albumSort = AlbumSort.named(albumSortName)
    val playlistSort = PlaylistSort.valueOf(playlistSortName ?: PlaylistSort.NAME.name)
    LaunchedEffect(session.token, tab, albumSort, albumSortName != null) {
        // A revisit or sort change reuses the loaded library; leaving the tab stops following it.
        if (tab == 1) { if (albumSortName != null) albums.albums(albumSort) } else albums.pause()
        if (tab == 3) playlists.playlists()
    }
    var settingsOpen by navClock.stamp(rememberSaveable { mutableStateOf(false) })
    /** CA-3 §3.1: the removal snackbar's Details opens Music storage. */
    var storageRequested by remember { mutableStateOf(false) }
    LaunchedEffect(openMusicStorage) { if (openMusicStorage) { storageRequested = true; settingsOpen = true; musicStorageOpened() } }
    LaunchedEffect(artistId, albumId, playlistId, tab) {
        preparationJob?.cancel(); preparing = false; preparationFailed = false
    }
    var controller by remember { mutableStateOf<MediaController?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(session.token) {
        val connection = PlaybackConnection(context) { revision++ }
        var active = true
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) { revision++ }
        }
        connection.controller.addListener({
            if (active) runCatching { connection.controller.get() }.onSuccess { controller = it; it.addListener(listener) }
        }, context.mainExecutor)
        onDispose { active = false; controller?.removeListener(listener); controller = null; connection.close() }
    }
    // The station feeding the queue (session extras), the Stations sheet and the name of a start.
    val stationNow = remember(controller, revision) { controller?.let { it.stationShown(app.stations::name) } }
    var stationsOpen by rememberSaveable { mutableStateOf(false) }
    var queuesOpen by rememberSaveable { mutableStateOf(false) }
    // revision makes the MediaController's event-driven getters observable to Compose.
    val currentId = remember(controller, revision) { controller?.currentMediaItem?.mediaId }
    // A controller that is (re)connecting reports nothing: the last playback identity stays.
    val subject = remember(controller, revision) { controller?.let { playbackSubject(it.currentMediaItem) } }
    // PF-9b (spec §3.3): with nothing queued, the most recent Continue Listening album is the playback subject (same identity as when it
    // plays, so starting it never recolours). Nothing queued and no history: the brand theme, but only once Continue Listening is known to
    // be empty; until then the previous colour stays (after a cold start: the one the last process committed, AccentResolver.restore).
    val seed = homeState.continueListening.firstOrNull()?.album
    var seedCover by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(subject, resumeRevision, seed?.id, seed?.artworkId, homeState.resumeKnown) {
        val current = subject ?: return@LaunchedEffect
        if (current.identity != null) { seedCover = null; app.accents.setPlayback(current.identity, current.coverId); return@LaunchedEffect }
        // Replacing the queue passes through "no item" for a moment; only a queue that stays empty shows the seed or the brand theme.
        kotlinx.coroutines.delay(300)
        val empty = playbackSubject(null, null, null)
        val next = seed?.let { playbackSubject(it.id, it.id, it.artworkId) } ?: empty.takeIf { homeState.resumeKnown } ?: return@LaunchedEffect
        seedCover = next.coverId
        app.accents.setPlayback(next.identity, next.coverId)
    }
    LaunchedEffect(albumId, resumeRevision) {
        if (albumId == null) app.accents.showAlbum(null, owner = accents)
    }
    LaunchedEffect(artistId, resumeRevision) {
        if (artistId == null) app.accents.showArtist(null, owner = accents)
    }
    val pageDisplayed by app.accents.page.collectAsState()
    val dockTint by app.accents.dockTint.collectAsState()
    val playbackDisplayed by app.accents.playback.collectAsState()
    // The dock and the Material defaults outside the pages keep following the resolver's page accent; each page below
    // draws its own accent (MO-1).
    // PF-13: the page accent's cross-fade is read only where it is drawn (the dock, the offline line, menus and snackbars, Search),
    // never by the shell itself; the shell-wide Material theme takes the committed accent. Pages and the player wear their own.
    val pageTheme = remember(pageDisplayed.palette) { io.github.segno_app.android.ui.theme.AccentState.of(pageDisplayed.palette) }
    val pageAccent = io.github.segno_app.android.ui.theme.rememberAccentStateOf(pageTheme)
    val playbackAccent = rememberAccentState(playbackDisplayed.palette, playerBackdrop = true)
    fun homeAlbum(id: String) = (homeState.albums + homeState.recentlyPlayed + homeState.bestNew + homeState.continueListening.map { it.album }).firstOrNull { it.id == id }
    /** The cover id the tapped tile showed (MO-1), until the album page knows its own. */
    var albumHint by remember { mutableStateOf<Pair<String, String?>?>(null) }
    /**
     * Opens an album page. [coverKnown]: [coverId] is the album's cover (null = the album has none), as a tile knows it.
     * The resolver looks the colour up in memory right here, so a cached album page has its colour before its first frame.
     */
    /** MO-1: a page opened from Now Playing or the queue appears in place; the player's own morph (NPS-6b) is its transition. */
    var inPlaceKey by remember { mutableStateOf<String?>(null) }
    fun openAlbum(id: String, coverId: String?, coverKnown: Boolean, keepArtist: Boolean = false) {
        inPlaceKey = null
        // Reopening the shown album without a cover (Now Playing's album link) must not forget the cover the page knows.
        if (coverKnown || id != albumId) {
            albumHint = if (coverKnown) id to coverId else null
            app.accents.showAlbum(id, coverId, coverKnown, owner = accents)
        }
        albumId = id; playlistId = null; settingsOpen = false
        if (!keepArtist) artistId = null
    }
    /** The artist photo the tapped stub showed (MO-1), until the artist page knows its own. */
    var artistHint by remember { mutableStateOf<Pair<String, String?>?>(null) }
    /**
     * Opens an artist page (in the artist's own accent, like an album page). [coverKnown]: [coverId] is the
     * artist photo as the caller's stub knows it (null = none); the resolver commits a cached colour right here (MO-1). The
     * artist page comes last in the screen order, so the pages above it (album, playlist, settings) close.
     */
    fun openArtist(id: String, coverId: String? = null, coverKnown: Boolean = false) {
        // As openAlbum: reopening the shown artist without a photo must not forget the photo the page knows.
        if (coverKnown || id != artistId) {
            artistHint = if (coverKnown) id to coverId else null
            app.accents.showArtist(id, coverId, coverKnown, owner = accents)
        }
        artistId = id; albumId = null; playlistId = null; settingsOpen = false
    }
    // NAV-2 (PF-6, PF-7): Back on a non-Home tab's root goes to Home; only Back on Home leaves the app. The handler is enabled only
    // on a tab root (no page and no settings open), so it never depends on being declared before the page handlers below: the
    // last enabled handler wins, and a handler added later (or always composed) cannot be shadowed by this one. Search, queue,
    // licences and Now Playing register their own handlers in their screens. Pf7DeviceTest walks every state.
    BackHandler(tab != 0 && albumId == null && artistId == null && playlistId == null && !settingsOpen) {
        tab = 0
    }
    BackHandler(playlistId != null) { playlistId = null }
    BackHandler(settingsOpen) { settingsOpen = false }
    BackHandler(artistId != null && albumId == null) { artistId = null }
    BackHandler(albumId != null) { albumId = null }
    /**
     * OF-1c-b: a view shows the phone's content or the live one ([io.github.segno_app.android.ui.offline.PhoneOrLive]); FX-5 item 3:
     * every list and page screen reloads from the server on a pull, through its existing reload path. [loading] reads a
     * state's loading flag: the live state's for the way back, the shown state's for the pull indicator.
     */
    @Composable fun <T> PhoneOrLiveRefreshable(fromPhone: Boolean, phone: T?, live: T, loading: (T) -> Boolean, failed: Boolean,
        reload: () -> Unit, content: @Composable (T) -> Unit) =
        io.github.segno_app.android.ui.offline.PhoneOrLive(fromPhone, phone, live, phoneLibrary.onPhone, loading(live), failed) { shown ->
            // ADR-015 §6: a coverId names one image for good, so a pull reloads the page only, never its covers.
            io.github.segno_app.android.ui.common.PullRefresh(loading(shown), isOnline, reload,
                io.github.segno_app.android.ui.theme.LocalSegnoAccent.current.raw /* the page's own accent (AccentTheme per page) */) { content(shown) }
        }
    fun mediaItems(songs: List<Song>) = songs.map { io.github.segno_app.android.playback.QueueMediaItems.from(it) }
    /**
     * [playlist]: the page the songs come from. Its whole list in its order starts as the playlist itself (`load
     * {playlistId}`, as the Mac); a shuffle or a part as its songs under its name. Either way the queue is named after it.
     */
    fun playSongs(songs: List<Song>, startIndex: Int = 0, playlist: PlaylistPage? = null) {
        if (songs.isEmpty()) return
        val pick = pickForPlay(songs, startIndex) { it.id } ?: return
        val items = mediaItems(pick.items)
        val tagged = if (playlist == null) items else {
            val whole = pick.leftOut == 0 && startsAsPlaylist(songs, playlist)
            val first = items.first().mediaMetadata
            val extras = android.os.Bundle(first.extras).apply {
                putString(io.github.segno_app.android.playback.LOAD_NAME, playlist.playlist.name)
                if (whole) putString(io.github.segno_app.android.playback.LOAD_PLAYLIST, playlist.playlist.id)
            }
            listOf(items.first().buildUpon().setMediaMetadata(first.buildUpon().setExtras(extras).build()).build()) + items.drop(1)
        }
        controller?.apply { setMediaItems(tagged, pick.start, 0); prepare(); play() }
    }
    fun enqueueSongs(songs: List<Song>) {
        val here = phoneOnly(songs)
        if (here.size < songs.size) phoneNotice(if (here.isEmpty()) io.github.segno_app.android.ui.offline.NOT_SAVED
            else io.github.segno_app.android.ui.offline.queuedSaved("Added to queue", here.size))
        if (here.isEmpty()) return
        controller?.addMediaItems(mediaItems(here))
    }
    /** Resume album items carry the album as their continuation (the album page's Continue and the album ⋮ sheet). */
    fun resumeItems(album: Album, songs: List<Song>) = songs.map { io.github.segno_app.android.playback.QueueMediaItems.from(it, album, album.id) }
    /** Wide-layouts §2: the album from its resume song [index], that song at its saved [positionMs] (Connect: `load` `positionMs`). */
    fun resumeAlbum(album: Album, songs: List<Song>, index: Int, positionMs: Long) {
        val resumeSong = songs.getOrNull(index) ?: return
        val pick = pickForPlay(songs, index) { it.id } ?: return
        val start = io.github.segno_app.android.ui.album.albumResumeStartMs(pick, resumeSong.id, positionMs)
        controller?.apply { setMediaItems(resumeItems(album, pick.items), pick.start, start); prepare(); play() }
    }
    /** Album-page enqueue (AL-3): returns the entry ids of the inserted queue items for Undo. */
    fun enqueueTracked(songs: List<Song>, next: Boolean): List<String> =
        controller?.let { io.github.segno_app.android.playback.QueueInsertions.insert(it, mediaItems(songs), next) }.orEmpty()
    /** Undo removes exactly the entries that insert added, if they are still in the queue. */
    fun undoEnqueued(ids: List<String>) { controller?.let { io.github.segno_app.android.playback.QueueInsertions.undo(it, ids) } }
    /** An album's page from the index (tracks in §5.2 order); null when the index has no such album. */
    suspend fun indexAlbum(id: String): AlbumPage? = index.album(id).firstOrNull()
    fun prepareAlbums(albums: List<Album>, action: (List<Song>) -> Unit) {
        if (!preparing) preparationJob = scope.launch(Dispatchers.Main.immediate) {
            preparing = true; preparationFailed = false
            try { action(albums.flatMap {
                // Offline the albums come from the phone's catalogue (no request); the action then takes the tracks here.
                val page = if (phoneActionsNow()) phoneLibrary.albumPage(it.id) ?: return@flatMap emptyList()
                    else indexAlbum(it.id) ?: return@flatMap emptyList()
                io.github.segno_app.android.ui.menu.albumSongs(page)
            }) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { preparationFailed = true }
            finally { preparing = false }
        }
    }
    // The one shared item sheet (album, track, playlist, artist) for every screen, with this shell's actions.
    val menus = remember(session.token) { io.github.segno_app.android.ui.menu.ItemMenuState() }
    var playlistRevision by remember { mutableIntStateOf(0) }
    val menuActions = remember(session.token, controller) { io.github.segno_app.android.ui.menu.MenuActions(
        writes = { app.indexWrites(session) }, menuWrites = { io.github.segno_app.android.ui.menu.MenuWrites.of(session.server) },
        // Offline the phone's tracks with the index's own resume point (wide-layouts §2: the sheet's Resume album, offline too).
        loadAlbum = { id -> if (phoneActionsNow()) phoneLibrary.albumPage(id)?.let { p -> p.copy(album = p.album.copy(resume = indexAlbum(id)?.album?.resume)) }
            else indexAlbum(id) },
        // Offline: the kept playlist from the phone (no request); online the index's.
        loadPlaylist = { id -> if (phoneActionsNow()) phoneLibrary.playlistPage(id) else index.playlist(id).firstOrNull() },
        loadArtist = { id -> if (phoneActionsNow()) phoneLibrary.artistPage(id)
            // The artist's own releases (the sheet plays those, as before the port); "appears on" stays on the page.
            else index.artist(id).firstOrNull()?.let { p -> ArtistPage(p.artist, p.albums.filter { it.id !in p.appearsOn }) } },
        savedPlaylists = { index.playlists().firstOrNull() },
        play = ::playSongs,
        enqueue = { songs, next -> enqueueTracked(songs, next) },
        undo = { ids -> undoEnqueued(ids) },
        playAlbums = { albums -> prepareAlbums(albums) { playSongs(it) } },
        // Connect §2.15: Segno builds the artist's queue (offline the phone's own catalogue, above).
        playArtist = { id, order -> !phoneActionsNow() && app.reachability.state.value.reachable &&
            app.connect.run(replaces = true) { it.loadArtist(id, order, here = app.connect.localIntentHere()) } },
        enqueueAlbums = { albums, then -> prepareAlbums(albums) { songs -> if (then != null) then(songs) else enqueueSongs(songs) } },
        openAlbum = { album -> openAlbum(album.id, album.artworkId, coverKnown = album.coverId != null) },
        openArtist = { id -> openArtist(id) },
        rate = { id, value -> actions.rate(id, value) },
        playlistChanged = { _ -> requestSync(); playlistRevision++ },
        playlistDeleted = { id -> requestSync(); if (playlistId == id) playlistId = null },
        unauthorized = { sessions.segnoUnauthorized(session.token) },
        phoneOnly = ::phoneOnly,
        phoneMode = ::phoneActionsNow,
        currentMediaId = { controller?.currentMediaItem?.mediaId },
        onPhone = ::hereNow,
        resumeAlbum = ::resumeAlbum,
        appendRemaining = { album, songs -> controller?.let { io.github.segno_app.android.playback.QueueInsertions.insert(it, resumeItems(album, songs), false) }.orEmpty() },
    ) }
    suspend fun trackAlbumPage(album: String): AlbumPage? = (if (phoneActionsNow()) phoneLibrary.albumPage(album) else null)
        ?: indexAlbum(album)
    // The writes the server offers (`GET /server`), again when the session becomes verified.
    val sessionState by sessions.state.collectAsState()
    // Offline no ratings or stars are shown: Segno owns them.
    val writesReachable = reachabilityState.value.reachable
    val menuWrites = remember(sessionState, writesReachable) {
        io.github.segno_app.android.ui.menu.MenuWrites.of(session.server).let { if (writesReachable) it else it.copy(ratings = false) } }
    // The radio button once the server's features are known.
    val autodj = remember(sessionState) { session.knownFeatures != null }
    // The Queues button beside the DJ button (the server answered and a Segno device).
    val queuesButton = remember(sessionState) { app.queuesShown() }
    CompositionLocalProvider(LocalLibraryActions provides actions, LocalLibrarySession provides session,
        io.github.segno_app.android.ui.menu.LocalMenuWrites provides menuWrites,
        io.github.segno_app.android.ui.offline.LocalPhoneShown provides phoneShown,
        io.github.segno_app.android.ui.menu.LocalItemMenus provides menus,
        LocalOpenPlaylist provides { id -> playlistId = id; albumId = null; artistId = null },
        // The queue and Now Playing know the album id only; a page seen before keeps its colour (AccentResolver).
        LocalOpenAlbum provides { id -> openAlbum(id, null, coverKnown = false); inPlaceKey = ShellScreen.AlbumPage(tab, id).key },
        LocalOpenTrackArtist provides { album, song ->
            scope.launch {
                // The queue item has no artist ID: its album page (snapshot first, then the server) names it.
                val page = trackAlbumPage(album)
                val track = page?.songs?.firstOrNull { it.id == song }
                val target = track?.artistId ?: track?.artists?.firstOrNull()?.id ?: page?.album?.artistId ?: page?.album?.artists?.firstOrNull()?.id
                if (target != null) openArtist(target)
            }
        },
        io.github.segno_app.android.ui.library.LocalOpenArtist provides { id -> openArtist(id) },
        io.github.segno_app.android.ui.library.LocalTrackCredit provides { album, song ->
            trackAlbumPage(album)?.songs?.firstOrNull { it.id == song }?.credit.orEmpty()
        }) {
    // Material defaults (buttons, switches, progress bars, fields) follow the page accent, never brand gold (FX-5).
    io.github.segno_app.android.ui.theme.AccentTheme(pageTheme) {
    val dockState = io.github.segno_app.android.ui.shell.rememberDockState(tab, controller?.currentMediaItem != null,
        short = androidx.compose.ui.platform.LocalWindowInfo.current.containerDpSize.height < 480.dp)
    // Wide-layouts §7: phone landscape has the rail at the start instead of the dock, where it fits; lists then keep only the
    // nav bar's room below.
    val shellRail = io.github.segno_app.android.ui.shell.railGeometry()
    val railShown = shellRail != null
    val navBottom = io.github.segno_app.android.ui.common.navBarBottom()
    val dockStack = if (railShown) navBottom else io.github.segno_app.android.ui.shell.expandedStack(controller?.currentMediaItem != null)
    // The shell recomposes only when the line changes (a derived value, OF-1c-perf).
    val lineKind = offlineViews.lineKind
    // The lists' bottom padding grows and shrinks with the line, in the same 200 ms, so nothing jumps.
    val lineSlot by androidx.compose.animation.core.animateDpAsState(
        if (lineKind != io.github.segno_app.android.ui.offline.OfflineLineKind.NONE) io.github.segno_app.android.ui.offline.OfflineLineSlot else 0.dp,
        androidx.compose.animation.core.tween(200), label = "Offline line slot")
    CompositionLocalProvider(io.github.segno_app.android.ui.shell.LocalDockPadding provides dockStack + lineSlot,
        io.github.segno_app.android.ui.common.LocalRail provides railShown,
        io.github.segno_app.android.ui.offline.LocalOfflineViews provides offlineViews,
        io.github.segno_app.android.ui.offline.LocalPhoneNotice provides phoneNotice) {
    PlayerLayer(controller, revision, fetcher, playbackAccent, dockTint, rail = shellRail, dockLayer = { mini, dockSlide ->
        Box(Modifier.fillMaxSize()) {
            // P3 (slice a): when the dock folds the line follows it down (no gap above the folded dock). Read inside the dock
            // layer, so a fold recomposes only this layer, never the shell.
            // The rail never folds: the fold runs only for the dock.
            val dockFold = if (shellRail == null) io.github.segno_app.android.ui.shell.dockFold(dockState, controller?.currentMediaItem != null) else null
            val select = { index: Int -> tab = index; albumId = null; artistId = null; playlistId = null; settingsOpen = false }
            val rail = shellRail
            if (rail != null) io.github.segno_app.android.ui.shell.SideRail(rail, tab, select, controller?.currentMediaItem != null, playbackAccent,
                dockSlide, dockTint, mini)
            else io.github.segno_app.android.ui.shell.BottomDock(tab, select, dockState, controller?.currentMediaItem != null, playbackAccent,
                Modifier.align(Alignment.BottomCenter).then(dockSlide), dockTint, mini)
            // OF-1c-a: above the dock's shade (drawn by BottomDock over the page), under the player when it opens.
            io.github.segno_app.android.ui.theme.AccentTheme(pageAccent) {
                // Wide layouts: as wide as the dock's box (its 600 plus its 8 dp sides), clear of the side insets. Beside the rail:
                // centred in the content area, 8 above the nav bar, never folding (wide-layouts §7).
                val safe = io.github.segno_app.android.ui.common.pageSafeSides()
                io.github.segno_app.android.ui.offline.OfflineLine(lineKind, offlineViews.choose,
                    Modifier.align(Alignment.BottomCenter).padding(start = safe.start, end = safe.end)
                        .widthIn(max = io.github.segno_app.android.ui.shell.DockMaxWidth + 16.dp).fillMaxWidth()
                        .padding(bottom = if (rail != null) navBottom + 8.dp else dockStack + 2.dp)
                        .offset { androidx.compose.ui.unit.IntOffset(0, (io.github.segno_app.android.ui.shell.FoldedRowHeight * (dockFold?.value ?: 0f)).roundToPx()) })
            }
        }
    }) {
    Box(Modifier.fillMaxSize().background(io.github.segno_app.android.ui.theme.Base)) {
        Box(Modifier.fillMaxSize().then(if (railShown) Modifier else dockState.modifier)) {
            // BG-1 (PF-6), BG-2: Home's calm backdrop (the playing album's faint cover and one corner light) sits behind every screen that
            // has no backdrop of its own: Home and its lists, Search, Settings with Licences, the playlist page and the Albums, Playlists and
            // Artists tabs. One call site, so moving between them keeps the same layer (no flash, the cover cross-fades). Album and artist
            // pages draw their own. The layer is also recorded, so the tabs' pinned header bands replay exactly these pixels.
            val screen: ShellScreen = when {
                settingsOpen -> ShellScreen.Settings(tab)
                playlistId != null -> ShellScreen.PlaylistPage(tab, playlistId!!)
                albumId != null -> ShellScreen.AlbumPage(tab, albumId!!)
                artistId != null -> ShellScreen.ArtistPage(tab, artistId!!)
                else -> ShellScreen.Root(tab)
            }
            // The "Not saved offline" notice belongs to the page it was tapped on.
            LaunchedEffect(screen.key) {
                if (menuSnackbar.currentSnackbarData?.visuals?.message == io.github.segno_app.android.ui.offline.NOT_SAVED) menuSnackbar.currentSnackbarData?.dismiss()
            }
            val pages = androidx.compose.animation.core.updateTransition(screen, label = "Page")
            val tappedAt = remember(screen) { navClock.at }
            // The calm layer stays while a page that sits on it is still fading out or already fading in.
            val calmBackdrop = pages.currentState.calm || pages.targetState.calm
            val calmLayer = androidx.compose.ui.graphics.rememberGraphicsLayer()
            if (calmBackdrop) {
                val atmosphere by androidx.compose.animation.core.animateFloatAsState(if (pageDisplayed.identity != null) 1f else 0f,
                    androidx.compose.animation.core.tween(450), label = "Home backdrop")
                Box(Modifier.fillMaxSize().drawWithContent {
                    val content = this
                    calmLayer.record { content.drawContent() }
                    drawLayer(calmLayer)
                }) { io.github.segno_app.android.ui.theme.HomeAtmosphere(fetcher, subject?.coverId ?: seedCover, playbackAccent, atmosphere) }
            }
            // Spec M4 ("Fade-through"): one page per screen. The outgoing page fades out in 90 ms and keeps its own
            // accent; the incoming page reveals itself (RevealedPage: when its colour is ready, 90 to 150 ms, then 210 ms
            // fade and scale). The dock is outside, so it stays put; saved state per page keeps scroll positions.
            pages.AnimatedContent(Modifier.fillMaxSize(), transitionSpec = {
                if (targetState.key == inPlaceKey) androidx.compose.animation.ContentTransform(androidx.compose.animation.EnterTransition.None,
                    androidx.compose.animation.ExitTransition.None, sizeTransform = null)
                else androidx.compose.animation.ContentTransform(androidx.compose.animation.EnterTransition.None,
                    androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(PageMotion.OUT_MS.toInt(), easing = PageMotion.Accelerate)),
                    sizeTransform = null)
            }, contentKey = { it.key }) { page ->
            val entering = remember { transition.currentState == androidx.compose.animation.EnterExitState.PreEnter && page.key != inPlaceKey }
            val active = transition.targetState == androidx.compose.animation.EnterExitState.Visible
            // Every page except an album or artist page wears the playing colour, which is always ready.
            val own = when (page) {
                is ShellScreen.AlbumPage -> PageMotion.albumOwn(pageDisplayed.identity, pageDisplayed.palette, page.id,
                    playbackDisplayed.identity, playbackDisplayed.palette)
                is ShellScreen.ArtistPage -> PageMotion.artistOwn(pageDisplayed.identity, pageDisplayed.palette, page.id)
                else -> playbackDisplayed.palette
            }
            savedScreens.SaveableStateProvider(page.key) {
            RevealedPage(own, entering, active, tappedAt) { accent ->
            io.github.segno_app.android.ui.theme.AccentTheme(accent) {
            when (page) {
            is ShellScreen.Settings -> {
                io.github.segno_app.android.ui.settings.SettingsScreen(
                    tailscale = tailscaleSetting(app),
                    offline = io.github.segno_app.android.ui.settings.OfflineSwitches(completeOnly, app.settings::setCompleteAlbumsOnly),
                    signOut = { app.scope.launch { sessions.signOut() } }, back = { settingsOpen = false },
                    storageRequested = storageRequested, storageOpened = { storageRequested = false },
                    // The session's address is normalised and never carries user info (ServerUrl, sign-in check).
                    account = io.github.segno_app.android.ui.settings.SettingsAccount(session.serverUrl, session.username))
            }
            is ShellScreen.PlaylistPage -> {
                val id = page.id
                ScreenModels("playlist-$id") {
                    val model: CollectionViewModel = viewModel(factory = viewModelFactory { initializer { CollectionViewModel(index, requestSync) } })
                    val live by model.state.collectAsState()
                    LaunchedEffect(id, playlistRevision) { model.playlist(id) }
                    // OF-1c-b: offline, a kept playlist from the phone, its missing tracks dimmed.
                    val fromPhone = io.github.segno_app.android.ui.offline.rememberFromPhone(phoneMode, live.answers, { live.loading }) { model.playlist(id) }
                    val phonePage by produceState<CollectionState?>(null, id, fromPhone, phoneLibrary.revision) { if (fromPhone) value = phoneLibrary.playlist(id) }
                    // Home's toned-down corner glow over the playing album's faint cover (the shared layer above).
                    PhoneOrLiveRefreshable(fromPhone, phonePage, live, { it.loading }, live.failed, { model.playlist(id) }) { state ->
                        PlaylistScreen(state, fetcher, accent, controller != null, { playlistId = null }, { model.playlist(id) },
                            { songs, index -> playSongs(songs, index, state.playlist) }, currentId?.removePrefix("song/"),
                            playbackAccent,
                            currentPlaylistIndex = controller?.currentMediaItemIndex, liveAlbum = ::indexAlbum, phoneAlbum = phoneLibrary::albumPage)
                    }
                }
            }
            is ShellScreen.AlbumPage -> {
                val id = page.id
                ScreenModels(id) {
                    val album: AlbumViewModel = viewModel(key = "album-${session.token}-$id", factory = viewModelFactory { initializer { AlbumViewModel(id, index, requestSync) } })
                    val live by album.state.collectAsState()
                    // OF-1c-b: offline, the album from the phone: every track, the missing ones dimmed, "7 of 12" under the cover.
                    val fromPhone = io.github.segno_app.android.ui.offline.rememberFromPhone(phoneMode, live.answers, { live.loading }, album::refresh)
                    val phonePage by produceState<AlbumState?>(null, id, fromPhone, phoneLibrary.revision) { if (fromPhone) value = phoneLibrary.album(id) }
                    val state = phonePage?.takeIf { fromPhone } ?: live
                    val displayedAlbum = homeAlbum(id)
                    // The album context (FX-5): the artwork the sleeve shows, once known; no coverArt is an explicit fallback.
                    // Until the page or Home knows the album, the tapped tile's cover stands in (MO-1).
                    val hint = albumHint?.takeIf { it.first == id }
                    val coverKnown = state.page != null || displayedAlbum != null || hint != null
                    val cover = when { state.page != null -> state.page?.album?.artworkId; displayedAlbum != null -> displayedAlbum.artworkId; else -> hint?.second }
                    // Only the shown page drives the context: a leaving album must not take it back from the next one.
                    LaunchedEffect(id, cover, coverKnown, resumeRevision, active) { if (active) app.accents.showAlbum(id, cover, coverKnown, owner = accents) }
                    DisposableEffect(id) { onDispose { app.accents.leaveAlbum(id, owner = accents) } }
                    PhoneOrLiveRefreshable(fromPhone, phonePage, live, { it.loading }, live.failed, album::refresh) { state ->
                        AlbumScreen(displayedAlbum ?: state.page?.album ?: Album(id, "Album"), state, fetcher, accent,
                            currentId, controller?.isPlaying == true, controller != null, { albumId = null }, album::refresh,
                            play = { index ->
                                state.page?.let { page ->
                                    // Offline: the tracks on the phone, from the tapped one.
                                    val pick = pickForPlay(page.songs, index) { it.id } ?: return@let
                                    controller?.apply {
                                        val items = pick.items.map { song ->
                                            io.github.segno_app.android.playback.QueueMediaItems.from(song, page.album)
                                        }
                                        setMediaItems(items, pick.start, 0); prepare(); play()
                                    }
                                }
                            }, toggle = { controller?.togglePlayback() },
                            artist = { target -> openArtist(target) },
                            // Wide-layouts §2: the album's own point from the index page (`live`), also while the phone's page is shown.
                            resume = live.page?.album?.resume,
                            resumePlay = { index, positionMs -> state.page?.let { page -> resumeAlbum(page.album, page.songs, index, positionMs) } })
                    }
                }
            }
            is ShellScreen.ArtistPage -> {
                val id = page.id
                ScreenModels("artist-$id") {
                    val model: LibraryViewModel = viewModel(factory = viewModelFactory { initializer { LibraryViewModel(session, sessions, index, requestSync, app.networkRecovered, isOnline) } })
                    val live by model.state.collectAsState()
                    LaunchedEffect(id) { model.artist(id) }
                    // OF-1c-b: offline, own albums plus "Appears on" from the phone.
                    val fromPhone = io.github.segno_app.android.ui.offline.rememberFromPhone(phoneMode, live.answers, { live.loading }) { model.artist(id) }
                    val phonePage by produceState<LibraryState?>(null, id, fromPhone, phoneLibrary.revision) { if (fromPhone) value = phoneLibrary.artist(id) }
                    // The artist context: the artist photo's accent, once the photo is known; until the page
                    // knows its artist the tapped stub's photo stands in (MO-1). Only the shown page drives the context.
                    val shown = (phonePage?.takeIf { fromPhone } ?: live).artist?.artist
                    val hint = artistHint?.takeIf { it.first == id }
                    val coverKnown = shown != null || hint != null
                    val cover = if (shown != null) shown.coverArt else hint?.second
                    LaunchedEffect(id, cover, coverKnown, resumeRevision, active) { if (active) app.accents.showArtist(id, cover, coverKnown, owner = accents) }
                    DisposableEffect(id) { onDispose { app.accents.leaveArtist(id, owner = accents) } }
                    PhoneOrLiveRefreshable(fromPhone, phonePage, live, { it.loading }, live.failed, { model.artist(id) }) { state ->
                        ArtistScreen(state, fetcher, accent, newest,
                            sort = {
                                val selected = !newest
                                newest = selected
                                libraryPreferences.setArtistNewestFirst(selected)
                            },
                            back = { artistId = null }, retry = { model.artist(id) }, open = { openAlbum(it.id, it.artworkId, coverKnown = true, keepArtist = true) })
                    }
                }
            }
            is ShellScreen.Root -> when (page.tab) {
            1 -> {
                // The library tabs sit on Home's calm backdrop (the shared layer above, fixed behind the list).
                val reload = { albums.albums(albumSort, refresh = true) }
                // OF-1c-b: offline, the albums on the phone in the chosen sort; back online, they stay until the live list is in.
                val fromPhone = io.github.segno_app.android.ui.offline.rememberFromPhone(phoneMode, albumsState.answers, { albumsState.loading }) { albums.albums(albumSort, refresh = true) }
                val phoneAlbums by produceState<CollectionState?>(null, fromPhone, phoneLibrary.revision, albumSort) {
                    if (fromPhone) phoneLibrary.albums(albumSort.type, albumSort.sections)?.let { value = it }
                }
                PhoneOrLiveRefreshable(fromPhone, phoneAlbums, albumsState, { it.loading }, albumsState.failed, reload) { shown ->
                    AlbumsTab(shown, albumSort, albumsDense == true, fetcher, accent, calmLayer,
                        reload, { openAlbum(it.id, it.artworkId, coverKnown = true) }, ::selectAlbumSort, ::setAlbumsDense)
                }
            }
            3 -> {
                // Until the saved sort is read the tab shows only the backdrop, so a saved sort never flashes the default one.
                // OF-1c-b: offline, the kept playlists only.
                val fromPhone = io.github.segno_app.android.ui.offline.rememberFromPhone(phoneMode, playlistsState.answers, { playlistsState.loading }, playlists::playlists)
                if (playlistSortName != null) PhoneOrLiveRefreshable(fromPhone, phoneLibrary.playlists, playlistsState, { it.loading },
                    playlistsState.failed, playlists::playlists) { shown ->
                    PlaylistsTab(shown, playlistSort, fetcher, accent, calmLayer,
                        playlists::playlists, { playlistId = it }, ::selectPlaylistSort)
                }
            }
            2 -> {
                // OF-1c-b: offline, the album artists of the music on the phone.
                val fromPhone = io.github.segno_app.android.ui.offline.rememberFromPhone(phoneMode, artistsState.answers, { artistsState.loading }, artists::artists)
                PhoneOrLiveRefreshable(fromPhone, phoneLibrary.artists, artistsState, { it.loading }, artistsState.failed, artists::artists) { shown ->
                    // OF-1c-c: offline, the recently played row is the phone's (its play dates, only albums here).
                    // N-1: online it follows plays (Home's `played`), not Home's Recently Played (listens, Continue wins).
                    val recent = if (shown !== artistsState) phoneLibrary.homeShelves?.recentlyPlayed.orEmpty() else homeState.played
                    ArtistsScreen(shown, fetcher, artists::artists, { openArtist(it.id, it.coverArt, coverKnown = true) }, recent, accent,
                        calmLayer)
                }
            }
            4 -> {
                // OF-1c-c: offline, Search reads the catalogue's FTS index, only what's on the phone; the model keeps the query
                // (no request) for the way back, which asks the server for it and cross-fades when the answer is in.
                val fromPhone = io.github.segno_app.android.ui.offline.rememberFromPhone(phoneMode, searchState.answers, { searchState.loading }) { search.search(searchState.query) }
                // Typing is debounced as online (250 ms); the first read and a cache change are not.
                var phoneSearched by remember { mutableStateOf<String?>(null) }
                val phoneResults by produceState<LibraryState?>(null, fromPhone, searchState.query, phoneLibrary.revision) {
                    if (!fromPhone) return@produceState
                    val query = searchState.query
                    if (phoneSearched != null && phoneSearched != query) kotlinx.coroutines.delay(250)
                    val found = phoneLibrary.search(query)
                    phoneSearched = query
                    value = searchState.copy(query = query, results = found, fromPhone = true,
                        loading = false, pending = false, failed = false, offline = false)
                }
                val searchQuery: (String) -> Unit = { query -> if (phoneModeNow.value) search.hold(query) else search.search(query) }
                PhoneOrLiveRefreshable(fromPhone, phoneResults?.copy(query = searchState.query), searchState, { it.loading },
                    searchState.failed, { searchQuery(searchState.query) }) { shownSearch ->
                    SearchScreen(shownSearch, fetcher, searchQuery, { openArtist(it.id, it.coverArt, coverKnown = true) }, { openAlbum(it.id, it.artworkId, coverKnown = true) },
                        { song ->
                            if (!preparing) preparationJob = scope.launch(Dispatchers.Main.immediate) {
                                preparing = true; preparationFailed = false
                                try {
                                    // Offline: the result's album from the phone (no request); Play then takes the tracks here.
                                    val queue = if (phoneActionsNow()) phoneLibrary.albumPage(song.albumId.orEmpty())?.songs
                                        ?.let { songs -> io.github.segno_app.android.ui.library.SearchPlayback(songs, songs.indexOfFirst { it.id == song.id }.coerceAtLeast(0)) }
                                        ?: io.github.segno_app.android.ui.library.SearchPlayback(listOf(song), 0)
                                        else resolveSearchPlayback(song, ::indexAlbum)
                                    ensureActive()
                                    if (sessions.isCurrent(session.token)) playSongs(queue.songs, queue.startIndex)
                                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                                catch (_: Exception) { preparationFailed = true }
                                finally { preparing = false }
                            }
                        }, pageAccent.value, calmLayer)
                }
            }
            else -> {
                // The backdrop is the shared layer above; with nothing queued (the brand theme), Home stays plain base.
                val reloadHome = { home.refresh(); Unit }
                // OF-1c-c: offline, Home from the phone (shelves on the catalogue, Continue Listening where the next track is here);
                // back online it stays until the live shelves are in.
                val fromPhone = io.github.segno_app.android.ui.offline.rememberFromPhone(phoneMode, homeState.answers, { homeState.loading }) { home.refresh() }
                val liveHome = homeState
                val phoneHome = remember(fromPhone, homeState.playingAlbumId, phoneLibrary.revision) {
                    if (fromPhone) phoneLibrary.home(homeState) else null }
                PhoneOrLiveRefreshable(fromPhone, phoneHome, liveHome, { it.loading }, homeState.failed, reloadHome) { shownHome ->
                    HomeScreen(shownHome, fetcher, reloadHome,
                        openSettings = { settingsOpen = true }, openPlaylist = { playlistId = it.id },
                        openList = { list -> val sort = list.sort; if (sort == null) tab = 3 else { selectAlbumSort(sort); tab = 1 } },
                        // Offline: no stations and no queue selector (offline is a plain fallback).
                        stationButton = if ((autodj || queuesButton) && reachabilityState.value.reachable) ({
                            if (autodj) io.github.segno_app.android.ui.stations.StationButton(stationNow?.name) { stationsOpen = true }
                            if (queuesButton && controller != null) io.github.segno_app.android.ui.queue.QueuesButton { queuesOpen = true }
                        }) else null) { openAlbum(it.id, it.artworkId, coverKnown = true) }
                }
            }
            }
            }
            }
            }
            }
            }
            io.github.segno_app.android.ui.theme.AccentTheme(pageAccent) {
                io.github.segno_app.android.ui.menu.ItemMenuHost(menus, menuActions, fetcher, menuSnackbar)
                // Material caps the snackbar at 600 and the host centres it; the side insets keep it clear in landscape.
                val safe = io.github.segno_app.android.ui.common.pageSafeSides()
                io.github.segno_app.android.ui.common.SegnoSnackbarHost(menuSnackbar, Modifier.align(Alignment.BottomCenter)
                    .padding(start = safe.start, end = safe.end, bottom = io.github.segno_app.android.ui.shell.LocalDockPadding.current))
                // The DJs and Queues sheets take the playing album's scheme (Material roles on it).
                if (stationsOpen && autodj) io.github.segno_app.android.ui.theme.AccentTheme(playbackAccent) {
                    val stationList by app.stations.stations.collectAsState()
                    io.github.segno_app.android.ui.stations.StationsSheet(controller, stationList,
                        refresh = { app.stations.refresh(session.token) { session.segno.autodjStations() } },
                        reachable = reachabilityState.value.reachable,
                        running = stationNow ?: io.github.segno_app.android.ui.stations.StationShown(null, null), onDismiss = { stationsOpen = false })
                }
                val queuesController = controller
                if (queuesOpen && queuesButton && queuesController != null) io.github.segno_app.android.ui.theme.AccentTheme(playbackAccent) {
                    io.github.segno_app.android.ui.queue.QueuesSheet(queuesController, revision, fetcher) { queuesOpen = false }
                }
            }
            // CA-3 §3.1: kept music removed for space. Showing the snackbar is delivery only (snackbarShown); the record
            // stays on Music storage until OK there.
            val offline by app.offlineLibrary.collectAsState()
            val removedForSpace = offline?.removedForSpace?.collectAsState()?.value
            // Keyed by the removal date: showing it updates snackbarAt, which must not restart (and cancel) this effect.
            LaunchedEffect(removedForSpace?.at, offline, lifecycle) {
                val library = offline ?: return@LaunchedEffect
                if (removedForSpace == null) return@LaunchedEffect
                // "The next time the app is in the foreground" (§3.1): every time the app comes to the front the record is read
                // again and checked (a removal while away, the 24 h suppression over). Leaving the front cancels a snackbar
                // still queued behind another, and nothing is marked delivered until the snackbar is really on screen.
                lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                    val notice = library.removedForSpace.value?.takeIf { it.snackbarDue(System.currentTimeMillis()) } ?: return@repeatOnLifecycle
                    val count = notice.titles.size
                    val message = "Removed ${context.resources.getQuantityString(io.github.segno_app.android.R.plurals.albums, count, count)} you preferred offline to keep " +
                        "${app.cacheSettings.policy.value.keepFreeBytes / 1_000_000_000L} GB free"
                    val result = coroutineScope {
                        val delivered = launch {
                            androidx.compose.runtime.snapshotFlow { menuSnackbar.currentSnackbarData?.visuals?.message }.first { it == message }
                            library.snackbarShown()
                        }
                        menuSnackbar.showNotice(message, NoticeAction.Details).also { delivered.cancel() }
                    }
                    if (result == SnackbarResult.ActionPerformed) { storageRequested = true; settingsOpen = true }
                }
            }
            if (preparing) LinearProgressIndicator(Modifier.align(Alignment.TopCenter).fillMaxWidth(), color = io.github.segno_app.android.ui.theme.LocalSegnoAccent.current.raw)
            if (preparationFailed) Surface(Modifier.align(Alignment.BottomCenter)) { Text("Couldn't prepare playback", Modifier.padding(16.dp)) }
        }
        // Clear of the side rail and cutouts, as the offline line and the snackbar.
        val bannerSafe = io.github.segno_app.android.ui.common.pageSafeSides()
        Box(Modifier.align(Alignment.BottomCenter).padding(start = bannerSafe.start, end = bannerSafe.end,
            bottom = io.github.segno_app.android.ui.shell.LocalDockPadding.current)) { banner() }

    }
}
}
}
}

}

/** Settings' Tailscale switch, with Tailscale installed. */
@Composable
private fun tailscaleSetting(app: io.github.segno_app.android.SegnoApp): io.github.segno_app.android.ui.settings.TailscaleSetting? {
    if (!remember { app.tailscaleInstalled() }) return null
    val enabled by app.settings.switchTailscale.collectAsState()
    return io.github.segno_app.android.ui.settings.TailscaleSetting(enabled, app.settings::setSwitchTailscale)
}

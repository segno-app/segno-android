package io.github.segno_app.android

import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

import android.app.Application
import io.github.segno_app.android.session.CredentialStore
import io.github.segno_app.android.session.SessionRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class SegnoApp : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    /** The process's one network callback registration (cache, playback, reachability, plays, recovery); never closed. */
    lateinit var network: io.github.segno_app.android.net.NetworkMonitor
        private set
    /** Emits whenever a default network becomes available or validated; screens showing an error use it to reload (PF-2 item 7). */
    val networkRecovered: kotlinx.coroutines.flow.SharedFlow<Unit> get() = network.recovered
    /** FX-5 item 1: the one accent source every surface reads (prepare, then commit; see AccentResolver). */
    val accents = io.github.segno_app.core.accent.AccentResolver(scope)
    /** NPS-3: which track's waveform intro already ran; survives Now Playing being closed and reopened. */
    val waveformIntro = io.github.segno_app.core.waveform.WaveformIntro()
    lateinit var sessions: SessionRepository
    /** The change-feed sync of the verified session (pull-to-refresh and own writes call [LibrarySyncHost.trigger]). */
    lateinit var librarySync: io.github.segno_app.android.session.LibrarySyncHost
        private set
    lateinit var settings: io.github.segno_app.android.settings.SettingsStore
        private set
    /** Resolved servers of past sign-ins, for the sign-in dropdown (§12.1). */
    lateinit var recentServers: io.github.segno_app.android.session.RecentServers
        private set
    /** Plain-http servers the user agreed to sign in to without encryption; forgotten only with their recent entry. */
    lateinit var plainHttpConsent: io.github.segno_app.android.session.PlainHttpConsent
        private set
    /** BAT-2c: the one gate for background server requests (offline: none; server not answering: shared backoff). */
    lateinit var serverGate: io.github.segno_app.core.connectivity.ServerGate
        private set
    /** OF-1b: the one connectivity state (OF-1 §4) and the only reachability probe; OF-1c reads [Reachability.state]. */
    lateinit var reachability: io.github.segno_app.core.connectivity.Reachability
        private set
    /** ADR-015 §9: a car host's library requests keep this true for five minutes (AutoLibraryCallback). */
    val carBrowsing by lazy { io.github.segno_app.core.connectivity.CarBrowsing(scope, { android.os.SystemClock.elapsedRealtime() }) }
    /** ADR-015 §8: the plays outbox (`POST /plays`). */
    lateinit var plays: io.github.segno_app.android.plays.PlaysHost
        private set
    /** §10.1: the last `GET /autodj/stations` answer, read when the Stations sheet opens (names for the pill and the tag). */
    val stations = io.github.segno_app.core.sync.StationList()
    /** The last wake read of the queues (for the Queues list and the car's Queues tab). */
    val queueList = io.github.segno_app.core.queues.QueueList()
    /** The playback service's queue link while a session plays (rule 13: plays carry its queue id). */
    @Volatile var queueSync: io.github.segno_app.core.sync.QueueSync? = null
    /**
     * The app switches Tailscale, if the user allows it in Settings. One per process, so "the app turned it on" outlives
     * a service restart. The probe is `GET /health` (no token in it: without the tunnel the network may be a stranger's,
     * and the address plain http); the VPN check is the default network's transport.
     */
    val tailscale by lazy {
        io.github.segno_app.core.sync.TailscaleSwitch(
            vpnActive = { defaultCaps()?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true },
            allowed = { settings.maySwitchTailscale() },
            probe = { sessions.connected?.segno?.let { it.health(); true } },
            send = ::sendTailscale,
            validated = { defaultCaps()?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true },
            networkType = { defaultCaps().let { caps -> when {
                caps == null -> "none"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                else -> "other"
            } } },
            // Each connect or disconnect the app sends, with its reason (preview builds; a no-op in release).
            log = { io.github.segno_app.android.diag.BatteryLog.reach(it) },
            // No default network at all (airplane mode, a dead zone): no connect command (checked without a VPN).
            hasNetwork = { defaultCaps() != null })
    }
    private fun defaultCaps() = getSystemService(android.net.ConnectivityManager::class.java).let { it.getNetworkCapabilities(it.activeNetwork) }
    /**
     * Tailscale for Android's automation broadcast (tailscale-android `IPNReceiver`, actions `com.tailscale.ipn.CONNECT_VPN`
     * and `DISCONNECT_VPN`, explicit component). False when Tailscale is not installed: then nothing happens.
     */
    private fun sendTailscale(connect: Boolean): Boolean {
        val intent = tailscaleIntent(connect)
        if (packageManager.queryBroadcastReceivers(intent, 0).isEmpty()) return false
        sendBroadcast(intent)
        return true
    }
    private fun tailscaleIntent(connect: Boolean) =
        android.content.Intent(if (connect) "$TAILSCALE.CONNECT_VPN" else "$TAILSCALE.DISCONNECT_VPN")
            .setClassName(TAILSCALE, "$TAILSCALE.IPNReceiver").addFlags(android.content.Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
    /** Settings shows its Tailscale switch only then. */
    fun tailscaleInstalled(): Boolean = packageManager.queryBroadcastReceivers(tailscaleIntent(true), 0).isNotEmpty()
    lateinit var cacheSettings: io.github.segno_app.android.cache.CacheSettings
        private set
    /** Segno Connect: the live view, its link and commands (API §7.9). */
    val connect by lazy { io.github.segno_app.android.connect.ConnectHost(this, scope) }
    /** Segno Connect §2.10: the newest album ratings Segno pushed (album id → rating); the player's metadata reads them. */
    val liveRatings = java.util.concurrent.ConcurrentHashMap<String, Int>()
    /** Bumped on each rating change applied here, so screens read the index again. */
    val ratingsRevision = kotlinx.coroutines.flow.MutableStateFlow(0)

    /** §2.10 `userdata.updated` of another device: the album rating into the index at once, the rest via the feed. */
    fun applyUserdata(u: io.github.segno_app.core.connect.UserdataUpdate) {
        // This phone's own rating is in the index already; a play count after its own live play is not.
        if (u.playCount == null && u.by?.deviceId != null && u.by?.deviceId == connect.deviceId) return
        if (u.kind == "album" && u.rating != null) liveRatings[u.id] = u.rating!!
        val session = sessions.connected
        // §2.10/§2.13: ratings and, after a live play, play count and time go into the index at once.
        if (session != null) scope.launch {
            runCatching { indexWrites(session).applyUserdata(u.kind, u.id, u.rating, u.starredAt, u.playCount, u.lastPlayedAt, u.lastStartedAt) }
            ratingsRevision.value++
        } else ratingsRevision.value++
        librarySync.trigger()
    }
    /** BP-CONN-28 `resume.updated` / `resume.deleted`: the album's point into the index at once (Continue, Recently Played). */
    fun applyResume(event: io.github.segno_app.core.connect.ConnectEvent.ResumeChanged) {
        val session = sessions.connected ?: return
        scope.launch {
            runCatching {
                val writes = indexWrites(session)
                event.point?.let { writes.applyResume(it) } ?: writes.deleteResume("album", event.albumId)
            }
        }
    }

    /** PF-9b: the last committed playback colour, restored into [accents] at start so a cold start opens in it. */
    lateinit var playbackAccent: io.github.segno_app.android.artwork.PlaybackAccentStore
        private set
    /**
     * The current account's music cache. Only handed out while it belongs to the session's
     * account and is not retired. The object itself outlives a sign-out ([keptCache]) so the same account signing in
     * again reuses it; between a sign-out and the next account's cache it is hidden, so nobody writes a dropped
     * (retired, or about to be) cache or reads another account's copies.
     */
    val trackCache: io.github.segno_app.core.cache.TrackCache?
        get() = keptCache?.takeIf { ::sessions.isInitialized && !it.retired && it.directory.name == accountKeyOf(sessions.state.value) }
    @Volatile private var keptCache: io.github.segno_app.core.cache.TrackCache? = null
    /** The one music cache's adds, housekeeping and background downloads (CA-2), per signed-in session. */
    val offlineLibrary = kotlinx.coroutines.flow.MutableStateFlow<io.github.segno_app.android.cache.OfflineLibrary?>(null)
    /** Device tests: a fake free-space source, set before sign-in. */
    @Volatile internal var freeSpaceOverride: io.github.segno_app.core.cache.FreeSpace? = null
    /** CA-3 §7.1: the player is playing or buffering (published by the playback service; a paused service is idle). */
    val playbackActive = kotlinx.coroutines.flow.MutableStateFlow(false)
    /** BAT-2: screen state and "screen off and playing", the one place the background traffic asks. */
    lateinit var quietPlayback: io.github.segno_app.android.playback.QuietPlayback
        private set
    /** ART-1: covers that failed are tried again once ONLINE returns with the screen on (CoverImage). */
    @Volatile var coverRetries: io.github.segno_app.core.connectivity.CoverRetries? = null
        private set
    /** Activities on screen now; the process lifecycle ([transferGate]) learns of the last one's stop 0.7 s later. */
    val startedActivities = kotlinx.coroutines.flow.MutableStateFlow(0)
    /**
     * DL-1: downloads transfer while the app is visible or the user-initiated transfer job runs; once the system stops
     * the job they wait for it to run again, even while the app is visible (JobService contract).
     */
    val transferGate = io.github.segno_app.android.cache.TransferGate(scope, io.github.segno_app.android.cache.DownloadJobService.running)
    /** CA-3 §7.1: the app is active, so the cache maintenance ticker runs: on screen, playing or buffering, or the download job runs. */
    private val cacheActive: kotlinx.coroutines.flow.StateFlow<Boolean> by lazy {
        combine(transferGate.visible, playbackActive, io.github.segno_app.android.cache.DownloadJobService.running) { shown, playing, job -> shown || playing || job }
            .stateIn(scope, kotlinx.coroutines.flow.SharingStarted.Eagerly, false)
    }
    /** OF-1a: the signed-in account's `library.db` (one per server + user; opened lazily off the main thread). */
    @Volatile var library: io.github.segno_app.core.library.LibraryStore? = null
        private set
    /**
     * Counts the passes over the phone's content (the offline views and the car's phone lists read again): after
     * the music cache or the library index changed, at most one per [PHONE_GAP_MS] (tests: the views follow a track that
     * lands or a sync).
     */
    val phoneRuns = kotlinx.coroutines.flow.MutableStateFlow(0)

    /**
     * The `library.db` store of the account [key]: the same instance while the account stays, a new one (the old one
     * closed) when it changes. Cheap and safe on the main thread (no disk access until first use). Its file lives apart
     * from the music files (`no_backup/library/<key>/`). DB-1: it also holds the music cache's index; a damaged database
     * that has to be recreated reads as "no index", and the cache then adopts its audio files instead of deleting them.
     */
    @Synchronized fun libraryStore(key: String): io.github.segno_app.core.library.LibraryStore {
        library?.takeIf { it.file.parentFile?.name == key && !it.isClosed }?.let { return it }
        // Closing may checkpoint the WAL: not on the caller's (main) thread.
        library?.let { old -> scope.launch(Dispatchers.IO) { old.close() } }
        return newLibraryStore(key).also { library = it }
    }

    /**
     * ADR-015 §1: the media seam of [session]: requests only while it is the connected one, the index's
     * `contentHash`, and a Segno `401` to [SessionRepository.segnoUnauthorized].
     */
    fun sessionMedia(session: io.github.segno_app.android.session.Session): io.github.segno_app.core.segno.MediaRequests =
        io.github.segno_app.android.session.SessionMedia(session,
            current = { sessions.connected?.token == session.token },
            indexHash = { id -> libraryStore(session.accountKey).use(null) { it.index().songContentHash(id) } },
            onUnauthorized = { token -> scope.launch { sessions.segnoUnauthorized(token) } },
            onIndexStale = { librarySync.trigger() })

    /**
     * ADR-015 §4, ADR-014 S5: which of [ids] the account [key]'s complete index has (the local queue filter);
     * null while it is not complete (nothing is filtered). IO.
     */
    suspend fun presentSongs(key: String, ids: Collection<String>): Set<String>? =
        io.github.segno_app.core.segno.IndexReader(libraryStore(key)).presentSongs(ids)

    /**
     * ADR-014 §6: [session]'s writes to Segno laid into its index; a success asks the library sync for a run.
     * The device id is the one `GET /me` named for the token; without one no
     * write counts as the app's own (a conflict is shown instead of a silent success).
     */
    fun indexWrites(session: io.github.segno_app.android.session.Session): io.github.segno_app.core.segno.IndexWrites =
        io.github.segno_app.core.segno.IndexWrites(session.segno, libraryStore(session.accountKey), session.deviceId.orEmpty()) { librarySync.trigger() }

    /**
     * Drops the library handle (closed off the main thread); the next [libraryStore] opens the account's own.
     * Never the store of the account signed in by now ([current]): a swap publishes SignedOut and the next
     * account back to back, and that one's store may already be open when the SignedOut pass gets here.
     */
    @Synchronized private fun closeLibrary(current: String?) {
        library?.takeIf { closesOnSignOut(it.file.parentFile?.name, current) }?.let { old -> library = null; scope.launch(Dispatchers.IO) { old.close() } }
    }

    /** OF-1e: the phone keeps one account's offline storage; a verified sign-in as another account deletes the rest. */
    val accountStorage: io.github.segno_app.core.cache.AccountStorage by lazy {
        // dataDir + no_backup is noBackupFilesDir without its main-thread exists() check (StrictMode).
        io.github.segno_app.core.cache.AccountStorage(java.io.File(applicationInfo.dataDir, "no_backup"), java.io.File(applicationInfo.dataDir, "cache"),
            log = { android.util.Log.w("SegnoAccount", it) })
    }

    /**
     * OF-1e: what objects of this process hold for other accounts (run on IO by [accountStorage], before files go). The
     * old account's playback stopped with its sign-out; its cache is retired (so no late writer recreates its folder)
     * and its library handle closed. Unsent plays stay: they carry their account and go only with that account's session.
     */
    /** The account the session collector last saw (null once signed out); read by [keepOnlyAccountOf]. */
    @Volatile private var shownAccount: String? = null

    private val keepOnlyInProcess = io.github.segno_app.core.cache.AccountStorage.InProcess { key ->
        keptCache?.takeIf { it.directory.name != key }?.let { keptCache = null; it.retire() }
        closeLibraryUnless(key)
        connect.forgetOthers(key)
        if (playbackAccent.read()?.accountKey?.let { it != key } == true) {
            // AccentResolver is main-thread state.
            kotlinx.coroutines.withContext(Dispatchers.Main.immediate) { accents.forgetPlayback() }
            playbackAccent.clear()
        }
    }

    /** A verified sign-in (before it is published): the same account keeps everything, another one deletes the rest. */
    private suspend fun keepOnlyAccountOf(session: io.github.segno_app.android.session.Session) {
        // Another account than the one the session collector last saw: its queue list and live view go before the new
        // session is published (the collector may never see the SignedOut in between, StateFlow conflates it).
        if (shownAccount.let { it != null && it != session.accountKey })
            kotlinx.coroutines.withContext(Dispatchers.Main.immediate) { queueList.clear(); connect.forget(); liveRatings.clear() }
        keepOnlyOtherAccountsGone(session)
    }

    private suspend fun keepOnlyOtherAccountsGone(session: io.github.segno_app.android.session.Session) = kotlinx.coroutines.withContext(Dispatchers.IO) {
        // The account is (server.id, user.id) (§3.6); the same key names its folders and its plays.
        accountStorage.signedIn(session.accountKey, keepOnlyInProcess)
    }

    @Synchronized private fun closeLibraryUnless(key: String) {
        library?.takeIf { it.file.parentFile?.name != key }?.let { old -> library = null; old.close() }
    }

    /** A store on the account [key]'s file that [libraryStore] does not know (device tests use their own and close it themselves). */
    fun newLibraryStore(key: String): io.github.segno_app.core.library.LibraryStore {
        // dataDir + no_backup is noBackupFilesDir without its main-thread exists() check (StrictMode, FX-3 B17).
        val file = java.io.File(applicationInfo.dataDir, "no_backup/library/$key/library.db")
        return io.github.segno_app.core.library.LibraryStore(file, build = { path ->
            io.github.segno_app.store.LibraryDatabase.open(androidx.room.Room.databaseBuilder<io.github.segno_app.store.LibraryDatabase>(this, path),
                androidx.sqlite.driver.AndroidSQLiteDriver(), Dispatchers.IO)
        }, log = { android.util.Log.w("SegnoLibrary", it) },
            // DB-1: the open runs quick_check only after a reboot (or once the store saw damage); read on IO at the first open.
            bootCount = { android.provider.Settings.Global.getInt(contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1).takeIf { it >= 0 } })
    }

    private var offlineJob: kotlinx.coroutines.Job? = null
    private var offlineToken: java.util.UUID? = null
    override fun onCreate() {
        super.onCreate()
        // DB-4: first, so the kept playback colour is read on IO while the rest starts; the shell's first frame finds it in memory.
        playbackAccent = io.github.segno_app.android.artwork.PlaybackAccentStore(this, scope).also { it.preload() }
        io.github.segno_app.android.session.DeviceClientName.init(this)
        io.github.segno_app.android.diag.BatteryLog.start(this) // BAT-1a: debug and preview builds only (no-op in release)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            // Back within the 0.7 s after a quit the process lifecycle says nothing.
            override fun onActivityStarted(activity: android.app.Activity) { startedActivities.value++; if (!transferGate.visible.value) transferGate.cameToFront() }
            override fun onActivityStopped(activity: android.app.Activity) { startedActivities.value-- }
            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {}
            override fun onActivityResumed(activity: android.app.Activity) {}
            override fun onActivityPaused(activity: android.app.Activity) {}
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: android.app.Activity) {}
        })
        androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.addObserver(androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                // BAT-1: an idle library has no timer; coming to the front is one of its wake-ups (housekeeping, expiry).
                androidx.lifecycle.Lifecycle.Event.ON_START -> { transferGate.cameToFront(); offlineLibrary.value?.poke() }
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> transferGate.setVisible(false)
                else -> Unit
            }
        })
        if (BuildConfig.DEBUG) android.os.StrictMode.setThreadPolicy(
            android.os.StrictMode.ThreadPolicy.Builder().detectDiskReads().detectDiskWrites().detectNetwork()
                .penaltyListener(mainExecutor) { violation ->
                    // Stack only: no request URLs, credentials or library data.
                    android.util.Log.w("SegnoMainThread", violation.javaClass.simpleName + "\n" +
                        violation.stackTrace.joinToString("\n"))
                }.build())
        var gate: io.github.segno_app.core.connectivity.ServerGate? = null
        var reach: io.github.segno_app.core.connectivity.Reachability? = null
        network = io.github.segno_app.android.net.NetworkMonitor(this, onServerNetworkChanged = { reach?.networkChanged(); gate?.reset() },
            // On the way to Wi-Fi a tunnel the app started goes off.
            onWifiBecameDefault = { tailscale.wifiBecameDefault() })
        scope.launch { networkRecovered.collect { accents.retryFailed() } }
        // Kept with the signed-in account (server + user): another account never restores it.
        accents.onPlaybackCommitted = { memory -> accountKeyOf(sessions.state.value)?.let { playbackAccent.write(it, memory) } }
        settings = io.github.segno_app.android.settings.SettingsStore(this, scope)
        cacheSettings = io.github.segno_app.android.cache.CacheSettings(this)
        // The Music storage values are read once on IO; the screens then read them from memory.
        scope.launch(Dispatchers.IO) { cacheSettings.policy; cacheSettings.customChosen; cacheSettings.loadTracksAhead() }
        val credentials = CredentialStore(this)
        plainHttpConsent = io.github.segno_app.android.session.PlainHttpConsent(this, scope)
        // × forgets the server and its plain-http agreement.
        recentServers = io.github.segno_app.android.session.RecentServers(this, scope) { url -> plainHttpConsent.forget(url) }
        sessions = SessionRepository(credentials, io.github.segno_app.android.session.DeviceIdentity(this),
            recentServers::add, plainHttpConsent, onVerifiedSignIn = ::keepOnlyAccountOf,
            // Only while the server answers; bounded (PlaysHost.SIGN_OUT_FLUSH_MS), the plays stay on failure.
            beforeSignOut = { if (reachability.state.value.reachable) plays.flushForSignOut() })
        // ADR-014 §2: the library index follows Segno's change feed while the session is verified; screens read it from 2b.
        librarySync = io.github.segno_app.android.session.LibrarySyncHost(sessions.state, scope, transferGate.visible,
            onUnauthorized = sessions::segnoUnauthorized, reverify = sessions::reverify) { session ->
            io.github.segno_app.core.segno.LibrarySync(session.segno, libraryStore(session.accountKey), session.server?.limits?.pageSize ?: 500)
        }.also { it.start() }
        scope.launch { networkRecovered.collect { librarySync.trigger() } }
        // An accent read before the index had it (the first snapshot) is read again after each caught-up sync.
        scope.launch { librarySync.completed.collect { accents.indexChanged() } }
        quietPlayback = io.github.segno_app.android.playback.QuietPlayback(this, scope, playbackActive)
        // BAT-3: screen off and playing (BAT-6: or nothing playing): close idle server connections shortly after each request burst.
        val idleConnections = io.github.segno_app.android.net.IdleConnectionCloser(scope, quietPlayback.closesIdleConnections,
            { io.github.segno_app.android.net.HttpClientFactory.client.connectionPool.evictAll() })
        io.github.segno_app.android.net.ConnectionActivity.onActivity = idleConnections::activity
        reachability = io.github.segno_app.core.connectivity.Reachability(scope, { android.os.SystemClock.elapsedRealtime() }, probe = {
            // ADR-015 §9: Segno's `GET /health`; only its decoded answer counts (a captive portal's 200 does not).
            sessions.connected?.segno?.reachable()
        }, quiet = quietPlayback.quiet, initial = network.network.value,
            // OF-1b r1 (battery): the back schedule runs only while the app is visible, playing or a car is browsing
            // (ADR-015 §9: a dead zone then turns the link UNREACHABLE and the car shows the phone's music).
            attended = io.github.segno_app.core.connectivity.Attendance.flow(scope, transferGate.visible, playbackActive,
                carBrowsing.browsing),
            // OF-2: debug and "-pre" builds log each failure (counted or why not); release passes nothing.
            log = if (io.github.segno_app.android.diag.BatteryLog.ENABLED) { line ->
                io.github.segno_app.android.diag.BatteryLog.reach("$line restrictBackground=${network.restrictBackground}")
            } else null,
            // OF-2: a return to the front gets its grace also while playing (attended stays true then).
            visible = transferGate.visible,
        ).also { reach = it }
        scope.launch { network.network.collect(reachability::network) }
        scope.launch { network.blocked.collect(reachability::blocked) }
        coverRetries = io.github.segno_app.core.connectivity.CoverRetries(scope, reachability.state.map { it.reachable }, quietPlayback.screenOn)
        // The gate reads the network from the shared state (one reading for both).
        serverGate = io.github.segno_app.core.connectivity.ServerGate(reachability.online, { android.os.SystemClock.elapsedRealtime() }) { kind ->
            io.github.segno_app.android.diag.BatteryLog.count(when (kind) {
                io.github.segno_app.core.connectivity.ServerGate.Kind.PLAYS -> io.github.segno_app.android.diag.BatteryIds.SKIPPED_PLAYS
                io.github.segno_app.core.connectivity.ServerGate.Kind.PING -> io.github.segno_app.android.diag.BatteryIds.SKIPPED_PING
            })
        }.also { gate = it }
        reachability.gate = serverGate
        io.github.segno_app.android.net.ServerContact.connect(reachability) { serverGate.reset() }
        plays = io.github.segno_app.android.plays.PlaysHost(this, scope, sessions.state, sessions::segnoUnauthorized,
            { librarySync.trigger() }, network.available, quietPlayback, serverGate)
        connect.start()
        // Segno device kinds: `kind=car` while Android Auto runs; the change goes out at once with a GET /live.
        io.github.segno_app.android.session.CarConnectionWatch(this, scope) { connect.refresh() }.start()
        scope.launch {
            var signedIn = false
            var lastAccount: String? = null
            sessions.state.collect { state ->
                // PF-9b: signing out, or signing in as another user or server, forgets the kept playback colour.
                val account = accountKeyOf(state)
                // AV-5: also the in-memory playback subject (else the next sign-in derives and stores the old one again).
                // A swap through Connecting reaches SignedOut with signedIn already false; lastAccount still names it.
                if (state is io.github.segno_app.android.session.SessionState.SignedOut && (signedIn || lastAccount != null)) { accents.forgetPlayback(); playbackAccent.clear() }
                // AA-3: the signed-out account's local queue copy goes too (also when the playback service never saw it, e.g. a cold NeedsLogin).
                if (state is io.github.segno_app.android.session.SessionState.SignedOut) { queueList.clear(); connect.forget(); liveRatings.clear() }
                if (state is io.github.segno_app.android.session.SessionState.SignedOut) lastAccount?.let { key ->
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { io.github.segno_app.android.playback.OwnQueueFiles.forget(this@SegnoApp, key) }
                }
                if (account != null && lastAccount != null && account != lastAccount) { accents.forgetPlayback(); playbackAccent.clear(); liveRatings.clear() }
                // OF-1b: signed out, or another user or server: the old server's answers say nothing about the next one.
                if (io.github.segno_app.android.net.AccountSwitch.leftAccount(lastAccount, account, state is io.github.segno_app.android.session.SessionState.SignedOut))
                    io.github.segno_app.android.net.AccountSwitch.forgetServer(reachability, serverGate)
                if (account != null) lastAccount = account else if (state is io.github.segno_app.android.session.SessionState.SignedOut) lastAccount = null
                shownAccount = lastAccount
                signedIn = state is io.github.segno_app.android.session.SessionState.Connected || state is io.github.segno_app.android.session.SessionState.NeedsLogin
                val session = (state as? io.github.segno_app.android.session.SessionState.Connected)?.session
                if (session?.token != offlineToken) {
                    offlineJob?.cancel()
                    offlineJob?.join()
                    offlineJob = null
                    offlineToken = null
                    // Signed out: nothing of the old library stays published (the job and the notification follow it).
                    if (session == null) {
                        offlineLibrary.value?.let { it.shutdown(); offlineLibrary.value = null }
                        // Explicitly, not by watching the state: a job waiting for Wi-Fi must not outlive the session.
                        io.github.segno_app.android.cache.DownloadJobs.cancelIfIdle(this@SegnoApp)
                    }
                }
                // The signed-out account's library handle closes once its offline library stopped (OF-1e's account
                // pass did it at the next sign-in): a later account never finds the old store in [library] while it closes.
                if (state is io.github.segno_app.android.session.SessionState.SignedOut) closeLibrary(accountKeyOf(sessions.state.value))
                if (session != null) kotlinx.coroutines.withContext(Dispatchers.IO) {
                    val key = session.accountKey
                    // CA-6: read once.
                    // A cache without an index (DB-1) is kept for the same key.
                    val cache = keptCache?.takeIf { it.reusableFor(key) } ?: run {
                        // The other account's cache is retired before it goes, so a late writer of
                        // it (read-ahead, kept download, cover, waveform) never asks for its library.db again.
                        // Dropped first, retired second: [trackCache] never hands it out once the retire begins.
                        val dropped = keptCache
                        keptCache = null
                        dropped?.retire()
                        offlineLibrary.value = null
                        val directory = java.io.File(noBackupFilesDir, "music/$key")
                        // CA-3: the music storage settings are read off the main thread once, then from memory.
                        cacheSettings.policy.value
                        // DB-1: the index lives in the account's library.db (asked for at each write: a closed store reopens).
                        // Never once the cache is retired (another account connected): that would reopen the old
                        // file and close the current account's store.
                        var owner: io.github.segno_app.core.cache.TrackCache? = null
                        io.github.segno_app.core.cache.TrackCache(directory,
                            io.github.segno_app.core.cache.CacheIndexDb({ android.util.Log.w("SegnoCache", it) }, retired = { owner?.retired == true }) { libraryStore(key) },
                            freeSpaceOverride ?: io.github.segno_app.android.cache.AndroidFreeSpace(this@SegnoApp, directory),
                            policy = { cacheSettings.policy.value }, log = { android.util.Log.w("SegnoCache", it) },
                        ).also { owner = it; keptCache = it }
                    }
                    if (offlineToken != session.token) {
                        val job = kotlinx.coroutines.SupervisorJob(scope.coroutineContext[kotlinx.coroutines.Job])
                        offlineJob = job
                        offlineToken = session.token
                        fun current() = sessions.connected
                            ?.takeIf { it.token == session.token } ?: throw java.io.IOException("No active session")
                        offlineLibrary.value = io.github.segno_app.android.cache.OfflineLibrary(
                            CoroutineScope(scope.coroutineContext + job), cache, network.state,
                            // Cache downloads are Segno's `/download`: always the whole file, never an offset.
                            media = sessionMedia(session),
                            reachability = reachability, transfersAllowed = transferGate.allowed,
                            onUserWork = transferGate::userAskedForWork, active = cacheActive, savePolicy = { policy, custom -> cacheSettings.setPolicy(policy, custom) },
                            visible = transferGate.visible, screenOn = quietPlayback.screenOn,
                            coverSource = io.github.segno_app.android.artwork.KeptCoverSource(this@SegnoApp, ::current), networkSwitches = network.switches,
                            // The pictures of the playlists shown offline (kept or not), like played albums.
                            playlistCovers = {
                                val catalogue = io.github.segno_app.core.library.OfflineCatalogue(libraryStore(key))
                                val onPhone = cache.records().mapTo(HashSet()) { it.songId }
                                io.github.segno_app.android.cache.PlaylistCovers(
                                    catalogue.playlists(onPhone, settings.completeAlbumsOnly.value).first.mapNotNullTo(HashSet()) { it.coverArt },
                                    catalogue.playlistCoverIds())
                            },
                            indexSynced = librarySync.completed,
                            // ADR-015 §4: the cache follows the index (class names and counts only in the log).
                            reconcile = io.github.segno_app.core.cache.CacheReconcile(libraryStore(key), cache) { android.util.Log.i("SegnoCache", it) }
                                .let { reconcile -> suspend { reconcile.run(); Unit } },
                            // §6.6: kept songs' waveforms with their download; a 401 signs the session out as usual.
                            keptWaveforms = { ids ->
                                val now = current()
                                // Counted like the playing window's batch (BAT-2).
                                if (now.knownFeatures == null) emptyMap() else try {
                                    io.github.segno_app.android.diag.BatteryLog.count(io.github.segno_app.android.diag.BatteryIds.WAVEFORM_FETCHES)
                                    now.segno.waveforms(ids).items
                                }
                                catch (e: io.github.segno_app.core.segno.SegnoError.Problem) { if (e.status == 401) sessions.segnoUnauthorized(now.token); throw e }
                            })
                        watchPhone(CoroutineScope(scope.coroutineContext + job), offlineLibrary.value!!, libraryStore(key))
                    }
                }
                io.github.segno_app.android.playback.PlaybackDependencies.media = session?.let(::sessionMedia) ?: io.github.segno_app.android.session.NoMedia
            }
        }
        // DL-1: one notification for the background downloads, and the transfer job whenever work appears.
        scope.launch {
            val schedule = io.github.segno_app.android.cache.DownloadSchedule(
                ensureJob = { anyNetwork -> io.github.segno_app.android.cache.DownloadJobs.ensure(this@SegnoApp, anyNetwork) },
                cancelJobIfIdle = { io.github.segno_app.android.cache.DownloadJobs.cancelIfIdle(this@SegnoApp) })
            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
            offlineLibrary.flatMapLatest { it?.downloads?.map { state -> true to state } ?: kotlinx.coroutines.flow.flowOf(false to io.github.segno_app.core.cache.DownloadState()) }
                .combine(io.github.segno_app.android.cache.DownloadJobService.running) { (hasLibrary, state), running -> Triple(hasLibrary, state, running) }
                .collect { (hasLibrary, state, running) ->
                    io.github.segno_app.android.cache.DownloadNotifications.update(this@SegnoApp, state, running)
                    schedule.onState(state.active || state.coversDue, hasLibrary, anyNetwork = state.queue != null)  // ART-1b: kept covers too
                }
        }
        scope.launch {
            io.github.segno_app.android.artwork.ArtworkContentProvider.initialize(this@SegnoApp)
            // Before the session: the shell's first frame reads the restored colour.
            // Only the stored account's colour; another account's (or one with no stored sign-in) is dropped.
            // OF-1e: finish an account wipe a crash or kill interrupted, before any account data is read or written.
            accountStorage.resume(sessions.storedAccountKey(), keepOnlyInProcess)
            playbackAccent.readFor(sessions.storedAccountKey())?.let(accents::restore)
            sessions.restore()
            // AV-5: a restored colour whose session did not come back must not leak into the next sign-in.
            if (sessions.state.value is io.github.segno_app.android.session.SessionState.SignedOut) { accents.forgetPlayback(); playbackAccent.clear() }
        }
    }

    /**
     * ADR-014 §5: the phone's content is the index plus the music cache, so it changes when either does: the
     * offline library's publishes (downloads, adds, deletes) and every index or cache write. Bursts (a snapshot's pages, a
     * download batch) collapse into one pass per [PHONE_GAP_MS]; nothing is fetched (the catalogue collector is gone).
     */
    private fun watchPhone(scope: CoroutineScope, library: io.github.segno_app.android.cache.OfflineLibrary,
                           store: io.github.segno_app.core.library.LibraryStore) {
        scope.launch(Dispatchers.IO) {
            combine(library.revision, store.observe(*PHONE_TABLES) { }) { _, _ -> }
                .conflate()
                .collect {
                    phoneRuns.value++
                    kotlinx.coroutines.delay(PHONE_GAP_MS)
                }
        }
    }

    /** The hashed server + user key of a signed-in (or needs-login) state, else null. */
    private fun accountKeyOf(state: io.github.segno_app.android.session.SessionState): String? {
        val session = when (state) {
            is io.github.segno_app.android.session.SessionState.Connected -> state.session
            is io.github.segno_app.android.session.SessionState.NeedsLogin -> state.session
            else -> return null
        }
        return session.accountKey
    }

    private companion object {
        const val PHONE_GAP_MS = 5_000L
        /** Tailscale for Android's package (its `namespace`, no separate `applicationId`). */
        const val TAILSCALE = "com.tailscale.ipn"
        /** What the offline views and the car's phone lists read (ADR-014 §5). */
        val PHONE_TABLES = arrayOf("idx_albums", "idx_songs", "idx_artists", "idx_album_artists", "idx_song_artists",
            "idx_playlists", "idx_playlist_songs", "idx_sync_state", "cache_tracks", "cache_sets")
    }
}

/** The library handle on [storeKey] closes at sign-out unless it is the store of the account signed in now ([current]). */
internal fun closesOnSignOut(storeKey: String?, current: String?): Boolean = current == null || storeKey != current

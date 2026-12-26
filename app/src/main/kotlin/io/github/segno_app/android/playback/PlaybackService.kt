package io.github.segno_app.android.playback

import android.content.Intent
import android.app.PendingIntent
import io.github.segno_app.android.MainActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import io.github.segno_app.core.playback.*
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.distinctUntilChanged

/** App/session composition seam; the library/session owner installs these when authenticated. */
object PlaybackDependencies {
    /** ADR-015 §1: the current session's media requests (`SegnoApp` sets it at each session change). */
    var media: io.github.segno_app.core.segno.MediaRequests = io.github.segno_app.android.session.NoMedia
    /**
     * The seam the service's engine and read-ahead use. It reads [media] at each call (a later sign-in applies) and
     * forwards every member (a wrapper that dropped one once cost the shipping engine its offsets).
     */
    val engineMedia: io.github.segno_app.core.segno.MediaRequests = object : io.github.segno_app.core.segno.MediaRequests {
        override fun stream(source: io.github.segno_app.core.playback.TrackSource.Remote) = media.stream(source)
        override fun download(songId: String, format: StreamFormat) = media.download(songId, format)
        override fun features() = media.features()
        override fun contentHash(songId: String) = media.contentHash(songId)
        override fun unauthorized() = media.unauthorized()
    }
    /** The engine exactly as [PlaybackService] builds it (Mp2bOffsetResumeDeviceTest drives this one). */
    @UnstableApi
    fun newEngine(context: android.content.Context) = ExoAudioEngine(context, engineMedia)
    val resolveEntry: (MediaItem) -> QueueEntry = { item ->
        require(item.mediaId.startsWith("song/"))
        QueueEntry(item.mediaId.removePrefix("song/"),
            id = item.mediaMetadata.extras?.getString("queueEntryId")?.let { runCatching { java.util.UUID.fromString(it) }.getOrNull() } ?: java.util.UUID.randomUUID(),
            albumRating = item.mediaMetadata.extras?.takeIf { it.containsKey("albumRating") }?.getInt("albumRating"),
            formatName = item.mediaMetadata.extras?.getString("formatName"),
            bitRate = item.mediaMetadata.extras?.takeIf { it.containsKey("bitRate") }?.getInt("bitRate"),
            bitDepth = item.mediaMetadata.extras?.takeIf { it.containsKey("bitDepth") }?.getInt("bitDepth"),
            sampleRate = item.mediaMetadata.extras?.takeIf { it.containsKey("sampleRate") }?.getInt("sampleRate"), title = item.mediaMetadata.title?.toString().orEmpty(),
            artist = item.mediaMetadata.artist?.toString().orEmpty(), album = item.mediaMetadata.albumTitle?.toString().orEmpty(),
            durationMs = item.mediaMetadata.durationMs ?: 0,
            year = item.mediaMetadata.releaseYear, albumArtist = item.mediaMetadata.albumArtist?.toString(),
            albumId = item.mediaMetadata.extras?.getString("albumId"),
            replayGain = item.mediaMetadata.extras?.readReplayGain(),
            trackNumber = item.mediaMetadata.trackNumber, discNumber = item.mediaMetadata.discNumber,
            discSubtitle = item.mediaMetadata.extras?.getString("discSubtitle"),
            coverArtId = item.mediaMetadata.extras?.getString("coverArtId"),
            albumContinuationId = item.mediaMetadata.extras?.getString("albumContinuationId"),
            startToken = item.mediaMetadata.extras?.takeIf { it.containsKey(AutoLibraryCallback.START_TOKEN) }?.getLong(AutoLibraryCallback.START_TOKEN))
    }
}

@UnstableApi
class PlaybackService : MediaLibraryService() {
    private var session: MediaLibrarySession? = null
    // Safety net only: workers handle their own errors. Class name only; messages may contain URLs.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, error ->
        android.util.Log.e("SegnoPlayback", "Playback service task failed: ${error.javaClass.simpleName}")
    })
    private var guard: AudioSessionGuard? = null
    /** The session's queue sync (local copy, station, Segno link); [syncs] lets the car buttons follow its station. */
    private val syncs = kotlinx.coroutines.flow.MutableStateFlow<io.github.segno_app.core.sync.QueueSync?>(null)
    private var sync: io.github.segno_app.core.sync.QueueSync?
        get() = syncs.value
        set(value) { syncs.value = value; app.queueSync = value }
    private val app get() = application as io.github.segno_app.android.SegnoApp
    /** [ended]: the session that ended (sign-out, a swap); the lease it held is released (Connect §2.4: release only at the end, on quit and on sign-out). */
    private fun closeSync(ended: io.github.segno_app.android.session.Session? = null) {
        // Through the ended session's own client (the state may already carry the next one's), and the holder
        // stops at once, so the next session starts with nothing held.
        ended?.let { e -> connect?.session?.detach(io.github.segno_app.core.connect.holderTransport { e.segno })?.let { release -> app.scope.launch { release() } } }
        // The ended session's adds are not undone in the next one.
        connect?.forgetUndos()
        sync?.close(); sync = null
    }
    /**
     * BAT-1b: an activity of the app is started, i.e. its UI can be on screen (ProcessLifecycleOwner; stops ~700 ms
     * after the last activity, also when the screen turns off). Session extras, fast position samples, the waveform
     * poll and the 1 s read-ahead poll serve that UI only; without it they stop or slow down. The app's one flag
     * ([io.github.segno_app.android.cache.TransferGate.visible], set at the same ON_START/ON_STOP).
     */
    private val uiVisible get() = app.transferGate.visible
    // The keeper's first lookup, if it could not run yet (playing, an Auto start pending), runs on the next start.
    private val lifecycleObserver = androidx.lifecycle.LifecycleEventObserver { _, event ->
        if (event == androidx.lifecycle.Lifecycle.Event.ON_START) sync?.cameToFront()
    }
    // BAT-2: the screen state has one source (QuietPlayback), shared with the plays and the session covers.
    private val screenOn get() = app.quietPlayback.screenOn.value
    // Application scope so exit I/O outlives the service; the coordinator serializes it with its own writes.
    // Returns the lease's release, if one went out.
    private fun saveOnExit(releasesLease: Boolean = true): kotlinx.coroutines.Job? {
        sync?.terminationSave()?.let { save -> app.scope.launch { withTimeoutOrNull(5_000) { save() } } }
        // Connect §2.4: the exit path releases the holder's lease (after the local copy is captured).
        return if (releasesLease) connect?.session?.takeIf { it.holding }?.let { s -> app.scope.launch { withTimeoutOrNull(5_000) { s.release() } } }
        else null
    }

    /** A transient focus loss will resume on gain ([AudioFocusPolicy]). */
    private val transientHold = kotlinx.coroutines.flow.MutableStateFlow(false)
    private var foregroundRequired: Boolean? = null
    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        io.github.segno_app.android.diag.BatteryLog.count(io.github.segno_app.android.diag.BatteryIds.NOTIFICATION_UPDATE)
        if (foregroundRequired != startInForegroundRequired) {
            foregroundRequired = startInForegroundRequired
            io.github.segno_app.android.diag.BatteryLog.event(io.github.segno_app.android.diag.BatteryIds.EV_FOREGROUND, if (startInForegroundRequired) 1 else 0)
        }
        super.onUpdateNotification(session, startInForegroundRequired)
    }

    /**
     * BAT-6d: leave the foreground as soon as deep sleep has released the player, not when Media3's uptime timeout fires.
     * Media3 1.11.1 passes this method's boolean on to `MediaNotificationManager.updateNotification`, which calls
     * `startForeground` or `notify` + `stopForeground(false)` with it; the boolean of `onUpdateNotification(session, Boolean)`
     * is not used. Play (playWhenReady) brings the foreground back through Media3's own path.
     */
    private var deepSleep: DeepSleep? = null
    override fun onUpdateNotificationAsync(session: MediaSession, startInForegroundRequired: Boolean): ListenableFuture<Void> {
        // Connect: another device's playback is only shown here: no notification, no lock-screen player.
        if (connect?.viewer() != null) {
            // §2.12: right after a finished release the foreground stays for the routed station start (ConnectHost).
            if (app.connect.endGraceLeftMs() > 0) { dropAfterEndGrace(); @Suppress("UNCHECKED_CAST") return Futures.immediateVoidFuture() as ListenableFuture<Void> }
            dropMediaNotification()
            @Suppress("UNCHECKED_CAST") return Futures.immediateVoidFuture() as ListenableFuture<Void>
        }
        val asleep = deepSleep?.asleep?.value == true
        return super.onUpdateNotificationAsync(session,
            BackgroundWorkPolicy.runsInForeground(startInForegroundRequired, asleep, session.player.playWhenReady))
    }

    /** The end-of-queue grace (§2.12): drop the notification only if this phone still just views once it is over. */
    private var endGraceDrop: kotlinx.coroutines.Job? = null
    private fun dropAfterEndGrace() {
        if (endGraceDrop?.isActive == true) return
        endGraceDrop = scope.launch {
            while (app.connect.endGraceLeftMs() > 0) kotlinx.coroutines.delay(app.connect.endGraceLeftMs())
            if (connect?.viewer() != null) dropMediaNotification()
        }
    }

    /** Out of the foreground and the media notification gone (a cancel alone cannot remove a foreground one). */
    private fun dropMediaNotification() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(android.app.NotificationManager::class.java).cancel(MEDIA_NOTIFICATION_ID)
        foregroundRequired = null
    }

    /** BAT-6d: the deep-sleep grace by wall time; a non-wakeup alarm needs no permission and fires at the next CPU wake. */
    private val wallAlarm = WallAlarm { afterMs, onFire ->
        val alarms = getSystemService(android.app.AlarmManager::class.java)
        val listener = android.app.AlarmManager.OnAlarmListener { onFire() }
        alarms.set(android.app.AlarmManager.ELAPSED_REALTIME, android.os.SystemClock.elapsedRealtime() + afterMs,
            "segno:deep-sleep", listener, android.os.Handler(android.os.Looper.getMainLooper()))
        return@WallAlarm { alarms.cancel(listener) }
    }

    override fun onCreate() {
        super.onCreate()
        // Media3's default notification with the app's status-bar glyph instead of Media3's note (spec §15).
        setMediaNotificationProvider(androidx.media3.session.DefaultMediaNotificationProvider.Builder(this).build()
            .apply { setSmallIcon(io.github.segno_app.android.R.drawable.ic_stat_segno) })
        // Connect: a routed start in the background that Android won't let into the foreground can't really play; the
        // holder then answers `cannot_play` instead of confirming (Segno keeps the old holder playing).
        setListener(object : androidx.media3.session.MediaSessionService.Listener {
            override fun onForegroundServiceStartNotAllowedException() { connect?.foregroundRefused() }
        })
        // BAT-6 (d): Media3 ends the foreground service this long after playback stops being "engaged" (paused or
        // stopped); its default is DEFAULT_FOREGROUND_SERVICE_TIMEOUT_MS, 10 min.
        setForegroundServiceTimeoutMs(BackgroundWorkPolicy.DEEP_SLEEP_GRACE_MS)
        io.github.segno_app.android.diag.BatteryLog.event(io.github.segno_app.android.diag.BatteryIds.EV_SERVICE_CREATE)
        // The app's one network watch: it outlives this service (no registration of its own).
        val monitor = app.network
        val engine = PlaybackDependencies.newEngine(this)
        scope.launch { uiVisible.collect { engine.setFastPositionSamples(it) } }
        val controller = PlaybackController(engine,
            sourceResolver = io.github.segno_app.core.connectivity.CachedSourceResolver({ app.trackCache }, { monitor.state.value },
                { app.reachability.state.value.reachable }, servable = { wanted ->
                // ADR-015 §2: Opus only from a server that lists it (saved features until `GET /server` answers).
                PlaybackDependencies.engineMedia.features()?.streamFormat(wanted) ?: StreamFormat.RAW
            },
                // Opus choices into the battery log (preview builds; release passes nothing).
                log = if (io.github.segno_app.android.diag.BatteryLog.ENABLED) { line -> io.github.segno_app.android.diag.BatteryLog.reach(line) } else null),
            networkAvailable = { monitor.state.value.available }, nowMs = { android.os.SystemClock.elapsedRealtime() })
        val prefetcher = io.github.segno_app.android.cache.Prefetcher(io.github.segno_app.android.net.HttpClientFactory.client)
        val cacheWorker = io.github.segno_app.android.cache.QueueCacheWorker(prefetcher, { monitor.state.value },
            { app.cacheSettings.tracksAhead }, PlaybackDependencies.engineMedia)
        val prefetchWake = Channel<Unit>(Channel.CONFLATED)
        // Main thread, in memory only: window pins follow the queue at once, not the download worker, and
        // leases taken at hand-off are released only once the engine can no longer open those files.
        fun protectCachedFiles() {
            val cache = app.trackCache ?: return
            val state = controller.state.value
            cache.pin(cacheWorker.pins(state.queue, state.currentIndex))
            cache.retainLeases(controller.engineSources.filterIsInstance<TrackSource.CachedFile>().map { it.path })
        }
        scope.launch { controller.state.collect { protectCachedFiles() } }
        // BAT-1a: playback state markers for the battery log (debug and preview builds; a no-op in release).
        if (io.github.segno_app.android.diag.BatteryLog.ENABLED) scope.launch {
            controller.state.collect { s ->
                io.github.segno_app.android.diag.BatteryLog.playback(when {
                    s.waiting != null -> io.github.segno_app.android.diag.BatteryIds.PLAYBACK_WAITING
                    s.isPlaying && s.isBuffering -> io.github.segno_app.android.diag.BatteryIds.PLAYBACK_BUFFERING
                    s.isPlaying -> io.github.segno_app.android.diag.BatteryIds.PLAYBACK_PLAYING
                    s.isPrepared || s.currentIndex != null -> io.github.segno_app.android.diag.BatteryIds.PLAYBACK_PAUSED
                    else -> io.github.segno_app.android.diag.BatteryIds.PLAYBACK_IDLE
                })
            }
        }
        // CA-3 §7.1: playing or buffering (playWhenReady and READY or BUFFERING) keeps the cache maintenance ticker running.
        scope.launch { controller.state.collect { app.playbackActive.value = it.isPlaying && (it.isActuallyPlaying || it.isBuffering) } }
        // CA-2: "played" means the track became current (not the gapless pre-load of the next file); CA-3 counts it.
        scope.launch {
            var played: OccurrenceId? = null
            controller.state.collect { state ->
                val occurrence = state.currentOccurrence ?: return@collect
                if (occurrence.item.occurrence == played) return@collect
                played = occurrence.item.occurrence
                // Off the main thread (the record and cover locks are also held across disk writes).
                val cache = app.trackCache ?: return@collect
                val meta = io.github.segno_app.core.cache.TrackMeta.from(occurrence.entry)
                val songId = occurrence.entry.songId
                scope.launch(Dispatchers.IO) { cache.markPlayed(songId, meta) }
            }
        }
        // BAT-6: only a real network switch resets the retry clock, the FR-1 rounds, the read-ahead backoff and probes a
        // paused wait; signal-strength and bandwidth updates of the same network do none of that.
        val networkSwitches = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        scope.launch {
            monitor.switches.collect {
                controller.networkChanged()
                prefetcher.networkChanged()
                networkSwitches.tryEmit(Unit)
                prefetchWake.trySend(Unit)
                // Tailscale on a network change is the Connect link's (ConnectHost): playing keeps its socket wanted,
                // and every reconnect (also the one on this change) asks TailscaleSwitch.ensure first.
            }
        }
        scope.launch { monitor.changes.collect { prefetchWake.trySend(Unit) } }
        // BAT-6 (d): deep sleep after a pause of DEEP_SLEEP_GRACE_MS once the read-ahead has no download running.
        val readAheadBusy = kotlinx.coroutines.flow.MutableStateFlow(false)
        val deepSleep = DeepSleep(controller.state, readAheadBusy, controller::releaseIdle, transientHold = transientHold,
            wait = { wallClockDelay(it, wallAlarm) },
            // BAT-7: the pause save's pooled connection would otherwise stay open (server keep-alives wake the CPU)
            // until the 20 s uptime closer runs; deep sleep has already waited a minute of wall time.
            closeIdleConnections = { scope.launch(Dispatchers.IO) { io.github.segno_app.android.net.HttpClientFactory.client.connectionPool.evictAll() } },
        ).also { this.deepSleep = it }
        scope.launch { deepSleep.run() }
        // BAT-6d: re-run Media3's foreground decision when deep sleep starts or ends (onUpdateNotificationAsync).
        // BAT-7: and unstart the service once asleep and paused (a bound UI keeps it; otherwise onDestroy runs now).
        scope.launch {
            deepSleep.asleep.drop(1).collect { asleep ->
                triggerNotificationUpdate()
                // This phone's own engine; the session player shows a followed device's play state while viewing.
                if (BackgroundWorkPolicy.stopsService(asleep, controller.playWhenReady)) stopSelf()
            }
        }
        // Deep sleep (nothing plays) with the UI hidden is idle: the tunnel the app turned on goes off,
        // whichever of the two came last (asleep while the app was open, or the app left after a visit woke the tunnel).
        // The queue paused here ends first (a bound UI keeps the service): it would keep the socket open (ADR-017).
        scope.launch {
            combine(deepSleep.asleep, uiVisible) { asleep, visible -> asleep && !visible }
                .distinctUntilChanged().collect { if (it) { connect?.session?.windowOver(); app.connect.idle() } }
        }
        val probe = ConnectionProbe(controller,
            session = { app.sessions.connected?.let { session ->
                ConnectionProbe.Session(session.token, ConnectionProbe.health(session.segno)) } },
            nowMs = { android.os.SystemClock.elapsedRealtime() })
        // The probe loop (sleeps to the scheduled retry; BAT-6: nothing while a wait is paused).
        scope.launch { probe.run() }
        // BAT-1b: the read-ahead worker wakes on what changes its window instead of polling every second without a UI.
        scope.launch {
            var queue: List<QueueEntry>? = null
            var index: Int? = null
            controller.state.collect { state ->
                if (state.queue === queue && state.currentIndex == index) return@collect
                queue = state.queue; index = state.currentIndex
                prefetchWake.trySend(Unit)
            }
        }
        scope.launch { app.sessions.state.collect { prefetchWake.trySend(Unit) } }
        scope.launch { uiVisible.collect { prefetchWake.trySend(Unit) } }
        scope.launch {
            while (isActive) {
                // A wait that ended (timeout, a signal-only wake) after falling asleep runs no further pass.
                // BAT-6b: likewise while an auto-resume wait sleeps past its lock cap; its end (or a switch) wakes it.
                ReadAheadRest.await(deepSleep.asleep, controller.state, networkSwitches)
                val cache = app.trackCache
                val state = controller.state.value
                if (cache != null && (controller.queue.isNotEmpty() || sync?.initialQueueResolved == true)) {
                    io.github.segno_app.android.diag.BatteryLog.count(io.github.segno_app.android.diag.BatteryIds.CACHE_CYCLE)
                    protectCachedFiles()
                    try {
                        readAheadBusy.value = true
                        withContext(Dispatchers.IO) {
                            cacheWorker.cycle(cache, state.queue, state.currentIndex,
                                stillCurrent = { controller.state.value.let { it.queue == state.queue && it.currentIndex == state.currentIndex && ReadAheadRest.cycleMayContinue(it) } },
                                // BAT-3: a successor prepared before its download finished plays from the file.
                                downloaded = { songId -> scope.launch { controller.trackCached(songId) } })
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        // Storage trouble must not end the worker; pending downloads keep their retry schedule.
                        android.util.Log.w("SegnoPlayback", "Track cache pass failed: ${e.javaClass.simpleName}")
                    } finally { readAheadBusy.value = false }
                } else prefetcher.updateWindow(emptyList())
                // BAT-6 (d): asleep, no read-ahead pass or retry timer runs until Play (or another item) or a network switch
                // (the check at the top of the loop; after a switch one pass runs, then it sleeps again).
                if (!ReadAheadRest.rests(deepSleep.asleep.value, controller.state.value)) withTimeoutOrNull(prefetcher.retryDelayMs(BackgroundWorkPolicy.readAheadIdleMs(uiVisible.value))) { prefetchWake.receive() }
            }
        }
        // BAT-3b: likewise when another downloader ("Load for offline", a keep) completes the successor's copy.
        scope.launch { io.github.segno_app.android.cache.QueueCacheWorker.followPublishedCopies(app.offlineLibrary) { controller.cacheChanged() } }
        // §6.6: Segno's waveforms for the upcoming songs, one `POST /batch/waveforms` at a time; nothing is decoded.
        // BAT-2: only while the app's UI is started (screen on); no request with the screen off.
        scope.launch {
            val waveformUi = kotlinx.coroutines.flow.combine(uiVisible, app.quietPlayback.screenOn) { v, on -> BackgroundWorkPolicy.waveformPollMs(v, on) != null }
            // This process, per session: songs answered `missing` are not asked again; pending or failed ones after 30 s.
            var askedFor: java.util.UUID? = null
            val missing = mutableSetOf<String>()
            val lastAskedAt = mutableMapOf<String, Long>()
            // Following another device: the live queue's songs (the engine is empty then), else the player's.
            fun upcoming() = connect?.followedUpcoming(5)
                ?: controller.queue.drop((controller.currentIndex ?: 0).coerceAtLeast(0)).take(5).map { it.songId }
            // A request that failed while the network was gone is tried again at once when it is back, not after 30 s.
            launch { app.networkRecovered.collect { lastAskedAt.clear() } }
            while (isActive) {
                fun pollMs() = BackgroundWorkPolicy.waveformPollMs(uiVisible.value, screenOn)
                if (pollMs() == null) waveformUi.first { it }
                io.github.segno_app.android.diag.BatteryLog.count(io.github.segno_app.android.diag.BatteryIds.WAVEFORM_LOOP)
                val cache = app.trackCache
                val session = app.sessions.connected
                if (session?.token != askedFor) { askedFor = session?.token; missing.clear(); lastAskedAt.clear() }
                val window = upcoming().distinct()
                if (cache != null && session != null && window.isNotEmpty()) {
                    withContext(Dispatchers.IO) { cache.waveforms.load(window) }
                    val features = session.knownFeatures
                    val now = android.os.SystemClock.elapsedRealtime()
                    val ask = io.github.segno_app.core.waveform.WaveformFetchPolicy.songsToAsk(window, cache.waveforms::has, missing,
                        lastAskedAt, now, features?.waveformBatch, features != null)
                    // Re-check right before the request is counted and sent (no suspension in between).
                    if (ask.isNotEmpty() && pollMs() != null) {
                        io.github.segno_app.android.diag.BatteryLog.count(io.github.segno_app.android.diag.BatteryIds.WAVEFORM_FETCHES)
                        // Pending, failed and unanswered songs wait RETRY_MS; stored ones are skipped by `has`.
                        ask.forEach { lastAskedAt[it] = now }
                        try {
                            val batch = session.segno.waveforms(ask)
                            missing += batch.missing
                            if (app.trackCache === cache && app.sessions.isCurrent(session.token)) withContext(Dispatchers.IO) {
                                batch.items.forEach { (id, blob) -> io.github.segno_app.core.cache.WaveformStore.decode(blob)?.let { cache.storeWaveform(id, it) } }
                            }
                        } catch (e: CancellationException) { throw e }
                        catch (e: io.github.segno_app.core.segno.SegnoError.Problem) {
                            if (e.status == 401) app.sessions.segnoUnauthorized(session.token)
                        } catch (_: Exception) { }
                    }
                }
                if (pollMs() != null) delay(500)
            }
        }
        this.controller = controller
        PlaybackDiagnostics.onControllerCreated(controller)
        // NP-2: the Now Playing format chip reads this (same process, main thread); nothing leaves the app.
        AudioDetailsHub.provider = provider@{
            val occurrence = controller.state.value.currentOccurrence ?: return@provider null
            AudioDetailsInput(serverSuffix = occurrence.entry.formatName, source = occurrence.item.source,
                engine = controller.engineDetails(), serverBitRateKbps = occurrence.entry.bitRate,
                bitDepth = occurrence.entry.bitDepth, sampleRateHz = occurrence.entry.sampleRate)
        }
        // Cover bytes for the current item's metadata (SystemUI/Auto now-playing read it without a provider grant).
        val coverFetchers = HashMap<java.util.UUID, io.github.segno_app.android.artwork.CoverArtFetcher>()
        val live = io.github.segno_app.android.connect.ConnectPlayback(app, scope, controller).also { connect = it }
        // Connect: a viewer has no media notification, lock-screen player or foreground (spec §3); the moment this phone
        // stops holding (stop, transfer away) the last one goes, so no stale track can stay. Holding again brings it back
        // through Media3's own update.
        scope.launch {
            combine(app.connect.store.state, app.reachability.state) { _, _ -> live.viewer() != null }
                .distinctUntilChanged().collect { if (it) { if (app.connect.endGraceLeftMs() > 0) dropAfterEndGrace() else dropMediaNotification() } }
        }
        val player = SegnoPlayer(controller, { PlaybackDependencies.resolveEntry(it) }, { id ->
            val session = app.sessions.connected
            session?.let { s ->
                val fetcher = coverFetchers.getOrPut(s.token) { coverFetchers.clear(); io.github.segno_app.android.artwork.CoverArtFetcher(this, s) }
                // The store's 1024 slot first; a re-encoded cover is written there once (the account's own store only).
                val cache = { app.trackCache?.takeIf { it.directory.name == s.accountKey } }
                SessionCover.select(id, fetcher::bytes,
                    stored = { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching { cache()?.covers?.exact(id, io.github.segno_app.core.cache.CoverStore.SESSION)?.readBytes() }.getOrNull() } },
                    keep = { bytes -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching { cache()?.putCover(id, io.github.segno_app.core.cache.CoverStore.SESSION, bytes) } } },
                ).takeIf { app.sessions.isCurrent(s.token) }
            }
        }, { item ->
            // Auto requests that raced a sign-out or account switch never reach the queue.
            io.github.segno_app.android.session.admitsSessionTag(item.mediaMetadata.extras?.getString(AutoLibraryCallback.SESSION_TAG), app.sessions::isCurrent)
        }, coverOffsets = { state ->
            // The play intent of the state being published: a buffering track change must not flip back to the neighbours.
            BackgroundWorkPolicy.sessionCoverOffsets(screenOn, state.isPlaying) },
            seekable = { state -> currentItemSeekable(state, { app.trackCache?.contains(it) == true }, engine.seeksInsideTranscodes()) },
            // BP-CONN-40: while a station feeds the queue, Repeat stays off.
            stationFeeds = ::stationFeeds,
            connect = live, liveRating = { app.liveRatings[it] })
        live.attach(player)
        live.startPlayCounting()
        // A copy completed by any downloader can make the current transcode seekable for every session client.
        scope.launch { io.github.segno_app.android.cache.QueueCacheWorker.followPublishedCopies(app.offlineLibrary) { player.refreshSeekCapability() } }
        scope.launch {
            var last: io.github.segno_app.android.session.Session? = null
            app.sessions.state.collect { state ->
                if (state == io.github.segno_app.android.session.SessionState.SignedOut) {
                    // AA-3: the local queue copy is deleted by SegnoApp on sign-out (OwnQueueFiles.forget fences late writers).
                    // The coordinator is closed first so that clearing the player cannot queue a save.
                    closeSync(ended = last)
                    resetLocally(controller)
                } else if (state is io.github.segno_app.android.session.SessionState.NeedsLogin) player.stop()
                val change = sessionChange(last, state) ?: return@collect
                closeSync(ended = change.ended)
                if (change.reset) resetLocally(controller)
                last = change.next
                change.next?.let { connected ->
                    val ownQueue = OwnQueueFiles.store(app, connected)
                    sync = io.github.segno_app.core.sync.QueueSync(controller, scope,
                        { copy -> withContext(Dispatchers.IO) { ownQueue.write(copy) } }, screenOn = { screenOn },
                        // Batched plays go out right behind each queue write (the radio is up anyway).
                        onSaved = { app.plays.coordinator.flushBatch() },
                        // Connect: the phone's own copy is shown only while Segno cannot be reached (offline).
                        loadLocal = { if (live.active()) null else withContext(Dispatchers.IO) { ownQueue.read() } },
                        // ADR-015 §4: a restored local copy leaves out the songs a complete index no longer has.
                        presentSongs = { ids -> app.presentSongs(connected.accountKey, ids) },
                        // An engine emptied by Connect (stop, transfer, viewing) keeps the copy for offline use.
                        keepsCopyWhenEmptied = { live.active() },
                        // Connect §2.4: stations, refills, leases and queue writes are Segno's; this keeps the local copy only.
                        )
                }
            }
        }
        androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.addObserver(lifecycleObserver)
        // While a call (a transient focus loss) will resume playback, Media3 keeps its default foreground timeout
        // (10 min, as before BAT-6) instead of the 1 min one, and deep sleep waits; set before the suspension is published.
        guard = AudioSessionGuard(this, controller, scope) { pending ->
            setForegroundServiceTimeoutMs(if (pending) DEFAULT_FOREGROUND_SERVICE_TIMEOUT_MS else BackgroundWorkPolicy.DEEP_SLEEP_GRACE_MS)
            transientHold.value = pending
        }
        // ReplayGain is always on (today's "on" behaviour: album/track chosen automatically); no setting.
        controller.setReplayGainEnabled(true)
        // AutoLibraryCallback authenticates controllers and serves the Auto tree; the app's own custom commands are added here.
        // The car shows the standard transport; only while a
        // station feeds the queue do dislike and Skip album join it ([stationButtonActions]).
        session = MediaLibrarySession.Builder(this, player, object : AutoLibraryCallback(app, scope, {
            controller.queue.takeIf { it.isNotEmpty() }?.let { queue ->
                val station = shownStation(sync?.stationState?.value)
                io.github.segno_app.core.sync.OwnQueue(queue, (controller.currentIndex ?: 0).coerceIn(queue.indices), controller.positionMs.coerceAtLeast(0),
                    station.id, station.name)
            }
        }, { station, name -> sync?.expectStart(station, name) }, { sync }, { controller.isPlaying }, controller.state,
            viewing = { connect?.viewer() != null }, othersPlay = { connect?.viewer()?.playing == true && app.connect.store.state.value.connected },
            connectLive = { connect?.takeIf { it.active() }?.let { c -> CarConnect(app.connect.store.state.value, c.session.queueId) } }) {
            override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
                val base = super.onConnect(session, controller)
                if (!base.isAccepted) return base
                val own = controller.uid == android.os.Process.myUid()
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailablePlayerCommands(base.availablePlayerCommands)
                    .setAvailableSessionCommands(base.availableSessionCommands.buildUpon()
                        .apply { (if (own) OWN_COMMANDS else OUTSIDE_COMMANDS).forEach { add(androidx.media3.session.SessionCommand(it, android.os.Bundle.EMPTY)) } }
                        .build()).build()
            }
            override fun onCustomCommand(session: MediaSession, browser: MediaSession.ControllerInfo,
                command: androidx.media3.session.SessionCommand, args: android.os.Bundle): ListenableFuture<androidx.media3.session.SessionResult> {
                val ownApp = browser.uid == android.os.Process.myUid() && !session.isMediaNotificationController(browser)
                val car = browser.uid != android.os.Process.myUid() && ControllerTrust.isCarHost(browser.packageName)
                if (!ownApp && (command.customAction !in OUTSIDE_COMMANDS || (connect?.viewer() != null && !car)))
                    return Futures.immediateFuture(androidx.media3.session.SessionResult(androidx.media3.session.SessionError.ERROR_PERMISSION_DENIED))
                // Shuffle stays off while a station feeds the queue (BP-CONN-40).
                if (command.customAction == SHUFFLE_REMAINING &&
                    io.github.segno_app.core.sync.StationRules.allows(io.github.segno_app.core.sync.StationRules.Edit.SHUFFLE, stationFeeds())) {
                    if (connect?.active() == true) connect?.toggleShuffle() else controller.shuffleRemaining()
                }
                if (command.customAction == RETRY_CONNECTION) controller.retryNow()
                if (command.customAction == QueueInsertions.UNDO_INSERT) player.undoInsert(args.getStringArrayList(QueueInsertions.ARG_ENTRY_IDS).orEmpty().toSet())
                if (command.customAction == NEW_QUEUE) player.newQueue()
                if (command.customAction in STATION_COMMANDS) return stationCommand(command.customAction, args)
                if (command.customAction in QUEUE_COMMANDS) return queueCommand(command.customAction, args)
                return Futures.immediateFuture(androidx.media3.session.SessionResult(androidx.media3.session.SessionResult.RESULT_SUCCESS))
            }
        })
            .setSessionActivity(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .build()
        // Dislike and Skip album join the transport only while a station feeds the queue.
        scope.launch {
            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
            // Under Connect the live queue's station (the keeper only knows an offline copy's).
            combine(syncs.flatMapLatest { keeper -> keeper?.stationState ?: flowOf(io.github.segno_app.core.sync.StationState()) },
                app.connect.store.state, app.reachability.state) { local, _, _ -> shownStation(local) }
                .map { stationButtonActions(it.id) }
                .distinctUntilChanged().collect { actions -> session?.setMediaButtonPreferences(stationButtons(actions)) }
        }
        scope.launch {
            var previous: List<Any?>? = null
            var indexedCache: io.github.segno_app.core.cache.TrackCache? = null
            var indexedRevision = -1L
            var indexedQueue = emptyList<QueueEntry>()
            var cachedSongs = emptyList<String>()
            while (isActive) {
                // BAT-1b: only the app's own UI reads these extras; a newly started UI gets the current set at once.
                if (BackgroundWorkPolicy.extrasPollMs(uiVisible.value) == null) uiVisible.first { BackgroundWorkPolicy.extrasPollMs(it) != null }
                io.github.segno_app.android.diag.BatteryLog.count(io.github.segno_app.android.diag.BatteryIds.EXTRAS_LOOP)
                val cache = app.trackCache
                val queue = controller.queue
                val revision = cache?.revision ?: 0L
                if (cache !== indexedCache || revision != indexedRevision || queue != indexedQueue) {
                    cachedSongs = withContext(Dispatchers.Default) {
                        queue.filter { cache?.contains(it.songId) == true || it.source is TrackSource.CachedFile }.map { it.songId }
                    }
                    indexedCache = cache; indexedRevision = revision; indexedQueue = queue
                }
                val waiting = controller.recovery.waiting
                val seconds = waiting?.takeIf { it.scheduled }?.let { ((it.retryAtMs - android.os.SystemClock.elapsedRealtime() + 999) / 1000).coerceAtLeast(0) } ?: 0
                val source = controller.state.value.currentOccurrence?.item?.source
                val metered = io.github.segno_app.core.cache.CacheFormatPolicy.metered(monitor.state.value)
                val offline = !monitor.state.value.available || waiting != null
                val connectActive = connect?.active() == true
                val seekable = SeekPolicy.isSeekable(source, controller.currentEntry?.songId in cachedSongs, engine.seeksInsideTranscodes())
                // The song Now Playing shows: the followed device's while following (the engine is empty then).
                val shownSongId = connect?.followedUpcoming(1)?.firstOrNull() ?: controller.currentEntry?.songId
                val waveform = shownSongId?.let { cache?.waveform(it) }
                val stationState = shownStation(sync?.stationState?.value)
                // `source is CachedFile` has no extra of its own: it republishes the extras on a stream-to-file swap, so Now
                // Playing redraws and its streaming cloud goes.
                val signature = listOf(player.successorEntryId, waiting != null, seconds, metered, offline, seekable,
                    source is TrackSource.CachedFile, queueProgress(), queueWaitsForWifi(), cachedSongs, shownSongId, waveform,
                    stationState, connectActive)
                if (signature != previous) {
                    player.refreshSeekCapability() // also picks up the server's `features` once they are known
                    io.github.segno_app.android.diag.BatteryLog.count(io.github.segno_app.android.diag.BatteryIds.SESSION_EXTRAS)
                    session?.setSessionExtras(android.os.Bundle().apply {
                        putString(SUCCESSOR_ENTRY_ID, player.successorEntryId)
                        putBoolean("waiting", waiting != null); putLong("retrySeconds", seconds)
                        putBoolean(SEEKABLE, seekable)
                        putFloatArray("waveform", waveform?.toFloatArray())
                        putString("waveformSongId", shownSongId)
                        putBoolean("metered", metered); putBoolean("offline", offline); putBoolean(CONNECT_ACTIVE, connectActive)
                        putString("cacheProgress", queueProgress()); putBoolean(QUEUE_WAITS_FOR_WIFI, queueWaitsForWifi()); putStringArrayList("cachedSongs", ArrayList(cachedSongs))
                        // The station the UI shows (Home pill, Now Playing buttons and tag, the queue lock).
                        putString(StationCommands.EXTRA_STATION, stationState.id); putString(StationCommands.EXTRA_STATION_NAME, stationState.name)
                    })
                    previous = signature
                }
                // A station change is published at once, so the UI's lock matches the service's. The wait
                // follows the same source the value came from: with Connect the live queue's station (waiting on the local
                // keeper's state there never matched and spun Main at 100 % CPU, an ANR).
                val live = connect?.takeIf { it.active() }
                val stations = if (live != null) app.connect.store.state.map { live.liveStation() } else sync?.stationState
                withTimeoutOrNull(BackgroundWorkPolicy.extrasPollMs(true)!!) { stations?.first { it != stationState } ?: awaitCancellation() }
            }
        }
    }

    private var controller: PlaybackController? = null
    /** Segno Connect: viewer state, commands, the holder session (API §7.9). */
    private var connect: io.github.segno_app.android.connect.ConnectPlayback? = null
    /** A DJ feeds the shown queue (the live one under Connect, else the phone's own copy): Shuffle and Repeat stay off (BP-CONN-40). */
    private fun stationFeeds(): Boolean = if (connect?.active() == true) connect?.stationActive() == true else sync?.stationFeeds == true

    /** A station session command on the keeper; its [io.github.segno_app.core.sync.StationResult] rides in the result's extras. */
    private fun stationCommand(action: String, args: android.os.Bundle): ListenableFuture<androidx.media3.session.SessionResult> {
        return scope.future {
            val keeper = sync
            val result = try {
                when {
                    action != UNDO_DISLIKE && connect?.active() == true -> connect!!.station(action, args)
                    // Stations need Segno (Connect §2.5): offline there is none.
                    keeper == null || action != UNDO_DISLIKE -> io.github.segno_app.core.sync.StationResult.Unavailable
                    else -> {
                        val station = args.getString(StationCommands.ARG_STATION)
                        val album = args.getString(StationCommands.ARG_ALBUM)
                        val segno = app.sessions.connected?.segno
                        if (station == null || album == null || segno == null) io.github.segno_app.core.sync.StationResult.Unavailable
                        else { segno.autodjUndoDislike(station, album); io.github.segno_app.core.sync.StationResult.Undone }
                    }
                }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { io.github.segno_app.core.sync.StationResult.Unavailable }
            androidx.media3.session.SessionResult(androidx.media3.session.SessionResult.RESULT_SUCCESS, StationCommands.toBundle(result))
        }
    }
    /** Session commands: open a server queue (its id), read the queues. */
    private fun queueCommand(action: String, args: android.os.Bundle): ListenableFuture<androidx.media3.session.SessionResult> {
        connect?.takeIf { it.active() }?.let { live -> return connectQueueCommand(live, action, args) }
        // Offline (Segno not reachable): no queue can be opened; the list shows its offline state.
        return Futures.immediateFuture(androidx.media3.session.SessionResult(androidx.media3.session.SessionResult.RESULT_SUCCESS,
            android.os.Bundle().apply { putBoolean(EXTRA_QUEUE_OPENED, false) }))
    }

    /** Connect: the Queues list's pick is `switch` (it plays where Play goes); its read is `GET /queues`. */
    private fun connectQueueCommand(live: io.github.segno_app.android.connect.ConnectPlayback, action: String, args: android.os.Bundle):
        ListenableFuture<androidx.media3.session.SessionResult> {
        return scope.future {
            val opened = try {
                when (action) {
                    OPEN_QUEUE -> args.getString(ARG_QUEUE_ID)?.let { id -> live.switch(id) } == true
                    else -> { app.connect.readQueues(); true }
                }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
            androidx.media3.session.SessionResult(androidx.media3.session.SessionResult.RESULT_SUCCESS,
                android.os.Bundle().apply { putBoolean(EXTRA_QUEUE_OPENED, opened) })
        }
    }

    /** The station the UI, the car and the notification show: the live queue's under Connect, else the local copy's. */
    private fun shownStation(local: io.github.segno_app.core.sync.StationState?): io.github.segno_app.core.sync.StationState =
        connect?.takeIf { it.active() }?.liveStation() ?: local ?: io.github.segno_app.core.sync.StationState()

    /** "Caching 12 of 40" while "Load for offline" runs (the queue sheet shows it; DL-1 shared state). */
    private fun queueProgress(): String {
        val state = app.offlineLibrary.value?.downloads?.value ?: return ""
        val queue = state.queue ?: return ""
        return if (state.waitingForWifi) "${queue.onPhone} of ${queue.total} ready offline" else "Caching ${queue.onPhone} of ${queue.total}"
    }
    /** "Load for offline" is waiting for proper Wi-Fi (downloads run only there). */
    private fun queueWaitsForWifi(): Boolean = app.offlineLibrary.value?.downloads?.value?.let { it.queue != null && it.waitingForWifi } == true

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session
    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiped away while playing, the service plays on: its lease stays.
        // This phone's own engine (viewing a playing Mac is not playing here).
        val playsHere = controller?.playWhenReady == true
        val release = saveOnExit(releasesLease = !playsHere)
        // Not playing here, the app quits: after the release its socket closes with 4000 (§7.9.16 step 9).
        if (!playsHere) { app.connect.quit(release); stopSelf() }
    }
    override fun onDestroy() {
        io.github.segno_app.android.diag.BatteryLog.event(io.github.segno_app.android.diag.BatteryIds.EV_SERVICE_DESTROY)
        io.github.segno_app.android.diag.BatteryLog.playback(io.github.segno_app.android.diag.BatteryIds.PLAYBACK_IDLE)
        AudioDetailsHub.provider = null
        // The service also ends when it stops itself paused in the background: the pause ended the lease already
        // (§7.9.4), so nothing is released here (release only at the end of the queue, on quit and sign-out; the end of
        // the queue released already). The paused queue held here ends with the service, and its socket may close.
        saveOnExit(releasesLease = false)
        connect?.detach()
        // The service stops itself only when idle (paused, in the background): off, if the app turned it on.
        app.playbackActive.value = false
        app.connect.idle()
        closeSync()
        androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.removeObserver(lifecycleObserver)
        guard?.release(); scope.cancel()
        session?.let { it.release(); it.player.release() }
        session = null
        super.onDestroy()
    }
}

/** Media3's DefaultMediaNotificationProvider id (the app uses the default provider with its own small icon). */
private const val MEDIA_NOTIFICATION_ID = 1001

/** Session extra: may the current item be seeked (PF-2 item 5; the PF-4 waveform bar builds on it). */
const val SEEKABLE = "seekable"
/** Session extra: "Load for offline" has downloads waiting for proper Wi-Fi. */
const val QUEUE_WAITS_FOR_WIFI = "queueWaitsForWifi"
/** Session extra: Segno Connect owns the queue (ConnectPlayback.active()), so New queue goes out as `new` (no Undo). */
const val CONNECT_ACTIVE = "connectActive"
/**
 * New queue under Connect (§7.9 `new`): a session command, not `clearMediaItems`, since removing every row is a plain
 * `/live/edit remove` there (the last song's swipe as on the Mac).
 */
const val NEW_QUEUE = "io.github.segno_app.queue.NEW_QUEUE"
const val SHUFFLE_REMAINING = "io.github.segno_app.queue.SHUFFLE_REMAINING"
/** Session command: try the server again now (the player's connection error). */
const val RETRY_CONNECTION = "io.github.segno_app.RETRY_CONNECTION"
/** Session commands: start a station (id, name), Skip album, dislike, Undo dislike (station, album). */
const val START_STATION = "io.github.segno_app.station.START"
const val SKIP_ALBUM = "io.github.segno_app.station.SKIP_ALBUM"
const val DISLIKE_ALBUM = "io.github.segno_app.station.DISLIKE_ALBUM"
const val UNDO_DISLIKE = "io.github.segno_app.station.UNDO_DISLIKE"
internal val STATION_COMMANDS = setOf(START_STATION, SKIP_ALBUM, DISLIKE_ALBUM, UNDO_DISLIKE)

/** Session commands for the Queues list: open a server queue ([ARG_QUEUE_ID]), read the queues. */
const val OPEN_QUEUE = "io.github.segno_app.queue.OPEN"
const val READ_QUEUES = "io.github.segno_app.queue.READ"
internal val QUEUE_COMMANDS = setOf(OPEN_QUEUE, READ_QUEUES)
/** What the app's own screens may ask for. */
internal val OWN_COMMANDS = STATION_COMMANDS + QUEUE_COMMANDS + setOf(SHUFFLE_REMAINING, RETRY_CONNECTION, QueueInsertions.UNDO_INSERT, NEW_QUEUE)
/** What other controllers may ask for (the car, the system's media controls): the two buttons they show while a DJ plays. */
internal val OUTSIDE_COMMANDS = setOf(SKIP_ALBUM, DISLIKE_ALBUM)
const val ARG_QUEUE_ID = "queueId"
/** In a queue command's result: the queue is open here (and playing when asked to). */
const val EXTRA_QUEUE_OPENED = "queueOpened"

/**
 * The car's buttons for [actions] ([stationButtonActions]): the dislike left of the transport, Skip album right of
 * it; the overflow slot lets Media3 map them to the platform session's custom actions (what Auto reads).
 */
private fun stationButtons(actions: Set<String>): com.google.common.collect.ImmutableList<androidx.media3.session.CommandButton> =
    com.google.common.collect.ImmutableList.copyOf(listOfNotNull(
        androidx.media3.session.CommandButton.Builder(androidx.media3.session.CommandButton.ICON_THUMB_DOWN_UNFILLED)
            .setDisplayName("Don't play this album here").setSessionCommand(androidx.media3.session.SessionCommand(DISLIKE_ALBUM, android.os.Bundle.EMPTY))
            .setSlots(androidx.media3.session.CommandButton.SLOT_BACK_SECONDARY, androidx.media3.session.CommandButton.SLOT_OVERFLOW).build().takeIf { DISLIKE_ALBUM in actions },
        androidx.media3.session.CommandButton.Builder(androidx.media3.session.CommandButton.ICON_FAST_FORWARD)
            .setDisplayName("Skip album").setSessionCommand(androidx.media3.session.SessionCommand(SKIP_ALBUM, android.os.Bundle.EMPTY))
            .setSlots(androidx.media3.session.CommandButton.SLOT_FORWARD_SECONDARY, androidx.media3.session.CommandButton.SLOT_OVERFLOW).build().takeIf { SKIP_ALBUM in actions },
    ))

/**
 * The custom actions the car's media button preferences carry: while [station] feeds the queue, Skip album and the
 * dislike; none on a plain queue (the standard transport).
 */
internal fun stationButtonActions(station: String?): Set<String> =
    if (station == null) emptySet() else setOf(SKIP_ALBUM, DISLIKE_ALBUM)

/**
 * A session state change as the playback service takes it ([last]: the session it runs for). Null: nothing changes,
 * also while [SessionState.Connecting] (the last connected session is kept across it, so A → Connecting → B
 * is a swap like A → B). Else [ended] ends (its lease released), [reset] empties the local player (a swap: [last]'s
 * audio must not play on under [next]) and [next] (null: none) starts.
 */
internal class SessionChange(val ended: io.github.segno_app.android.session.Session?, val reset: Boolean, val next: io.github.segno_app.android.session.Session?)

internal fun sessionChange(last: io.github.segno_app.android.session.Session?, state: io.github.segno_app.android.session.SessionState): SessionChange? {
    if (state == io.github.segno_app.android.session.SessionState.Connecting) return null
    val connected = (state as? io.github.segno_app.android.session.SessionState.Connected)?.session
    if (connected?.token == last?.token) return null
    return SessionChange(ended = last, reset = last != null && connected != null, next = connected)
}

/**
 * A sign-out or a session swap empties this phone's own player, nothing else. Never through the session player
 * (`player.clearMediaItems()`): with Segno Connect active that is a Segno edit, `/live/edit remove` of every row, which
 * empties the live queue on the server. A SignedOut → Connected change the state flow conflated would send it for the
 * new session.
 */
internal fun resetLocally(controller: PlaybackController) {
    controller.stop()
    controller.clear()
}

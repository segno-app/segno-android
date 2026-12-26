package io.github.segno_app.android.connect

import android.content.Context
import android.os.SystemClock
import io.github.segno_app.android.SegnoApp
import io.github.segno_app.android.session.Session
import io.github.segno_app.android.session.SessionState
import io.github.segno_app.core.connect.*
import io.github.segno_app.core.segno.DeviceHeader
import io.github.segno_app.core.segno.ServerInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

/**
 * Segno Connect in the app (API §7.9): the events link, the one persisted [LiveStore] every
 * screen renders, and [commands] for every control. The socket is open while the app is in front or playing (also in the
 * background while playing), and while this phone waits paused as the play target inside its resume window
 * ([pausedHere]), after `TailscaleSwitch.ensure()`; a tunnel turned on only for the live view goes off when the UI
 * leaves and nothing played. `queue.command` goes to the playback service's executor ([executor]).
 */
class ConnectHost(private val app: SegnoApp, private val scope: CoroutineScope) : ConnectSink {
    private val prefs = app.getSharedPreferences("connect", Context.MODE_PRIVATE)
    @Volatile private var accountKey: String? = null

    val store = LiveStore(persist = { text -> accountKey?.let { key ->
        prefs.edit().apply { if (text == null) remove(key) else putString(key, text) }.apply() } })

    /** The connected session's commands; null without one (signed out, not verified yet). No fallback for other servers. */
    @Volatile var commands: LiveCommands? = null
        private set
    @Volatile var deviceId: String? = null
        private set

    /** A resumption's Play answer (the playback service starts the holder on `play_here`). */
    @Volatile var resumeOutcome: (suspend (Outcome) -> Unit)? = null

    /** A command from another screen replaces the live queue: the playback service ends its adds' Undo. */
    @Volatile var queueReplaced: (() -> Unit)? = null

    /**
     * A cold service's Play (Bluetooth, headset, car resumption), and a viewer's headset/Bluetooth Play,
     * set by the playback service while it runs. The argument: `target: "here"`.
     */
    @Volatile var resumePlay: ((here: Boolean) -> Unit)? = null

    /** A cold Play Segno did not answer starts the phone's own queue: it stays local until handed over. */
    @Volatile var ownStart: (() -> Unit)? = null

    /** Set by the playback service while it runs (the holder lives there). */
    @Volatile var executor: (suspend (QueueCommand, Long?) -> Unit)? = null

    /** The last command from a car host (Android Auto): any Play or start from the car plays here (`target: "here"`). */
    @Volatile private var carAtMs = 0L
    fun carCommand() { carAtMs = SystemClock.elapsedRealtime() }
    fun carRequest(): Boolean = SystemClock.elapsedRealtime() - carAtMs < CAR_WINDOW_MS

    private val link = ConnectLink(scope, SystemClock::elapsedRealtime,
        open = { since, pingMs, listener -> app.sessions.connected?.segno?.events(since, pingMs, listener) },
        ensureServer = { app.tailscale.ensure() }, sink = this, log = ::log)

    private var playedThisProcess = false

    /**
     * §2.12: after this phone's finished release at the end of a queue, Segno may route the station
     * start straight back here. Until then the socket stays open and the playback service stays in the foreground, so
     * a phone in the background or with the screen off can still start it (Android refuses a new foreground start).
     */
    @Volatile private var endGraceUntil = 0L
    fun finishedHere() { endGraceUntil = SystemClock.elapsedRealtime() + END_GRACE_MS }
    fun endGraceLeftMs(): Long = (endGraceUntil - SystemClock.elapsedRealtime()).coerceAtLeast(0)

    /**
     * §7.9.4, §7.9.7: the playback service holds the queue paused here inside its resume window. Segno routes Play to
     * this phone only while it is present, so the socket stays open until the window ends (the service clears it).
     */
    val pausedHere = MutableStateFlow(false)

    /** §7.9.9 `connect.resultTimeoutMs` of the connected server. */
    fun resultTimeoutMs(): Long = ServerInfo.resultTimeoutMs(app.sessions.connected?.server)

    fun start() {
        scope.launch {
            app.sessions.state.map { (it as? SessionState.Connected)?.session }.distinctUntilChangedBy { it?.token }.collect(::sessionChanged)
        }
        scope.launch {
            combine(app.transferGate.visible, app.playbackActive, pausedHere, app.sessions.state) { shown, active, paused, state ->
                Triple(shown, active || paused, state is SessionState.Connected && state.session.deviceId != null)
            }.collectLatest { (_, _, signedIn) ->
                // As they are now: a quit may have hidden the app since this change was sent.
                val shown = app.transferGate.visible.value
                val playing = app.playbackActive.value || pausedHere.value
                if (playing) playedThisProcess = true
                if (shown) app.tailscale.wanted()
                val wanted = signedIn && (shown || playing)
                // A blip of either signal (track change, buffering, an activity transition) must not drop the socket:
                // Segno saw it close and reopen around track writes. Open at once, close only after a quiet grace.
                if (!wanted && signedIn) {
                    kotlinx.coroutines.delay(CLOSE_GRACE_MS)
                    while (endGraceLeftMs() > 0) kotlinx.coroutines.delay(endGraceLeftMs())
                }
                link.setWanted(wanted)
                // The UI left and nothing played in this process: a tunnel turned on only for the live view goes off.
                if (!shown && !playing && !playedThisProcess) app.tailscale.idle()
            }
        }
        scope.launch { app.networkRecovered.collect { link.networkChanged() } }
        // Back in front with the socket still open (playing): the live view again, rendered in place.
        scope.launch { app.transferGate.visible.collect { if (it && link.isOpen) refresh() } }
    }

    private fun sessionChanged(session: Session?) {
        link.reset()
        commands = session?.let { LiveCommands(it.segno.connectTransport(), ::log) }
        commandReceived = false // per session, as the new commands' `recent`
        deviceId = session?.deviceId
        val key = session?.accountKey
        if (key != accountKey) {
            accountKey = key
            // The account's last live view, drawn while catching up (never an old local queue).
            store.load(key?.let { prefs.getString(it, null) })
        }
    }

    /**
     * A command from any screen (artist menu, output sheet, Queues list): sent, and its answer handed to the playback
     * service ([resumeOutcome]: a `play_here` starts the holder). False without a session. [replaces]: the command
     * replaces the live queue (a load, New queue).
     */
    fun run(replaces: Boolean = false, block: suspend (LiveCommands) -> Outcome): Boolean {
        val c = commands ?: return false
        // [replaces]: a load or New queue: no earlier add is undone after it.
        if (replaces) queueReplaced?.invoke()
        scope.launch { val o = serial.withLock { block(c) }; resumeOutcome?.invoke(o) }
        return true
    }

    /**
     * Every Connect command of this app goes out one at a time, in the order given, and its answer
     * comes back in that order (the playback service's controls, other screens, the car, the hand-over).
     */
    val serial = kotlinx.coroutines.sync.Mutex()

    /** The device a transfer was sent to, until Segno's live view shows it playing (the chip's spinner). */
    val pendingTransfer = MutableStateFlow<String?>(null)
    private var transferJob: kotlinx.coroutines.Job? = null

    /**
     * The "Play on" sheet's tap (§2.7): `live/transfer`; this device answers `play_here`. Another device must confirm
     * first (Segno waits `resultTimeoutMs` for its first write); `command.failed`, a refusal (`409 device_offline`) or no
     * live view naming it within that wait plus [TRANSFER_SLACK_MS] is a short toast, and the state stays as it was.
     */
    fun transfer(device: LiveDevice) {
        val c = commands ?: return
        transferJob?.cancel()
        pendingTransfer.value = device.deviceId
        transferJob = scope.launch {
            val o = serial.withLock { c.transfer(device.deviceId) }
            resumeOutcome?.invoke(o)
            val ok = when (o) {
                is Outcome.PlayHere, is Outcome.Applied -> true
                is Outcome.Failed -> false
                is Outcome.Sent -> kotlinx.coroutines.withTimeoutOrNull(resultTimeoutMs() + TRANSFER_SLACK_MS) {
                    store.state.first { s ->
                        s.queue?.lease?.deviceId == device.deviceId || s.failed?.commandId == o.commandId
                    }.let { it.failed?.commandId != o.commandId }
                } ?: false
            }
            pendingTransfer.value = null
            // A newer load, switch, new or pause superseded the transfer: nothing to say.
            val superseded = (o as? Outcome.Sent)?.let { store.state.value.failed?.takeIf { f -> f.commandId == it.commandId }?.reason == "superseded" } == true
            if (!ok && !superseded) android.widget.Toast.makeText(app, "${if (device.deviceId == deviceId) DeviceHeader.ownLabel() else device.deviceName} didn't respond",
                android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * The app quits (swiped away while not playing here): once [release] (the lease's release, if any) is done or has
     * had [QUIT_WAIT_MS], the socket closes with 4000 "quit" (§7.9.16 step 9). Coming back to the front opens it again;
     * back in front or playing again before the release is done, the quit is off.
     */
    fun quit(release: kotlinx.coroutines.Job?) {
        // The queue paused here ends with the quit; the service clears it only when it is destroyed.
        pausedHere.value = false
        quitJob = scope.launch {
            if (!quitHolds(release, app.startedActivities, QUIT_WAIT_MS) { app.playbackActive.value || pausedHere.value }) return@launch
            // The process's own "hidden" comes 0.7 s after the last activity stopped; until then the socket would open again.
            app.transferGate.setVisible(false)
            link.quit()
            app.tailscale.idle()
        }
    }
    private var quitJob: kotlinx.coroutines.Job? = null

    /**
     * Nothing plays and the UI is hidden (deep sleep, the playback service's end): the socket closes at once (1000), then
     * the tunnel goes off. In this order: a socket still wanted would turn the tunnel on again. A quit on its way does both.
     */
    fun idle() {
        if (quitJob?.isActive == true) return
        pausedHere.value = false
        if (!app.transferGate.visible.value && !app.playbackActive.value && endGraceLeftMs() == 0L) link.setWanted(false)
        app.tailscale.idle()
    }

    /** The live queue's id (the Queues list's current row, the car's). */
    fun liveQueueId(): String? = store.state.value.queue?.id

    /** The Queues list's read (`GET /queues`, DJ queues left out, §10.1) into [SegnoApp.queueList]. */
    suspend fun readQueues() {
        val client = app.sessions.connected?.segno ?: return
        // A failed read leaves the list and its answer count alone: the list shows it offline (S5).
        val list = try { client.queues() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { return }
        app.queueList.update(list.value, list.serverTimeMs)
    }

    /**
     * `GET /live`, rendered in place, unless a `live.updated` came in while it was read: that one is newer (the
     * Mac's eventsApplied).
     */
    fun refresh() {
        scope.launch {
            val before = liveEvents
            val c = commands
            // An answer for a session that ended meanwhile belongs to nobody.
            c?.live()?.let { if (c !== commands) Unit else if (liveEvents == before) store.apply(LiveInput.Updated(it, SystemClock.elapsedRealtime())) else log("GET /live older than an event: dropped") }
        }
    }
    @Volatile private var liveEvents = 0L

    /** Routed commands are carried out one at a time, in the order Segno sent them. */
    private val commandQueue = kotlinx.coroutines.channels.Channel<ConnectEvent.Command>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    init {
        scope.launch {
            for (c in commandQueue) {
                val run = executor
                if (run == null) log("command ${c.command.action}: no playback service, dropped")
                else try { run(c.command, c.serverTimeMs) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { log("command ${c.command.action}: ${e.javaClass.simpleName}") }
            }
        }
    }

    /**
     * A `queue.command` arrived in this session (a routed start may be on its way to the holder). A routed pause or
     * next aimed at a stale holder (someone on the Mac controlling the phantom) counts too and so blocks the release: the
     * safe side, the lease then runs out.
     */
    @Volatile var commandReceived = false
        private set

    // ---- ConnectSink ----

    // Every (re)connect reads the live view fresh (GET /live), whatever the replay brings: after a long outage the
    // replay may be a `resync` or nothing at all.
    override fun opened() { store.apply(LiveInput.Opened); refresh() }
    override fun dropped() { store.apply(LiveInput.Dropped) }
    override fun contactLost(lastContactAtMs: Long) { store.apply(LiveInput.ContactLost(lastContactAtMs)) }

    override fun event(event: ConnectEvent) {
        when (event) {
            is ConnectEvent.Live -> { liveEvents++; store.apply(LiveInput.Updated(event.snapshot, SystemClock.elapsedRealtime())) }
            is ConnectEvent.Command -> { commandReceived = true; commandQueue.trySend(event) }
            is ConnectEvent.Result -> {
                store.apply(LiveInput.Result(event.result))
                log("command ${event.result.commandId.take(8)} ${if (event.result.done) "done" else "failed"}")
            }
            is ConnectEvent.Userdata -> {
                store.apply(LiveInput.Userdata(event.update))
                app.applyUserdata(event.update)
            }
            ConnectEvent.Resync -> { app.librarySync.trigger(); refresh() }
            ConnectEvent.LibraryChanged -> app.librarySync.trigger()
            // BP-CONN-28: the full point (or its delete) into the index in place; the feed stays the final word.
            is ConnectEvent.ResumeChanged -> app.applyResume(event)
            is ConnectEvent.Hello, ConnectEvent.Ignored -> Unit
        }
    }

    /** Another account signed in ([key]): what a cut-short sign-out left of the earlier ones goes. */
    fun forgetOthers(key: String) { prefs.edit().apply { (prefs.all.keys - key).forEach { remove(it) } }.apply() }

    /**
     * Sign-out, or another account is about to be shown: nothing of this account's live view stays, and nothing of it
     * arrives any more ([sessionChanged] starts the next session from scratch).
     */
    fun forget() {
        val key = accountKey
        link.detach()
        commands = null
        accountKey = null
        key?.let { prefs.edit().remove(it).apply() }
        store.apply(LiveInput.Reset)
    }

    private companion object { const val CAR_WINDOW_MS = 2_000L; const val CLOSE_GRACE_MS = 5_000L; const val END_GRACE_MS = 10_000L; const val TRANSFER_SLACK_MS = 4_000L; const val QUIT_WAIT_MS = 2_000L }

    fun log(line: String) {
        if (!io.github.segno_app.android.diag.BatteryLog.ENABLED) return
        android.util.Log.i("SegnoConnect", line)
        io.github.segno_app.android.diag.BatteryLog.reach("connect $line")
    }
}

/**
 * Whether a quit still holds once [release] is done and the last activity stopped (both within [waitMs]): not when an
 * activity is on screen again ([startedActivities]) or something plays or waits paused here ([busy]).
 */
internal suspend fun quitHolds(release: kotlinx.coroutines.Job?, startedActivities: StateFlow<Int>, waitMs: Long, busy: () -> Boolean): Boolean {
    kotlinx.coroutines.withTimeoutOrNull(waitMs) { release?.join(); startedActivities.first { it == 0 } }
    return startedActivities.value == 0 && !busy()
}

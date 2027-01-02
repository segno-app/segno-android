package io.github.segno_app.android.connect

import android.content.Context
import android.os.SystemClock
import io.github.segno_app.android.SegnoApp
import io.github.segno_app.android.session.Session
import io.github.segno_app.android.session.SessionState
import io.github.segno_app.core.connect.*
import io.github.segno_app.core.segno.DeviceHeader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * Segno Connect v2 host in the app: owns [ConnectLink], persisted [LiveStore], the shared Rust
 * [ConnectMachine] (`segno-core`), and [commands] for every control.
 */
class ConnectHost(private val app: SegnoApp, private val scope: CoroutineScope) : ConnectSink {
    private val prefs = app.getSharedPreferences("connect", Context.MODE_PRIVATE)
    @Volatile private var accountKey: String? = null

    val store = LiveStore(persist = { text ->
        accountKey?.let { key ->
            prefs.edit().apply { if (text == null) remove(key) else putString(key, text) }.apply()
        }
    })

    /** Active session's Connect v2 runtime machine (`segno-core`). */
    @Volatile var machine: ConnectMachine? = null
        private set

    /** The connected session's commands; null without one. */
    @Volatile var commands: LiveCommands? = null
        private set

    @Volatile var deviceId: String? = null
        private set

    /** Active playback player attached by [ConnectPlayback] while the service runs. */
    @Volatile private var attachedPlayer: HolderPlayer? = null

    /** A command from another screen replaces the live queue: the playback service clears its add Undo history. */
    @Volatile var queueReplaced: (() -> Unit)? = null

    /** Cold service / Bluetooth / headset / car resumption Play handler set by [ConnectPlayback]. */
    @Volatile var resumePlay: ((here: Boolean) -> Unit)? = null

    /** Cold Play offline start hook set by [ConnectPlayback]. */
    @Volatile var ownStart: (() -> Unit)? = null

    /** The last command from a car host (Android Auto): Play/start from the car targets this device. */
    @Volatile private var carAtMs = 0L
    fun carCommand() { carAtMs = SystemClock.elapsedRealtime() }
    fun carRequest(): Boolean = SystemClock.elapsedRealtime() - carAtMs < CAR_WINDOW_MS

    private val link = ConnectLink(
        scope = scope,
        clock = SystemClock::elapsedRealtime,
        open = { since, pingMs, listener -> app.sessions.connected?.segno?.events(since, pingMs, listener) },
        ensureServer = { app.tailscale.ensure() },
        sink = this,
        log = ::log,
    )

    private var playedThisProcess = false
    private val wsWantedByMachine = MutableStateFlow(false)

    fun attachPlayer(player: HolderPlayer?) {
        attachedPlayer = player
        machine?.attachPlayer(player)
    }

    fun start() {
        scope.launch {
            app.sessions.state.map { (it as? SessionState.Connected)?.session }.distinctUntilChangedBy { it?.token }.collect(::sessionChanged)
        }
        scope.launch {
            combine(app.transferGate.visible, app.playbackActive, wsWantedByMachine, app.sessions.state) { shown, active, machineWants, state ->
                Triple(shown, active || machineWants, state is SessionState.Connected && state.session.deviceId != null)
            }.collectLatest { (_, _, signedIn) ->
                val shown = app.transferGate.visible.value
                val playing = app.playbackActive.value
                val machineWants = wsWantedByMachine.value
                if (playing) playedThisProcess = true
                if (shown) app.tailscale.wanted()
                machine?.foreground(shown)
                val wanted = signedIn && (shown || playing || machineWants)
                if (!wanted && signedIn) {
                    kotlinx.coroutines.delay(CLOSE_GRACE_MS)
                }
                link.setWanted(wanted)
                if (!shown && !playing && !playedThisProcess) app.tailscale.idle()
            }
        }
        scope.launch {
            app.networkRecovered.collect {
                link.networkChanged()
                machine?.networkUp()
            }
        }
        scope.launch {
            app.playbackActive.collect { playing ->
                if (playing && !link.isOpen && app.sessions.state.value is SessionState.Connected) {
                    link.networkChanged()
                }
            }
        }
        scope.launch {
            app.reachability.state.map { it.reachable }.distinctUntilChanged().drop(1).collect { reachable ->
                if (reachable) {
                    if (!link.isOpen) link.networkChanged()
                    machine?.networkUp()
                }
            }
        }
        scope.launch { app.transferGate.visible.collect { if (it && link.isOpen) refresh() } }
    }

    private fun sessionChanged(session: Session?) {
        machine?.close()
        machine = null
        wsWantedByMachine.value = false
        link.reset()
        deviceId = session?.deviceId
        val key = session?.accountKey
        if (key != accountKey) {
            accountKey = key
            store.load(key?.let { prefs.getString(it, null) })
        }
        if (session != null && session.deviceId != null) {
            val transport = session.segno.connectTransport()
            val outboxFile = File(app.applicationInfo.dataDir, "files/plays-v2-${session.accountKey}.json")
            val outbox = FileOutboxStorage(outboxFile)
            val created = ConnectMachine(
                deviceId = session.deviceId,
                scope = scope,
                transport = transport,
                store = store,
                outboxStorage = outbox,
                monotonicMs = SystemClock::elapsedRealtime,
                wallMs = System::currentTimeMillis,
                onOpenWs = { wsWantedByMachine.value = true; link.setWanted(true) },
                onCloseWs = { code ->
                    wsWantedByMachine.value = false
                    if (code == ConnectLink.QUIT_CODE) link.quit()
                    else if (!app.transferGate.visible.value && !app.playbackActive.value) link.setWanted(false)
                },
                onUnauthorized = { scope.launch { app.sessions.segnoUnauthorized(session.token) } },
                onPlaysAccepted = { app.librarySync.trigger() },
                log = ::log,
            )
            created.attachPlayer(attachedPlayer)
            created.start()
            machine = created
            commands = LiveCommands(transport, ::log) { _, bodyJson, once -> created.press(bodyJson, once) }
        } else {
            commands = null
        }
    }

    /** Every Connect command goes out in serialized order. */
    val serial = kotlinx.coroutines.sync.Mutex()

    /** Sends a command from any UI screen (artist menu, Queues list, etc.). False without a session. */
    fun run(replaces: Boolean = false, block: suspend (LiveCommands) -> Outcome): Boolean {
        val c = commands ?: return false
        if (replaces) queueReplaced?.invoke()
        scope.launch { serial.withLock { block(c) } }
        return true
    }

    /** The device a transfer is currently targeting (for chip spinner). */
    val pendingTransfer = MutableStateFlow<String?>(null)
    private var transferJob: kotlinx.coroutines.Job? = null

    /** "Play on" sheet tap: single-step Connect v2 `transfer` command. */
    fun transfer(device: LiveDevice) {
        val c = commands ?: return
        transferJob?.cancel()
        pendingTransfer.value = device.deviceId
        transferJob = scope.launch {
            val o = serial.withLock { c.transfer(device.deviceId) }
            val ok = o is Outcome.Applied
            pendingTransfer.value = null
            if (!ok) {
                android.widget.Toast.makeText(
                    app,
                    "${if (device.deviceId == deviceId) DeviceHeader.ownLabel() else device.deviceName} didn't respond",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    /** Headphone disconnect (`ACTION_AUDIO_BECOMING_NOISY`): stops locally and sets output inhibition. */
    fun pauseHere() {
        machine?.pauseHere()
    }

    /** True while local playback is inhibited after a headphone disconnect. */
    fun isOutputInhibited(): Boolean = machine?.outputInhibited() == true

    /** Car requests and explicit local taps while headphone-inhibited (when nobody else plays) target this device. */
    fun localIntentHere(): Boolean {
        if (carRequest()) return true
        if (!isOutputInhibited()) return false
        val ap = store.state.value.activePlayer
        return ap == null || ap.deviceId == deviceId
    }

    /** Explicit app quit: waits briefly for [release], then closes the WS with 4000 "quit". */
    fun quit(release: kotlinx.coroutines.Job?) {
        quitJob = scope.launch {
            if (!quitHolds(release, app.startedActivities, QUIT_WAIT_MS) { app.playbackActive.value }) return@launch
            app.transferGate.setVisible(false)
            link.quit()
            app.tailscale.idle()
        }
    }
    private var quitJob: kotlinx.coroutines.Job? = null

    /** Nothing plays and UI is hidden (deep sleep / service exit): close socket and idle tunnel. */
    fun idle() {
        if (quitJob?.isActive == true) return
        if (!app.transferGate.visible.value && !app.playbackActive.value && !wsWantedByMachine.value) link.setWanted(false)
        app.tailscale.idle()
    }

    fun liveQueueId(): String? = store.state.value.queue?.id

    /** Refreshes the Queues list (`GET /queues?include=runs`). */
    suspend fun readQueues() {
        val client = app.sessions.connected?.segno ?: return
        val list = try { client.queues() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { return }
        app.queueList.update(list.value, list.serverTimeMs)
    }

    /** Requests a fresh `GET /api/v1/live` via `segno-core`. */
    fun refresh() {
        machine?.networkUp()
    }

    // ---- ConnectSink ----

    override fun opened() {
        store.apply(LiveInput.Opened)
        machine?.wsConnected()
    }

    override fun dropped(explicitQuit: Boolean) {
        store.apply(LiveInput.Dropped)
        machine?.wsDisconnected(explicitQuit)
    }

    override fun contactLost(lastContactAtMs: Long) {
        store.apply(LiveInput.ContactLost(lastContactAtMs))
    }

    override fun rawFrame(text: String) {
        machine?.wsFrame(text)
    }

    override fun event(event: ConnectEvent) {
        when (event) {
            is ConnectEvent.Userdata -> {
                store.apply(LiveInput.Userdata(event.update))
                app.applyUserdata(event.update)
            }
            ConnectEvent.Resync -> app.librarySync.trigger()
            ConnectEvent.LibraryChanged -> app.librarySync.trigger()
            is ConnectEvent.ResumeChanged -> app.applyResume(event)
            is ConnectEvent.Live, is ConnectEvent.Hello, ConnectEvent.Ignored -> Unit
        }
    }

    fun forgetOthers(key: String) { prefs.edit().apply { (prefs.all.keys - key).forEach { remove(it) } }.apply() }

    fun forget() {
        val key = accountKey
        machine?.signOut()
        machine?.close()
        machine = null
        wsWantedByMachine.value = false
        link.detach()
        commands = null
        accountKey = null
        key?.let { prefs.edit().remove(it).apply() }
        store.apply(LiveInput.Reset)
    }

    private companion object {
        const val CAR_WINDOW_MS = 2_000L
        const val CLOSE_GRACE_MS = 5_000L
        const val QUIT_WAIT_MS = 2_000L
    }

    fun log(line: String) {
        if (!io.github.segno_app.android.diag.BatteryLog.ENABLED) return
        android.util.Log.i("SegnoConnect", line)
        io.github.segno_app.android.diag.BatteryLog.reach("connect $line")
    }
}

internal suspend fun quitHolds(
    release: kotlinx.coroutines.Job?,
    startedActivities: StateFlow<Int>,
    waitMs: Long,
    busy: () -> Boolean,
): Boolean {
    kotlinx.coroutines.withTimeoutOrNull(waitMs) { release?.join(); startedActivities.first { it == 0 } }
    return startedActivities.value == 0 && !busy()
}

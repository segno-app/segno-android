package io.github.segno_app.android

import android.app.ActivityManager
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.Player
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.playback.PlaybackConnection
import io.github.segno_app.android.playback.PlaybackService
import io.github.segno_app.core.segno.DeviceHeader
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.MultipleFailureException
import org.junit.runners.model.Statement
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * docs/rules/devices.md "QA-Segno is shared state" (with Segno's "How the restore works"): a test
 * that plays on QA-Segno leaves its live queue, its queue list and album resume points as it found them. Declare it
 * outermost, `@get:Rule(order = 0) val qa = SegnoQaState()`, and call [albums] with every album the test will play before
 * it plays. Inert when the run has no QA-Segno login.
 *
 * - **No queue is ever created there** (Segno's 20-queue cap, api-v1 §7.8, deletes the oldest queue on every `load` and
 *   `new`, and nothing brings it back): no app Play, Continue, album or artist play, shuffle, and no clearing of the
 *   player (that is `new`). A test that needs a queue calls [useTestQueue]: it fills the one fixed [TEST_QUEUE_ID] with
 *   `/live/edit` and makes it live; the test then signs in and resumes the live queue.
 * - Before the test: records the live queue (songs, index, position, state, lease), every queue id (`GET /queues?station=all`,
 *   DJ queues included), the test queue's songs and version, and the album resume points (the
 *   `GET /albums?sort=recent&progress=unfinished` shelf plus every [BASELINE] album's own point); writes the record to logcat and the
 *   instrumentation output (ids and ms only, never the address or a credential), and fails early with "QA-Segno not at
 *   baseline: …" when it differs from [BASELINE] (a held lease, a queue id outside [QUEUE_IDS], a missing test queue).
 *   A baseline queue that is gone is only logged (Segno's daily cleanup). QA-Segno unreachable at the start is a skip.
 *   The restore target is the record, not the constant.
 * - Cleanup: pauses (the app's MediaController, `live/command pause`), lets the app's in-flight Connect commands finish,
 *   stops the playback service and signs the app out, waits until no player is present (none online, then more than
 *   Segno's 5 s presence grace: a non-player's switch is otherwise routed to that device, which starts playing it,
 *   §7.9.4) and no lease is held (up to the lease TTL plus grace). Only when every one of those steps worked, the test
 *   queue's songs go back to the record (`/live/edit`, only when they differ, only while the test queue is verified
 *   live). The `switch` back to the recorded live queue and the `jump` (if the index or position still differ) run on
 *   every path where no player is present, also after a failed edit; then it re-reads and compares, the queue ids
 *   exactly. A record of "after" is always attempted.
 *   Resume points and plays cannot be written by a client (§8): a changed point fails the test; the maintainer restores
 *   QA-Segno. No retry loop.
 *
 * Why the cleanup also runs when a test times out: JUnit nests a test's statements. `@Test(timeout)` (FailOnTimeout)
 * wraps only the method body: it runs the body in a "Time-limited test" thread and, when the time is up, interrupts that
 * thread and throws TestTimedOutException in the thread evaluating it. `@Before`/`@After` and every rule are outside that
 * statement, so this rule's cleanup (after `test.evaluate()`, which every throwable leaves through the catch) runs on the
 * runner's thread for a pass, a failed assertion, any exception (a Compose idle or waitUntil timeout is one), a skip and a
 * timeout. After a timeout the interrupted body may still be in its own `finally`: the cleanup first waits for it (one
 * 15 s deadline for all such threads) and reports one that is still running. Order 0 puts it outside the Compose rule, so
 * the activity is gone before the cleanup pauses. Not covered: a killed process (instrumentation crash, force-stop, the
 * host's 540 s cap: keep `@Test(timeout)` at 360 s or less, the cleanup itself may take up to about 3 min); then the
 * "before" record in the log is what the maintainer restores from.
 */
class SegnoQaState(
    /** Which tests of the class play on QA-Segno (the others, e.g. fake-server tests in the same class, are left alone). */
    private val applies: (Description) -> Boolean = { true },
) : TestRule {
    /**
     * The live queue as `GET /live` has it. [queueId] null: not compared. [lastPlayer] (`GET /live`
     * `lastPlayer`) is logged, never compared: edits and switches keep it, only `new` clears it.
     */
    data class Queue(val queueId: String?, val items: List<String>, val index: Int, val positionMs: Long, val state: String,
                     val leaseDevice: String?, val lastPlayer: String? = null) {
        override fun toString() =
            "queue=${queueId ?: "-"} items=$items index=$index positionMs=$positionMs state=$state lease=${leaseDevice ?: "none"}" +
                " lastPlayer=${lastPlayer ?: "none"}"
    }

    /** `GET /live`: the live queue, the players online, and who a non-player's start or switch goes to ([playTarget]). */
    class Live(val queue: Queue?, val online: List<String>, val playTarget: String?, val lastPlayerOnline: Boolean) {
        /** Every sign of a player present: one online, a play target, the last player online. */
        val present get() = online + listOfNotNull(playTarget?.let { "play target $it" },
            queue?.lastPlayer?.takeIf { lastPlayerOnline }?.let { "last player $it" })
    }

    /** What [quiet] got done: [all] every step (edits wait for it), [absent] no player present (a switch waits for it). */
    private class Quiet(val all: Boolean, val absent: Boolean)

    /** An album resume point (api-v1 §8). [songId] null (the baseline): not compared. */
    data class Point(val index: Int, val songId: String?, val positionMs: Long) {
        override fun toString() = "index=$index song=${songId ?: "-"} positionMs=$positionMs"
    }

    /** [TEST_QUEUE_ID] as `GET /queues/{id}` has it. */
    data class TestQueue(val items: List<String>, val version: Long) {
        override fun toString() = "items=$items version=$version"
    }

    /**
     * [queue] null: the user has no live queue. [points]: album id to its point, null where it has none. [queueIds]: every
     * queue, every DJ queue included (`?station=all`); [testQueue] null: it is gone. [atMs]: wall-clock time of the read.
     */
    class Record(val queue: Queue?, val points: Map<String, Point?>, val playersOnline: List<String> = emptyList(),
                 val queueIds: Set<String> = emptySet(), val testQueue: TestQueue? = null,
                 val atMs: Long = System.currentTimeMillis()) {
        override fun toString() = "live ${queue ?: "none"}" + points.entries.joinToString("") { "\n  ${it.key}: ${it.value ?: "none"}" } +
            "\n  queues (${queueIds.size}): ${queueIds.sorted()}\n  test queue $TEST_QUEUE_ID: ${testQueue ?: "gone"}" +
            if (playersOnline.isEmpty()) "" else "\n  players online: $playersOnline"
    }

    /** Our own failure text (ids, ms, status codes): the only text that reaches a failure, never an exception's message. */
    private open class QaProblem(val text: String) : AssertionError(text)
    private class Unreachable(val call: String) : QaProblem("QA-Segno unreachable ($call)")

    companion object {
        private const val TAG = "SegnoQaState"
        private const val POSITION_SLACK_MS = 1_000L
        /** A signed-out app's push connection, plus Segno's 5 s online grace (§7.9.7). */
        private const val OFFLINE_WAIT_MS = 15_000L
        /**
         * More than Segno's 5 s presence grace after the last player went offline: a device
         * disconnected under 5 s ago still counts, and a non-player's switch is routed to it and starts playback there.
         */
        private const val PRESENT_GRACE_MS = 6_000L
        /**
         * A lease the app's sign-out left: the holder's last write plus the 70 s TTL, expired at `expiresAt` on Segno's
         * timer (§7.9.4, BP-LEASE-01), with slack. Not enough when QA-Segno restarts meanwhile: a restart gives a valid
         * lease a fresh TTL.
         */
        private const val LEASE_WAIT_MS = 80_000L
        /** The app's Connect commands already under way (one at a time, each bounded by the app). */
        private const val COMMANDS_WAIT_MS = 15_000L
        /** One deadline for every cut-off test body. */
        private const val BODY_WAIT_MS = 15_000L
        private const val RESUME_PAGES = 20

        // QA-Segno's queues (docs/rules/devices.md "Baseline"): the only place to edit.
        /** The live queue of the baseline. */
        const val LIVE_QUEUE_ID = "q_NzdrvWIL5qez"
        /** "Android test queue": the one queue tests fill ([useTestQueue]); empty, paused, not live, no lease. */
        const val TEST_QUEUE_ID = "q_GHTPKLbD-3t0"
        /**
         * Every other queue of the baseline (the 04:30 backup), oldest first: the "Unrated" DJ queue (listed with
         * `station=all`), 15 Gapless queues, five more, the live queue. Segno's
         * daily cleanup deletes idle ones (14 days; finished ones after 2), so a missing one is only logged.
         */
        val QUEUE_IDS = setOf(
            "q_kNlqEN2sKH4I",
            "q_R1OVGSkSrUtH", "q_P-ECPRHKyybE", "q_LN9ZolTio53T", "q_yJF172Ia7mmE", "q_ht2Ula09SdNu", "q_x6yMdksSDq_r",
            "q_pHHQ2DVKrgBl", "q_Jhz5-U8f8KWr", "q_LxVEWINfOZ_G", "q_KXQi67u3UFc8", "q_Z7Fz3wlf8BiA", "q_P8RTZ5ZXEMxf",
            "q_59Du0Z_oGXsj", "q_aBS9aHt8cYya", "q_-bS2FJffxidx",
            "q_HpdbmHgauAZs", "q_4lyViOoyTDzW", "q_Ckj-PuZt8Pi6", "q_D5Pl2XufLlvu", "q_tGlkpqVCSdOL",
            LIVE_QUEUE_ID,
        )

        /**
         * QA-Segno's baseline (docs/rules/devices.md). "Song 1" is the first song (index 0). The
         * SV8 point matches the live queue: while the queue holds SV8's songs, SV8 is not in Continue Listening (BP-CONN-22).
         */
        val BASELINE = Record(
            Queue(LIVE_QUEUE_ID, listOf("so_ivic3zfVR9q3", "so_7qhxIsJbS8ri", "so_b8PtNd7x_njE"), index = 0, positionMs = 1452,
                state = "paused", leaseDevice = null),
            linkedMapOf(
                "al_SV8nRfv0dg_H" to Point(0, null, 1452),
                "al_I7CSqzxGtpCD" to Point(1, null, 0),
                "al_Hxiru4V3eMOA" to Point(0, null, 8000),
            ),
        )
    }

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    @Volatile private var api: Api? = null
    @Volatile private var started: Record? = null
    private val points = LinkedHashMap<String, Point?>()

    /** Records the resume points of [ids] before the test plays them; the cleanup checks they are unchanged. */
    fun albums(vararg ids: String) {
        val api = api ?: return
        val fresh = synchronized(points) { ids.filter { it !in points } }
        if (fresh.isEmpty()) return
        val recorded = fresh.associateWith { api.point(it) }
        synchronized(points) { points.putAll(recorded) }
        note("albums: " + recorded.entries.joinToString { "${it.key}: ${it.value ?: "none"}" })
    }

    /** True when [albumId] had a resume point when the test started: any playback there moves it (avoid such albums). */
    fun hasResumePoint(albumId: String): Boolean = synchronized(points) { points[albumId] != null }

    /**
     * The test's queue (docs/rules/devices.md: tests never create one): signs the app out as the cleanup does, waits until
     * no player is online and no lease is held, makes [TEST_QUEUE_ID] live (`switch`) and replaces its songs with
     * [songIds] (`/live/edit` `remove`, `append`; §7.9.6, accepted from this non-player). The test then signs in again and
     * resumes the live queue. Returns the songs as Segno has them. The cleanup puts the recorded songs back.
     */
    fun useTestQueue(songIds: List<String>): List<String> = fillTestQueue(JSONObject().put("songIds", JSONArray(songIds)))

    /** [useTestQueue] with an artist's songs as Segno lists them (`append {artistId, order}`, the code `load` uses, §7.9.6). */
    fun useTestQueue(artistId: String, order: String): List<String> =
        fillTestQueue(JSONObject().put("artistId", artistId).put("order", order))

    private fun fillTestQueue(songs: JSONObject): List<String> {
        val api = api ?: throw QaProblem("useTestQueue outside a QA-Segno run (no SegnoQaState login)")
        val problems = mutableListOf<String>()
        // Every step of quiet, or nothing: a failed sign-out or a player still present makes the switch and edits unsafe.
        if (!quiet(api, problems).all) throw QaProblem("test queue not filled: ${problems.joinToString("; ")}")
        val current = api.testQueue() ?: throw QaProblem("test queue $TEST_QUEUE_ID is gone: ask the maintainer for a new one (never create one)")
        if (api.live().queue?.queueId != TEST_QUEUE_ID) api.switchTo(TEST_QUEUE_ID)
        // A failure from here leaves the test queue live: the cleanup switches back (it runs after the test body).
        val player = api.live().queue?.lastPlayer
        api.replaceSongs(current.items, null)
        api.edit(songs.put("op", "append"))
        val filled = api.testQueue() ?: throw QaProblem("test queue $TEST_QUEUE_ID is gone after the edit")
        val live = api.live().queue
        lastPlayerChanged(player, live?.lastPlayer)?.let { throw QaProblem(it) }
        note("test queue $TEST_QUEUE_ID filled: $filled, live ${live ?: "none"}")
        return filled.items
    }

    /** Edits keep the last player: it is the one before them or none; anything else means a device played. */
    private fun lastPlayerChanged(before: String?, after: String?): String? =
        if (after == null || after == before) null else "last player $after during the test queue's edits, was ${before ?: "none"}"

    override fun apply(test: Statement, description: Description): Statement = object : Statement() {
        override fun evaluate() {
            // Not a QA-Segno run, or not a QA-Segno test: nothing shared to guard.
            val login = SegnoQa.login()?.takeIf { applies(description) } ?: return test.evaluate()
            if (TEST_QUEUE_ID.isBlank() || QUEUE_IDS.isEmpty()) throw QaProblem("QA-Segno baseline not filled in (SegnoQaState.QUEUE_IDS, TEST_QUEUE_ID)")
            val api = Api(login)
            // Unreachable at the start is the runner's skip (as SegnoQa.signIn); an HTTP error is a failure.
            try { api.signIn() } catch (_: Unreachable) { assumeTrue("QA-Segno not reachable", false) }
            try {
                val before = api.record(BASELINE.points.keys)
                log("${description.methodName} before", before)
                val gone = QUEUE_IDS - before.queueIds
                if (gone.isNotEmpty()) note("baseline queues gone (Segno's daily cleanup, not a failure): ${gone.sorted()}")
                val unknown = before.queueIds - QUEUE_IDS - TEST_QUEUE_ID
                val problems = queueDiff(BASELINE.queue!!, before.queue, lease = true) +
                    pointsDiff(BASELINE.points, before.points, BASELINE.points.keys) +
                    listOfNotNull(
                        if (unknown.isNotEmpty()) "queues outside the baseline (someone created a queue): ${unknown.sorted()}" else null,
                        if (before.testQueue == null) "test queue $TEST_QUEUE_ID is gone: ask the maintainer for a new one (never create one)" else null,
                    )
                if (problems.isNotEmpty()) throw QaProblem("QA-Segno not at baseline: ${problems.joinToString("; ")}\nrecorded: $before")
                started = before
                synchronized(points) { points.clear(); points.putAll(before.points) }
                this@SegnoQaState.api = api
                val errors = mutableListOf<Throwable>()
                try { test.evaluate() } catch (t: Throwable) { errors += t }
                // Always reached: test.evaluate() returns, or throws into the catch above (timeouts included, see the class doc).
                try { restore(api, description) } catch (t: Throwable) { errors += t }
                MultipleFailureException.assertEmpty(errors)
            } finally {
                this@SegnoQaState.api = null
                api.signOut()
            }
        }
    }

    private fun restore(api: Api, description: Description) {
        val recorded = started!!
        val before = Record(recorded.queue, synchronized(points) { LinkedHashMap(points) }, queueIds = recorded.queueIds,
            testQueue = recorded.testQueue, atMs = recorded.atMs)
        val problems = mutableListOf<String>()
        attempt(problems, "cleanup") {
            val bodyDone = awaitTimedOutBodies()
            if (!bodyDone) problems += "a timed-out test body was still running"
            val quiet = quiet(api, problems)
            // Edits only when no test body runs and every step of quiet worked, and only on the verified test queue (Api.edit).
            if (bodyDone && quiet.all) attempt(problems, "test queue restore") { restoreTestQueue(api, before.testQueue, problems) }
            // Back to the recorded live queue on every path where no player is present, a failed edit included.
            val target = before.queue
            if (target?.queueId != null) attempt(problems, "switch back") { switchBack(api, target, quiet.absent, problems) }
        }
        // Always attempted, so a failure above still shows what QA-Segno looks like now.
        var after: Record? = null
        attempt(problems, "after record") { after = api.record(before.points.keys) }
        after?.let { now ->
            val target = before.queue
            if (target != null) {
                // A lease still held (it runs out by TTL, nothing here can end it) is reported too, never passed silently.
                problems += queueDiff(target.copy(state = if (target.state == "playing") "paused" else target.state), now.queue, lease = true)
            } else if (now.queue != null) problems += "a live queue appeared"
            problems += pointsDiff(before.points, now.points, before.points.keys + now.points.keys)
            problems += queueIdsDiff(before, now)
            if (now.testQueue?.items != before.testQueue?.items)
                problems += "test queue $TEST_QUEUE_ID ${now.testQueue ?: "gone"}, expected ${before.testQueue ?: "gone"}"
        }
        log("${description.methodName} after", after)
        if (problems.isNotEmpty()) throw QaProblem("QA-Segno not restored (the maintainer restores it, never by hand): " +
            "${problems.joinToString("; ")}\nbefore: $before\nafter: ${after ?: "unknown"}")
    }

    /** [block], its failure as one text in [problems] (our own text, or the exception's class: never its message). */
    private inline fun attempt(problems: MutableList<String>, what: String, block: () -> Unit) {
        try { block() } catch (e: QaProblem) { problems += e.text } catch (e: Throwable) { problems += "$what failed (${e.javaClass.simpleName})" }
    }

    /** The test queue's songs back to [want] (an edit acts on the live queue: the test queue becomes live first). */
    private fun restoreTestQueue(api: Api, want: TestQueue?, problems: MutableList<String>) {
        val test = api.testQueue() ?: return // gone: the comparison reports it
        if (want == null || test.items == want.items) return
        if (api.live().queue?.queueId != TEST_QUEUE_ID) api.switchTo(TEST_QUEUE_ID)
        val player = api.live().queue?.lastPlayer
        api.replaceSongs(test.items, want.items)
        lastPlayerChanged(player, api.live().queue?.lastPlayer)?.let { problems += it }
    }

    /**
     * `switch` back to [target] if another queue is live, then `jump` if its place still differs: only with no player
     * present ([absent], else checked again here), as a switch from a non-player is routed to a present device and starts
     * playback there (§7.9.4). Never an `index` for an empty queue (Segno answers 400).
     */
    private fun switchBack(api: Api, target: Queue, absent: Boolean, problems: MutableList<String>) {
        var live = api.live().queue
        val needsSwitch = live?.queueId != target.queueId
        val needsJump = { q: Queue? -> q != null && q.queueId == target.queueId && target.items.isNotEmpty() &&
            (q.index != target.index || abs(q.positionMs - target.positionMs) > POSITION_SLACK_MS) }
        if (!needsSwitch && !needsJump(live)) return
        if (!absent && !awaitAbsent(api, problems)) {
            problems += "live queue left on ${live?.queueId ?: "none"}: a player is present (a switch would start playback there)"
            return
        }
        if (needsSwitch) {
            api.liveWithNoPlayer("switch back")
            val switch = JSONObject().put("action", "switch").put("queueId", target.queueId)
            if (target.items.isNotEmpty()) switch.put("index", target.index).put("positionMs", target.positionMs)
            api.command(switch, noPlayerOk = true)
            live = api.live().queue
        }
        if (needsJump(live)) {
            api.liveWithNoPlayer("jump")
            api.command(JSONObject().put("action", "jump").put("index", target.index)
                .put("songId", target.items.getOrNull(target.index)).put("positionMs", target.positionMs))
        }
    }

    /**
     * Pause, let the app's commands under way finish, stop the app and sign it out, wait until no player is present, then
     * until no lease is held. [Quiet.all] only when every step worked (edits wait for it); [Quiet.absent] when no player is
     * present (a switch waits for it). The reasons are in [problems].
     */
    private fun quiet(api: Api, problems: MutableList<String>): Quiet {
        val known = problems.size
        runCatching { pauseLocally() }.onFailure { problems += "local pause failed (${it.javaClass.simpleName})" }
        // A failed pause is reported; the app is still stopped and signed out.
        runCatching { api.pause() }.onFailure { problems += (it as? QaProblem)?.text ?: "pause failed (${it.javaClass.simpleName})" }
        runCatching { stopApp() }.onFailure { problems += (it as? QaProblem)?.text ?: "app sign-out failed (${it.javaClass.simpleName})" }
        if (!awaitAbsent(api, problems)) return Quiet(all = false, absent = false)
        val holder = awaitNoLease(api)
        if (holder != null) problems += "lease held by $holder after ${LEASE_WAIT_MS / 1000} s"
        return Quiet(all = problems.size == known, absent = true)
    }

    /**
     * No player present: none online, then more than Segno's 5 s presence grace, and still none
     * online, no play target and no last player online. False, with the reason in [problems], while one is.
     */
    private fun awaitAbsent(api: Api, problems: MutableList<String>): Boolean {
        val online = awaitNoPlayerOnline(api)
        if (online.isNotEmpty()) { problems += "player still online: $online"; return false }
        Thread.sleep(PRESENT_GRACE_MS)
        val present = api.live().present
        if (present.isNotEmpty()) { problems += "player present after the grace: $present"; return false }
        return true
    }

    /** Bounded: the app's push connection closes on sign-out; Segno counts a device online 5 s longer. The players online. */
    private fun awaitNoPlayerOnline(api: Api): List<String> {
        val deadline = SystemClock.elapsedRealtime() + OFFLINE_WAIT_MS
        while (true) {
            val online = api.live().online
            if (online.isEmpty() || SystemClock.elapsedRealtime() >= deadline) return online
            Thread.sleep(1_000)
        }
    }

    /**
     * The app's sign-out releases its leases (§3.1); one left (a logout that did not get through) runs out by TTL. Waits
     * for that, logs who held it, and returns the holder when it is still held at the end.
     */
    private fun awaitNoLease(api: Api): String? {
        val start = SystemClock.elapsedRealtime()
        var first: String? = null
        while (true) {
            val holder = api.live().queue?.leaseDevice
            if (holder == null) {
                if (first != null) note("lease held by $first cleared after ${(SystemClock.elapsedRealtime() - start) / 1000} s")
                return null
            }
            if (first == null) first = holder
            if (SystemClock.elapsedRealtime() - start >= LEASE_WAIT_MS) return holder
            Thread.sleep(2_000)
        }
    }

    /** A body cut off by its timeout may still be running its own `finally`: one shared deadline. False if one still runs. */
    private fun awaitTimedOutBodies(): Boolean {
        val deadline = SystemClock.elapsedRealtime() + BODY_WAIT_MS
        val bodies = Thread.getAllStackTraces().keys.filter { it.name == "Time-limited test" && it.isAlive && it !== Thread.currentThread() }
        for (body in bodies) body.join((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1))
        return bodies.none { it.isAlive }
    }

    /** The app's own player, when its service runs (a MediaController would otherwise start it just to pause it). */
    private fun pauseLocally() {
        val context = instrumentation.targetContext
        @Suppress("DEPRECATION") // still lists the caller's own services
        val running = context.getSystemService(ActivityManager::class.java).getRunningServices(Int.MAX_VALUE)
            .any { it.service.className == PlaybackService::class.java.name }
        if (!running) return
        var connection: PlaybackConnection? = null
        try {
            instrumentation.runOnMainSync { connection = PlaybackConnection(context) }
            val controller = connection!!.controller.get(5, TimeUnit.SECONDS)
            // Only pause: never clear or replace its items (with Segno Connect that is `new` or `load`, a new queue).
            instrumentation.runOnMainSync { controller.pause() }
        } finally {
            connection?.let { c -> instrumentation.runOnMainSync { c.close() } }
        }
    }

    /**
     * No player of ours may stay online: the service stops and the app signs out (closes its socket, releases its leases,
     * §3.1). The app sends its Connect commands one at a time under `ConnectHost.serial`, launched from the main thread: a
     * command still under way when the logout goes out can be granted a lease after it, so they finish first.
     */
    private fun stopApp() {
        val context = instrumentation.targetContext
        val app = context.applicationContext as SegnoApp
        val failures = mutableListOf<String>()
        // Guarded one by one: the service stops and the app signs out whatever came before.
        runCatching { instrumentation.waitForIdleSync() }.onFailure { failures += "idle sync failed (${it.javaClass.simpleName})" }
        val settled = runCatching { runBlocking { withTimeoutOrNull(COMMANDS_WAIT_MS) { app.connect.serial.withLock { } } } != null }
            .getOrDefault(false)
        if (!settled) failures += "app's Connect commands still under way after ${COMMANDS_WAIT_MS / 1000} s"
        try {
            context.stopService(Intent(context, PlaybackService::class.java))
        } finally {
            runBlocking { app.sessions.signOut() }
        }
        if (failures.isNotEmpty()) throw QaProblem(failures.joinToString("; "))
    }

    /** Exactly the recorded queue ids: a new one means a queue was created (and the cap deleted the oldest, §7.8). */
    private fun queueIdsDiff(before: Record, after: Record): List<String> {
        val added = after.queueIds - before.queueIds
        val missing = before.queueIds - after.queueIds
        if (added.isEmpty() && missing.isEmpty()) return emptyList()
        val cleanup = if (cleanupBetween(before.atMs, after.atMs)) " (Segno's 04:30 cleanup ran between before and after)" else ""
        return listOf("queue ids changed: added ${added.sorted()}, missing ${missing.sorted()}$cleanup")
    }

    /** Segno's daily cleanup (04:30 Europe/Berlin, BP-Q-03) fell between [fromMs] and [toMs]. */
    private fun cleanupBetween(fromMs: Long, toMs: Long): Boolean {
        val zone = java.time.ZoneId.of("Europe/Berlin")
        var day = java.time.Instant.ofEpochMilli(fromMs).atZone(zone).toLocalDate()
        val last = java.time.Instant.ofEpochMilli(toMs).atZone(zone).toLocalDate()
        while (!day.isAfter(last)) {
            val at = day.atTime(4, 30).atZone(zone).toInstant().toEpochMilli()
            if (at in fromMs..toMs) return true
            day = day.plusDays(1)
        }
        return false
    }

    private fun queueDiff(expected: Queue, actual: Queue?, lease: Boolean): List<String> {
        if (actual == null) return listOf("no live queue")
        return listOfNotNull(
            if (expected.queueId != null && actual.queueId != expected.queueId) "live queue ${actual.queueId}, expected ${expected.queueId}" else null,
            if (actual.items != expected.items) "items ${actual.items}, expected ${expected.items}" else null,
            if (actual.index != expected.index) "index ${actual.index}, expected ${expected.index}" else null,
            if (abs(actual.positionMs - expected.positionMs) > POSITION_SLACK_MS) "positionMs ${actual.positionMs}, expected ${expected.positionMs}" else null,
            if (actual.state != expected.state) "state ${actual.state}, expected ${expected.state}" else null,
            if (lease && expected.leaseDevice == null && actual.leaseDevice != null) "lease held by ${actual.leaseDevice}" else null,
        )
    }

    /** Points of [albums] that differ; a point that appeared or went counts too. */
    private fun pointsDiff(expected: Map<String, Point?>, actual: Map<String, Point?>, albums: Set<String>) = albums.mapNotNull { album ->
        val want = expected[album]
        val got = actual[album]
        val same = if (want == null || got == null) want == got
        else got.index == want.index && got.positionMs == want.positionMs && (want.songId == null || got.songId == want.songId)
        if (same) null else "resume point $album ${got ?: "none"}, expected ${want ?: "none"}"
    }

    private fun log(what: String, record: Record?) = note("$what: ${record ?: "unknown"}")

    private fun note(text: String) {
        Log.i(TAG, text)
        instrumentation.sendStatus(0, Bundle().apply { putString("qa-state", text) })
    }

    /**
     * The rule's own Segno session over plain HTTP (api-v1 §3.1, §7.9.3, §7.9.5, §8): a non-player (`Segno-Device` with
     * platform `script` and `player=0` on every call, §7.9.17) with one fixed device id per emulator role, so two roles
     * never revoke each other's token (a login with an existing id revokes its old token, §3.1). The test's own session
     * cannot be used: tests sign out in their own `finally`. Failures name the call and the status only: no URL, host,
     * token or exception message.
     */
    private class Api(private val login: SegnoQa.Login) {
        private val base = login.url.trimEnd('/')
        private var token: String? = null
        private val deviceId = "segno-cleanup-${InstrumentationRegistry.getArguments().getString("segnoTargetRole") ?: "local"}"

        /** §7.9.17: this script's identity; `player=0`, so Segno never routes Play, a transfer or `play_here` to it. */
        private val deviceHeader = DeviceHeader.complete(
            DeviceHeader.value(deviceId, "Segno QA cleanup", null, "1", appName = "Segno QA cleanup", platform = "script",
                app = "segno-android-tests"), kind = "other", player = false)

        fun signIn() {
            val device = JSONObject().put("id", deviceId)
            val body = JSONObject().put("username", login.user).put("password", login.password).put("device", device)
            val (code, answer) = call("POST", "/api/v1/auth/login", body)
            if (code != 200) throw QaProblem("QA-Segno login answered $code")
            token = answer?.optString("token")?.takeIf { it.isNotEmpty() } ?: throw QaProblem("QA-Segno login without a token")
        }

        fun signOut() { if (token != null) runCatching { call("POST", "/api/v1/auth/logout") }; token = null }

        fun record(albums: Collection<String>): Record {
            val live = live()
            val points = LinkedHashMap(shelf())
            for (album in albums) if (album !in points) points[album] = point(album)
            return Record(live.queue, points, live.online, queueIds(), testQueue())
        }

        /** `GET /live` (§7.9.3): the live queue, the players online, the play target and the last player. */
        fun live(): Live {
            val (code, body) = call("GET", "/api/v1/live")
            if (code != 200 || body == null) throw QaProblem("QA-Segno GET /live answered $code")
            val last = body.optJSONObject("lastPlayer")
            val q = body.optJSONObject("queue")
            val queue = q?.let {
                val playback = it.optJSONObject("playback")
                Queue(it.optString("id"), ids(it.optJSONArray("entries")), playback?.optInt("index") ?: 0, playback?.optLong("positionMs") ?: 0,
                    it.optString("state", "paused"), body.optJSONObject("activePlayer")?.optString("deviceId"), last?.optString("deviceId"))
            }
            val devices = body.optJSONArray("devices")
            val online = List(devices?.length() ?: 0) { devices!!.getJSONObject(it) }
                .filter { it.optBoolean("online") && it.optBoolean("canPlay") }
                .map { "${it.optString("deviceId")} (${it.optString("platform")})" }
            // "here" (nobody named) has null ids.
            val target = body.optJSONObject("playTarget")?.takeUnless { it.isNull("deviceId") }?.optString("deviceId")
            return Live(queue, online, target, last?.optBoolean("online") == true)
        }

        /** Every queue id: `GET /queues?station=all` (one unpaged list, §7.2, DJ queues included, §10.1). */
        fun queueIds(): Set<String> {
            val (code, body) = call("GET", "/api/v1/queues?station=all")
            if (code != 200 || body == null) throw QaProblem("QA-Segno GET /queues answered $code")
            val items = body.optJSONArray("items")
            return List(items?.length() ?: 0) { items!!.getJSONObject(it).optString("id") }.toSet()
        }

        /** [TEST_QUEUE_ID]'s songs and version; null when it is gone. */
        fun testQueue(): TestQueue? {
            val (code, body) = call("GET", "/api/v1/queues/$TEST_QUEUE_ID")
            if (code == 404) return null
            if (code != 200 || body == null) throw QaProblem("QA-Segno GET test queue answered $code")
            return TestQueue(ids(body.optJSONArray("entries")), body.optLong("itemsVersion"))
        }

        /**
         * `GET /live`, refused while a player is present: read again right before every switch and edit, as one can connect
         * during the lease wait, and a switch would then start playback there.
         */
        fun liveWithNoPlayer(what: String): Live {
            val live = live()
            if (live.present.isNotEmpty()) throw QaProblem("$what not sent: player present ${live.present}")
            return live
        }

        /** Makes [queueId] live; with no player online Segno answers `409 no_player` and it is live all the same (§7.9.7). */
        fun switchTo(queueId: String) {
            liveWithNoPlayer("switch")
            command(JSONObject().put("action", "switch").put("queueId", queueId), noPlayerOk = true)
        }

        /**
         * The live queue's songs [current] become [songs] (null or empty: none): `remove` all, with every one of the [current]
         * songs as its guard (Segno answers 409 index_mismatch otherwise), then `append`.
         */
        fun replaceSongs(current: List<String>, songs: List<String>?) {
            val live = liveWithNoPlayer("replace songs")
            if (live.queue?.queueId != TEST_QUEUE_ID || live.queue.items != current) throw QaProblem("test queue changed before edit")
            val (_, body) = call("GET", "/api/v1/live")
            val entries = body?.optJSONObject("queue")?.optJSONArray("entries")
            val entryIds = List(entries?.length() ?: 0) { entries!!.getJSONObject(it).getString("entryId") }
            if (entryIds.isNotEmpty()) edit(JSONObject().put("action", "edit_remove").put("entryIds", JSONArray(entryIds)))
            if (!songs.isNullOrEmpty()) edit(JSONObject().put("action", "edit_insert").put("songIds", JSONArray(songs)))
        }

        fun edit(edit: JSONObject) {
            val action = if (edit.optString("op") == "append") "edit_insert" else edit.optString("action")
            edit.remove("op")
            edit.put("action", action)
            if (liveWithNoPlayer("edit $action").queue?.queueId != TEST_QUEUE_ID) throw QaProblem("edit not sent: test queue is not live")
            val (code, answer) = call("POST", "/api/v1/live/command", edit)
            if (code != 200) throw QaProblem("QA-Segno edit $action answered $code")
            if (answer?.optJSONObject("live")?.optJSONObject("queue")?.optString("id") != TEST_QUEUE_ID)
                throw QaProblem("QA-Segno edit $action answered with another queue")
        }

        private fun ids(array: JSONArray?) = List(array?.length() ?: 0) { array!!.getJSONObject(it).getString("songId") }

        /** Continue Listening's album points: `GET /albums?sort=recent&progress=unfinished`, each item's `resume` (§4.5, §8; the
         *  now-playing album is in neither progress filter, so tracked albums are also read one by one). */
        private fun shelf(): Map<String, Point> {
            val points = LinkedHashMap<String, Point>()
            var cursor: String? = null
            repeat(RESUME_PAGES) {
                val page = "/api/v1/albums?sort=recent&progress=unfinished&limit=100" +
                    (cursor?.let { "&cursor=" + URLEncoder.encode(it, "UTF-8") } ?: "")
                val (code, body) = call("GET", page)
                if (code != 200 || body == null) throw QaProblem("QA-Segno GET /albums?sort=recent answered $code")
                val items = body.optJSONArray("items")
                for (i in 0 until (items?.length() ?: 0)) items!!.getJSONObject(i).let { album ->
                    resumePoint(album)?.let { points[album.optString("id")] = it }
                }
                cursor = body.optString("cursor").takeIf { body.optBoolean("hasMore") && it.isNotEmpty() } ?: return points
            }
            throw QaProblem("QA-Segno has more than $RESUME_PAGES pages of unfinished albums")
        }

        /** One album's own point: the Album's `resume` from `GET /albums/{id}?include=songs` (§4.5, §8); null when it has none. */
        fun point(album: String): Point? {
            val (code, body) = call("GET", "/api/v1/albums/$album?include=songs")
            if (code == 404) return null
            if (code != 200 || body == null) throw QaProblem("QA-Segno album $album answered $code")
            val obj = body.optJSONObject("album") ?: throw QaProblem("QA-Segno album $album answered without an album")
            return resumePoint(obj)
        }

        private fun resumePoint(album: JSONObject): Point? = album.optJSONObject("resume")?.let {
            Point(it.optInt("index"), it.optString("songId"), it.optLong("positionMs"))
        }

        /** With no player online there is nothing to pause: `409 no_player` is fine. */
        fun pause() = command(JSONObject().put("action", "pause"), noPlayerOk = true)

        /** 200 { live } (applied) or 202 (forwarded to the active player); with [noPlayerOk] also `409 no_player`, which still made the queue live (§7.9.7). */
        fun command(command: JSONObject, noPlayerOk: Boolean = false) {
            val (code, body) = call("POST", "/api/v1/live/command", command)
            val noPlayer = code == 409 && body?.optString("code") == "no_player"
            if (code != 200 && code != 202 && !(noPlayerOk && noPlayer)) throw QaProblem("QA-Segno ${command.optString("action")} answered $code")
        }

        private fun call(method: String, path: String, body: JSONObject? = null): Pair<Int, JSONObject?> {
            val c = try { URL(base + path).openConnection() as HttpURLConnection } catch (_: IOException) { throw Unreachable(method) }
            try {
                c.requestMethod = method; c.connectTimeout = 5_000; c.readTimeout = 10_000
                token?.let { c.setRequestProperty("Authorization", "Bearer $it") }
                c.setRequestProperty(DeviceHeader.HEADER, deviceHeader)
                if (body != null) {
                    c.doOutput = true; c.setRequestProperty("Content-Type", "application/json")
                    c.outputStream.use { it.write(body.toString().toByteArray()) }
                }
                val code = c.responseCode
                val text = (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
                return code to text.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
            } catch (_: IOException) {
                // Its message would carry the host: only the call, no cause.
                throw Unreachable(method)
            } finally {
                c.disconnect()
            }
        }
    }
}

/**
 * For a start a test only needs to see (docs/rules/devices.md): pauses [this] as soon as it plays, well within 1 s, so
 * Segno never hears 30 s and writes no resume point. Call on the player's thread (main) before the action that starts
 * playback; the listener removes itself. The latch opens once it paused (the start was granted).
 */
internal fun Player.pauseOnStart(): java.util.concurrent.CountDownLatch {
    val paused = java.util.concurrent.CountDownLatch(1)
    addListener(object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (!isPlaying) return
            removeListener(this)
            pause()
            paused.countDown()
        }
    })
    return paused
}

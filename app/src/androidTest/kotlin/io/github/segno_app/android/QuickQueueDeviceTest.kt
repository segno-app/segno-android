package io.github.segno_app.android

import android.content.Intent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.media3.session.MediaController
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.playback.SegnoPlayer
import io.github.segno_app.android.playback.PlaybackConnection
import io.github.segno_app.android.playback.PlaybackService
import io.github.segno_app.core.playback.QueueEntry
import io.github.segno_app.core.testing.FakeSegnoServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * QU-1 under Segno Connect: one queue-edit smoke through the real queue sheet and service,
 * fake server and synthetic library only. The loaded songs become Segno's live queue; an album drag between
 * collapsed albums, a row drag, two swipes and the last one's Undo each reach that live queue (§7.9.6 `POST /live/edit`).
 * The gesture details are unit tests (QueueReorderTest, QueueRevealTest, QueueAlbumDropTest).
 */
class QuickQueueDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val app get() = context.applicationContext as SegnoApp
    private var connection: PlaybackConnection? = null
    private var player: MediaController? = null

    private fun waitTag(tag: String) = compose.waitUntil(15_000) {
        try { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() } catch (_: IllegalStateException) { false }
    }
    /** [check] on the main thread until it holds; a timeout says [what] and the last [state] seen with it. */
    private fun eventually(what: String, timeoutMs: Long = 15_000, check: () -> Boolean) {
        var last = ""
        try {
            compose.waitUntil(timeoutMs) { var result = false; compose.runOnIdle { result = check(); last = state() }; result }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) { throw AssertionError("timed out: $what; $last", e) }
    }
    private var state: () -> String = { "" }
    /** The player's song ids in queue order (main thread). */
    private fun playerSongs() = player!!.let { p -> (0 until p.mediaItemCount).map { p.getMediaItemAt(it).mediaId.removePrefix("song/") } }
    /**
     * The tags of the [count] rows ([kind] `queueRow`) or album headers (`queueGroup`) the sheet shows, top to bottom. Read
     * from the sheet: an adopted edit gives the entries new ids, which a controller does not report while the songs stay the same.
     */
    private fun shown(kind: String, count: Int): List<String> {
        var tags = emptyList<String>()
        compose.waitUntil(5_000) {
            tags = compose.onAllNodes(SemanticsMatcher("tag $kind") { tagOf(it)?.startsWith("$kind-") == true }, true).fetchSemanticsNodes()
                .sortedBy { it.boundsInRoot.top }.mapNotNull(::tagOf)
            tags.size == count
        }
        return tags
    }
    private fun tagOf(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.TestTag)

    /** Long-press drag of the row or album header [from] onto [to] (a quarter past its centre, in the drag's direction). */
    private fun drag(from: String, to: String) {
        val source = compose.onNodeWithTag(from, true)
        val a = source.fetchSemanticsNode().boundsInRoot
        val b = compose.onNodeWithTag(to, true).fetchSemanticsNode().boundsInRoot
        compose.mainClock.autoAdvance = false
        try {
            source.performTouchInput { down(center) }
            compose.mainClock.advanceTimeBy(650)
            if (from.startsWith("queueRow")) compose.onNodeWithTag("queueLifted").assertExists()
            val delta = b.center.y - a.center.y + if (b.top > a.top) b.height * .25f else -b.height * .25f
            repeat(12) {
                compose.onNodeWithTag("queueList").performTouchInput { moveBy(Offset(0f, delta / 12), 50) }
                compose.mainClock.advanceTimeBy(50)
            }
            compose.onNodeWithTag("queueList").performTouchInput { up() }
        } finally { compose.mainClock.autoAdvance = true }
    }

    @Test(timeout = 180_000) fun dragSwipeAndUndoEditSegnosLiveQueue() {
        org.junit.Assert.assertTrue("Refusing to sign out an app that is not an isolated test build", context.packageName.startsWith("io.github.segno_app.android."))
        java.util.logging.Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = java.util.logging.Level.OFF
        runBlocking { app.sessions.signOut() }
        context.stopService(Intent(context, PlaybackService::class.java))
        // album-1 (track-1, track-2) and album-2 (track-3) of the synthetic library: two album blocks (3 songs, BP-Q-07) and a song.
        val songs = listOf("track-1", "track-2", "track-1", "track-3", "track-2", "track-1", "track-2")
        FakeSegnoServer().use { server ->
            try {
                assertNull(runBlocking { app.sessions.login(server.baseUrl, "synthetic", "synthetic-password") })
                awaitIndex(app)
                waitTag("home")
                compose.runOnIdle { connection = PlaybackConnection(context) }
                player = connection!!.controller.get(15, TimeUnit.SECONDS)
                compose.runOnIdle {
                    player!!.setMediaItems(songs.map { SegnoPlayer.mediaItem(QueueEntry(it, durationMs = 2000)) }, 0, 0)
                    player!!.prepare()
                }
                // The loaded list is Segno's live queue; the phone shows it (Segno's entries, Segno's titles).
                eventually("Segno has the loaded queue", 30_000) { server.segnoQueues.allQueues.any { it.items == songs } }
                val queueId = server.segnoQueues.allQueues.single { it.items == songs }.id
                fun live() = server.segnoQueues.queue(queueId)!!.items
                state = { "live=${live()} player=${(0 until player!!.mediaItemCount).map { player!!.getMediaItemAt(it).mediaId }} " +
                    "playing=${player!!.isPlaying} index=${player!!.currentMediaItemIndex}" }
                // A Connect load always plays (~2 s songs): pause once it shows, so the rows stay put and the queue never ends.
                eventually("the live queue plays here", 30_000) { player!!.mediaItemCount == songs.size && player!!.isPlaying }
                compose.runOnIdle { player!!.pause() }
                eventually("paused") { !player!!.isPlaying }
                waitTag("miniPlayer")
                compose.onNodeWithTag("miniPlayer").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnLongClick)
                waitTag("queueSheet")
                // Album drag with every album collapsed after the sheet opened: the first album below the last one.
                compose.onNodeWithTag("queueOptions").performClick()
                compose.onNodeWithTag("collapseAllQueue").performClick()
                shown("queueGroup", 2).let { (first, last) -> drag(first, last) }
                val moved = songs.drop(3) + songs.take(3)
                eventually("the album drag reaches the live queue", 20_000) { live() == moved && playerSongs() == moved }
                compose.onNodeWithTag("queueOptions").performClick()
                compose.onNodeWithTag("expandAllQueue").performClick()
                compose.onNodeWithTag("queueList").performScrollToIndex(0)

                // Drag: the second row down onto the fourth.
                shown("queueRow", songs.size).let { drag(it[1], it[3]) }
                // Where the row lands is the sheet's rule (a row inside an album group takes the drop before it); here the
                // new order must reach Segno's live queue.
                eventually("the drag reaches the live queue", 20_000) { live() != moved && live() == playerSongs() }
                val dragged = live()
                // Only the dragged row moved, the others keep their order. By song id: the holder's adopt of Segno's list
                // gives the rows new entry ids (EngineHolderPlayer.adopt).
                assertTrue("only the second row moved: $dragged",
                    dragged.indices.any { at -> moved.toMutableList().apply { add(at, removeAt(1)) } == dragged })

                // Swipe the second row away twice, then Undo: only the last one comes back. Undo is taken while its short notice shows.
                fun swipeSecond() = compose.onNodeWithTag(shown("queueRow", live().size)[1], true).performTouchInput { swipeLeft() }
                val once = dragged.filterIndexed { i, _ -> i != 1 }
                val twice = once.filterIndexed { i, _ -> i != 1 }
                swipeSecond()
                eventually("the first swipe reaches the live queue", 3_000) { live() == once && playerSongs() == once }
                swipeSecond()
                eventually("the second swipe reaches the live queue", 3_000) { live() == twice && playerSongs() == twice }
                compose.waitUntil(5_000) { compose.onAllNodesWithText("Undo").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("Undo").performClick()
                eventually("Undo reaches the live queue", 20_000) { live() == once && playerSongs() == once }
            } finally {
                compose.runOnIdle { player?.let { it.pause(); it.clearMediaItems() }; connection?.close() }
                player = null; connection = null
                context.stopService(Intent(context, PlaybackService::class.java))
                runBlocking { app.sessions.signOut() }
            }
        }
    }
}

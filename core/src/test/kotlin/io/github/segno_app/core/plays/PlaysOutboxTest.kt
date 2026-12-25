package io.github.segno_app.core.plays

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * ADR-015 §8: the durable plays outbox, a port of the Mac's `PlaysOutbox` tests
 * (the Mac app's `PlaysTests.swift`) on the ScrobbleOutbox pattern. Synthetic ids only.
 */
class PlaysOutboxTest {
    @get:Rule val folder = TemporaryFolder()
    private val day = 24 * 60 * 60_000L
    private val now = 100 * day
    private fun file() = File(folder.root, "plays.json")
    private fun outbox() = PlaysOutbox(file())
    private fun play(id: String, at: Long = now, account: String = "acct", song: String = "so_$id") =
        PendingPlay(playId = id, accountKey = account, songId = song, clientPlayedAt = at, playedMs = 214_000)

    @Test fun recordedPlaysSurviveAReloadFromTheFile() {
        val box = outbox()
        box.record(play("a", now - 2_000), now)
        box.record(play("b", now - 1_000), now)
        val reloaded = outbox()
        assertEquals(listOf(play("a", now - 2_000), play("b", now - 1_000)), reloaded.all())
        assertEquals("oldest first", listOf("a", "b"), reloaded.pending("acct", 10, now).map { it.playId })
    }

    @Test fun theSamePlayIdIsStoredOnce() {
        val box = outbox()
        box.record(play("a"), now)
        box.record(play("a"), now)
        assertEquals(1, outbox().all().size)
    }

    @Test fun playsOlderThan14DaysGoAndAtMost500StayTheNewest() {
        val box = outbox()
        box.record(play("old", now - PlaysPolicy.MAX_AGE_MS - 1), now)
        box.record(play("edge", now - PlaysPolicy.MAX_AGE_MS), now)
        assertEquals(listOf("edge"), box.all().map { it.playId })
        for (i in 0 until 505) box.record(play("p$i", now - 10_000 + i), now)
        val kept = outbox().all()
        assertEquals(PlaysPolicy.MAX_ENTRIES, kept.size)
        assertEquals("the oldest went first", "p5", kept.minByOrNull { it.clientPlayedAt }!!.playId)
        assertTrue(kept.any { it.playId == "p504" })
    }

    @Test fun pendingPrunesByTheGivenTime() {
        val box = outbox()
        box.record(play("a", now), now)
        assertEquals(emptyList<PendingPlay>(), box.pending("acct", 10, now + PlaysPolicy.MAX_AGE_MS + 1))
        assertTrue(outbox().all().isEmpty())
    }

    @Test fun pendingIsTheAccountsOldestUpToTheLimit() {
        val box = outbox()
        box.record(play("c", now - 1_000), now)
        box.record(play("x", now - 5_000, account = "other"), now)
        box.record(play("a", now - 3_000), now)
        box.record(play("b", now - 2_000), now)
        assertEquals(listOf("a", "b"), box.pending("acct", 2, now).map { it.playId })
        assertEquals(listOf("x"), box.pending("other", 10, now).map { it.playId })
    }

    @Test fun removeDropsOnlyTheGivenIds() {
        val box = outbox()
        listOf("a", "b", "c").forEachIndexed { i, id -> box.record(play(id, now - 10 + i), now) }
        box.remove(setOf("a", "c"))
        assertEquals(listOf("b"), outbox().all().map { it.playId })
    }

    @Test fun anUnreadableEntryCostsOnlyItself() {
        // One entry with a missing member and one of the wrong type, between two good ones.
        file().writeText(
            """{"schema":1,"entries":[
              {"playId":"a","accountKey":"acct","songId":"so_a","clientPlayedAt":$now,"playedMs":1},
              {"playId":"broken","accountKey":"acct","clientPlayedAt":$now,"playedMs":1},
              {"playId":"typed","accountKey":"acct","songId":"so_t","clientPlayedAt":"yesterday","playedMs":1},
              {"playId":"b","accountKey":"acct","songId":"so_b","clientPlayedAt":$now,"playedMs":1,"queueId":null}
            ]}""")
        assertEquals(listOf("a", "b"), outbox().all().map { it.playId })
    }

    @Test fun aFileThatIsNoJsonReadsAsEmpty() {
        file().writeText("this is not json")
        val box = outbox()
        assertTrue(box.all().isEmpty())
        box.record(play("a"), now)
        assertEquals(listOf("a"), outbox().all().map { it.playId })
    }

    @Test fun unreadableStorageIsNotEmptyAndNeverReplacesTheUnsentPlays() {
        outbox().record(play("a"), now)
        // The file is there but cannot be read (an I/O error): that is not "no plays".
        check(file().setReadable(false))
        org.junit.Assume.assumeFalse("root reads every file", file().canRead())
        try {
            val box = outbox()
            try { box.record(play("b"), now); fail("an I/O error must throw, not read as empty") } catch (_: java.io.IOException) {}
        } finally {
            file().setReadable(true)
        }
        assertEquals("the unsent play is still there", listOf("a"), outbox().all().map { it.playId })
    }
}

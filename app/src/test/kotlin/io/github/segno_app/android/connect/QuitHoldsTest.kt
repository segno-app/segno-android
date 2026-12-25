package io.github.segno_app.android.connect

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** §7.9.16 step 9: when a task swiped away closes the socket with the quit code. */
@OptIn(ExperimentalCoroutinesApi::class)
class QuitHoldsTest {
    @Test fun nothingToReleaseAndNoActivityQuitsAtOnce() = runTest {
        assertTrue(quitHolds(null, MutableStateFlow(0), 2_000) { false })
        assertEquals(0L, currentTime)
    }

    @Test fun anActivityStillStoppingIsWaitedFor() = runTest {
        val started = MutableStateFlow(1)
        val quit = async { quitHolds(null, started, 2_000) { false } }
        delay(300); started.value = 0
        assertTrue(quit.await()); assertEquals(300L, currentTime)
    }

    @Test fun backInFrontBeforeTheReleaseIsDoneIsNoQuit() = runTest {
        val started = MutableStateFlow(0)
        val release = launch { delay(1_000) }
        val quit = async { quitHolds(release, started, 2_000) { false } }
        delay(500); started.value = 1
        assertFalse(quit.await())
    }

    @Test fun aReleaseWithoutAnAnswerDelaysTheQuitAtMostTheWait() = runTest {
        val release = launch { delay(5_000) }
        assertTrue(quitHolds(release, MutableStateFlow(0), 2_000) { false })
        assertEquals(2_000L, currentTime)
    }

    @Test fun playingAgainIsNoQuit() = runTest {
        assertFalse(quitHolds(null, MutableStateFlow(0), 2_000) { true })
    }
}

package io.github.segno_app.android.ui.common

import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReplaceNoticeTest {
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun undoBelongsToTheLastNotice() = runTest {
        val host = SnackbarHostState()
        val first = async { host.replaceNotice("Removed from queue", NoticeAction.Undo) }
        runCurrent()
        val second = async { host.replaceNotice("Removed from queue", NoticeAction.Undo) }
        runCurrent()
        assertEquals(SnackbarResult.Dismissed, first.await())
        host.currentSnackbarData!!.performAction()
        assertEquals(SnackbarResult.ActionPerformed, second.await())
        runCurrent()
        assertNull(host.currentSnackbarData)
    }
}

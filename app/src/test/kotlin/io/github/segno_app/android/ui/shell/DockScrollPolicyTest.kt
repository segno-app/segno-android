package io.github.segno_app.android.ui.shell

import org.junit.Assert.*
import org.junit.Test

class DockScrollPolicyTest {
    @Test fun thresholdsReverseAndAccessibilityGuard() {
        val state = DockScrollPolicy()
        state.scroll(-23f, true); assertFalse(state.collapsed)
        state.scroll(-1f, true); assertTrue(state.collapsed)
        state.scroll(7f, true); assertTrue(state.collapsed)
        state.scroll(1f, true); assertFalse(state.collapsed)
        state.scroll(-20f, true); state.scroll(1f, true); state.scroll(-5f, true)
        assertFalse(state.collapsed)
        state.scroll(-24f, true); assertTrue(state.collapsed)
        state.scroll(-100f, false); assertFalse(state.collapsed)
    }

    /** Wide layouts: a short window opens the dock folded; scrolling back up still opens it. */
    @Test fun foldOpensFoldedAndScrollStillExpands() {
        val state = DockScrollPolicy()
        state.fold(); assertTrue(state.collapsed)
        state.scroll(-30f, true); assertTrue(state.collapsed)
        state.scroll(8f, true); assertFalse(state.collapsed)
    }

    /** Phone landscape: every tab tap folds the dock again, the current tab too; portrait keeps it open. */
    @Test fun aTabTapFoldsAShortDock() {
        val policy = DockScrollPolicy()
        policy.settle(short = true, navigating = false); assertTrue(policy.collapsed)
        policy.settle(short = false, navigating = false); assertFalse(policy.collapsed)
        policy.fold(); policy.settle(short = true, navigating = true); assertFalse(policy.collapsed)
    }

    /** Focus outlives a switch to touch: only a keyboard user in the row keeps a short dock open. */
    @Test fun leftoverFocusDoesNotHoldTheDockOpen() {
        var keyboard = false
        val state = DockState { keyboard }.apply { short = true; settle() }
        state.focusChanged(true); assertTrue(state.collapsed) // focus restored in touch mode does not open it
        state.expand(); state.settle(); assertTrue(state.collapsed)
        state.expand(); state.scroll(-30f, true); assertTrue(state.collapsed)
        keyboard = true
        state.focusChanged(true); assertFalse(state.collapsed) // a keyboard user arriving opens it
        state.settle(); assertFalse(state.collapsed)
        state.scroll(-30f, true); assertFalse(state.collapsed)
    }
}

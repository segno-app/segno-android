package io.github.segno_app.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A swap's SignedOut pass closes the old account's library store, never the next account's. */
class CloseLibraryOnSignOutTest {
    @Test fun theSignedOutAccountsStoreCloses() {
        assertTrue("signed out for good", closesOnSignOut("acct-a", null))
        assertTrue("A's store while B is signed in", closesOnSignOut("acct-a", "acct-b"))
    }

    @Test fun theStoreOfTheAccountSignedInByNowStaysOpen() {
        assertFalse("B's store opened before the SignedOut pass got here", closesOnSignOut("acct-b", "acct-b"))
    }
}

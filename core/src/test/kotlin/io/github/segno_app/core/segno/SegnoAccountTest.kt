package io.github.segno_app.core.segno

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** §3.6: the account is `(server.id, user.id)`, not the address; the key is one-way. */
class SegnoAccountTest {
    private val serverId = "6f0c2c8e-6c4b-4d0e-9b8a-2d1f3a9c7e11"

    @Test fun sameIdsAreTheSameAccount() {
        assertEquals(SegnoAccount.key(serverId, "u_1"), SegnoAccount.key(serverId, "u_1"))
    }

    @Test fun anotherServerOrUserIsAnotherAccount() {
        val key = SegnoAccount.key(serverId, "u_1")
        assertNotEquals(key, SegnoAccount.key(serverId, "u_2"))
        assertNotEquals(key, SegnoAccount.key("7a1d3b9f-0000-4000-8000-000000000000", "u_1"))
        // No ambiguous concatenation: ("ab", "c") and ("a", "bc") differ.
        assertNotEquals(SegnoAccount.key("ab", "c"), SegnoAccount.key("a", "bc"))
    }

    @Test fun theKeyIsOneWay() {
        val key = SegnoAccount.key(serverId, "u_1")
        assertFalse(key.contains("6f0c2c8e"))
        assertFalse(key.contains("u_1"))
        assertEquals(key.lowercase(), key)
    }
}

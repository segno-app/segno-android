package io.github.segno_app.android.session

import java.io.File
import java.nio.file.Files
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** §3.1: `device.id` is a UUID per install and account (BP-AUTH-08), kept until the app data is cleared. */
class DeviceIdentityTest {
    private val dir: File = Files.createTempDirectory("sg1-device").toFile()
    @After fun cleanUp() { dir.deleteRecursively() }

    private val server = "https://music.example.org"
    private fun signedIn(id: String, user: String = "alice", url: String = server) =
        StoredSignIn(url, "token", "srv", "u_$user", user, deviceId = id)
    private fun DeviceIdentity.signIn(url: String, user: String, userId: String = "u_$user"): String =
        idFor(url, user, null).also { remember(listOf(url), listOf(user), "srv", userId, it) }

    @Test fun theFirstAccountGetsTheInstallIdAndKeepsIt() {
        val id = DeviceIdentity(dir).signIn(server, "alice")
        assertEquals(id, UUID.fromString(id).toString())
        assertEquals(id, File(dir, "segno-device-id").readText())
        assertEquals("a new process reads the same id", id, DeviceIdentity(dir).idFor(server, "alice", null))
    }

    @Test fun anotherAccountGetsItsOwnIdAndBothStay() {
        val identity = DeviceIdentity(dir)
        val alice = identity.signIn(server, "alice")
        val bob = identity.signIn(server, "bob")
        assertNotEquals(alice, bob)
        assertEquals(alice, DeviceIdentity(dir).idFor(server, "alice", null))
        assertEquals(bob, DeviceIdentity(dir).idFor(server, "bob", null))
    }

    @Test fun spellingsOfOneServerShareTheId() {
        val identity = DeviceIdentity(dir)
        val id = identity.signIn("https://Music.Example.org:443/", "alice")
        for (spelling in listOf("music.example.org", "HTTPS://music.example.org.", "music.example.org/", "http://music.example.org:80"))
            assertEquals(spelling, id, identity.idFor(spelling, " alice ", null))
        assertNotEquals("another port is another server", id, identity.idFor("music.example.org:4534", "alice", null))
    }

    @Test fun aNewSpellingOfAKnownAccountMovesToItsId() {
        val identity = DeviceIdentity(dir)
        val id = identity.signIn(server, "alice")
        val other = identity.idFor("other.example.org:4533", "alice", null)
        assertNotEquals(other, id)
        // Segno answers with the same account: both addresses lead to the newer id from now on.
        identity.remember(listOf("other.example.org:4533"), listOf("alice"), "srv", "u_alice", other)
        assertEquals(other, identity.idFor("other.example.org:4533", "alice", null))
        assertEquals(other, identity.idFor(server, "alice", null))
        assertNotEquals("the install id stays alice's on Segno, never another account's", id, identity.idFor(server, "bob", null))
    }

    @Test fun theAccountSignedInBeforeTheUpdateKeepsItsId() {
        File(dir, "segno-device-id").writeText("0d3c0000-0000-4000-8000-000000000001")
        val stored = signedIn("0d3c0000-0000-4000-8000-000000000001")
        val identity = DeviceIdentity(dir)
        assertEquals("0d3c0000-0000-4000-8000-000000000001", identity.idFor(server, "alice", stored))
        assertNotEquals("the install id belongs to alice", "0d3c0000-0000-4000-8000-000000000001", identity.idFor(server, "bob", stored))
    }

    @Test fun namesWithTabsAndLineBreaksStayOneEntry() {
        val identity = DeviceIdentity(dir)
        val odd = identity.signIn(server, "a\tb\nalice")
        assertEquals(odd, identity.idFor(server, "a\tb\nalice", null))
        assertNotEquals(odd, identity.idFor(server, "alice", null))
    }

    @Test fun anIdThatWasNeverRememberedIsReused() {
        val identity = DeviceIdentity(dir)
        val first = identity.idFor(server, "alice", null)
        assertEquals("a failed sign-in claims nothing", first, identity.idFor(server, "bob", null))
    }

    @Test fun clearedAppDataGivesANewId() {
        val first = DeviceIdentity(dir).signIn(server, "alice")
        dir.listFiles()!!.forEach { it.delete() }
        assertNotEquals(first, DeviceIdentity(dir).idFor(server, "alice", null))
    }
}

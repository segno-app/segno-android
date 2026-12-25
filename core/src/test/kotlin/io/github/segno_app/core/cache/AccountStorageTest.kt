package io.github.segno_app.core.cache

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** OF-1e: one account's offline storage on the phone; a verified sign-in as another account deletes the rest. */
class AccountStorageTest {
    private val root = Files.createTempDirectory("of1e").toFile()
    private val noBackup = File(root, "no_backup")
    private val cache = File(root, "cache")
    private val shared = File(root, "shared_prefs")
    private val files = File(root, "files")
    private val a = io.github.segno_app.core.segno.SegnoAccount.key("https://a.example", "synthetic")
    private val b = io.github.segno_app.core.segno.SegnoAccount.key("https://b.example", "synthetic")
    private val c = io.github.segno_app.core.segno.SegnoAccount.key("https://a.example", "other")
    private fun storage() = AccountStorage(noBackup, cache, Dispatchers.Unconfined)

    @After fun cleanUp() { root.deleteRecursively() }

    /** Every account-bound store of [key], with a byte in each file. */
    private fun account(key: String): List<File> = listOf(
        File(noBackup, "music/$key/index.json"), File(noBackup, "music/$key/abc.opus"), File(noBackup, "music/$key/abc.opus.part"),
        File(noBackup, "music/$key/sets/kept-albums.json"), File(noBackup, "music/$key/waveforms/abc.waveform"),
        File(noBackup, "library/$key/library.db"), File(noBackup, "library/$key/library.db-wal"), File(noBackup, "library/$key/library.db-shm"),
        File(noBackup, "queue/$key.json"), File(noBackup, "queue/$key.json.tmp"),
    ).onEach { it.parentFile.mkdirs(); it.writeText("x") }

    /** What is never account-bound: settings, recent servers, consents, switches, the login, install key. */
    private fun settings(): List<File> = listOf(
        File(shared, "settings.xml"), File(shared, "library.xml"), File(shared, "track-cache.xml"), File(shared, "developer.xml"),
        File(noBackup, "credentials.bin"), File(noBackup, "artwork-key"),
        File(noBackup, "music/README-not-a-key"), File(cache, "other-cache/x"),
    ).onEach { it.parentFile.mkdirs(); it.writeText("x") }

    private fun pictures() = File(cache, "artwork/0123abcd").also { it.parentFile.mkdirs(); it.writeText("x") }

    @Test fun sameAccountKeepsEveryStore() = runBlocking {
        val mine = account(a); val kept = settings(); val picture = pictures()
        storage().signedIn(a)
        val again = storage().signedIn(a)
        assertFalse(again.accountChanged)
        assertTrue((mine + kept + picture).all { it.isFile })
    }

    @Test fun differentAccountDeletesEveryAccountBoundStoreAndKeepsSettings() = runBlocking {
        val old = account(a); val kept = settings(); val picture = pictures()
        storage().signedIn(a)
        val cleared = mutableListOf<String>()
        val result = storage().signedIn(b) { cleared += it }
        assertTrue(result.accountChanged); assertTrue(result.complete)
        assertTrue("A's files are gone", old.none { it.exists() })
        assertFalse("A's folders are gone", File(noBackup, "music/$a").exists() || File(noBackup, "library/$a").exists())
        assertFalse("the picture cache is account-bound", picture.exists())
        assertTrue("settings stay", kept.all { it.isFile })
        assertEquals("in-process stores keep only B", listOf(b), cleared)
        assertFalse(storage().pending())
    }

    @Test fun signOutKeyIsRememberedSoTheNextAccountStillClearsThePictureCache() = runBlocking {
        storage().signedIn(a)
        val picture = pictures() // A had no offline music, only pictures
        assertTrue(storage().signedIn(b).accountChanged)
        assertFalse(picture.exists())
    }

    @Test fun noCallMeansNothingIsDeleted() = runBlocking {
        // A failed or cancelled sign-in and a sign-out never call the pass; a restart without a marker resumes nothing.
        val old = account(a); val picture = pictures()
        assertNull(storage().resume(a))
        assertTrue((old + picture).all { it.isFile })
    }

    @Test fun interruptedWipeResumesAtTheNextStart() = runBlocking {
        val old = account(a)
        storage().signedIn(a)
        account(b)
        // B signed in; the process died after the marker was written, before anything was deleted.
        File(noBackup, AccountStorage.MARKER).writeText("$b\n0\n")
        assertTrue(storage().pending())
        val cleared = mutableListOf<String>()
        val result = storage().resume(b) { cleared += it }!!
        assertTrue(result.complete)
        assertTrue(old.none { it.exists() })
        assertTrue(File(noBackup, "music/$b/index.json").isFile)
        assertEquals(listOf(b), cleared)
        assertFalse(storage().pending())
        assertNull("done once", storage().resume(b))
    }

    @Test fun unreadableMarkerDeletesNothing() = runBlocking {
        val old = account(a)
        File(noBackup, AccountStorage.MARKER).apply { parentFile.mkdirs(); writeText("garbage") }
        val result = storage().resume(a)!!
        assertFalse(result.accountChanged)
        assertTrue(old.all { it.isFile })
        assertFalse(storage().pending())
    }

    @Test fun leftoversOfAThirdKeyAreRemoved() = runBlocking {
        // Today's phones: A and C left folders behind, nothing remembered which account came last.
        val first = account(a); val third = account(c); val mine = account(b)
        val result = storage().signedIn(b)
        assertTrue(result.accountChanged)
        assertTrue((first + third).none { it.exists() })
        assertTrue(mine.all { it.isFile })
    }

    @Test fun leftoversGoAlsoWhenTheSameAccountSignsInAgain() = runBlocking {
        storage().signedIn(b)
        val third = account(c); val mine = account(b)
        storage().signedIn(b)
        assertTrue(third.none { it.exists() })
        assertTrue(mine.all { it.isFile })
    }

    @Test fun inProcessFailureKeepsTheMarkerForTheNextStart() = runBlocking {
        val old = account(a)
        storage().signedIn(a)
        val result = storage().signedIn(b) { error("store busy") }
        assertFalse(result.complete)
        assertTrue("files still go", old.none { it.exists() })
        assertTrue(storage().pending())
        assertTrue(storage().resume(b)!!.complete)
        assertFalse(storage().pending())
    }

    @Test fun staleMarkerNeverDeletesTheSignedInAccount() = runBlocking {
        // B signs in (pass interrupted), B signs out, A signs in, cold start: A's data stays.
        account(a)
        storage().signedIn(a)
        val theirs = account(b)
        storage().signedIn(b) { error("store busy") }
        assertTrue(storage().pending())
        theirs.forEach { it.delete() }; File(noBackup, "music/$b").deleteRecursively()
        File(noBackup, "library/$b").deleteRecursively()
        val mine = account(a)
        assertFalse(storage().signedIn(a).accountChanged)
        assertFalse("the stale marker is gone", storage().pending())
        assertNull(storage().resume(a))
        assertTrue(mine.all { it.isFile })
    }

    @Test fun staleMarkerIsDroppedAtColdStartWithoutDeleting() = runBlocking {
        val mine = account(a)
        File(noBackup, AccountStorage.MARKER).writeText("$b\n0\n")
        assertTrue(storage().resume(a)!!.deleted.isEmpty())
        assertTrue(mine.all { it.isFile })
        assertFalse(storage().pending())
        File(noBackup, AccountStorage.MARKER).writeText("$b\n0\n")
        storage().resume(null)
        assertTrue("no stored login: nothing deleted", mine.all { it.isFile })
        assertFalse(storage().pending())
    }

    @Test fun sameAccountWithNoChangeClearsAStaleMarker() = runBlocking {
        storage().signedIn(a)
        File(noBackup, AccountStorage.MARKER).writeText("$b\n0\n")
        storage().signedIn(a)
        assertFalse(storage().pending())
    }

    @Test fun differentUserOnTheSameServerIsWiped() = runBlocking {
        val old = account(a)
        storage().signedIn(a)
        val result = storage().signedIn(c)
        assertTrue(result.accountChanged)
        assertTrue(old.none { it.exists() })
    }

    @Test fun pictureCacheStaysWhenOnlyLeftoversAreFound() = runBlocking {
        val picture = pictures()
        account(c)
        storage().signedIn(a) // nothing remembered: leftovers only
        assertTrue(picture.isFile)
        assertTrue(File(noBackup, "music/$c").exists().not())
        account(b)
        storage().signedIn(b) // a real account change
        assertFalse(picture.exists())
    }
}

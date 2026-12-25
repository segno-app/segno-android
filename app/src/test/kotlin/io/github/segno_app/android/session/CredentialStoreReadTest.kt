package io.github.segno_app.android.session

import android.security.keystore.KeyPermanentlyInvalidatedException
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.KeyStoreException
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The stored Segno sign-in (token + ids, never a password) is deleted only when it is unusable; transient
 * errors keep it. A file of another format is signed out. Synthetic values only.
 */
class CredentialStoreReadTest {
    private val dir: File = Files.createTempDirectory("fr2").toFile()
    private val file = File(dir, "credentials.bin")
    private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @After fun cleanUp() { dir.deleteRecursively() }

    private val signIn = JSONObject().put("serverUrl", "https://music.example.org").put("token", "synthetic-device-token")
        .put("serverId", "6f0c2c8e-6c4b-4d0e-9b8a-2d1f3a9c7e11").put("userId", "u_1").put("username", "demo").toString()
    /** A record of another shape (format byte 1, with a password). */
    private val otherFormat = JSONObject().put("serverUrl", "https://music.example.org")
        .put("username", "demo").put("password", "secret").toString()

    /** Same layout as CredentialStore.write: format byte, 12-byte IV, GCM ciphertext. */
    private fun save(plain: String = signIn, with: SecretKey = key, format: Byte = SIGN_IN_FORMAT) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, with) }
        file.writeBytes(byteArrayOf(format) + cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8)))
    }

    private fun read(bytes: () -> ByteArray = { file.readBytes() }, key: () -> SecretKey? = { this.key }) =
        readSignIn(exists = { file.exists() }, bytes = bytes, delete = { file.delete() }, key = key)

    /** android.jar stubs throw from every constructor, so allocate the Keystore exception without one. */
    private fun invalidatedKey(): KeyPermanentlyInvalidatedException {
        val field = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        return unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, KeyPermanentlyInvalidatedException::class.java) as KeyPermanentlyInvalidatedException
    }

    @Test fun readsAValidSignIn() {
        save()
        val read = read()!!
        assertEquals("https://music.example.org", read.serverUrl)
        assertEquals("synthetic-device-token", read.token)
        assertEquals("6f0c2c8e-6c4b-4d0e-9b8a-2d1f3a9c7e11", read.serverId)
        assertEquals("u_1", read.userId)
        assertEquals("demo", read.username)
        assertTrue(file.exists())
    }

    @Test fun anotherFormatByteIsSignedOutAndDeleted() {
        save(plain = otherFormat, format = 1)
        assertNull(read()); assertFalse("the file with the password goes", file.exists())
    }

    @Test fun anotherShapeUnderTheFormatByteIsSignedOut() {
        save(plain = otherFormat)
        assertNull(read()); assertFalse(file.exists())
    }

    @Test fun noFileIsNull() { assertNull(read()) }

    // Unusable: the file is deleted.

    @Test fun badTagDeletes() {
        save(with = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()) // AEADBadTagException
        assertNull(read()); assertFalse(file.exists())
    }

    @Test fun invalidatedKeyDeletes() {
        save(); assertNull(read(key = { throw invalidatedKey() })); assertFalse(file.exists())
    }

    @Test fun unrecoverableKeyDeletes() {
        save(); assertNull(read(key = { throw UnrecoverableKeyException("test") })); assertFalse(file.exists())
    }

    @Test fun missingKeyDeletes() {
        save(); assertNull(read(key = { null })); assertFalse(file.exists())
    }

    @Test fun malformedFileDeletes() {
        file.writeBytes(byteArrayOf(7) + ByteArray(40)) // unknown format byte
        assertNull(read()); assertFalse(file.exists())
        file.writeBytes(byteArrayOf(SIGN_IN_FORMAT, 0, 0)) // too short
        assertNull(read()); assertFalse(file.exists())
    }

    @Test fun malformedJsonDeletes() {
        save(plain = "not json"); assertNull(read()); assertFalse(file.exists())
        save(plain = "{\"serverUrl\":\"https://music.example.org\"}"); assertNull(read()); assertFalse(file.exists())
        save(plain = JSONObject(signIn).apply { remove("token") }.toString()); assertNull(read()); assertFalse(file.exists())
    }

    // Transient: null, the file is kept and still reads afterwards.

    @Test fun keyStoreExceptionKeeps() {
        save(); assertNull(read(key = { throw KeyStoreException("test") })); assertKeptAndReadable()
    }

    @Test fun ioExceptionKeeps() {
        save(); assertNull(read(bytes = { throw IOException("test") })); assertKeptAndReadable()
    }

    @Test fun runtimeExceptionKeeps() {
        save(); assertNull(read(key = { throw RuntimeException("test") })); assertKeptAndReadable()
    }

    private fun assertKeptAndReadable() {
        assertTrue(file.exists())
        assertEquals("demo", read()!!.username)
    }

    // ADR-015 §2: the saved features, no secret beside the token.

    @Test fun theSavedFeaturesRoundTrip() {
        val media = io.github.segno_app.core.segno.MediaFeatures(mapOf("transcode" to 1, "downloads" to 2), listOf("opus"))
        val value = StoredSignIn("https://music.example.org", "synthetic-device-token", "6f0c2c8e-6c4b-4d0e-9b8a-2d1f3a9c7e11", "u_1", "demo", media)
        save(signInJson(value))
        val read = read()!!
        assertEquals(media, read.media)
        assertEquals("synthetic-device-token", read.token)
        assertTrue(file.exists())
    }

    /** ADR-015 §6: `covers.sizes` is kept with the other media features, so a restored session asks the right size. */
    @Test fun theSavedCoverSizesRoundTrip() {
        val media = io.github.segno_app.core.segno.MediaFeatures(mapOf("covers" to 1), emptyList(), coverSizes = listOf(472, 1440))
        save(signInJson(StoredSignIn("https://music.example.org", "synthetic-device-token", "6f0c2c8e-6c4b-4d0e-9b8a-2d1f3a9c7e11", "u_1", "demo", media)))
        assertEquals(media, read()!!.media)
    }

    /**
     * `limits.waveformBatch` is kept too, so the media a verified restore builds from `GET /server`
     * equals the saved ones and the sign-in file is not rewritten at every start.
     */
    @Test fun theSavedWaveformBatchRoundTripsSoAVerifiedRestoreComparesEqual() {
        val media = io.github.segno_app.core.segno.MediaFeatures(mapOf("waveforms" to 1), emptyList(), waveformBatch = 200)
        save(signInJson(StoredSignIn("https://music.example.org", "synthetic-device-token", "6f0c2c8e-6c4b-4d0e-9b8a-2d1f3a9c7e11", "u_1", "demo", media)))
        assertEquals(media, read()!!.media)
        val unpublished = io.github.segno_app.core.segno.MediaFeatures(mapOf("waveforms" to 1), emptyList())
        save(signInJson(StoredSignIn("https://music.example.org", "synthetic-device-token", "6f0c2c8e-6c4b-4d0e-9b8a-2d1f3a9c7e11", "u_1", "demo", unpublished)))
        assertEquals(unpublished, read()!!.media)
    }

    @Test fun aSignInSavedBefore3aReadsWithoutFeatures() {
        save(signIn)
        val read = read()!!
        assertNull(read.media)
        assertEquals("u_1", read.userId)
    }

    @Test fun theStoredJsonHoldsOnlyTheSignInAndTheFeatures() {
        val json = JSONObject(signInJson(StoredSignIn("https://music.example.org", "synthetic-device-token", "s", "u_1", "demo",
            io.github.segno_app.core.segno.MediaFeatures(mapOf("transcode" to 1), listOf("opus")))))
        val keys = json.keys().asSequence().toSet()
        assertFalse("never a password", keys.any { it.contains("password", ignoreCase = true) })
        assertEquals(setOf("serverUrl", "token", "serverId", "userId", "username"), keys - setOf("features", "transcodeFormats", "media"))
    }

    /** §3.2: the `/me` device id is an additive field of the same format (no bump). */
    @Test fun theDeviceIdRoundTripsAndAnOldRecordHasNone() {
        save(signInJson(StoredSignIn("http://music.example.org", "synthetic-device-token", "6f0c2c8e-6c4b-4d0e-9b8a-2d1f3a9c7e11",
            "u_1", "demo", deviceId = "3b2a1c0d-9e8f-4a7b-8c6d-5e4f3a2b1c0d")))
        assertEquals("3b2a1c0d-9e8f-4a7b-8c6d-5e4f3a2b1c0d", read()!!.deviceId)
        save() // a record without the device id
        assertNull(read()!!.deviceId)
        assertTrue("same format byte, the old record is kept", file.exists())
    }

    @Test fun withMediaKeepsTheDeviceId() {
        val signIn = StoredSignIn("http://music.example.org", "synthetic-device-token", "s", "u_1", "demo", deviceId = "d-1")
        assertEquals("d-1", signIn.withMedia(io.github.segno_app.core.segno.MediaFeatures(emptyMap(), emptyList(), emptyList(), null)).deviceId)
    }
}

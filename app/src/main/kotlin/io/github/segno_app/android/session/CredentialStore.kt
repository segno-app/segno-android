package io.github.segno_app.android.session

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

/** The stored Segno sign-in, encrypted with a Keystore AES-GCM key; the password is never stored. */
class CredentialStore(context: Context) : SignInStorage {
    private val file by lazy { AtomicFile(java.io.File(context.noBackupFilesDir, "credentials.bin")) }
    private fun existingKey(): SecretKey? =
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey("segno-login", null) as? SecretKey
    private fun key(): SecretKey {
        return existingKey() ?: KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder("segno-login", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            }.generateKey()
    }
    override suspend fun read(): StoredSignIn? = withContext(Dispatchers.IO) {
        readSignIn(exists = { file.baseFile.exists() }, bytes = { file.readFully() }, delete = { file.delete() }, key = ::existingKey)
    }
    override suspend fun write(value: StoredSignIn) = withContext(Dispatchers.IO) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val plain = signInJson(value).toByteArray(Charsets.UTF_8)
        val bytes = byteArrayOf(SIGN_IN_FORMAT) + cipher.iv + cipher.doFinal(plain)
        val stream = file.startWrite()
        try { stream.write(bytes); file.finishWrite(stream) }
        catch (error: Exception) { file.failWrite(stream); throw error }
    }
    override suspend fun clear() = withContext(Dispatchers.IO) { file.delete() }
}

private fun unusable(error: Exception) = error is AEADBadTagException || error is KeyPermanentlyInvalidatedException ||
    error is UnrecoverableKeyException || error is JSONException

/**
 * The stored Segno sign-in (encrypted, same Keystore scheme as [CredentialStore]). The password is never stored.
 * No generated toString: [token] is a credential and the rest is private user data.
 */
class StoredSignIn(
    val serverUrl: String, val token: String, val serverId: String, val userId: String, val username: String,
    /**
     * ADR-015 §2: the last verified `GET /server` answer's `features` and `transcode.formats` (no
     * secret), offered by a restored session until its verification answers. Null: never saved.
     */
    val media: io.github.segno_app.core.segno.MediaFeatures? = null,
    /** The device id `GET /me` named; null when not stored (counts as "differs"). */
    val deviceId: String? = null,
) {
    fun withMedia(media: io.github.segno_app.core.segno.MediaFeatures) =
        StoredSignIn(serverUrl, token, serverId, userId, username, media, deviceId)
}

/**
 * The stored JSON of [value] (what [CredentialStore.write] encrypts and [readSignIn] decrypts), with
 * [StoredSignIn.media] as `media: {features, transcodeFormats, coverSizes, waveformBatch?}` when known (the batch
 * limit is kept so a verified restore compares equal and does not rewrite the file).
 */
internal fun signInJson(value: StoredSignIn): String {
    val json = JSONObject().put("serverUrl", value.serverUrl).put("token", value.token).put("serverId", value.serverId)
        .put("userId", value.userId).put("username", value.username)
    // Optional members, same format byte (absent reads as null).
    value.deviceId?.let { json.put("deviceId", it) }
    value.media?.let { media ->
        val features = JSONObject().apply { media.features.forEach { (name, version) -> put(name, version) } }
        json.put("media", JSONObject().put("features", features).put("transcodeFormats", org.json.JSONArray(media.transcodeFormats))
            .put("coverSizes", org.json.JSONArray(media.coverSizes)).apply { media.waveformBatch?.let { put("waveformBatch", it) }
                media.coverVersion?.let { put("coverVersion", it) } })
    }
    return json.toString()
}

/** [signInJson]'s `media`; null when absent or not readable (it is only a hint). */
private fun mediaOf(json: JSONObject): io.github.segno_app.core.segno.MediaFeatures? {
    val media = json.optJSONObject("media") ?: return null
    val features = media.optJSONObject("features") ?: return null
    val formats = media.optJSONArray("transcodeFormats")
    // ADR-015 §6: absent: no renditions known (`original`) until `GET /server` answers.
    val sizes = media.optJSONArray("coverSizes")
    return io.github.segno_app.core.segno.MediaFeatures(
        features.keys().asSequence().associateWith { features.optInt(it) },
        if (formats == null) emptyList() else (0 until formats.length()).mapNotNull { formats.optString(it).takeIf(String::isNotEmpty) },
        if (sizes == null) emptyList() else (0 until sizes.length()).mapNotNull { i -> sizes.optInt(i, -1).takeIf { it > 0 } },
        media.optInt("waveformBatch", -1).takeIf { it > 0 },
        media.optString("coverVersion").takeIf { it.isNotEmpty() },
    )
}

/** The stored sign-in ([CredentialStore], fakes in tests). */
internal interface SignInStorage {
    suspend fun read(): StoredSignIn?
    suspend fun write(value: StoredSignIn)
    suspend fun clear()
}

/** Format byte of a stored [StoredSignIn]; a file with any other byte cannot be read. */
internal const val SIGN_IN_FORMAT: Byte = 2

/**
 * Decrypts the stored sign-in. The file is deleted only when it can never be read again: a missing key
 * ([key] returns null), a key Keystore reports as invalidated or unrecoverable, a failed GCM tag check, or a malformed
 * file (format check or JSON). Any other error (a transient Keystore or IO failure) returns null and keeps the file.
 * The Segno format: byte [SIGN_IN_FORMAT], 12-byte IV, GCM ciphertext of the JSON
 * `{serverUrl, token, serverId, userId, username}` (plus `media`, [signInJson], and `deviceId`). A file of another format is signed out (null, deleted).
 */
internal fun readSignIn(
    exists: () -> Boolean, bytes: () -> ByteArray, delete: () -> Unit, key: () -> SecretKey?,
): StoredSignIn? {
    if (!exists()) return null
    try {
        val data = bytes()
        // FR-2 rules: a malformed file or an unknown format can never be read: delete.
        if (data.size <= 28 || data[0] != SIGN_IN_FORMAT) { delete(); return null }
        val secret = key() ?: run { delete(); return null }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, data.copyOfRange(1, 13)))
        val json = JSONObject(String(cipher.doFinal(data.copyOfRange(13, data.size)), Charsets.UTF_8))
        return StoredSignIn(json.getString("serverUrl"), json.getString("token"), json.getString("serverId"),
            json.getString("userId"), json.getString("username"), mediaOf(json),
            json.optString("deviceId").takeIf { it.isNotBlank() })
    } catch (error: Exception) {
        if (unusable(error)) delete()
        return null
    }
}

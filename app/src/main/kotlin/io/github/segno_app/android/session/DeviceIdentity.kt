package io.github.segno_app.android.session

import android.content.Context
import java.io.File
import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * §3.1: `device.id`, a UUID per install and account, kept in plain app storage (not a secret) until the app data is
 * cleared. Segno refuses an id that belongs to another account (BP-AUTH-08), so every account signed in on this phone
 * has its own.
 *
 * - `segno-device-id`: the install's first id. Only the first account that signs in gets it: once any account is
 *   recorded, or the stored sign-in names it, a new account gets a new id.
 * - `segno-device-ids`: a JSON array, one entry per account and address: `id`, `serverId`, `userId`, `address` and
 *   `username`. The address key ignores the scheme, letter case, a trailing dot, the default port and a trailing slash;
 *   the user name is exact, as Segno's sign-in compares it. An entry is written after a sign-in with its id succeeded,
 *   and for the stored sign-in at every start and sign-out (an account signed in before accounts had their own ids).
 */
class DeviceIdentity internal constructor(private val dir: File) {
    constructor(context: Context) : this(context.filesDir)

    private val installFile = File(dir, "segno-device-id")
    private val accountsFile = File(dir, "segno-device-ids")

    private data class Entry(val id: String, val serverId: String, val userId: String, val address: String, val username: String)

    /** The id for signing in to [server] as [username]; [signedIn] is the stored sign-in, if any. */
    @Synchronized
    fun idFor(server: String, username: String, signedIn: StoredSignIn?): String {
        val address = addressKey(server)
        val name = username.trim()
        val entries = read()
        entries.firstOrNull { it.address == address && it.username == name }?.let { return it.id }
        signedIn?.deviceId?.takeIf { isUuid(it) && addressKey(signedIn.serverUrl) == address && signedIn.username == name }
            ?.let { return it }
        val install = installId()
        val claimed = entries.isNotEmpty() || signedIn?.deviceId == install
        return if (claimed) UUID.randomUUID().toString() else install
    }

    /**
     * A sign-in with [id] as `(serverId, userId)` succeeded: each of [servers] with each of [usernames] leads to [id]
     * from now on, and so does every address this account was reached by before (two spellings of one server end up
     * with one id).
     */
    @Synchronized
    fun remember(servers: Collection<String>, usernames: Collection<String>, serverId: String, userId: String, id: String) {
        val names = usernames.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val fresh = servers.mapNotNull(::addressKey).toSet().flatMap { address -> names.map { address to it } }
        val (same, others) = read().partition { it.serverId == serverId && it.userId == userId }
        val pairs = (fresh + same.map { it.address to it.username }).toSet()
        val kept = others.filterNot { (it.address to it.username) in pairs }
        write(kept + pairs.map { (address, name) -> Entry(id, serverId, userId, address, name) })
    }

    private fun installId(): String {
        readUuid(installFile)?.let { return it }
        val id = UUID.randomUUID().toString()
        atomicWrite(installFile, id)
        return id
    }

    private fun read(): List<Entry> {
        val text = runCatching { accountsFile.readText() }.getOrNull() ?: return emptyList()
        val array = try { JSONArray(text) } catch (_: JSONException) { return emptyList() }
        return (0 until array.length()).mapNotNull { index ->
            val o = array.optJSONObject(index) ?: return@mapNotNull null
            Entry(o.optString("id"), o.optString("serverId"), o.optString("userId"), o.optString("address"), o.optString("username"))
                .takeIf { isUuid(it.id) }
        }
    }

    private fun write(entries: List<Entry>) = atomicWrite(accountsFile, JSONArray(entries.map {
        JSONObject().put("id", it.id).put("serverId", it.serverId).put("userId", it.userId).put("address", it.address)
            .put("username", it.username)
    }).toString())

    private fun atomicWrite(file: File, text: String) {
        dir.mkdirs()
        val temporary = File(dir, file.name + ".tmp")
        temporary.writeText(text)
        if (!temporary.renameTo(file)) { file.writeText(text); temporary.delete() }
    }

    companion object {
        private fun isUuid(value: String) = runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)
        private fun readUuid(file: File) = runCatching { file.readText().trim() }.getOrNull()?.takeIf(::isUuid)

        /** `host[:port][/path]` of [server]: no scheme, lower case, no trailing dot, no default port, no trailing slash. */
        internal fun addressKey(server: String): String? {
            val url = runCatching { io.github.segno_app.core.net.ServerUrl.normalizeServerURL(server) }.getOrNull()?.toHttpUrlOrNull() ?: return null
            val host = url.host.lowercase().trimEnd('.')
            val port = if (url.port == 80 || url.port == 443) "" else ":${url.port}"
            return host + port + url.encodedPath.trimEnd('/')
        }
    }
}

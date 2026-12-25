package io.github.segno_app.core.segno

/**
 * api-v1 §7.9.17 / connect spec §2.16: the `Segno-Device` header every authenticated request (REST and the events
 * upgrade) and the sign-in carry: `installId=…; name=…; platform=android; model=…; app=segno-android;
 * appName=Segno%20for%20Android; appVersion=…; kind=phone|tablet|car; player=1`, each value percent-encoded UTF-8
 * (RFC 3986 unreserved characters kept), a value over 128 bytes left out (Segno would drop it).
 */
object DeviceHeader {
    const val HEADER = "Segno-Device"
    /** `appName`: the Devices page's and the web output menu's sub line ("Segno for Android 1.4.0"). */
    const val APP_NAME = "Segno for Android"
    private const val MAX_BYTES = 128

    /** The header without `kind` and `player`, set once at app start ([value]). Null: not sent (unit tests, tools). */
    @Volatile var base: String? = null
    /** The device's own kind (`phone` | `tablet`), set at app start. */
    @Volatile var kind: String? = null
    /** Android Auto is connected: `kind=car` until it disconnects (Segno keeps the latest reported kind). */
    @Volatile var inCar = false

    /**
     * Connect spec §2.16: the base kind this device reports (`phone` until [kind] is set), for its own label and icon;
     * never `car`, so while Android Auto projects the own row keeps its word and icon.
     */
    val ownKind: String get() = kind ?: "phone"

    /**
     * Connect spec §2.16 "An app's own row": the app never titles itself with its reported name; it is
     * "This" plus the word for its [ownKind], "This phone" or "This tablet", wherever it names itself (Play on, queue
     * and resume captions, toasts).
     */
    fun ownLabel(capital: Boolean = true): String = (if (capital) "This " else "this ") + if (ownKind == "tablet") "tablet" else "phone"

    /** What every [SegnoClient] request sends: always a `kind` (the own one until set) and `player=1` (the app plays). */
    val header: String? get() = base?.let { complete(it, if (inCar) "car" else ownKind, player = true) }

    /** [base] (from [value]) with the required `kind` and `player` (`1`: plays music and carries out routed commands). */
    fun complete(base: String, kind: String, player: Boolean): String = "$base; kind=${encode(kind)}; player=${if (player) 1 else 0}"

    fun value(installId: String, name: String, model: String?, appVersion: String, appName: String = APP_NAME,
        platform: String = "android", app: String = "segno-android"): String =
        listOf("installId" to installId, "name" to name, "platform" to platform, "model" to model, "app" to app,
            "appName" to appName, "appVersion" to appVersion)
            .mapNotNull { (k, v) -> v?.trim()?.takeIf { it.isNotEmpty() }?.let { k to encode(it) } }
            .filter { (_, v) -> v.length <= MAX_BYTES }
            .joinToString("; ") { (k, v) -> "$k=$v" }

    fun encode(value: String): String = buildString {
        for (b in value.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            if (c in 'A'.code..'Z'.code || c in 'a'.code..'z'.code || c in '0'.code..'9'.code || c == '-'.code || c == '.'.code ||
                c == '_'.code || c == '~'.code) append(c.toChar()) else append('%').append("%02X".format(c))
        }
    }
}

package io.github.segno_app.core.segno

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// Small readers and writers the Segno and Connect code share.

/** §2.10 timestamp (RFC 3339 UTC) → epoch ms; null when absent or unreadable. */
internal fun epochMs(time: String?): Long? = time?.let { try { java.time.Instant.parse(it).toEpochMilli() } catch (_: Exception) { null } }

/** The member [key] as text; null when absent, JSON `null` or not a primitive. */
internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

/** Song ids as a JSON array. */
internal fun jsonIds(songIds: List<String>) = JsonArray(songIds.map(::JsonPrimitive))

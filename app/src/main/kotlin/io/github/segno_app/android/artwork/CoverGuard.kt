package io.github.segno_app.android.artwork

/**
 * Size guard for every cover that leaves the app towards Android Auto or the system UI: bitmap bytes in
 * session metadata and the content-provider files behind browse artwork. A server may ignore `size` and return
 * the original (a 3000 px PNG, a 5 MB JPEG); a host decoding that, or a Binder parcel carrying it, can crash
 * the head unit. Covers above the edge or byte limit are re-encoded smaller, never dropped; only undecodable
 * data yields null.
 */
object CoverGuard {
    /** Provider edge ceiling; browse lists request the medium class, 472 px. Session bytes have a separate ceiling. */
    const val MAX_EDGE = 512
    /** The hosts' ceiling for session bytes; the store keeps the shrunk copy under this size (`CoverStore.SESSION`). */
    const val SESSION_MAX_EDGE = 1024
    /** Browse files stay far below Binder-sized data; a 472 px WebP is a few tens of KiB. */
    const val BROWSE_MAX_BYTES = 256 * 1024
    const val MIN_EDGE = 64

    /** Edges tried, largest first, for a cover that must fit [maxEdge]. */
    fun edges(maxEdge: Int): List<Int> =
        listOf(maxEdge, maxEdge * 3 / 4, maxEdge / 2, maxEdge / 4, MIN_EDGE).filter { it in MIN_EDGE..maxEdge }.distinct()

    /** [edgeOf] gives the longest edge in px (null: not an image), [shrink] re-encodes to at most that edge (null: failed). */
    fun fit(
        bytes: ByteArray,
        maxEdge: Int,
        maxBytes: Int,
        shrink: (ByteArray, Int) -> ByteArray? = ::shrinkJpeg,
        edgeOf: (ByteArray) -> Int? = ::longestEdge,
        edges: List<Int> = edges(maxEdge),
    ): ByteArray? {
        val longest = edgeOf(bytes)?.takeIf { it > 0 } ?: return null
        if (longest <= maxEdge && bytes.size <= maxBytes) return bytes
        for (edge in edges) {
            val small = try { shrink(bytes, edge) } catch (_: OutOfMemoryError) { null }
            if (small != null && small.size in 1..maxBytes) return small
        }
        return null
    }

    /** Bytes whose header decodes with both edges above zero: a proxy, login or error page sent as `200` is not an image. */
    fun isImage(bytes: ByteArray): Boolean {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        return bounds.outWidth > 0 && bounds.outHeight > 0
    }

    fun longestEdge(bytes: ByteArray): Int? {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        return maxOf(bounds.outWidth, bounds.outHeight).takeIf { it > 0 }
    }

    /** The decoded size of a [width] x [height] image whose longest edge must be at most [edge]: aspect kept, never up. */
    fun shrinkTarget(width: Int, height: Int, edge: Int): Pair<Int, Int> {
        val longest = maxOf(width, height)
        if (longest <= edge) return width to height
        val ratio = edge.toDouble() / longest
        return maxOf(1, Math.round(width * ratio).toInt()) to maxOf(1, Math.round(height * ratio).toInt())
    }

    /** Media type of cover bytes by their signature: Segno sends WebP, [shrinkJpeg] and the placeholder write JPEG. */
    fun mimeType(bytes: ByteArray): String = when {
        bytes.size >= 12 && String(bytes, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(bytes, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> "image/webp"
        bytes.size >= 4 && bytes[0] == 0x89.toByte() && String(bytes, 1, 3, Charsets.ISO_8859_1) == "PNG" -> "image/png"
        else -> "image/jpeg"
    }

    /**
     * Re-encode as JPEG, longest edge at most [edge]. Decoded straight to the target size
     * ([shrinkTarget], no full-size bitmap and no second scaled one), recycled after the encode.
     */
    fun shrinkJpeg(bytes: ByteArray, edge: Int): ByteArray? {
        val bitmap = try {
            android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(java.nio.ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                val (w, h) = shrinkTarget(info.size.width, info.size.height, edge)
                if (w != info.size.width || h != info.size.height) decoder.setTargetSize(w, h)
            }
        } catch (_: java.io.IOException) { return null } catch (_: IllegalArgumentException) { return null }
        return try {
            // A transparent picture (Segno's playlist pictures) keeps its alpha: WebP; an opaque one stays JPEG.
            val format = if (bitmap.hasAlpha()) android.graphics.Bitmap.CompressFormat.WEBP_LOSSY else android.graphics.Bitmap.CompressFormat.JPEG
            java.io.ByteArrayOutputStream().use { out -> bitmap.compress(format, 85, out); out.toByteArray() }
        } finally { bitmap.recycle() }
    }
}

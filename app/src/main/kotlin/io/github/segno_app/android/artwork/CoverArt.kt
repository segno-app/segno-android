package io.github.segno_app.android.artwork

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.drawscope.withTransform
import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import io.github.segno_app.android.session.Session
import io.github.segno_app.core.segno.CoverClass
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import androidx.compose.ui.graphics.graphicsLayer

/**
 * Authenticated URLs are transient: neither cache ever uses them as a key. A cover is asked for by its size class
 * ([CoverClass], named at every call site); [size] is the class's wanted edge, which keys both caches.
 */
data class CoverArt(val id: String, val sizeClass: CoverClass) {
    val size: Int get() = sizeClass.wanted
}

/**
 * How large a cover decodes. Large covers decode at most at the screen width (the sleeve, the album
 * header and the artist banner draw full width, cropped, so the shorter edge reaches it); small and medium decode as sent.
 * AA-2 guard: bytes at least twice the class's edge (a server ignoring `size`, or a larger stored copy) decode down to it.
 * Never upscaled. One bitmap per cover and class is shared by every element of that class.
 */
internal object CoverDecode {
    /** Bitmaps are native memory since Android 8 (ADR-010). */
    const val MEMORY_CACHE_BYTES = 128 * 1024 * 1024

    /** Largest decoded picture: a cover of an extreme shape decodes smaller than its class asks for. */
    const val MAX_PIXELS = 8_000_000L

    /** The decoded width and height for a [width] x [height] cover of [cover] on a screen [screenWidth] px wide. */
    fun target(width: Int, height: Int, cover: CoverClass, screenWidth: Int): Pair<Int, Int> {
        val (w, h) = classTarget(width, height, cover, screenWidth)
        val pixels = w.toLong() * h
        if (pixels <= MAX_PIXELS) return w to h
        val scale = Math.sqrt(MAX_PIXELS.toDouble() / pixels)
        // The shorter edge is at least 1, so the longer one of a very thin cover needs its own limit.
        fun edge(length: Int) = (length * scale).toLong().coerceIn(1, MAX_PIXELS).toInt()
        val (tw, th) = edge(w) to edge(h)
        return if (tw.toLong() * th <= MAX_PIXELS) tw to th
        else if (tw > th) (MAX_PIXELS / th).toInt() to th else tw to (MAX_PIXELS / tw).toInt()
    }

    private fun classTarget(width: Int, height: Int, cover: CoverClass, screenWidth: Int): Pair<Int, Int> {
        val shorter = minOf(width, height)
        val edge = when {
            cover == CoverClass.LARGE -> screenWidth
            shorter >= 2 * cover.wanted -> cover.wanted
            else -> return width to height
        }
        if (edge <= 0 || shorter <= edge) return width to height
        val scale = edge.toDouble() / shorter
        return maxOf(1, Math.round(width * scale).toInt()) to maxOf(1, Math.round(height * scale).toInt())
    }

    /** Software bitmaps: the artist banner reads pixels for its colour, and [prepareToDraw] uploads the texture early. */
    fun decode(data: ByteArray, cover: CoverClass, screenWidth: Int): android.graphics.Bitmap = try {
        android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(java.nio.ByteBuffer.wrap(data))) { decoder, info, _ ->
            decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
            val (w, h) = target(info.size.width, info.size.height, cover, screenWidth)
            if (w != info.size.width || h != info.size.height) decoder.setTargetSize(w, h)
        }.also { it.prepareToDraw() }
    } catch (e: IOException) { throw e } catch (e: Exception) { throw IOException("Artwork unavailable", e) }
}
object CoverArtKeyer {
    /** §6.5: the renderer [version] is part of the key (a new renderer: each cover fetched once more). */
    fun key(serverKey: String, art: CoverArt, version: String? = null): String =
        "art:$serverKey:${art.id}:${art.size}" + (version?.let { ":v=$it" } ?: "")
    fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    fun pictureFile(directory: File, account: String, art: CoverArt, version: String? = null): File =
        File(directory, digest(key(account, art, version)))
}
/**
 * §6.5: `GET /covers/{coverId}?size=`, the token in the header only. A Segno `401` ends the
 * session through [media] (`segnoUnauthorized` for [session]'s own token, off this thread); the error still propagates.
 * ADR-015 §6: the size is the one the server offers (`covers.sizes`, else `original`; [CoverGuard.fit] shrinks
 * oversized bytes where it matters). While the server's media features are unknown (neither saved nor answered), nothing
 * is requested and the placeholder shows.
 */
internal suspend fun segnoCover(session: Session, media: io.github.segno_app.core.segno.MediaRequests?, art: CoverArt): ByteArray {
    val features = session.knownFeatures ?: throw IOException("Server features not known")
    return try { session.segno.cover(art.id, art.size, features.coverSizes, features.coverVersion) } catch (e: io.github.segno_app.core.segno.SegnoError.Problem) {
        if (e.unauthorized) media?.unauthorized()
        throw e
    }
}

/** The cover store's key for bytes fetched at [size]: one [CoverStore.ORIGINAL] while the server offers no renditions. */
internal fun coverStoredAs(session: Session, size: Int): Int =
    if (session.knownFeatures?.coverSizes?.isEmpty() == true) io.github.segno_app.core.cache.CoverStore.ORIGINAL else size

class CoverArtFetcher(context: Context, private val session: Session) {
    private val resources = context.resources
    private val directory by lazy { File(context.cacheDir, "artwork") }
    val serverKey = session.accountKey
    private val app = context.applicationContext as? io.github.segno_app.android.SegnoApp
    /** OF-1c1: this account's music cache, whose one cover store holds the kept covers (same lock, line and size total as their owners). */
    private fun kept(): io.github.segno_app.core.cache.TrackCache? = app?.trackCache?.takeIf { it.directory.name == serverKey }
    private fun readImage(file: File): ByteArray? = runCatching { file.readBytes().takeIf(CoverGuard::isImage) }.getOrNull()
    private val lock = Mutex()
    private val bitmaps = object : android.util.LruCache<String, android.graphics.Bitmap>(CoverDecode.MEMORY_CACHE_BYTES) {
        override fun sizeOf(key: String, value: android.graphics.Bitmap) = value.allocationByteCount
    }
    /** §6.5 `covers.version`, read per call (it arrives with `GET /server`). */
    private val version: String? get() = session.knownFeatures?.coverVersion
    private fun keyOf(art: CoverArt) = CoverArtKeyer.key(serverKey, art, version)
    fun cached(art: CoverArt): android.graphics.Bitmap? = bitmaps.get(keyOf(art))
    /** ART-1: moves when covers that failed may load now (back ONLINE with the screen on); [CoverImage] tries again. */
    val retries: kotlinx.coroutines.flow.StateFlow<Int> = app?.coverRetries?.ticks ?: kotlinx.coroutines.flow.MutableStateFlow(0)
    suspend fun bytes(art: CoverArt): ByteArray = withContext(Dispatchers.IO) {
        io.github.segno_app.android.diag.BatteryLog.count(io.github.segno_app.android.diag.BatteryIds.ARTWORK_LOADS)
        val store = kept()?.covers?.also { it.version = version }
        // ADR-015 §6: the key is Segno's coverId, which names one image for good (§6.5): no revalidation, no refresh.
        // OF-1c1 order: the store's exact size, the old picture cache's exact size (moved into the store), the store's
        // larger copy; then the network, then (failed) the store's smaller copy. Never a request from the store.
        lock.withLock { local(art) }?.let { return@withContext it }
        if (io.github.segno_app.android.BuildConfig.DEBUG) android.util.Log.d("SegnoArtwork", "network ${art.size}") // BAT-4b trace: size only
        val bytes = try { segnoCover(session, app?.sessionMedia(session), art) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            // OF-1c1 offline: a copy of an older renderer, else a large request falls back to the stored medium copy, a
            // medium one to the small copy.
            (store?.lookup(art.id, art.size) ?: store?.fallback(art.id, art.size))?.let(::readImage)?.let { return@withContext it }
            throw IOException("Artwork unavailable")
        }
        coroutineContext.ensureActive()
        lock.withLock {
            // A successful HTTP status can still contain a proxy/login/error page. Never poison the cache.
            if (!CoverGuard.isImage(bytes)) throw IOException("Artwork unavailable")
            val cache = kept()
            // ART-1: every size fetched is kept as delivered in the durable store (songs give way, never the artwork);
            // without renditions the original once, for every size.
            val stored = cache != null && runCatching { cache.putCover(art.id, coverStoredAs(session, art.size), bytes) }.getOrDefault(false)
            // No music cache for this account yet (the first moments after sign-in), or the store refused it
            // (below Keep free space, nothing can give way): the old picture cache holds it, and local() moves it in later.
            if (!stored && cache?.retired != true) runCatching { writePicture(art, bytes) }
            bytes
        }
    }
    /** The old picture cache (`cacheDir/artwork`): written only while this account has no durable store yet. Under [lock]. */
    private fun writePicture(art: CoverArt, bytes: ByteArray) {
        directory.mkdirs()
        val file = CoverArtKeyer.pictureFile(directory, serverKey, art, version)
        val temp = File.createTempFile(file.name, ".tmp", directory)
        try { temp.writeBytes(bytes); check(temp.renameTo(file)) } finally { temp.delete() }
        var total = directory.listFiles().orEmpty().sumOf { it.length() }
        directory.listFiles().orEmpty().sortedBy { it.lastModified() }.forEach {
            if (total > 256L * 1024 * 1024) { total -= it.length(); it.delete() }
        }
    }
    /**
     * The copies on the phone for [art], in the OF-1c1 order (store exact, old picture cache exact, store larger).
     * An old picture-cache copy moves into the store without a download. Call under [lock].
     */
    private fun local(art: CoverArt): ByteArray? {
        val (id, size) = art.id to art.size
        val file = CoverArtKeyer.pictureFile(directory, serverKey, art, version)
        val covers = kept()?.covers
        val picture = {
            if (!file.isFile) null else file.readBytes().let { cached ->
                if (CoverGuard.isImage(cached)) cached.also { if (covers == null) file.setLastModified(System.currentTimeMillis()) else covers.adopt(id, size, file) }
                // A stored file that is not an image (an error page with a 200) is never served.
                else { file.delete(); null }
            }
        }
        if (covers == null) return picture()
        // The current renderer's copies only: an older one is fetched again (and read if that fails, above).
        return covers.current(id, size)?.let(::readImage) ?: picture() ?: covers.largerCurrent(id, size)?.let(::readImage)
    }
    /** Decoding is CPU-bound: two at a time keeps a fast flick through a large grid from starving the UI and render threads. */
    private val decodeGate = kotlinx.coroutines.sync.Semaphore(2)
    suspend fun bitmap(art: CoverArt): android.graphics.Bitmap = withContext(Dispatchers.Default) {
        val key = keyOf(art)
        bitmaps.get(key)?.let { return@withContext it }
        val data = bytes(art)
        val bitmap = decodeGate.withPermit { CoverDecode.decode(data, art.sizeClass, resources.displayMetrics.widthPixels) }
        // Two cold misses for one cover both decode; the first to finish is the one bitmap every element shares (an offline
        // fallback that wins this race stays for the session, as any fallback does without a race).
        synchronized(bitmaps) { bitmaps.get(key) ?: bitmap.also { bitmaps.put(key, it) } }
    }
}

/** [sizeClass] is the element's size class, named at every call site (no default). */
@Composable
fun CoverImage(fetcher: CoverArtFetcher, id: String?, modifier: Modifier = Modifier, sizeClass: CoverClass,
    alignment: androidx.compose.ui.Alignment = androidx.compose.ui.Alignment.Center,
    /** Drawn instead of the app logo when there is no id or the load failed (AV-4: artists show their initials). */
    missing: (@Composable BoxScope.() -> Unit)? = null) {
    val cached = remember(fetcher, id, sizeClass) { id?.let { fetcher.cached(CoverArt(it, sizeClass)) } }
    var failed by remember(fetcher, id, sizeClass) { mutableStateOf(false) }
    // A cover that failed (offline) is tried again when ONLINE returns with the screen on,
    // without being scrolled off and back.
    val retry by fetcher.retries.collectAsState()
    var attempt by remember(fetcher, id, sizeClass) { mutableIntStateOf(0) }
    LaunchedEffect(retry) { if (failed) attempt++ }
    val bitmap by produceState<android.graphics.Bitmap?>(cached, fetcher, id, sizeClass, attempt) {
        value = cached
        if (id != null && cached == null) try { value = fetcher.bitmap(CoverArt(id, sizeClass)); failed = false }
        catch (e: CancellationException) { throw e } catch (_: Exception) { failed = true }
    }
    // A cached cover draws at once. A late one fades in over the placeholder; a Crossfade per cell is too heavy for a 2,000-cell grid.
    Box(modifier) {
        val image = bitmap
        var settled by remember(fetcher, id, sizeClass) { mutableStateOf(cached != null) }
        if (image == null || !settled) {
            val absent = id == null || failed
            if (absent && missing != null) missing() else CoverPlaceholder(missing = absent)
        }
        if (image != null) {
            val alpha = remember(image) { androidx.compose.animation.core.Animatable(if (settled) 1f else 0f) }
            LaunchedEffect(image) { if (!settled) { alpha.animateTo(1f, androidx.compose.animation.core.tween(150)); settled = true } }
            Image(image.asImageBitmap(), null, Modifier.fillMaxSize().graphicsLayer { this.alpha = alpha.value }, alignment = alignment, contentScale = ContentScale.Crop)
        }
    }
}

/** The neutral artwork tile (the loading tile's tone). */
val CoverTile = io.github.segno_app.android.ui.theme.SurfaceHigh

/** Static loading tile, or the macOS espresso/ink barred monogram (SegnoPlaceholderCover.svg). */
@Composable
internal fun CoverPlaceholder(missing: Boolean) {
    if (!missing) { Box(Modifier.fillMaxSize().background(CoverTile)); return }
    androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) { drawSegnoPlaceholder() }
}

/** The barred monogram on its espresso ground, in a 1024 box scaled to the draw size (shared by [CoverPlaceholder] and [placeholderCover]). */
internal fun androidx.compose.ui.graphics.drawscope.DrawScope.drawSegnoPlaceholder() {
    drawRect(Color(0xFF211F1C))
    val ink = androidx.compose.ui.graphics.Brush.radialGradient(listOf(Color(0xFF6B5638), Color(0xFF4B3E2E)), Offset(527.62f, 512f), 250f)
    val highlight = Color(0xFFFFE9C8).copy(alpha = .09f)
    val shadow = Color(0xFF0B0A09).copy(alpha = .55f)
    val radius = CornerRadius(14.445f)
    val bars = PlaceholderBars
    withTransform({ scale(size.width / 1024f, size.height / 1024f, Offset.Zero) }) {
        // Three passes over all bars, in this order: the highlight, the shadow 3 higher, the ink 1 lower and 4 shorter.
        for (i in bars.indices step 3) drawRoundRect(highlight, Offset(bars[i], bars[i + 1]), Size(28.89f, bars[i + 2]), radius)
        for (i in bars.indices step 3) drawRoundRect(shadow, Offset(bars[i], bars[i + 1] - 3f), Size(28.89f, bars[i + 2]), radius)
        for (i in bars.indices step 3) drawRoundRect(ink, Offset(bars[i], bars[i + 1] + 1f), Size(28.89f, bars[i + 2] - 4f), radius)
    }
}

/** The monogram's 16 bars as left, top, height (each 28.89 wide) in the 1024 box: the highlight pass of [drawSegnoPlaceholder]. */
private val PlaceholderBars = floatArrayOf(
    327.625f, 405.85f, 218.30f,
    370.105f, 334.93f, 360.14f,
    412.585f, 296.75f, 184.04f,
    412.585f, 549.21f, 184.04f,
    455.075f, 275.13f, 150.92f,
    455.075f, 603.95f, 150.92f,
    497.555f, 265.72f, 144.19f,
    497.555f, 620.09f, 144.19f,
    540.035f, 267.13f, 145.07f,
    540.035f, 617.80f, 145.07f,
    582.525f, 279.55f, 154.95f,
    582.525f, 595.50f, 154.95f,
    625.005f, 304.93f, 141.32f,
    625.005f, 583.75f, 141.32f,
    667.485f, 349.12f, 97.13f,
    667.485f, 583.75f, 97.13f
)

/**
 * AA-4b: [CoverPlaceholder] as JPEG bytes at [edge] px, for hosts that read covers through [ArtworkContentProvider]
 * (Android Auto): a cover with no copy on the phone that the server can't send shows what the phone shows, not a failed URI.
 */
internal fun placeholderCover(edge: Int): ByteArray {
    val bitmap = android.graphics.Bitmap.createBitmap(edge, edge, android.graphics.Bitmap.Config.ARGB_8888)
    androidx.compose.ui.graphics.drawscope.CanvasDrawScope().draw(androidx.compose.ui.unit.Density(1f), androidx.compose.ui.unit.LayoutDirection.Ltr,
        androidx.compose.ui.graphics.Canvas(bitmap.asImageBitmap()), Size(edge.toFloat(), edge.toFloat())) { drawSegnoPlaceholder() }
    return java.io.ByteArrayOutputStream().also { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it); bitmap.recycle() }.toByteArray()
}

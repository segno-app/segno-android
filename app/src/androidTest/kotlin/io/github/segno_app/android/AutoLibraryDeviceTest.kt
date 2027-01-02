package io.github.segno_app.android

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.media3.common.MediaMetadata
import io.github.segno_app.android.artwork.CoverGuard
import io.github.segno_app.android.playback.CurrentArtworkData
import io.github.segno_app.android.playback.MetadataGuard
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaBrowser
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.artwork.ArtworkContentProvider
import io.github.segno_app.android.playback.PlaybackService
import io.github.segno_app.android.session.SessionState
import io.github.segno_app.core.testing.FakeSegnoServer
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
// Media3's copy of MediaBrowserCompat: the client Android Auto uses, served by Media3's legacy bridge.
import androidx.media3.session.legacy.MediaBrowserCompat as LegacyBrowser
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** What Android Auto does, driven through the public MediaBrowser API against the fake server. */
@UnstableApi
class AutoLibraryDeviceTest {
    /** True when no URI-looking field of [metadata] points at a web server. */
    private fun hasNoWebUri(metadata: MediaMetadata): Boolean {
        if (!MetadataGuard.isLocal(metadata.artworkUri)) return false
        val extras = metadata.extras ?: return true
        return extras.keySet().none { key ->
            when (val v = extras.get(key)) {
                is String -> v.startsWith("http://", true) || v.startsWith("https://", true)
                is android.net.Uri -> !MetadataGuard.isLocal(v)
                else -> false
            }
        }
    }
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val sessions get() = (context.applicationContext as SegnoApp).sessions
    private var browser: MediaBrowser? = null
    private var legacy: LegacyBrowser? = null

    private fun <T> main(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }
    private fun <T> Future<T>.await(): T = get(20, TimeUnit.SECONDS)
    private fun eventually(what: String, check: () -> Boolean) {
        val deadline = android.os.SystemClock.elapsedRealtime() + 20_000
        var tries = 0
        while (!check()) {
            assertTrue("Timed out: $what", android.os.SystemClock.elapsedRealtime() < deadline && ++tries < 2_000)
            Thread.sleep(25)
        }
    }

    @Before fun setup() {
        java.util.logging.Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = java.util.logging.Level.OFF
        instrumentation.uiAutomation.executeShellCommand("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS").close()
        runBlocking { sessions.signOut() }
        browser = main {
            MediaBrowser.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync()
        }.await()
    }

    @After fun teardown() {
        main { legacy?.disconnect(); legacy = null; browser?.let { it.clearMediaItems(); it.release() } }
        browser = null
        runBlocking { sessions.signOut() }
        context.stopService(Intent(context, PlaybackService::class.java))
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
    }

    private fun browser(): MediaBrowser = browser!!

    private fun children(parent: String, page: Int = 0, size: Int = 50): List<MediaItem> {
        val result = main { browser().getChildren(parent, page, size, null) }.await()
        assertEquals("children of $parent", LibraryResult.RESULT_SUCCESS, result.resultCode)
        return result.value!!
    }

    /** [waitFor] is an album of this test's own fake (one account per fake): its index, not any complete one. */
    private fun signIn(server: FakeSegnoServer, waitFor: String = "album-1") {
        assertNull(runBlocking { sessions.login(server.baseUrl, "synthetic", "synthetic-password") })
        assertTrue(sessions.state.value is SessionState.Connected)
        val app = context.applicationContext as SegnoApp
        eventually("the index holds $waitFor") { indexHasAlbum(app, waitFor) }
    }

    @Test(timeout = 180_000) fun browseRootToShelvesToAlbumToTracksWithPaging() {
        FakeSegnoServer().use { server ->
            signIn(server)
            val root = main { browser().getLibraryRoot(null) }.await()
            assertEquals(LibraryResult.RESULT_SUCCESS, root.resultCode)
            assertTrue(root.value!!.mediaMetadata.isBrowsable == true)
            val tabs = children(root.value!!.mediaId)
            assertEquals(listOf("Home", "DJs", "Playlists", "Queues"), tabs.map { it.mediaMetadata.title.toString() })
            val shelves = children("home")
            // Continue Listening shows (the fake lists `features.resume`).
            assertEquals(listOf("Recently Added", "Recent Releases", "Recently Played", "Continue Listening", "Playlists"),
                shelves.map { it.mediaMetadata.title.toString() })
            val albums = children("home/newest")
            // The index's `added` order (Segno's createdAt): album-2 is the newer one in the fake.
            assertEquals(listOf("album/album-2", "album/album-1"), albums.map { it.mediaId })
            assertTrue(albums.all { it.mediaMetadata.isBrowsable == true && it.mediaMetadata.isPlayable == false })
            val tracks = children("album/album-1")
            assertEquals(listOf("Signal One", "Signal Two"), tracks.map { it.mediaMetadata.title.toString() })
            assertEquals(listOf("track/track-1@album/album-1", "track/track-2@album/album-1"), tracks.map { it.mediaId })
            // Browse covers are small files, requested at the browse size (the medium class).
            assertEquals("472", albums.first { it.mediaMetadata.artworkUri != null }.mediaMetadata.artworkUri!!.getQueryParameter("size"))
            // Paging: one item per page, then an empty page past the end.
            assertEquals(listOf("album/album-2"), children("home/newest", 0, 1).map { it.mediaId })
            assertEquals(listOf("album/album-1"), children("home/newest", 1, 1).map { it.mediaId })
            assertTrue(children("home/newest", 2, 1).isEmpty())
            // There are no Albums and Artists tabs: their ids are unknown.
            for (former in listOf("albums", "artists"))
                assertNotEquals(former, LibraryResult.RESULT_SUCCESS, main { browser().getChildren(former, 0, 10, null) }.await().resultCode)
            assertEquals(listOf("playlist/playlist-1"), children("playlists").map { it.mediaId })
            val unknown = main { browser().getChildren("nonsense", 0, 10, null) }.await()
            assertNotEquals(LibraryResult.RESULT_SUCCESS, unknown.resultCode)
            val item = main { browser().getItem("album/album-2") }.await()
            assertEquals("Colour Study", item.value!!.mediaMetadata.title.toString())
        }
    }

    /** BP-CONN-28: the car's Continue shelf is the index's points (the feed's `resume` items); its node plays the album from the resume track. */
    @Test(timeout = 180_000) fun continueShelfListsTheResumePointAndPlaysTheAlbumFromItsTrack() {
        FakeSegnoServer().use { server ->
            server.segnoMedia.resumePoints["album-1"] = io.github.segno_app.core.testing.FakeSegnoMedia.ResumeEntry("track-2", 1, 0,
                1_700_000_000_000)
            signIn(server)
            eventually("the Continue shelf lists album-1 at track-2") {
                children("home/continue").map { it.mediaId } == listOf("continue/album-1@track-2")
            }
            val item = children("home/continue").single()
            assertEquals("Continuous Signal", item.mediaMetadata.title.toString())
            assertTrue(item.mediaMetadata.isPlayable == true)
            // Prepared, not played: the queue is the whole album with the resume track current at 0:00.
            main { browser().apply { setMediaItem(item); prepare() } }
            val b = browser()
            eventually("the album queued from track-2") { main { b.mediaItemCount == 2 && b.currentMediaItemIndex == 1 } }
            main {
                assertEquals(listOf("song/track-1", "song/track-2"), (0 until b.mediaItemCount).map { b.getMediaItemAt(it).mediaId })
                assertTrue(b.currentPosition < 1_000)
            }
        }
    }

    @Test(timeout = 180_000) fun playingATrackQueuesItsAlbumFromThatTrackAndSessionExposesTheQueue() {
        FakeSegnoServer().use { server ->
            signIn(server)
            // A foreground activity permits Android 16's audio-focus request.
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val track = children("album/album-1")[1]
            main { browser().apply { setMediaItem(track); prepare(); play() } }
            val b = browser()
            eventually("queue of the album with the selected track current") {
                main { b.mediaItemCount == 2 && b.currentMediaItemIndex == 1 }
            }
            eventually("playing") { main { b.isPlaying } }
            main {
                assertEquals(listOf("song/track-1", "song/track-2"), (0 until b.mediaItemCount).map { b.getMediaItemAt(it).mediaId })
                assertEquals("Signal Two", b.currentMediaItem!!.mediaMetadata.title.toString())
                val art = b.currentMediaItem!!.mediaMetadata.artworkUri.toString()
                assertTrue("Artwork is a credential-free content URI: $art", art.startsWith("content://${ArtworkContentProvider.AUTHORITY}/art/"))
                assertFalse(art.contains("synthetic") || art.contains("127.0.0.1") || ("t" in b.currentMediaItem!!.mediaMetadata.artworkUri!!.queryParameterNames) || ("s" in b.currentMediaItem!!.mediaMetadata.artworkUri!!.queryParameterNames))
                b.pause()
            }
            Thread.sleep(500)
            instrumentation.uiAutomation.takeScreenshot().let { bitmap ->
                java.io.File(context.filesDir, "p47-synthetic-playback.png").outputStream().use {
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
                bitmap.recycle()
            }
        }
    }

    /** Playlists and Continue Listening queue their containers. */
    @Test(timeout = 180_000) fun playlistsAndContinueListeningQueueTheirContainers() {
        FakeSegnoServer().use { server ->
            signIn(server)
            val b = browser()
            val fromPlaylist = children("playlist/playlist-1")[1]
            main { b.setMediaItem(fromPlaylist) }
            eventually("playlist queue from its second track") { main { b.mediaItemCount == 2 && b.currentMediaItemIndex == 1 } }
            main { assertEquals(listOf("song/track-1", "song/track-3"), (0 until 2).map { b.getMediaItemAt(it).mediaId }) }
            // A whole album from the top.
            val colour = children("home/newest").single { it.mediaId == "album/album-2" }
            main { b.setMediaItem(colour) }
            eventually("album queue") { main { b.mediaItemCount == 1 && b.getMediaItemAt(0).mediaId == "song/track-3" } }
        }
    }

    /** SystemUI and Auto's now-playing read the framework session without `onConnect`, so no URI grant: the cover must be bitmap data. */
    @Test(timeout = 180_000) fun currentItemMetadataCarriesTheCoverAsBytesForControllersWithoutAGrant() {
        FakeSegnoServer().use { server ->
            signIn(server)
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val b = legacyConnect()
            val track = children("album/album-1")[1]
            main { browser().apply { setMediaItem(track); prepare(); play() } }
            // What SystemUI sees: the plain framework MediaController of the session.
            val framework = main {
                val token = b.sessionToken.token as android.media.session.MediaSession.Token
                android.media.session.MediaController(context, token)
            }
            fun art() = main { framework.metadata }
            eventually("framework metadata carries the cover bitmap") { art()?.getBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART) != null }
            val metadata = art()!!
            val bitmap = metadata.getBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART)!!
            assertTrue("Decoded cover: ${bitmap.width}x${bitmap.height}", bitmap.width > 0 && bitmap.height > 0)
            assertNotNull(metadata.getBitmap(android.media.MediaMetadata.METADATA_KEY_DISPLAY_ICON))
            for (key in listOf(android.media.MediaMetadata.METADATA_KEY_ART_URI, android.media.MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
                android.media.MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI)) assertNull("No provider URI for $key", metadata.getString(key))
            // The queue keeps the credential-free URI for hosts that hold a grant; the player-level metadata carries the bytes.
            main {
                assertTrue(browser().mediaMetadata.artworkData!!.size > 100)
                assertNull(browser().mediaMetadata.artworkUri)
                assertTrue(browser().currentMediaItem!!.mediaMetadata.artworkUri.toString().startsWith("content://${ArtworkContentProvider.AUTHORITY}/art/"))
                browser().pause()
            }
            // Also while no item is prepared (stopped): the session still shows an item, and it must not fall back to the URI.
            main { browser().stop() }
            eventually("stopped") { main { browser().playbackState == androidx.media3.common.Player.STATE_IDLE } }
            Thread.sleep(300)
            main { assertTrue(browser().mediaItemCount > 0) }
            val stopped = art()!!
            assertNotNull("Cover after stop", stopped.getBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART))
            assertNull(stopped.getString(android.media.MediaMetadata.METADATA_KEY_ART_URI))
            assertNull(stopped.getString(android.media.MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI))
            // Signing out empties the queue and the cover with it.
            runBlocking { sessions.signOut() }
            eventually("cover cleared on sign-out") { art()?.getBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART) == null }
        }
    }

    @Test(timeout = 180_000) fun artworkIsServedThroughTheContentProviderWithoutCredentials() {
        FakeSegnoServer().use { server ->
            signIn(server)
            val album = children("home/newest")[0]
            val uri = album.mediaMetadata.artworkUri!!
            assertEquals(ArtworkContentProvider.AUTHORITY, uri.authority)
            assertNull("No credentials or server address in the URI", uri.getQueryParameter("t") ?: uri.getQueryParameter("s") ?: uri.getQueryParameter("u"))
            assertFalse(uri.toString().contains("127.0.0.1"))
            val bytes = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            assertTrue("JPEG magic", bytes.size > 100 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte())
            // Signed out, the provider serves nothing.
            runBlocking { sessions.signOut() }
            assertNull(ArtworkContentProvider.uri("album-2", 300))
            assertThrows(java.io.FileNotFoundException::class.java) { context.contentResolver.openInputStream(uri)!!.close() }
        }
    }

    @Test(timeout = 180_000) fun untrustedCallersCannotReadArtworkAndForgedUrisAreRefused() {
        FakeSegnoServer().use { server ->
            signIn(server)
            val uri = children("home/newest")[0].mediaMetadata.artworkUri!!
            // The shell uid is another caller with no grant: the provider is not exported.
            val (out, stdin, err) = instrumentation.uiAutomation.executeShellCommandRwe("content read --uri '$uri'")
            stdin.close()
            val data = ParcelFileDescriptor.AutoCloseInputStream(out).use { it.readBytes() }
            val shell = ParcelFileDescriptor.AutoCloseInputStream(err).use { String(it.readBytes()) }
            assertEquals("No image bytes reach an untrusted caller", 0, data.size)
            assertTrue("Untrusted caller must be denied, got: ${shell.take(300)}",
                shell.contains("SecurityException") || shell.contains("not exported") || shell.contains("Permission Denial"))
            // Even this app cannot use a URI whose MAC is missing, wrong or made for another id.
            val bare = uri.buildUpon().clearQuery().appendQueryParameter("size", "472").build()
            val forged = uri.buildUpon().clearQuery().appendQueryParameter("size", "472").appendQueryParameter("k", "00".repeat(16)).build()
            val swapped = ArtworkContentProvider.uri("album-2")!!.buildUpon().path("/art/album-1").build()
            for (bad in listOf(bare, forged, swapped))
                assertThrows(java.io.FileNotFoundException::class.java) { context.contentResolver.openInputStream(bad)!!.close() }
            // Opaque: two installs-worth of keys differ; at least the MAC is not derivable from the id alone.
            assertEquals(32, uri.getQueryParameter("k")!!.length)
        }
    }

    @Test(timeout = 180_000) fun signedOutBrowsingAsksForSignInOnThePhone() {
        assertEquals(LibraryResult.RESULT_SUCCESS, main { browser().getLibraryRoot(null) }.await().resultCode)
        val result = main { browser().getChildren("root", 0, 50, null) }.await()
        assertEquals(LibraryResult.RESULT_ERROR_SESSION_AUTHENTICATION_EXPIRED, result.resultCode)
        assertEquals(io.github.segno_app.android.playback.AutoLibraryCallback.CAR_NOT_CONNECTED, result.sessionError?.message)
    }
    private fun legacyConnect(): LegacyBrowser {
        val connected = java.util.concurrent.CompletableFuture<Unit>()
        legacy = main {
            LegacyBrowser(context, ComponentName(context, PlaybackService::class.java),
                object : LegacyBrowser.ConnectionCallback() {
                    override fun onConnected() { connected.complete(Unit) }
                    override fun onConnectionFailed() { connected.completeExceptionally(AssertionError("Legacy connection failed")) }
                }, null).also { it.connect() }
        }
        connected.await()
        assertEquals("root", main { legacy!!.root })
        assertEquals("Main remains responsive", main { "Main remains responsive" })
        return legacy!!
    }

    @Test(timeout = 60_000) fun legacyBrowserConnectsWhileSignedOutAndReloadsAfterSignIn() {
        val b = legacyConnect()
        val signedOut = java.util.concurrent.CompletableFuture<Unit>()
        val loaded = java.util.concurrent.CompletableFuture<List<String>>()
        main { b.subscribe("root", android.os.Bundle(), object : LegacyBrowser.SubscriptionCallback() {
            override fun onError(parentId: String?, options: android.os.Bundle?) { signedOut.complete(Unit) }
            override fun onChildrenLoaded(parentId: String?, children: MutableList<LegacyBrowser.MediaItem>?, options: android.os.Bundle?) {
                if (children.isNullOrEmpty()) signedOut.complete(Unit) else loaded.complete(children.map { it.mediaId!! })
            }
        }) }
        signedOut.await()
        FakeSegnoServer().use { server ->
            signIn(server)
            assertEquals(listOf("home", "djs", "playlists", "queues"), loaded.await())
        }
    }

    @Test(timeout = 60_000) fun legacyBrowserConnectsDuringDelayedCredentialRestoration() {
        // Delay the actual storage read, rather than merely delaying a network verification after restoration.
        val app = context.applicationContext as SegnoApp
        val original = app.sessions
        val field = SegnoApp::class.java.getDeclaredField("sessions").apply { isAccessible = true }
        val reading = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        FakeSegnoServer().use { server ->
            // ADR-014 §5: the car's root is empty until the account's index completed a snapshot, and the swapped
            // repository below is not the one the library sync follows: sync this fake's account first, then restore it
            // with a token the fake issued.
            signIn(server)
            runBlocking { sessions.signOut() }
            val token = runBlocking { io.github.segno_app.core.segno.SegnoClient(server.baseUrl, null, okhttp3.OkHttpClient())
                .login("synthetic", server.password, io.github.segno_app.core.segno.DeviceInfo("0d3c6a2e-1b4f-4c2a-9e7d-5f8a1b2c3d4e")).token }
            val signIn = io.github.segno_app.android.session.StoredSignIn(server.baseUrl, token, server.serverId, server.userId, "synthetic")
            val store = object : io.github.segno_app.android.session.SignInStorage {
                override suspend fun read(): io.github.segno_app.android.session.StoredSignIn {
                    reading.complete(Unit); release.await()
                    return signIn
                }
                override suspend fun write(value: io.github.segno_app.android.session.StoredSignIn) {}
                override suspend fun clear() {}
            }
            // Verify against the fake's own server id, or the restore sees another server.
            val restoring = io.github.segno_app.android.session.testSessions(store,
                io.github.segno_app.android.session.FakeSegnoHttp().apply { serverId = server.serverId })
            main { browser?.release(); browser = null }
            context.stopService(Intent(context, PlaybackService::class.java))
            field.set(app, restoring)
            val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch { restoring.restore() }
            try {
                runBlocking { kotlinx.coroutines.withTimeout(5000) { reading.await() } }
                val b = legacyConnect()
                val loaded = java.util.concurrent.CompletableFuture<List<String>>()
                main { b.subscribe("root", android.os.Bundle(), object : LegacyBrowser.SubscriptionCallback() {
                    override fun onChildrenLoaded(parentId: String?, children: MutableList<LegacyBrowser.MediaItem>?, options: android.os.Bundle?) {
                        // ADR-014 §5: the root is empty until the first snapshot; the reload after it has the tabs.
                        if (!children.isNullOrEmpty()) loaded.complete(children.map { it.mediaId!! })
                    }
                }) }
                release.complete(Unit)
                assertEquals(listOf("home", "djs", "playlists", "queues"), loaded.await())
            } finally {
                release.complete(Unit)
                runBlocking { job.join() }
                main { legacy?.disconnect(); legacy = null }
                context.stopService(Intent(context, PlaybackService::class.java))
                field.set(app, original)
            }
        }
    }

    @Test(timeout = 60_000) fun legacyLargeLibraryHasReachableContinuationFolders() {
        FakeSegnoServer().use { server ->
            server.albumList = (0 until 1100).map { io.github.segno_app.core.model.Album("large-$it", "Album $it") }
            server.listsInIndex = true
            signIn(server, waitFor = "large-1099")
            val b = legacyConnect()
            val visited = mutableListOf<String>()
            var parent = "home/newest"
            repeat(11) {
                val loaded = java.util.concurrent.CompletableFuture<List<LegacyBrowser.MediaItem>>()
                val id = parent
                main { b.subscribe(id, android.os.Bundle(), object : LegacyBrowser.SubscriptionCallback() {
                    override fun onChildrenLoaded(parentId: String?, children: MutableList<LegacyBrowser.MediaItem>?, options: android.os.Bundle?) {
                        loaded.complete(children.orEmpty().toList())
                    }
                    override fun onError(parentId: String?, options: android.os.Bundle?) { loaded.completeExceptionally(AssertionError("Legacy children failed")) }
                }) }
                val nodes = loaded.await()
                assertTrue(nodes.size <= 101)
                visited += nodes.filter { it.mediaId!!.startsWith("album/") }.map { it.mediaId!! }
                main { b.unsubscribe(id) }
                nodes.lastOrNull()?.takeIf { it.mediaId!!.startsWith("range/") }?.let { parent = it.mediaId!! }
            }
            assertEquals(1100, visited.size)
            assertTrue(visited == (0 until 1100).map { "album/large-$it" })
        }
    }

    @Test(timeout = 60_000) fun artworkFetchFinishingAfterSignOutReturnsNoBytes() {
        FakeSegnoServer().use { server ->
            signIn(server)
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            // Park Segno's `/covers` (the Segno cover id).
            server.beforeEndpoint = { if (it.startsWith("covers/")) { entered.countDown(); check(release.await(10, TimeUnit.SECONDS)) } }
            val uri = ArtworkContentProvider.uri("cv_album-1", 474)!!
            val result = java.util.concurrent.CompletableFuture.supplyAsync {
                runCatching { context.contentResolver.openInputStream(uri)!!.use { it.readBytes() } }
            }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                runBlocking { sessions.signOut() }
                release.countDown()
                assertTrue(result.await().exceptionOrNull() is java.io.FileNotFoundException)
            } finally { release.countDown() }
        }
    }

    @Test(timeout = 60_000) fun coldArtworkKeyIsPreparedOffMainAndFirstUriPassesStrictMode() {
        FakeSegnoServer().use { server ->
            // Exercise key creation and its first use independently of test ordering and browse warmups.
            val field = ArtworkContentProvider::class.java.getDeclaredField("key").apply { isAccessible = true }
            field.set(null, null)
            java.io.File(context.noBackupFilesDir, "artwork-key").delete()
            runBlocking { ArtworkContentProvider.initialize(context) }
            signIn(server)
            val violations = mutableListOf<android.os.strictmode.Violation>()
            main {
                val previous = android.os.StrictMode.getThreadPolicy()
                android.os.StrictMode.setThreadPolicy(android.os.StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads().detectDiskWrites().penaltyListener(java.util.concurrent.Executor { it.run() }) { violations += it }.build())
                try { assertNotNull(ArtworkContentProvider.uri("album-1")) }
                finally { android.os.StrictMode.setThreadPolicy(previous) }
            }
            assertTrue("Artwork URI caused main-thread disk I/O: $violations", violations.isEmpty())
        }
    }

    @Test fun phoneAndAutoShareQueueMetadataIncludingResumeHints() {
        val song = io.github.segno_app.core.model.Song("s", "Song", albumId = "a", suffix = "flac", track = 2)
        val album = io.github.segno_app.core.model.Album("a", "Album", coverId = "cover", userRating = 4)
        val phone = io.github.segno_app.android.playback.QueueMediaItems.from(song, album)
        val auto = io.github.segno_app.android.playback.AutoMediaItems.queue(io.github.segno_app.core.library.PlaybackRequest(listOf(song), 0, album)).single()
        assertEquals(phone, auto)
        val resume = io.github.segno_app.android.playback.AutoMediaItems.queue(io.github.segno_app.core.library.PlaybackRequest(listOf(song), 0, album, "a")).single()
        assertEquals("a", resume.mediaMetadata.extras!!.getString("albumContinuationId"))
    }

    @Test fun installedHostImpostorIsRejectedButThePinnedAutoPublisherIsAccepted() {
        val pm = context.packageManager
        val impostor = "com.android.car.media"
        runCatching { pm.getPackageUid(impostor, 0) }.getOrNull()?.let { uid ->
            assertNotEquals(android.os.Process.myUid(), uid)
            assertFalse(io.github.segno_app.android.playback.ControllerTrust.accepts(uid, android.os.Process.myUid(), false,
                true, io.github.segno_app.android.playback.ControllerTrust.approvedSigner(pm, impostor)))
        }
        assertFalse(io.github.segno_app.android.playback.ControllerTrust.approvedSigner(pm, impostor))
        assertTrue(io.github.segno_app.android.playback.ControllerTrust.approvedSigner(pm, "com.google.android.projection.gearhead"))
        val art = context.packageManager.resolveContentProvider(ArtworkContentProvider.AUTHORITY, 0)!!
        assertFalse(art.exported)
    }


    @Test(timeout = 180_000) fun noWebArtworkUriAppearsInTheBrowseTreeQueueOrCurrentMetadata() {
        FakeSegnoServer().use { server ->
            signIn(server)
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            fun check(item: MediaItem, where: String) {
                assertTrue("$where: ${item.mediaMetadata.artworkUri}", hasNoWebUri(item.mediaMetadata))
                assertFalse("$where mediaUri", item.localConfiguration?.uri?.scheme?.startsWith("http") == true)
                val text = item.mediaMetadata.toBundle().toString() + item.mediaMetadata.extras.toString()
                assertFalse("$where leaks the server address: $text", text.contains(server.baseUrl.removeSuffix("/")))
            }
            val seen = mutableListOf<String>()
            fun walkAll(parent: String, depth: Int) {
                children(parent, 0, 100).forEach {
                    check(it, it.mediaId); seen += it.mediaId
                    if (depth < 3 && it.mediaMetadata.isBrowsable == true && !it.mediaId.startsWith("continue/")) walkAll(it.mediaId, depth + 1)
                }
            }
            walkAll("root", 0)
            // No Artists tab; an artist page opens from search.
            walkAll("artist/artist-1", 1)
            assertTrue(seen.containsAll(listOf("home", "album/album-1", "track/track-1@album/album-1", "track/track-1@playlist/playlist-1")))
            assertEquals(LibraryResult.RESULT_SUCCESS, main { browser().search("synthetic", null) }.await().resultCode)
            main { browser().getSearchResult("synthetic", 0, 50, null) }.await().value!!.forEach { check(it, "search") }
            val first = children("album/album-1")[0]
            main { browser().apply { setMediaItem(first); prepare(); play() } }
            eventually("current artwork bytes") { main { browser().mediaMetadata.artworkData != null } }
            main {
                check(browser().currentMediaItem!!, "queue item")
                assertTrue(hasNoWebUri(browser().mediaMetadata))
                assertNull(browser().mediaMetadata.artworkUri)
                for (i in 0 until browser().mediaItemCount) check(browser().getMediaItemAt(i), "queue $i")
                browser().pause()
            }
        }
    }

    private fun pngOf(edge: Int): ByteArray {
        val bitmap = android.graphics.Bitmap.createBitmap(edge, edge, android.graphics.Bitmap.Config.ARGB_8888)
        val row = IntArray(edge)
        for (y in 0 until edge) { for (x in 0 until edge) row[x] = 0xFF000000.toInt() or ((x * 255 / edge) shl 16) or ((y * 255 / edge) shl 8); bitmap.setPixels(row, 0, edge, 0, y, edge, 1) }
        return java.io.ByteArrayOutputStream().also { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private fun noisyJpeg(edge: Int): ByteArray {
        val random = java.util.Random(7)
        val bitmap = android.graphics.Bitmap.createBitmap(edge, edge, android.graphics.Bitmap.Config.ARGB_8888)
        bitmap.setPixels(IntArray(edge * edge) { random.nextInt() or (0xFF shl 24) }, 0, edge, 0, 0, edge, edge)
        return java.io.ByteArrayOutputStream().also { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 100, it) }.toByteArray()
    }

    private fun edgeOf(bytes: ByteArray) = android.graphics.BitmapFactory.Options().also {
        it.inJustDecodeBounds = true; android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, it)
    }.let { maxOf(it.outWidth, it.outHeight) }

    @Test(timeout = 240_000) fun extremeCoversAreShrunkForSessionAndBrowseNeverDroppedAndNeverOversize() {
        FakeSegnoServer().use { server ->
            val png = pngOf(3000)
            val jpeg = noisyJpeg(1900)
            assertEquals(3000, edgeOf(png)); assertTrue("5 MB JPEG is ${jpeg.size}", jpeg.size > 4_500_000)
            // Served by Segno's `/covers` at any offered size (the session cover asks for one of covers.sizes, ≤ 1024).
            server.segnoMedia.coverOverrides = mapOf("cv_album-1" to png, "cv_album-2" to jpeg)
            signIn(server)
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val b = legacyConnect()
            // Browse artwork through the provider.
            for (album in children("home/newest")) {
                val bytes = context.contentResolver.openInputStream(album.mediaMetadata.artworkUri!!)!!.use { it.readBytes() }
                assertTrue("browse cover for ${album.mediaId}: ${bytes.size} bytes, ${edgeOf(bytes)} px", bytes.size in 1..CoverGuard.BROWSE_MAX_BYTES && edgeOf(bytes) in 1..ArtworkContentProvider.DEFAULT_SIZE)
            }
            val framework = main { android.media.session.MediaController(context, b.sessionToken.token as android.media.session.MediaSession.Token) }
            for (album in listOf("album/album-1", "album/album-2")) {
                val track = children(album)[0]
                main { browser().apply { setMediaItem(track); prepare(); play() } }
                eventually("artwork bytes for $album") { main { browser().mediaMetadata.artworkData != null && browser().currentMediaItem?.mediaMetadata?.extras?.getString("albumId") != null } }
                main {
                    val data = browser().mediaMetadata.artworkData!!
                    assertTrue("session cover ${data.size} bytes ${edgeOf(data)} px", data.size in 1..CurrentArtworkData.MAX_BYTES && edgeOf(data) in 1..1024)
                    if (album == "album/album-1") assertEquals("flat PNG keeps the full session resolution", 1024, edgeOf(data))
                    assertTrue(MetadataGuard.parcelSize(browser().mediaMetadata) <= MetadataGuard.MAX_PARCEL_BYTES)
                }
                eventually("framework bitmap") { main { framework.metadata?.getBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART) != null } }
                val bitmap = main { framework.metadata!!.getBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART)!! }
                assertTrue("framework bitmap ${bitmap.width}x${bitmap.height}", maxOf(bitmap.width, bitmap.height) <= 1024)
                main { browser().pause() }
            }
        }
    }

    @Test fun metadataGuardCutsTextDropsWebUrisAndKeepsTheCoverWithinTheParcelLimit() {
        val extras = android.os.Bundle().apply { putString("coverArtId", "c1"); putString("remote", "https://server.example/art.jpg") }
        val cover = ByteArray(CurrentArtworkData.MAX_BYTES)
        val base = MediaMetadata.Builder().setTitle("T".repeat(1_000_000)).setArtworkUri(Uri.parse("https://server.example/api/v1/covers/cv_1"))
            .setArtworkData(cover, MediaMetadata.PICTURE_TYPE_FRONT_COVER).setExtras(extras).build()
        val guarded = MetadataGuard.guard(base)
        assertEquals(MetadataGuard.MAX_TEXT, guarded.title!!.length)
        assertNull(guarded.artworkUri)
        assertFalse(guarded.extras!!.containsKey("remote")); assertEquals("c1", guarded.extras!!.getString("coverArtId"))
        assertTrue(hasNoWebUri(guarded))
        assertEquals("cover within the limit is kept", cover.size, guarded.artworkData!!.size)
        assertTrue(MetadataGuard.parcelSize(guarded) <= MetadataGuard.MAX_PARCEL_BYTES)
        // A cover that alone breaks the limit is the last thing dropped.
        val huge = MetadataGuard.guard(MediaMetadata.Builder().setTitle("t").setArtworkData(ByteArray(900 * 1024), MediaMetadata.PICTURE_TYPE_FRONT_COVER).build())
        assertNull(huge.artworkData)
        // Local content URIs stay.
        val local = Uri.parse("content://io.github.segno_app.android.p52.artwork/art/x?size=288")
        assertEquals(local, MetadataGuard.guard(MediaMetadata.Builder().setArtworkUri(local).build()).artworkUri)
    }
}

package io.github.segno_app.core.accent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AccentResolverTest {
    /** A synthetic chromatic palette whose every colour is [color]. */
    private fun palette(color: ArtworkColor) =
        AccentPalette(AccentKind.chromatic, color, color, color, ArtworkColor(1.0, 1.0, 1.0), .16, color, 1.0)
    private val yellow = palette(ArtworkColor(.85, .75, .15))
    private val green = palette(ArtworkColor(.22, .62, .26))
    private val red = palette(ArtworkColor(.8, .2, .1))
    /** No accent, a failure, a `brand` object: the session's fallback, here the brand constants (no server fallback given). */
    private val fallback = AccentPalette.brand
    private val brand = AccentPalette.brand
    private val brandShown = DisplayedAccent(null, AccentPalette.brand)
    private val session = Any()

    /** Covers named after their accent; "slow-*" covers take 2 s, "broken" throws. */
    private suspend fun derive(cover: String): AccentPalette {
        if (cover.startsWith("slow-")) delay(2_000)
        return when (cover.removePrefix("slow-")) {
            "yellow" -> yellow; "green" -> green; "red" -> red
            else -> throw java.io.IOException("cover unavailable")
        }
    }

    private fun TestScope.resolver(): Pair<AccentResolver, MutableList<DisplayedAccent>> {
        val resolver = AccentResolver(this)
        val seen = mutableListOf<DisplayedAccent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { resolver.page.collect { seen += it } }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { resolver.playback.collect { seen += it } }
        return resolver to seen
    }

    @Test fun courtesyTracksCommittedAlbumAndClearsWhenLeavingWithoutChangingPlayback() = runTest {
        val (resolver, _) = resolver()
        resolver.attach(session, ::derive)
        resolver.setPlayback("playing", "red")
        runCurrent()
        resolver.showAlbum("other", "slow-green", true)
        runCurrent()
        assertEquals(.12f, resolver.dockTint.value, 0f)
        advanceTimeBy(2000); runCurrent()
        assertEquals(.05f, resolver.dockTint.value, 0f)
        assertEquals(red, resolver.playback.value.palette)
        assertEquals(green, resolver.page.value.palette)
        resolver.showAlbum(null)
        assertEquals(.12f, resolver.dockTint.value, 0f)
        assertEquals(red, resolver.playback.value.palette)
    }


    @Test fun detachAttachRestoresUnchangedPlaybackAndAlbumWithFreshLoader() = runTest {
        val resolver = AccentResolver(this)
        resolver.attach(session) { throw java.io.IOException() }
        resolver.setPlayback("same-song", "green")
        resolver.showAlbum("same-album", "red", true)
        runCurrent()
        assertEquals(fallback, resolver.page.value.palette)
        resolver.detach(session)
        val replacement = Any()
        resolver.attach(replacement, ::derive)
        // No new setPlayback/showAlbum emission is needed after restore.
        resolver.detach(session) // A late disposal from the previous shell cannot detach the new one.
        advanceUntilIdle()
        assertEquals(red, resolver.page.value.palette)
        assertEquals(green, resolver.playback.value.palette)
    }

    @Test fun retiringActivityCannotClearTheResumedActivityAlbum() = runTest {
        val resolver = AccentResolver(this)
        val old = Any()
        resolver.attach(old, ::derive)
        resolver.showAlbum("old", "red", true, owner = old); runCurrent()
        resolver.attach(session, ::derive)
        resolver.showAlbum("resumed", "green", true, owner = session)
        resolver.showAlbum(null, owner = old)
        advanceUntilIdle()
        assertEquals(green, resolver.page.value.palette)
    }

    @Test fun reattachingSameSessionReplacesStaleLoaderAndRetriesUnchangedIdentity() = runTest {
        val resolver = AccentResolver(this)
        resolver.attach(session) { throw java.io.IOException() }
        resolver.setPlayback("same", "green"); runCurrent()
        resolver.attach(session, ::derive); runCurrent()
        assertEquals(green, resolver.playback.value.palette)
    }

    @Test fun recoveryRestartsRequestStillWaitingOnOldNetworkAndIgnoresLateResult() = runTest {
        val resolver = AccentResolver(this)
        var calls = 0
        val late = CompletableDeferred<Unit>()
        resolver.attach(session) {
            if (++calls == 1) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                late.await(); red
            } else green
        }
        resolver.setPlayback("same", "cover"); runCurrent()
        resolver.retryFailed(); runCurrent()
        assertEquals(green, resolver.playback.value.palette)
        late.complete(Unit); advanceUntilIdle()
        assertEquals(green, resolver.playback.value.palette)
        assertEquals(2, calls)
    }

    @Test fun cancelledLoaderDoesNotBlockForegroundRetry() = runTest {
        val resolver = AccentResolver(this)
        var cancelled = true
        resolver.attach(session) {
            if (cancelled) throw kotlinx.coroutines.CancellationException("loader disposed") else green
        }
        resolver.setPlayback("same", "green"); runCurrent()
        cancelled = false
        resolver.retryFailed(); runCurrent()
        assertEquals(green, resolver.playback.value.palette)
    }

    @Test fun foregroundBypassesLongBackoff() = runTest {
        val resolver = AccentResolver(this)
        var offline = true
        resolver.attach(session) { if (offline) throw java.io.IOException() else green }
        resolver.setPlayback("same", "green"); runCurrent()
        advanceTimeBy(3_001); runCurrent()
        advanceTimeBy(10_001); runCurrent()
        offline = false
        resolver.retryFailed(); runCurrent()
        assertEquals(green, resolver.playback.value.palette)
    }

    @Test fun noPlaybackIdentityGivesTheBrandColour() = runTest {
        val (resolver, _) = resolver()
        resolver.attach(session, ::derive)
        advanceUntilIdle()
        assertEquals(brand, resolver.page.value.palette)
        resolver.setPlayback("song-1", "yellow"); advanceUntilIdle()
        assertEquals(yellow, resolver.page.value.palette)
        resolver.setPlayback(null, null); advanceUntilIdle()
        assertEquals(brandShown, resolver.page.value)
        assertEquals(brandShown, resolver.playback.value)
    }

    @Test fun trackChangeWithSlowDerivationNeverEmitsTheFallback() = runTest {
        val (resolver, seen) = resolver()
        resolver.attach(session, ::derive)
        resolver.setPlayback("song-a", "yellow"); advanceUntilIdle()
        seen.clear()
        resolver.setPlayback("song-b", "slow-green")
        advanceTimeBy(1_000)
        assertEquals("A stays while B derives", yellow, resolver.page.value.palette)
        assertEquals(yellow, resolver.playback.value.palette)
        advanceUntilIdle()
        assertEquals(green, resolver.page.value.palette)
        assertEquals(green, resolver.playback.value.palette)
        assertTrue("Only A and B, never brand or fallback: $seen", seen.all { it.palette == yellow || it.palette == green })
    }

    @Test fun pauseKeepsTheAccent() = runTest {
        val (resolver, seen) = resolver()
        resolver.attach(session, ::derive)
        resolver.setPlayback("song-a", "yellow"); advanceUntilIdle()
        seen.clear()
        // Pausing re-reports the same item: the identity does not depend on play/pause.
        repeat(3) { resolver.setPlayback("song-a", "yellow"); advanceUntilIdle() }
        assertEquals(yellow, resolver.page.value.palette)
        assertTrue("No new emission: $seen", seen.isEmpty())
    }

    @Test fun explicitFailureGoesToTheFallback() = runTest {
        val (resolver, _) = resolver()
        resolver.attach(session, ::derive)
        resolver.setPlayback("song-a", "yellow"); runCurrent()
        resolver.setPlayback("song-b", "broken"); runCurrent()
        assertEquals(DisplayedAccent("playing:song-b", fallback), resolver.page.value)
        // No artwork at all is an immediate, explicit failure too.
        resolver.setPlayback("song-c", null)
        assertEquals(fallback, resolver.page.value.palette)
    }

    @Test fun failedDerivationIsRetriedWhenTheNetworkIsBack() = runTest {
        var broken = true
        val (resolver, _) = resolver()
        resolver.attach(session) { cover -> if (broken) throw java.io.IOException() else derive(cover) }
        resolver.setPlayback("song-a", "yellow"); runCurrent()
        assertEquals(fallback, resolver.page.value.palette)
        broken = false
        resolver.retryFailed(); runCurrent()
        assertEquals(yellow, resolver.page.value.palette)
    }

        /** A derive that fails [failures] times, then succeeds. */
    private class Flaky(var failures: Int) {
        var calls = 0
        suspend fun derive(cover: String): AccentPalette { calls++; if (failures-- > 0) throw java.io.IOException(); return AccentPalette(AccentKind.chromatic, green, green, green, ArtworkColor(1.0, 1.0, 1.0), .16, green, 1.0) }
        private val green = ArtworkColor(.22, .62, .26)
    }

    @Test fun failedDerivationRecoversByItselfWithBackoff() = runTest {
        val flaky = Flaky(3)
        val (resolver, _) = resolver()
        resolver.attach(session, flaky::derive)
        resolver.setPlayback("song-a", "green"); runCurrent()
        assertEquals(fallback, resolver.page.value.palette)
        advanceTimeBy(3_000); runCurrent(); assertEquals(2, flaky.calls)   // 3 s
        advanceTimeBy(10_000); runCurrent(); assertEquals(3, flaky.calls)  // 10 s
        assertEquals(fallback, resolver.page.value.palette)
        advanceTimeBy(30_000); runCurrent(); assertEquals(4, flaky.calls)  // 30 s: succeeds
        assertEquals(green, resolver.page.value.palette)
        advanceTimeBy(300_000); runCurrent(); assertEquals(4, flaky.calls) // no more retries
    }

    @Test fun backoffSettlesAtOneMinute() = runTest {
        val flaky = Flaky(Int.MAX_VALUE)
        val (resolver, _) = resolver()
        resolver.attach(session, flaky::derive)
        resolver.setPlayback("song-a", "green"); runCurrent()
        advanceTimeBy(3_000 + 10_000 + 30_000 + 1); runCurrent(); assertEquals(4, flaky.calls)
        advanceTimeBy(60_000); runCurrent(); assertEquals(5, flaky.calls)
        advanceTimeBy(60_000); runCurrent(); assertEquals(6, flaky.calls)
        resolver.detach(session) // lets runTest finish
    }

    @Test fun recoversAfterAFailedNetworkRetryInBetween() = runTest {
        val flaky = Flaky(2)
        val (resolver, _) = resolver()
        resolver.attach(session, flaky::derive)
        resolver.setPlayback("song-a", "green"); runCurrent()
        resolver.retryFailed(); runCurrent()   // onAvailable fires, the server is still not reachable
        assertEquals(2, flaky.calls)
        assertEquals(fallback, resolver.page.value.palette)
        advanceTimeBy(3_001); runCurrent()     // re-armed backoff succeeds with no further trigger
        assertEquals(green, resolver.page.value.palette)
    }

    @Test fun retryStopsWhenTheIdentityChangesOrTheSessionEnds() = runTest {
        val flaky = Flaky(Int.MAX_VALUE)
        val (resolver, _) = resolver()
        resolver.attach(session, flaky::derive)
        resolver.setPlayback("song-a", "green"); runCurrent()
        resolver.setPlayback(null, null); runCurrent()
        val afterDrop = flaky.calls
        advanceTimeBy(200_000); runCurrent(); assertEquals(afterDrop, flaky.calls)
        resolver.setPlayback("song-b", "green"); runCurrent()
        resolver.detach(session); runCurrent()
        val afterDetach = flaky.calls
        advanceTimeBy(200_000); runCurrent(); assertEquals(afterDetach, flaky.calls)
    }

    /** §6.7: the server's `accents.fallback` replaces the brand constants for no accent, a `brand` object and a failure. */
    @Test fun theSessionsServerFallbackIsShownWhereverTheBrandWouldBe() = runTest {
        val served = palette(ArtworkColor(.1, .4, .45)).copy(kind = AccentKind.brand)
        val (resolver, _) = resolver()
        resolver.attach(session, { null }, fallback = served) { cover -> if (cover == "blank") brand else derive(cover) }
        runCurrent()
        assertEquals("no playback", served, resolver.page.value.palette)
        resolver.setPlayback("song-a", "blank"); runCurrent()
        assertEquals("a brand object", served, resolver.playback.value.palette)
        resolver.setPlayback("song-b", "broken"); runCurrent()
        assertEquals("a failure", served, resolver.playback.value.palette)
        resolver.showArtist("ar", null, coverKnown = true)
        assertEquals("an artist without a photo", DisplayedAccent("artist:ar", served), resolver.page.value)
        resolver.showArtist(null); resolver.setPlayback(null, null); resolver.detach(session); runCurrent()
        resolver.attach(session, ::derive); runCurrent()
        assertEquals("a new session starts from the constants", brandShown, resolver.page.value)
        resolver.detach(session)
    }

@Test fun albumPageCommitsItsAccentOnlyWhenReady() = runTest {
        val (resolver, seen) = resolver()
        resolver.attach(session, ::derive)
        resolver.setPlayback("song-a", "yellow"); advanceUntilIdle()
        seen.clear()
        // Opened from a list without metadata: nothing to derive yet, the playback accent stays.
        resolver.showAlbum("album-red"); advanceUntilIdle()
        assertEquals(yellow, resolver.page.value.palette)
        resolver.showAlbum("album-red", "slow-red", coverKnown = true)
        advanceTimeBy(1_000)
        assertEquals(yellow, resolver.page.value.palette)
        advanceUntilIdle()
        assertEquals(red, resolver.page.value.palette)
        assertEquals("Player surfaces keep the playback accent", yellow, resolver.playback.value.palette)
        assertTrue(seen.all { it.palette == yellow || it.palette == red })
    }

    @Test fun leavingAnAlbumPageCommitsThePlaybackAccentOnlyWhenItIsReady() = runTest {
        val (resolver, seen) = resolver()
        resolver.attach(session, ::derive)
        resolver.showAlbum("album-red", "red", coverKnown = true); advanceUntilIdle()
        assertEquals(red, resolver.page.value.palette)
        // Playback starts elsewhere while the album is shown; its accent is still deriving when the user leaves.
        resolver.setPlayback("song-b", "slow-green")
        seen.clear()
        resolver.showAlbum(null)
        advanceTimeBy(1_000)
        assertEquals("Album accent holds until the playback accent is ready", red, resolver.page.value.palette)
        advanceUntilIdle()
        assertEquals(green, resolver.page.value.palette)
        assertTrue("Never brand or fallback in between: $seen", seen.all { it.palette == red || it.palette == green })
    }

    @Test fun staleDerivationCannotOverwriteANewerSubject() = runTest {
        val gate = CompletableDeferred<Unit>()
        val (resolver, _) = resolver()
        resolver.attach(session) { cover -> if (cover == "yellow") gate.await(); derive(cover) }
        resolver.setPlayback("song-a", "yellow")
        resolver.setPlayback("song-b", "green"); advanceUntilIdle()
        gate.complete(Unit); advanceUntilIdle()
        assertEquals(green, resolver.page.value.palette)
    }

    @Test fun withoutASessionTheBrandThemeHoldsAndLateResultsAreDropped() = runTest {
        val (resolver, _) = resolver()
        resolver.setPlayback("song-a", "yellow"); advanceUntilIdle()
        assertEquals(brandShown, resolver.page.value)
        resolver.attach(session, ::derive)
        resolver.setPlayback("song-b", "slow-green")
        advanceTimeBy(500)
        resolver.detach(session); advanceUntilIdle()
        assertEquals(brandShown, resolver.page.value)
        assertEquals(brandShown, resolver.playback.value)
    }

    @Test fun displayContextResolvesLikeMacOS() {
        assertEquals(AccentDisplayContext.Brand, AccentDisplayContext.resolve(false, "a", "p"))
        assertEquals(AccentDisplayContext.Detail("a"), AccentDisplayContext.resolve(true, "a", "p"))
        assertEquals(AccentDisplayContext.Standard("p"), AccentDisplayContext.resolve(true, null, "p"))
        assertEquals(AccentDisplayContext.Standard(null), AccentDisplayContext.resolve(true, null, null))
    }

    /** ArtworkAndPresentationTests.swift "same album identity can repair stale artwork treatment". */
    @Test fun sameIdentityCanRepairItsAccent() {
        val model = AccentDisplayModel()
        model.remember("album", AccentDerivation.Ready(red))
        model.apply(AccentDisplayContext.Detail("album"), null)
        model.remember("album", AccentDerivation.Ready(green))
        model.apply(AccentDisplayContext.Detail("album"), null)
        assertEquals(green, model.page.palette)
    }

    /** "pending themes hold the previous valid treatment". */
    @Test fun pendingThemesHoldThePreviousValidTreatment() {
        val model = AccentDisplayModel()
        model.remember("playing", AccentDerivation.Ready(yellow))
        model.apply(AccentDisplayContext.Standard("playing"), "playing")
        model.apply(AccentDisplayContext.Standard("stale"), "stale")
        assertEquals(DisplayedAccent("playing", yellow), model.page)
        model.apply(AccentDisplayContext.Detail("red-pending"), "playing")
        assertEquals(yellow, model.page.palette)
        model.remember("red-pending", AccentDerivation.Ready(red))
        model.apply(AccentDisplayContext.Detail("red-pending"), "playing")
        assertEquals(red, model.page.palette)
        assertEquals(yellow, model.playback.palette)
    }

    /** "late playback artwork cannot replace the disconnected brand theme". */
    @Test fun latePlaybackArtworkCannotReplaceTheBrandTheme() {
        val model = AccentDisplayModel()
        model.remember("playing", AccentDerivation.Ready(yellow))
        model.apply(AccentDisplayContext.Standard("playing"), "playing")
        model.apply(AccentDisplayContext.Brand, "playing")
        model.remember("playing", AccentDerivation.Ready(red))
        model.apply(AccentDisplayContext.resolve(false, null, "playing"), "playing")
        assertEquals(brandShown, model.page)
        assertEquals(brandShown, model.playback)
    }

    // The album colour comes from the memory cache at the tap, and stays known after the page is left.

    @Test fun cachedAlbumCommitsInTheShowAlbumCallWithoutAnyDispatch() = runTest {
        val (resolver, seen) = resolver()
        resolver.attach(session, peek = { if (it == "green") green else null }, derive = ::derive)
        resolver.setPlayback("playing", "red"); runCurrent()
        assertEquals(red, resolver.page.value.palette)
        seen.clear()
        resolver.showAlbum("a", "green", true)
        // No runCurrent: the hit is committed synchronously, so the page's first frame already has its own colour.
        assertEquals(DisplayedAccent("album:a", green), resolver.page.value)
        assertEquals(red, resolver.playback.value.palette)
        assertTrue("the album identity never carries another colour", seen.none { it.identity == "album:a" && it.palette != green })
    }

    @Test fun uncachedAlbumKeepsThePreviousIdentityUntilItsColourIsDerived() = runTest {
        val (resolver, _) = resolver()
        resolver.attach(session, peek = { null }, derive = ::derive)
        resolver.setPlayback("playing", "red"); runCurrent()
        resolver.showAlbum("a", "slow-green", true); runCurrent()
        // Prepare, then commit: the page flow still names the playing identity, which an album page must not show as its own.
        assertEquals("playing:playing", resolver.page.value.identity)
        advanceTimeBy(2_000); runCurrent()
        assertEquals(DisplayedAccent("album:a", green), resolver.page.value)
    }

    @Test fun leftAlbumKeepsItsColourForTheNextVisitEvenBeforeTheCoverIsKnown() = runTest {
        val (resolver, _) = resolver()
        var derived = 0
        resolver.attach(session) { cover -> derived++; derive(cover) }
        resolver.setPlayback("playing", "red"); runCurrent()
        resolver.showAlbum("a", "slow-green", true); advanceTimeBy(2_000); runCurrent()
        resolver.showAlbum(null); runCurrent()
        assertEquals(red, resolver.page.value.palette)
        val before = derived
        // Opened from the queue: no cover id at the tap. The retained colour commits at once.
        resolver.showAlbum("a", null, false)
        assertEquals(DisplayedAccent("album:a", green), resolver.page.value)
        resolver.showAlbum("a", "slow-green", true); runCurrent()
        assertEquals(DisplayedAccent("album:a", green), resolver.page.value)
        assertEquals("the same cover is derived again (stale-colour repair), the page keeps its colour meanwhile", before + 1, derived)
    }

    // An artist page is a detail context like an album page: its own accent for the page, the shell's menus and snackbars
    // and the dock's courtesy guard, cached at the tap, retained, and retried like an album's.

    @Test fun cachedArtistCommitsAtTheTapAndDrivesTheCourtesyGuard() = runTest {
        val (resolver, seen) = resolver()
        resolver.attach(session, peek = { if (it == "green") green else null }, derive = ::derive)
        resolver.setPlayback("playing", "red"); runCurrent()
        seen.clear()
        resolver.showArtist("ar", "green", coverKnown = true)
        // No runCurrent: the artist page's first frame already has its own colour (no neutral page, no fade).
        assertEquals(DisplayedAccent("artist:ar", green), resolver.page.value)
        assertEquals(red, resolver.playback.value.palette)
        assertEquals("red playing under a green artist: the dock steps back", .05f, resolver.dockTint.value, 0f)
        assertTrue(seen.none { it.identity == "artist:ar" && it.palette != green })
        resolver.leaveArtist("ar"); runCurrent()
        assertEquals(red, resolver.page.value.palette)
        assertEquals(.12f, resolver.dockTint.value, 0f)
    }

    @Test fun uncachedArtistKeepsThePreviousAccentUntilItsOwnIsDerivedAndIsRetained() = runTest {
        val (resolver, seen) = resolver()
        var derived = 0
        resolver.attach(session) { cover -> derived++; derive(cover) }
        resolver.setPlayback("playing", "red"); runCurrent()
        seen.clear()
        // Opened by id only: nothing to derive yet, the previous accent stays (the page fades in from neutral).
        resolver.showArtist("ar"); runCurrent()
        assertEquals("playing:playing", resolver.page.value.identity)
        resolver.showArtist("ar", "slow-green", coverKnown = true); advanceTimeBy(1_000); runCurrent()
        assertEquals("playing:playing", resolver.page.value.identity)
        advanceTimeBy(1_500); runCurrent()
        assertEquals(DisplayedAccent("artist:ar", green), resolver.page.value)
        assertTrue("never the fallback in between: $seen", seen.all { it.palette == red || it.palette == green })
        // Left, then revisited by id only: the retained colour commits at once.
        resolver.showArtist(null); runCurrent()
        assertEquals(red, resolver.page.value.palette)
        val before = derived
        resolver.showArtist("ar")
        assertEquals(DisplayedAccent("artist:ar", green), resolver.page.value)
        assertEquals("nothing derived for the revisit before its cover is known", before, derived)
    }

    @Test fun aFailedArtistShowsTheFallbackAndIsRetriedLikeAnAlbum() = runTest {
        var broken = true
        val (resolver, _) = resolver()
        resolver.attach(session) { cover -> if (broken) throw java.io.IOException() else derive(cover) }
        resolver.showArtist("ar", "green", coverKnown = true); runCurrent()
        assertEquals(DisplayedAccent("artist:ar", fallback), resolver.page.value)
        broken = false
        advanceTimeBy(3_000); runCurrent()
        assertEquals("retried with the album backoff", DisplayedAccent("artist:ar", green), resolver.page.value)
        resolver.showArtist(null); runCurrent()
    }

    @Test fun anAlbumAndAnArtistPageHandOverWithoutClearingEachOther() = runTest {
        val (resolver, _) = resolver()
        resolver.attach(session, peek = { mapOf("green" to green, "yellow" to yellow)[it] }, derive = ::derive)
        resolver.setPlayback("playing", "red"); runCurrent()
        resolver.showArtist("ar", "green", coverKnown = true)
        // An album opened from the artist page; the artist page leaves after the album was shown.
        resolver.showAlbum("al", "yellow", coverKnown = true)
        resolver.leaveArtist("ar"); resolver.showArtist(null)
        assertEquals(DisplayedAccent("album:al", yellow), resolver.page.value)
        // Back to the artist: the shell ends the album context, the artist page shows itself (either order).
        resolver.showArtist("ar", "green", coverKnown = true)
        resolver.showAlbum(null); resolver.leaveAlbum("al")
        assertEquals(DisplayedAccent("artist:ar", green), resolver.page.value)
    }

    @Test fun failedAlbumColourIsNotRetained() = runTest {
        val (resolver, _) = resolver()
        resolver.attach(session, ::derive)
        resolver.setPlayback("playing", "red"); runCurrent()
        resolver.showAlbum("a", "broken", true); runCurrent()
        assertEquals(DisplayedAccent("album:a", fallback), resolver.page.value)
        resolver.showAlbum(null); runCurrent()
        resolver.showAlbum("a", null, false)
        assertNotEquals("album:a", resolver.page.value.identity)
    }


    /** An album shown with the fallback (no accent in the index yet) reads the index again on the next visit. */
    @Test fun anAlbumShownWithTheFallbackPicksUpItsAccentOnTheNextVisit() = runTest {
        val (resolver, seen) = resolver()
        var accent: AccentPalette = fallback
        resolver.attach(session) { cover -> if (cover == "late") accent else derive(cover) }
        resolver.setPlayback("playing", "red"); runCurrent()
        resolver.showAlbum("a", "late", true); runCurrent()
        assertEquals(DisplayedAccent("album:a", fallback), resolver.page.value)
        resolver.showAlbum(null); runCurrent()
        accent = green // the accent arrived in the feed meanwhile
        seen.clear()
        resolver.showAlbum("a", "late", true); runCurrent()
        assertEquals(DisplayedAccent("album:a", green), resolver.page.value)
        assertTrue("the revisit does not commit the old fallback first: $seen", seen.none { it.identity == "album:a" && it.palette == fallback })
    }

    /** The playing cover read before the index had its accent picks it up after the sync, without a fallback flash. */
    @Test fun aPlayingFallbackPicksUpItsAccentAfterTheIndexChanged() = runTest {
        val (resolver, seen) = resolver()
        var accent: AccentPalette = fallback
        var derived = 0
        resolver.attach(session) { cover -> derived++; if (cover == "late") accent else derive(cover) }
        resolver.setPlayback("playing", "late"); runCurrent()
        assertEquals(fallback, resolver.playback.value.palette)
        accent = green // the first snapshot finished
        seen.clear()
        resolver.indexChanged(); runCurrent()
        assertEquals(green, resolver.playback.value.palette)
        assertTrue("no other colour on the way: $seen", seen.all { it.palette == green || it.palette == fallback })
        resolver.indexChanged(); runCurrent()
        assertEquals("a subject with its accent is not read again", 2, derived)
    }

    /** A Segno `brand` accent is final: drawn in the session's fallback (not its own colours) and not derived again. */
    @Test fun aBrandAccentIsReadyInTheFallbackAndNotRetried() = runTest {
        val (resolver, _) = resolver()
        var derived = 0
        resolver.attach(session) { cover -> if (cover == "blank") { derived++; brand.copy(raw = ArtworkColor(.5, .5, .5)) } else derive(cover) }
        resolver.setPlayback("playing", "blank"); runCurrent()
        assertEquals(fallback, resolver.playback.value.palette)
        advanceTimeBy(10 * 60_000); runCurrent()
        assertEquals("no retry for a final answer", 1, derived)
        assertEquals(fallback, resolver.playback.value.palette)
    }

    @Test fun outgoingAlbumLeavingDoesNotClearTheIncomingAlbum() = runTest {
        val (resolver, _) = resolver()
        resolver.attach(session, peek = { mapOf("green" to green, "yellow" to yellow)[it] }, derive = ::derive)
        resolver.setPlayback("playing", "red"); runCurrent()
        resolver.showAlbum("a", "green", true)
        resolver.showAlbum("b", "yellow", true)
        resolver.leaveAlbum("a")
        assertEquals(DisplayedAccent("album:b", yellow), resolver.page.value)
        resolver.leaveAlbum("b")
        assertEquals(red, resolver.page.value.palette)
        assertNotEquals("album:b", resolver.page.value.identity)
    }
    /** A cold start opens in the colour the previous process committed; it stays until the current subject's own colour is ready. */
    @Test fun restoredPlaybackColourShowsFromTheFirstFrameUntilTheNewOneIsReady() = runTest {
        val (resolver, seen) = resolver()
        resolver.restore(PlaybackAccentMemory("playing:album:a", "yellow", yellow))
        assertEquals(DisplayedAccent("playing:album:a", yellow), resolver.page.value)
        assertEquals(DisplayedAccent("playing:album:a", yellow), resolver.playback.value)
        seen.clear()   // the flows' initial values, before the app restored (nothing composes before that)
        resolver.attach(session, ::derive)
        runCurrent()
        assertEquals("the restored subject is confirmed by its own derivation", yellow, resolver.page.value.palette)
        // The shell reports the Continue Listening seed (another album, slow cover): the restored colour stays meanwhile, never brand.
        resolver.setPlayback("album:b", "slow-green")
        runCurrent()
        assertEquals(yellow, resolver.page.value.palette)
        advanceTimeBy(2_000); runCurrent()
        assertEquals(DisplayedAccent("playing:album:b", green), resolver.page.value)
        assertTrue("no brand frame", seen.none { it.palette == brand })
    }

    @Test fun restoreIsIgnoredOnceASessionOrSubjectIsKnown() = runTest {
        val (resolver, _) = resolver()
        resolver.attach(session, ::derive)
        resolver.restore(PlaybackAccentMemory("playing:album:a", "yellow", yellow))
        assertEquals(brand, resolver.page.value.palette)
    }

    @Test fun committedPlaybackColoursAreReportedOncePerChange() = runTest {
        val (resolver, _) = resolver()
        val reported = mutableListOf<PlaybackAccentMemory>()
        resolver.onPlaybackCommitted = { reported += it }
        resolver.attach(session, ::derive)
        resolver.setPlayback("album:a", "yellow"); runCurrent()
        resolver.showAlbum("x", "green", true); runCurrent()   // an album page does not change the playback colour
        resolver.showAlbum(null); runCurrent()
        resolver.setPlayback("album:b", "broken"); runCurrent()   // a failed cover is not remembered
        resolver.setPlayback(null, null); runCurrent()            // nor the brand theme
        assertEquals(listOf(PlaybackAccentMemory("playing:album:a", "yellow", yellow)), reported)
    }

    /** A kept colour belongs to its server + user; another account, or none, gets nothing. */
    @Test fun keptPlaybackColourIsUsedOnlyForItsOwnAccount() {
        val kept = AccountPlaybackAccent("account-a", PlaybackAccentMemory("playing:album:a", "yellow", yellow))
        assertEquals(kept.memory, kept.forAccount("account-a"))
        assertNull("another user or server", kept.forAccount("account-b"))
        assertNull("no stored sign-in", kept.forAccount(null))
    }

    @Test fun aColourOfAnotherAccountIsNeverRestoredIntoTheResolver() = runTest {
        val (resolver, _) = resolver()
        AccountPlaybackAccent("account-a", PlaybackAccentMemory("playing:album:a", "yellow", yellow)).forAccount("account-b")?.let(resolver::restore)
        assertEquals(brand, resolver.page.value.palette)
        assertEquals(brand, resolver.playback.value.palette)
    }

    /** Sign-out ends the playback subject; the next session neither derives nor stores the old one. */
    @Test fun signOutForgetsThePlaybackSubjectSoTheNextSessionNeverDerivesOrStoresIt() = runTest {
        val (resolver, _) = resolver()
        val requested = mutableListOf<String>()
        val stored = mutableListOf<PlaybackAccentMemory>()
        resolver.onPlaybackCommitted = { stored += it }
        val loader: suspend (String) -> AccentPalette = { requested += it; derive(it) }
        resolver.attach(session, loader)
        resolver.setPlayback("album:a", "yellow")
        runCurrent()
        assertEquals(1, stored.size)
        resolver.detach(session); resolver.forgetPlayback()
        requested.clear(); stored.clear()
        resolver.attach(Any(), loader)
        runCurrent()
        assertEquals(emptyList<String>(), requested)
        assertEquals(emptyList<PlaybackAccentMemory>(), stored)
        assertEquals(brand, resolver.playback.value.palette)
    }

    /** Forget while the old shell is still attached; a late setPlayback must not restore the subject, the next session starts clean. */
    @Test fun forgetWhileAttachedSticksAgainstALateSetPlaybackUntilTheNextSession() = runTest {
        val (resolver, _) = resolver()
        val requested = mutableListOf<String>()
        val stored = mutableListOf<PlaybackAccentMemory>()
        resolver.onPlaybackCommitted = { stored += it }
        val loader: suspend (String) -> AccentPalette = { requested += it; derive(it) }
        resolver.attach(session, loader)
        resolver.setPlayback("album:a", "yellow")
        runCurrent()
        resolver.forgetPlayback()
        resolver.setPlayback("album:a", "yellow") // the old shell's late seed / player event
        runCurrent()
        resolver.detach(session)
        requested.clear(); stored.clear()
        resolver.attach(Any(), loader)
        runCurrent()
        assertEquals(emptyList<String>(), requested)
        assertEquals(emptyList<PlaybackAccentMemory>(), stored)
        assertEquals(brand, resolver.playback.value.palette)
        resolver.setPlayback("album:b", "yellow") // the new session's own playback works again
        runCurrent()
        assertEquals(listOf("yellow"), requested)
    }

    /** The forget is tied to the session key (token), not the attached object: a stale screen of the old token cannot clear it, a new token does. */
    @Test fun aStaleScreenOfTheOldTokenCannotClearTheForgetButANewTokenDoes() = runTest {
        val (resolver, _) = resolver()
        val requested = mutableListOf<String>()
        val loader: suspend (String) -> AccentPalette = { requested += it; derive(it) }
        resolver.attach(session, { null }, "token-1", derive = loader)
        resolver.setPlayback("album:a", "yellow")
        runCurrent()
        resolver.detach(session); resolver.forgetPlayback()
        requested.clear()
        // A second / stale composition of the old session attaches another object with the same token, and seeds the old subject.
        resolver.attach(Any(), { null }, "token-1", derive = loader)
        resolver.setPlayback("album:a", "yellow")
        runCurrent()
        assertEquals(emptyList<String>(), requested)
        assertEquals(brand, resolver.playback.value.palette)
        // The next real session (new token) gets colours normally.
        resolver.attach(Any(), { null }, "token-2", derive = loader)
        resolver.setPlayback("album:b", "yellow")
        runCurrent()
        assertEquals(listOf("yellow"), requested)
        assertEquals(yellow, resolver.playback.value.palette)
    }
}

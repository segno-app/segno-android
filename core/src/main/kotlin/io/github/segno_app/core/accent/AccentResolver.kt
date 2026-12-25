package io.github.segno_app.core.accent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * PF-9b: the last committed playback colour with the subject it belongs to ([identity] as the resolver keys it, e.g. `playing:album:<id>`, and
 * its [coverId]), kept by the app across process death so a cold start opens in it.
 */
data class PlaybackAccentMemory(val identity: String, val coverId: String, val palette: AccentPalette)

/**
 * PF-9b fix 1: a kept [memory] belongs to one account ([accountKey] is the hashed server + user key, never the address, user name or password).
 * It is used only for the same account; another user or server, or no stored account, gets nothing.
 */
data class AccountPlaybackAccent(val accountKey: String, val memory: PlaybackAccentMemory) {
    fun forAccount(current: String?): PlaybackAccentMemory? = memory.takeIf { current != null && current == accountKey }
}

/**
 * The app's single accent source (FX-5 item 1; macOS `PlaybackArtworkCoordinator` + `ArtworkTreatmentSettings`).
 * Every surface reads [page] (backdrops, buttons, pills, Settings) or [playback] (Now Playing, mini player,
 * queue). Inputs are the session's derivation function, the playback identity and the displayed album or artist page; this class
 * derives what they need, cancels stale work and commits through [AccentDisplayModel] (prepare, then commit).
 *
 * Owned at app level and driven from one thread: [scope] must run on that thread (the main dispatcher in the app).
 */
class AccentResolver(private val scope: CoroutineScope) {
    private data class Subject(val identity: String, val coverId: String?)
    private class Derivation(val coverId: String?, val job: Job?, val retry: Job? = null) {
        fun cancel() { job?.cancel(); retry?.cancel() }
    }

    private val model = AccentDisplayModel()
    private val mutablePage = MutableStateFlow(model.page)
    private val mutablePlayback = MutableStateFlow(model.playback)
    val page: StateFlow<DisplayedAccent> = mutablePage.asStateFlow()
    val playback: StateFlow<DisplayedAccent> = mutablePlayback.asStateFlow()

    private val mutableDockTint = MutableStateFlow(.12f)
    val dockTint: StateFlow<Float> = mutableDockTint.asStateFlow()

    /** PF-9b: told about every newly committed Ready playback colour (the app persists it for the next cold start). Main thread. */
    var onPlaybackCommitted: ((PlaybackAccentMemory) -> Unit)? = null
    private var remembered: PlaybackAccentMemory? = null

    private var session: Any? = null
    private var derive: (suspend (coverId: String) -> AccentPalette)? = null
    /** MO-1: the session's in-memory accent cache, read synchronously so a cached album or artist page commits at the tap. */
    private var peek: (coverId: String) -> AccentPalette? = { null }
    private var playing: Subject? = null
    /**
     * The displayed detail page (`album:<id>` or `artist:<id>`), plus its cover once known (a null cover with
     * [pageCoverKnown] = coverless: the fallback).
     */
    private var pageIdentity: String? = null
    private var pageCover: String? = null
    private var pageCoverKnown = false
    private val derivations = HashMap<String, Derivation>()
    /**
     * MO-1: album and artist pages left this session, with the cover their accent came from. Their Ready outcome is kept
     * (not dropped by [AccentDisplayModel.retainOnly]), so a revisit commits the page's colour at once, even before its
     * cover is known.
     */
    private val retainedPages = object : LinkedHashMap<String, String?>(64, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String?>?) = size > RETAINED_PAGES
    }

    /**
     * A session is established: [derive] computes a cover's accent (throws on failure); [peek] returns an accent already in
     * the session's memory cache without blocking (MO-1), or null. Replaces any earlier session.
     */
    fun attach(session: Any, derive: suspend (coverId: String) -> AccentPalette) = attach(session, { null }, derive = derive)

    /**
     * [sessionKey] identifies the signed-in session across screens (the app passes the session token): several attached objects
     * (a stale or second screen of the same session) share one key, and a [forgetPlayback] is tied to the key, not the object.
     * [fallback] is the session's brand palette (`GET /server` `accents.fallback`, [io.github.segno_app.core.segno.SegnoAccent.fallback]).
     */
    fun attach(
        session: Any, peek: (coverId: String) -> AccentPalette?, sessionKey: Any = session,
        fallback: AccentPalette = AccentPalette.brand, derive: suspend (coverId: String) -> AccentPalette,
    ) {
        if (this.session === session) {
            // Rebinding can replace a loader after activity restoration (and bring the server's fallback once it answered).
            this.derive = derive; this.peek = peek; model.fallback = fallback
            retryFailed()
            return
        }
        // AV-5: a forgotten subject stays forgotten until a different session (another key) attaches: a stale screen of the old one cannot clear it.
        if (forgotten && sessionKey != forgottenFor) forgotten = false
        reset()
        this.session = session; lastKey = sessionKey
        this.derive = derive; this.peek = peek; model.fallback = fallback
        refresh()
    }

    /**
     * The session ended (sign-out, server switch): back to the brand theme. Ignored for a session already replaced. The playback subject is
     * kept on purpose (a recreated Activity of the same session); to end it with the account, call [forgetPlayback] too.
     */
    fun detach(session: Any) {
        if (this.session !== session) return
        reset()
        refresh()
    }

    /**
     * AV-5: the signed-in account's playback subject ends with the session (sign-out, account change): the resolver forgets the subject and
     * the kept colour, so the next account's first frame is neutral and nothing derives or stores the old subject again. [detach] alone
     * keeps the subject on purpose (a recreated Activity of the same session).
     */
    fun forgetPlayback() {
        // Sticks until the next session attaches: a setPlayback in the frame before the old shell is removed (the 300 ms seed timer, a
        // player event) must not bring the old subject back.
        forgotten = true; forgottenFor = lastKey
        playing = null
        remembered = null
        refresh()
    }

    /**
     * PF-9b: a cold start begins with the playback colour the previous process committed last ([memory]): the subject stays the playback
     * subject and its colour the displayed one until the shell reports the current subject and that subject's colour is ready (the normal
     * prepare-then-commit path). Only into a fresh resolver: ignored once a session or a playback subject is known.
     */
    fun restore(memory: PlaybackAccentMemory) {
        if (session != null || playing != null) return
        playing = Subject(memory.identity, memory.coverId)
        remembered = memory
        model.restore(DisplayedAccent(memory.identity, memory.palette))
        publish(null)
    }

    /**
     * The current queue item: [identity] is stable per item and independent of play/pause; [coverId] is its artwork
     * (null: no artwork, the fallback accent). A null identity means nothing is queued (the brand theme).
     */
    fun setPlayback(identity: String?, coverId: String?) {
        if (forgotten) return
        val subject = identity?.let { Subject("playing:$it", coverId) }
        if (subject == playing) return
        playing = subject
        refresh()
    }

    /**
     * The album page on screen, or null (an album page is no longer shown; another detail page stays). [coverKnown] is
     * false while the page's metadata is still loading: the previous accent then stays until the album's accent is ready.
     */
    fun showAlbum(albumId: String?, coverId: String? = null, coverKnown: Boolean = false, owner: Any? = null) =
        showPage(ALBUM, albumId, coverId, coverKnown, owner)

    /**
     * The artist page on screen, or null: the artist's own accent (Segno's Artist `accent`, from the artist photo
     * [coverId]) for the page, like an album page's (the Mac's one accent per window, the page's).
     */
    fun showArtist(artistId: String?, coverId: String? = null, coverKnown: Boolean = false, owner: Any? = null) =
        showPage(ARTIST, artistId, coverId, coverKnown, owner)

    /**
     * MO-1: the page of [albumId] left composition. It clears the page context only while that album is still the displayed
     * one: during a page transition the outgoing page leaves after the incoming page has already been shown.
     */
    fun leaveAlbum(albumId: String, owner: Any? = null) = leavePage(ALBUM + albumId, owner)

    /** MO-1: the page of [artistId] left composition; as [leaveAlbum]. */
    fun leaveArtist(artistId: String, owner: Any? = null) = leavePage(ARTIST + artistId, owner)

    private fun showPage(kind: String, id: String?, coverId: String?, coverKnown: Boolean, owner: Any?) {
        // A retiring Activity must not clear the foreground Activity's restored context.
        if (owner != null && owner !== session) return
        // Null ends only a page of this kind: the next page (an artist after its album) may already have been shown.
        if (id == null && pageIdentity?.startsWith(kind) != true) return
        val identity = id?.let { kind + it }
        if (identity == pageIdentity && coverId == pageCover && coverKnown == pageCoverKnown) return
        pageIdentity = identity; pageCover = coverId; pageCoverKnown = identity != null && coverKnown
        refresh()
    }

    private fun leavePage(identity: String, owner: Any?) {
        if (owner != null && owner !== session) return
        if (pageIdentity == identity) { pageIdentity = null; pageCover = null; pageCoverKnown = false; refresh() }
    }

    /** Foreground/network recovery: restart unresolved work, including requests stuck on the old connection. */
    fun retryFailed() {
        derivations.entries.filter { (identity, d) -> d.coverId != null && (d.job != null || model.outcome(identity) !is AccentDerivation.Ready) }
            .map { it.key }.forEach { derivations.remove(it)?.cancel() }
        refresh()
    }

    /**
     * A library sync run ended: the index may now hold accents it lacked. The shown subjects whose cover
     * came out as the fallback ("no accent in the index yet", e.g. read during the first snapshot) are read again; the
     * fallback stays on screen until a real accent is ready. Subjects with an accent are left alone.
     */
    fun indexChanged() {
        derivations.entries.filter { (identity, d) ->
            d.coverId != null && d.job == null && readyAsFallback(identity) == true
        }.map { it.key }.forEach { derivations.remove(it)?.cancel() }
        refresh()
    }

    /** True: Ready in the fallback (no accent in the index yet, or Segno's `brand`); false: Ready in its own colour; null: not Ready. */
    private fun readyAsFallback(identity: String): Boolean? = (model.outcome(identity) as? AccentDerivation.Ready)?.let { it.palette == model.fallback }

    private var forgotten = false
    private var forgottenFor: Any? = null
    /** The key of the session attached last; survives [detach], so a forget after the shell left still knows whose it was. */
    private var lastKey: Any? = null

    private fun reset() {
        derivations.values.forEach { it.cancel() }
        derivations.clear()
        model.retainOnly(emptySet())
        retainedPages.clear()
        session = null; derive = null; peek = { null }; model.fallback = AccentPalette.brand
        remembered = null
    }

    private fun refresh() {
        val derive = derive
        val page = pageIdentity?.let { identity -> Subject(identity, pageCover).takeIf { pageCoverKnown } }
        val wanted = if (derive == null) emptyList() else listOfNotNull(playing, page).distinctBy { it.identity }
        val identities = wanted.map { it.identity }.toSet()
        derivations.keys.filter { it !in identities }.forEach { derivations.remove(it)?.cancel() }
        if (page != null) retainedPages[page.identity] = page.coverId
        // Left detail pages keep a Ready colour for the next visit; a failed one, or the fallback (no accent in the
        // index yet), is derived again, so an accent that arrived in the feed meanwhile shows on the revisit.
        model.retainOnly(identities + retainedPages.keys.filter { readyAsFallback(it) == false })
        if (derive != null) wanted.forEach { subject -> ensureDerived(subject, derive, 0) }
        commit()
    }

    private fun ensureDerived(subject: Subject, derive: suspend (String) -> AccentPalette, attempt: Int) {
        val existing = derivations[subject.identity]
        if (existing != null && existing.coverId == subject.coverId) return
        existing?.cancel()
        val cover = subject.coverId
        if (cover == null) {
            derivations[subject.identity] = Derivation(null, null)
            model.remember(subject.identity, AccentDerivation.Failed)
            return
        }
        // MO-1: a cover whose accent is already in memory commits in this call, before the page draws its first frame.
        peek(cover)?.let { cached ->
            derivations[subject.identity] = Derivation(cover, null)
            model.remember(subject.identity, AccentDerivation.Ready(shown(cached)))
            return
        }
        lateinit var request: Derivation
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val outcome = try { AccentDerivation.Ready(shown(derive(cover))) }
                catch (e: CancellationException) {
                    // A cancelled loader must not leave a permanently registered in-flight request.
                    if (derivations[subject.identity] === request) derivations.remove(subject.identity)
                    throw e
                } catch (_: Exception) { AccentDerivation.Failed }
            val current = derivations[subject.identity]
            if (current !== request || this@AccentResolver.derive !== derive) return@launch
            // A failed cover (offline, server warming up) is retried with backoff, no external trigger needed.
            val retry = if (outcome == AccentDerivation.Failed) scope.launch {
                delay(backoffMillis(attempt))
                if (derivations[subject.identity]?.coverId != cover || this@AccentResolver.derive !== derive) return@launch
                derivations.remove(subject.identity)
                ensureDerived(subject, derive, attempt + 1)
            } else null
            derivations[subject.identity] = Derivation(cover, null, retry)
            model.remember(subject.identity, outcome)
            commit()
        }
        request = Derivation(cover, job)
        derivations[subject.identity] = request
        job.start()
    }

    /**
     * Segno's `brand` kind (a cover with no visible pixel) is a final answer, not a failure: it is Ready
     * and drawn in the session's brand fallback, and not retried. The repository's "no accent in the index" is
     * [AccentPalette.brand] too, so it takes the server's fallback here.
     */
    private fun shown(palette: AccentPalette): AccentPalette = if (palette.kind == AccentKind.brand) model.fallback else palette

    private fun backoffMillis(attempt: Int): Long = RETRY_DELAYS_MS.getOrElse(attempt) { RETRY_DELAYS_MS.last() }

    private fun commit() {
        val context = AccentDisplayContext.resolve(derive != null, pageIdentity, playing?.identity)
        model.apply(context, playing?.identity)
        publish(model.page.palette.takeIf { context is AccentDisplayContext.Detail && model.page.identity == context.identity })
        val subject = playing
        val cover = subject?.coverId
        if (subject != null && cover != null && model.playback.identity == subject.identity && model.outcome(subject.identity) is AccentDerivation.Ready) {
            val memory = PlaybackAccentMemory(subject.identity, cover, model.playback.palette)
            if (memory != remembered) { remembered = memory; onPlaybackCommitted?.invoke(memory) }
        }
    }

    /** [detailPage]: the shown album or artist page's own accent, for the dock's courtesy guard (null on other pages). */
    private fun publish(detailPage: AccentPalette?) {
        mutablePage.value = model.page
        mutablePlayback.value = model.playback
        mutableDockTint.value = OneVoice.dockTint(model.playback.palette, detailPage)
    }

    private companion object {
        val RETRY_DELAYS_MS = longArrayOf(3_000, 10_000, 30_000, 60_000)
        const val RETAINED_PAGES = 512
        const val ALBUM = "album:"
        const val ARTIST = "artist:"
    }
}

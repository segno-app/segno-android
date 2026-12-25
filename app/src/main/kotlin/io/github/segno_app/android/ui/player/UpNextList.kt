package io.github.segno_app.android.ui.player

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.paddingFromBaseline
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.media3.session.MediaController
import io.github.segno_app.android.SegnoApp
import io.github.segno_app.android.R
import io.github.segno_app.android.artwork.CoverArtFetcher
import io.github.segno_app.android.ui.common.CapsText
import io.github.segno_app.android.ui.common.spokenText
import io.github.segno_app.android.ui.library.LocalLibrarySession
import io.github.segno_app.android.ui.menu.LocalMenuWrites
import io.github.segno_app.android.ui.queue.QueueTrack
import io.github.segno_app.android.ui.queue.QueueCell
import io.github.segno_app.android.ui.queue.QueueTrackEdge
import io.github.segno_app.android.ui.queue.currentRowGlyph
import io.github.segno_app.android.ui.queue.partlyOutside
import io.github.segno_app.android.ui.queue.queueCells
import io.github.segno_app.android.ui.queue.queueEntries
import io.github.segno_app.android.ui.theme.AccentState
import io.github.segno_app.core.library.AlbumRow
import io.github.segno_app.core.library.CollectionLength
import io.github.segno_app.core.model.Album
import io.github.segno_app.core.library.ReleaseTypeLabel
import io.github.segno_app.core.library.TrackListPresentation
import io.github.segno_app.core.playback.QueueEntry
import io.github.segno_app.core.queues.SegnoQueue
import io.github.segno_app.core.segno.IndexReader
import io.github.segno_app.android.ui.theme.SegnoType
import io.github.segno_app.android.ui.theme.Ink
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first

/**
 * The playing run of the queue, as the Mac's Now Playing Up Next shows it (the Mac app's `NowPlayingUpNext.swift`,
 * `UpNextRows`): the album block that holds the current song, or the run of single songs around it; a queue loaded from
 * a playlist is one run, the whole queue as loose songs (BP-Q-04). [start] is its first queue index; [playlist]: the
 * playlist's name ([upNextPlaylistName]), null for any other queue.
 */
internal data class UpNextRun(val start: Int, val entries: List<QueueEntry>, val loose: Boolean, val playlist: String? = null) {
    /**
     * The run's length in milliseconds (added up exactly, rounded once when drawn): the playing
     * [album]'s own length from Segno when the run is that whole album, so the header matches the album page; else its
     * songs' lengths added up.
     */
    fun lengthMs(album: Album?): Long {
        val albumMs = (album?.duration ?: 0) * 1000L
        val wholeAlbum = !loose && album != null && album.id == entries.first().albumId &&
            album.songCount == entries.size && entries.distinctBy { it.songId }.size == entries.size
        return if (wholeAlbum && albumMs > 0) albumMs else entries.sumOf { it.durationMs.coerceAtLeast(0) }
    }

    /** The playing song when queue index [current] is in this run, else its first. */
    fun song(current: Int): QueueEntry = entries.getOrNull(current - start) ?: entries.first()

    /**
     * What the header names (Now Playing header spec, the Mac's `UpNextRows`): a playlist's queue that playlist, whole
     * (BP-Q-04); an album run its release, with the kind word and year of the playing [album] (its index tile; null
     * until read) and the playing song's album name; loose songs (a run between albums, a queue of songs, a station's
     * songs) Up next.
     */
    fun header(current: Int, album: Album?): UpNextHeader {
        val lengthMs = lengthMs(album)
        if (playlist != null) return UpNextHeader(UpNextHeader.Kind.Playlist, "Playlist", playlist, lengthMs = lengthMs)
        if (!loose) {
            val song = song(current)
            // The year is the album's, as its page shows it, never the song's; none without one.
            return UpNextHeader(UpNextHeader.Kind.Release, ReleaseTypeLabel.kindWord(album?.releaseTypes), song.album.takeIf { it.isNotBlank() },
                album?.takeIf { it.id == song.albumId }?.releaseYear?.takeIf { it > 0 }, song.albumId?.takeIf { it.isNotEmpty() }, lengthMs)
        }
        return UpNextHeader(UpNextHeader.Kind.UpNext, "Up next", lengthMs = lengthMs)
    }
}

/**
 * The split stage's Up Next header: the caps [word], the [title] (none for Up next) and, for a release, its [year] and the
 * [albumId] its stars rate; [lengthMs] the run's ([UpNextRun.lengthMs]).
 */
internal data class UpNextHeader(val kind: Kind, val word: String, val title: String? = null, val year: Int? = null,
    val albumId: String? = null, val lengthMs: Long = 0) {
    enum class Kind { Release, Playlist, UpNext }

    /** The word and the title as one heading: "Album, Press Start", "Playlist, Road Trip", "Up next". */
    val heading: String get() = listOfNotNull(word, title).joinToString(", ")

    /**
     * The facts line from the fullest to the shortest, the first that fits is shown: the year (when known) before the
     * [count] and the length ("1998 · 42 songs · 1h 30m"); with no room the year goes first, then the length; the [count]
     * is never cut.
     */
    fun factLines(count: String): List<String> = spokenFactLines(count).map { it.first }

    /** [factLines], each with what TalkBack says for it ("1998, 12 songs, 1 hour 0 minutes"). */
    fun spokenFactLines(count: String): List<Pair<String, String>> {
        val facts = listOfNotNull(count, CollectionLength.ofMs(lengthMs)).joinToString(" · ")
        val spoken = listOfNotNull(count, CollectionLength.spokenMs(lengthMs)).joinToString(", ")
        return listOfNotNull(year?.let { "$it · $facts" to "$it, $spoken" }, facts to spoken, count to count).distinctBy { it.first }
    }

    /**
     * What the header crossfades on: its run (a new release word fades alone; a new count, and the album's year and own
     * length once the index answers, change in place).
     */
    val runKey: UpNextHeader get() = copy(word = "", year = null, lengthMs = 0)
}

/**
 * The live [queue]'s name for Up Next's header when it was loaded from a playlist (`playlistId`, §7.1, BP-Q-04); null for
 * any other queue (a station's included) and for a blank name.
 */
internal fun upNextPlaylistName(queue: SegnoQueue?): String? =
    queue?.takeIf { !it.playlistId.isNullOrEmpty() }?.name?.trim()?.takeIf { it.isNotEmpty() }

/** The run's list cells: its songs, under their disc headings in an album's run; a playlist's without any (BP-Q-04). */
internal fun upNextCells(run: UpNextRun): List<QueueCell> =
    queueCells(run.entries, run.entries.mapTo(HashSet()) { it.id }).filter { it.group == null && (run.playlist == null || it.disc == null) }

/**
 * The list item the top of the list rests on for the playing cell [currentCell], as the Mac: the one [above] cells above
 * it (a third of the rows that fit), or the disc heading above that, so a disc's first songs show under their heading
 * (DISC 1 included); 0 for none.
 */
internal fun upNextScrollTarget(cells: List<QueueCell>, currentCell: Int, above: Int): Int {
    val top = (currentCell - above).coerceAtLeast(0)
    return if (top > 0 && cells[top - 1].disc != null) top - 1 else top
}

/**
 * The list's bottom padding (dp) that lets its end stop on a whole row too: what is left of the height under the top
 * inset ([available]) after the last items that fit whole ([heights], every item's, in order). Read from the cells, not
 * from the layout, so the first frame already rests on a whole row.
 */
internal fun upNextEndPadding(heights: List<Float>, available: Float): Float {
    var sum = 0f
    for (height in heights.asReversed()) { if (sum + height > available) break; sum += height }
    return (available - sum).coerceAtLeast(0f)
}

/**
 * The run that holds queue index [current] (the first run when none does); null for an empty queue. A [playlist]'s queue
 * is one loose run of all its songs, whatever album runs it holds (BP-Q-04).
 */
internal fun upNextRun(entries: List<QueueEntry>, current: Int, playlist: String? = null): UpNextRun? {
    if (playlist != null) return if (entries.isEmpty()) null else UpNextRun(0, entries, loose = true, playlist = playlist)
    // As the Mac: consecutive single songs make one loose run; an album block is a run of its own.
    val blocks = mutableListOf<MutableList<TrackListPresentation.QueueGroup>>()
    for (group in TrackListPresentation.queueGroups(entries)) {
        val last = blocks.lastOrNull()
        if (group.isStandalone && last != null && last.last().isStandalone) last += group else blocks += mutableListOf(group)
    }
    val block = blocks.firstOrNull { run -> run.any { current in it.removableRange() } } ?: blocks.firstOrNull() ?: return null
    return UpNextRun(block.first().startIndex, block.flatMap { it.entries }, loose = block.size > 1 || block.first().isStandalone)
}

/**
 * Whether Now Playing shows the playing album's stars: only in an album's run, never for single songs (a playlist's, one
 * queued by hand), so nobody thinks they rate the album. The split stage's header holds them for a
 * release only, the same rule.
 */
internal fun showsAlbumStars(run: UpNextRun?): Boolean = run != null && !run.loose

/** The controller's playing run ([upNextRun]; [playlist] as there); null for an empty queue. */
@Composable
internal fun rememberUpNextRun(controller: MediaController, revision: Int, playlist: String?): UpNextRun? {
    val items = remember(controller, revision) { List(controller.mediaItemCount, controller::getMediaItemAt) }
    val entries = remember(items) { queueEntries(items) }
    val current = controller.currentMediaItemIndex
    return remember(entries, current, playlist) { upNextRun(entries, current, playlist) }
}

/**
 * The Up Next list's place and state, so the player's own drag (PlayerLayer) leaves it the drags it can still scroll.
 * Where it is gets read at the touch, from the live layouts: the details column slides in under a layer.
 */
internal class UpNextScroll {
    /** Now Playing's own layout: the drag's positions are in its coordinates. */
    var frame: LayoutCoordinates? = null
    var list: LazyListState? = null
    var listLayout: LayoutCoordinates? = null
    fun takes(at: Offset, dy: Float): Boolean {
        val state = list ?: return false
        val frame = frame?.takeIf { it.isAttached } ?: return false
        val layout = listLayout?.takeIf { it.isAttached } ?: return false
        return frame.localBoundingBoxOf(layout).contains(at) && if (dy > 0) state.canScrollBackward else state.canScrollForward
    }
}

/**
 * Tablet landscape Now Playing's Up Next (wide-layouts §6): the header naming the playing [run]
 * fixed above a hairline, then the run in the queue sheet's rows (48 high, on the backdrop), scrolling inside its frame
 * under a 24 dp faded foot, the playing row kept in view. A tap plays the row. A playlist's songs are loose rows with no
 * disc headings (BP-Q-04).
 */
@Composable
internal fun UpNextList(controller: MediaController, run: UpNextRun, revision: Int, fetcher: CoverArtFetcher,
    accent: AccentState, scroll: UpNextScroll, modifier: Modifier = Modifier) {
    val current = controller.currentMediaItemIndex
    val cells = remember(run) { upNextCells(run) }
    val indexOf = remember(run) { run.entries.withIndex().associate { (i, e) -> e.id to run.start + i } }
    val currentCell = remember(cells, indexOf, current) { cells.indexOfFirst { it.disc == null && indexOf[it.entry.id] == current } }
    val offline = controller.sessionExtras.getBoolean("offline")
    val cachedSongs = remember(controller, revision) { controller.sessionExtras.getStringArrayList("cachedSongs").orEmpty().toSet() }
    val (glyph, glyphAccent) = currentRowGlyph(controller)
    // The release word and the whole album's length are the playing album's (QueueEntry has neither): read from the index;
    // "Album" and the songs' sum until it answers.
    val album = rememberAlbumTile(if (run.loose) null else run.song(current).albumId)
    // Remembered: Now Playing recomposes every frame while it plays.
    val header = remember(run, current, album) { run.header(current, album) }
    val count = pluralStringResource(R.plurals.songs, run.entries.size, run.entries.size)
    val shown = remember(header, count) { header to header.spokenFactLines(count) }
    Column(modifier) {
        // A change of run crossfades the header with the line under the cover (250 ms, as Now Playing's track text); within
        // the run the word fades alone and the facts change in place (the Mac's header).
        // `using null`: no size transform, so the header's height doesn't animate or clip between kinds.
        AnimatedContent(shown, transitionSpec = { fadeIn(tween(250)) togetherWith fadeOut(tween(250)) using null },
            contentKey = { it.first.runKey }, label = "Up next header") { (layer, lines) ->
            UpNextHeading(layer, lines, controller, accent)
        }
        HorizontalDivider(Modifier.padding(start = QueueTrackEdge, end = QueueTrackEdge, top = 14.dp), thickness = Dp.Hairline, color = Color.White.copy(alpha = .1f))
        // The number column is as wide as the run's widest track number (all discs) in tabular
        // digits, so the numbers start on the one left edge and the titles stand 12 dp after them, never moving.
        val digits = remember(run) { (run.entries.maxOfOrNull { it.trackNumber ?: 0 } ?: 0).coerceAtLeast(1).toString().length }
        val measurer = rememberTextMeasurer()
        val numberWidth = with(LocalDensity.current) { remember(digits, measurer, this) { (measurer.measure("0", SegnoType.small).size.width * digits).toDp() } }
        // At rest the list starts on a whole row 8 dp under the hairline, the playing row a third of the
        // rows down, as the Mac; rows scrolled up fade out in the first 16 dp under the hairline, as the foot fades.
        BoxWithConstraints(Modifier.weight(1f).onGloballyPositioned { scroll.listLayout = it }
            .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen).drawWithCache {
                val fade = FootFade.toPx()
                val topFade = TopFade.toPx()
                val foot = Brush.verticalGradient(0f to Color.Black, 1f to Color.Transparent, startY = size.height - fade, endY = size.height)
                val top = Brush.verticalGradient(0f to Color.Transparent, 1f to Color.Black, startY = 0f, endY = topFade)
                onDrawWithContent {
                    drawContent(); drawRect(foot, blendMode = BlendMode.DstIn)
                    drawRect(top, size = Size(size.width, topFade), blendMode = BlendMode.DstIn)
                }
            }) {
            val above = ((maxHeight - TopInset) / (if (run.loose) LooseRowPitch else RowPitch)).toInt() / 3
            val list = rememberLazyListState(upNextScrollTarget(cells, currentCell, above))
            DisposableEffect(list) { scroll.list = list; onDispose { scroll.list = null; scroll.listLayout = null } }
            // The playing row stays in view, clear of the faded foot; keyed on the playing occurrence (another run's row
            // can share its cell index).
            val density = LocalDensity.current
            val foot = with(density) { FootFade.roundToPx() }
            LaunchedEffect(run.entries.getOrNull(current - run.start)?.id) {
                if (currentCell < 0) return@LaunchedEffect
                val info = list.layoutInfo
                val row = info.visibleItemsInfo.firstOrNull { it.index == currentCell }
                // 0: the top inset's start, under the fade.
                if (row == null || partlyOutside(row.offset, row.size, 0, info.viewportEndOffset - foot))
                    list.animateScrollToItem(upNextScrollTarget(cells, currentCell, above))
            }
            // The end stops on a whole row too: the bottom padding is what the last whole rows leave.
            val heights = remember(cells, run.loose) { cells.map { cellHeight(it, first = it === cells.first(), run.loose).value } }
            val endPadding = remember(heights, maxHeight) { upNextEndPadding(heights, (maxHeight - TopInset).value).dp }
            LazyColumn(Modifier.fillMaxSize().testTag("upNextList"), state = list,
                contentPadding = PaddingValues(top = TopInset, bottom = endPadding)) {
                items(cells, key = { it.key }) { cell ->
                    val disc = cell.disc
                    if (disc != null) UpNextDiscHeading(disc, cell.entry.discSubtitle, cell.discTracks, first = cells.first() == cell)
                    else {
                        val at = indexOf.getValue(cell.entry.id)
                        QueueTrack(cell.entry, at == current, run.loose, fetcher, offline && cell.entry.songId !in cachedSongs,
                            accent, glyph = glyph, glyphAccent = glyphAccent, surface = Color.Transparent, minHeight = RowPitch,
                            numberWidth = numberWidth) {
                            controller.seekTo(at, 0); controller.play()
                        }
                    }
                }
            }
        }
    }
}

/**
 * A disc's heading in the run, as the Mac's Now Playing: "DISC 2" in caps (with the disc's title after
 * it, when it has one) on the one left edge, the disc's length ("45m") right-aligned in the durations' column, no song
 * count; all tertiary, the baseline 6 dp above the first song's row. Above every heading but the [first], 16 dp more
 * than the gap between two rows: its baseline stands 64 dp below the last song's ([DiscBaseline]).
 */
@Composable
private fun UpNextDiscHeading(disc: Int, subtitle: String?, tracks: List<QueueEntry>, first: Boolean) {
    val row = remember(disc, subtitle, tracks) { AlbumRow.Disc(disc, subtitle?.takeIf { it.isNotBlank() }, tracks.size, tracks.sumOf { it.durationMs.coerceAtLeast(0) }) }
    val length = CollectionLength.ofMs(row.lengthMs)
    Row(Modifier.fillMaxWidth().padding(horizontal = QueueTrackEdge)
        .testTag("queueDisc-$disc").clearAndSetSemantics { heading(); contentDescription = listOfNotNull(row.name, row.title, CollectionLength.spokenMs(row.lengthMs)).joinToString(", ") }) {
        CapsText(row.name, Modifier.alignByBaseline().paddingFromBaseline(top = if (first) FirstDiscBaseline else DiscBaseline, bottom = 6.dp), color = Ink.tertiary)
        Text(row.title?.let { " · $it" }.orEmpty(), Modifier.weight(1f).alignByBaseline(), style = SegnoType.small, color = Ink.tertiary,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        length?.let { Text(it, Modifier.alignByBaseline().padding(start = 8.dp), style = SegnoType.small, color = Ink.tertiary, maxLines = 1) }
    }
}

/**
 * The header's three lines: the caps word, the title (up to two lines; none for Up next) and the first of the facts
 * [lines] that fits, with an album's stars at the end, their right edge on the durations'. The text starts on the one
 * left edge with the hairline, the disc headings and the numbers. The word and the title are
 * one heading; the stars keep their own label.
 */
@Composable
private fun UpNextHeading(header: UpNextHeader, lines: List<Pair<String, String>>, controller: MediaController, accent: AccentState) {
    Column(Modifier.fillMaxWidth().padding(horizontal = QueueTrackEdge)) {
        Column(Modifier.testTag("upNextHeading").clearAndSetSemantics { heading(); contentDescription = header.heading }) {
            Crossfade(header.word, animationSpec = tween(250), label = "Up next word") { CapsText(it) }
            header.title?.let {
                Text(it, Modifier.padding(top = 6.dp), style = SegnoType.runTitle, color = Ink.primary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        var width by remember { mutableIntStateOf(0) }
        Row(Modifier.padding(top = 6.dp).fillMaxWidth().onSizeChanged { width = it.width }, verticalAlignment = Alignment.CenterVertically) {
            // The first line that fits (the year goes first, then the length); tried anew when the lines or the width change.
            var line by remember(lines, width) { mutableIntStateOf(0) }
            val (text, spoken) = lines[line.coerceAtMost(lines.lastIndex)]
            Text(text, Modifier.weight(1f).testTag("upNextFacts").spokenText(spoken), style = SegnoType.body,
                color = Ink.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                onTextLayout = { if (it.hasVisualOverflow && line < lines.lastIndex) line++ })
            // The album's stars only when the server offers `ratings`. They keep their 48 dp touch height, reaching
            // over the line's gaps instead of pushing the hairline down. Each layer of a crossfade rates its own album: the
            // playing item's rating only when it is this album's.
            val albumId = header.albumId
            if (header.kind == UpNextHeader.Kind.Release && albumId != null && LocalMenuWrites.current.ratings)
                Box(Modifier.padding(start = 12.dp).height(StarSize).wrapContentHeight(unbounded = true)) {
                    val extras = controller.mediaMetadata.extras?.takeIf { it.getString("albumId") == albumId }
                    AlbumRatingControl(albumId, extras?.takeIf { it.containsKey("albumRating") }?.getInt("albumRating"), accent.raw, StarSize)
                }
        }
    }
}

/** The playing album's tile from the index; null while unknown (no album, not indexed, not read yet). */
@Composable
private fun rememberAlbumTile(albumId: String?): Album? {
    val session = LocalLibrarySession.current
    val app = LocalContext.current.applicationContext as? SegnoApp
    // Keyed state, not produceState: a new album starts from null at once, never from the previous album's tile.
    var album by remember(albumId, session?.accountKey) { mutableStateOf<Album?>(null) }
    LaunchedEffect(albumId, session?.accountKey) {
        if (albumId == null || session == null || app == null) return@LaunchedEffect
        val index = IndexReader(app.libraryStore(session.accountKey))
        album = index.albumTile(albumId)
        // An album the index did not know yet (the first snapshot) is read again after each caught-up sync.
        // One read on open: `completed` repeats its current count on subscription (dropped); no sync (offline): no wait.
        if (album == null) app.librarySync.completed.drop(1).first { index.albumTile(albumId)?.also { album = it } != null }
    }
    return album
}

private val StarSize = 16.dp

/**
 * A queue row's title baseline sits 29 dp below its top in a 48 dp row (14 sp body, 18 sp line, centred), so 19 dp above
 * the next row; a disc heading's baseline 19 + 45 = 64 dp below the last title's, 16 dp more than the rows' 48. The first
 * heading of the list stands 18 dp under its top.
 */
private val DiscBaseline = 45.dp
private val FirstDiscBaseline = 18.dp

/** Where the list's rows start under the hairline, at rest; the fade over them there. */
private val TopInset = 8.dp
private val TopFade = 16.dp
/** A row of the run (QueueTrack's `minHeight`); a loose run's row is its 48 dp cover and 2 dp above and below. */
private val RowPitch = 48.dp
private val LooseRowPitch = 52.dp

/** A cell's height in the list: a row, or a disc heading (its baseline from the top and 6 dp under it). */
private fun cellHeight(cell: QueueCell, first: Boolean, loose: Boolean): Dp = when {
    cell.disc != null -> (if (first) FirstDiscBaseline else DiscBaseline) + 6.dp
    loose -> LooseRowPitch
    else -> RowPitch
}

/** The list's faded foot. */
private val FootFade = 24.dp

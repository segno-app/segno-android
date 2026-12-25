package io.github.segno_app.android.ui.library

import androidx.compose.foundation.*
import io.github.segno_app.core.segno.CoverClass
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.segno_app.android.artwork.*
import io.github.segno_app.android.ui.theme.AccentState
import io.github.segno_app.android.ui.theme.Base
import io.github.segno_app.core.model.*
import io.github.segno_app.android.ui.common.*
import io.github.segno_app.android.ui.theme.SegnoType
import io.github.segno_app.android.ui.theme.Ink

@Composable private fun Avatar(artist: Artist, fetcher: CoverArtFetcher, modifier: Modifier = Modifier, accent: AccentState? = null) {
    Box(modifier.size(80.dp).clip(CircleShape).background(accent?.wash ?: MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
        val initialsText: @Composable BoxScope.() -> Unit = {
            Text(initials(artist.name), Modifier.align(Alignment.Center).decorative(), fontSize = 28.sp, fontWeight = FontWeight.ExtraBold, color = accent?.text ?: MaterialTheme.colorScheme.onSecondaryContainer)
        }
        if (artist.coverArt != null) CoverImage(fetcher, artist.coverArt, Modifier.fillMaxSize(), missing = initialsText, sizeClass = CoverClass.SMALL) else initialsText()
    }
}

@Composable private fun Match(text: String, query: String, accent: AccentState, style: TextStyle = LocalTextStyle.current) {
    val start = text.indexOf(query.trim(), ignoreCase = true)
    Text(buildAnnotatedString {
        if (start < 0 || query.isBlank()) append(text) else {
            append(text.take(start)); withStyle(SpanStyle(color = accent.text, fontWeight = FontWeight.Bold)) { append(text.substring(start, start + query.trim().length)) }; append(text.substring(start + query.trim().length))
        }
    }, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/**
 * PF-9b: a Search section heading that stays pinned at the top of the results while its section scrolls under it. It sits on a band of Home's
 * calm backdrop ([backdrop], the shell's shared layer replayed at this heading's position), so rows never show through and no new colour appears.
 */
@Composable private fun SearchHeading(text: String, backdrop: GraphicsLayer?, origin: () -> LayoutCoordinates?) {
    var offset by remember { mutableStateOf(Offset.Zero) }
    Box(Modifier.fillMaxWidth().testTag("searchHeading-$text")
        .onPlaced { coordinates -> origin()?.takeIf { it.isAttached }?.let { offset = it.localPositionOf(coordinates, Offset.Zero) } }
        .drawBehind {
            clipRect {
                drawRect(Base)
                if (backdrop != null) translate(-offset.x, -offset.y) { drawLayer(backdrop) }
            }
        }) { CapsText(text, Modifier.padding(vertical = 12.dp).semantics { heading() }) }
}

/**
 * NF-2: the text to search after a field edit, or null when only the cursor or the IME's composition changed (no new
 * search3 and no second "N results" for the same query).
 */
internal fun searchedText(old: TextFieldValue, new: TextFieldValue): String? = new.text.takeIf { it != old.text }

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable fun SearchScreen(state: LibraryState, fetcher: CoverArtFetcher, query: (String) -> Unit,
    openArtist: (Artist) -> Unit, openAlbum: (Album) -> Unit, play: (Song) -> Unit, accent: AccentState, backdrop: GraphicsLayer? = null) {
    // Every result type has its item sheet on long-press.
    val menus = io.github.segno_app.android.ui.menu.LocalItemMenus.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    var field by remember { mutableStateOf(TextFieldValue(state.query, TextRange(0, state.query.length))) }
    // Focus and the keyboard wait until this page is the active one and visible (not while it fades out, or before its reveal).
    val shown = io.github.segno_app.android.ui.shell.LocalPageOwnership.current.shown
    LaunchedEffect(shown) { if (shown) { focus.requestFocus(); withFrameNanos { }; keyboard?.show() } }
    LaunchedEffect(state.query) { if (field.text != state.query) field = TextFieldValue(state.query) }
    // The screen fills the shell's backdrop bounds, so a heading's position in it is its position in the shared calm layer.
    val origin = remember { arrayOfNulls<LayoutCoordinates>(1) }
    // Wide layouts: the 720 column, clear of the side insets (the dock and the other pages centre the same way).
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val sides = pageColumnSides(maxWidth) + 16.dp
        Column(Modifier.fillMaxSize().onPlaced { origin[0] = it }.pageSemantics("Search").statusBarsPadding()
            .padding(start = sides.start, end = sides.end)) {
            OutlinedTextField(value = field, onValueChange = { edited -> val old = field; field = edited; searchedText(old, edited)?.let(query) }, singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp).focusRequester(focus).testTag("search-query"),
                shape = RoundedCornerShape(28.dp),
                placeholder = { Text("Search artists, albums and songs") },
                leadingIcon = { Icon(Icons.Default.Search, null) }, trailingIcon = {
                    if (field.text.isNotEmpty()) IconButton(onClick = { field = TextFieldValue(""); query("") }) { Icon(Icons.Default.Close, "Clear search") }
                })
            DelayedProgress(state.loading)
            if (state.failed) Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (state.offline) "Search needs the server. You’re offline." else "Search failed", Modifier.weight(1f))
                TextButton(onClick = { query(state.query) }) { Text("Retry") }
            }
            // OF-1c-a: the shell's offline line says why; the results only say where they come from.
            if (state.fromPhone && state.query.isNotBlank()) {
                Row(Modifier.padding(bottom = 8.dp).testTag("fromThisPhone"), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.CloudOff, null, Modifier.size(14.dp), tint = Ink.secondary)
                    Text("Saved music", Modifier.padding(start = 6.dp), style = SegnoType.detail, color = Ink.secondary)
                }
            }
            LazyColumn(Modifier.testTag("search-results"), contentPadding = PaddingValues(bottom = io.github.segno_app.android.ui.shell.LocalDockPadding.current + 16.dp)) {
                if (state.query.isBlank()) item { Text("Search artists, albums and songs") }
                else if (!state.pending && !state.failed && state.results == SearchResults()) item {
                    Column {
                        Text(if (state.fromPhone) "No saved music matches “${state.query.trim()}”" else "No results for “${state.query.trim()}”")
                        // Offline, say why.
                        if (state.fromPhone) Text("Offline, Search finds only saved music.",
                            Modifier.padding(top = 4.dp), style = SegnoType.detail, color = Ink.secondary)
                    }
                }
                if (state.results.artists.isNotEmpty()) {
                    stickyHeader(key = "heading-artists") { SearchHeading("Artists", backdrop) { origin[0] } }
                    item { LazyRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        items(state.results.artists, key = { it.id }) { artist -> Column(Modifier.width(88.dp).testTag("result-artist-${artist.id}").combinedClickable(onClick = { openArtist(artist) },
                            onLongClick = { menus?.artist(artist) }, onLongClickLabel = "Artist actions"), horizontalAlignment = Alignment.CenterHorizontally) {
                            Avatar(artist, fetcher, accent = accent); Match(artist.name, state.query, accent)
                        } }
                    } }
                }
                if (state.results.albums.isNotEmpty()) stickyHeader(key = "heading-albums") { SearchHeading("Albums", backdrop) { origin[0] } }
                // Albums and tracks read apart at a glance. Albums: 72 dp rows, 56 dp cover with the Small rating badge,
                // `item` title, "Album · artist · year".
                items(state.results.albums, key = { "album-${it.id}" }) { album ->
                    Row(Modifier.fillMaxWidth().testTag("result-album-${album.id}")
                        .albumCell(currentRating(album.id, album.userRating), { openAlbum(album) }, { menus?.album(album) }).heightIn(min = 72.dp).padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Box {
                            CoverImage(fetcher, album.artworkId, Modifier.size(56.dp).framedArt(56.dp), sizeClass = CoverClass.SMALL)
                            AlbumRatingBadge(currentRating(album.id, album.userRating), BadgeSize.Small)
                        }
                        Column(Modifier.weight(1f).padding(start = 12.dp)) {
                            Match(album.name, state.query, accent, SegnoType.item)
                            // OF-1c2: offline, a partial album says how much of it is here ("7 of 12"), as on Home, Albums and artist pages.
                            Text(listOfNotNull(io.github.segno_app.core.library.ReleaseTypeLabel.of(album.releaseTypes), album.artistName.takeIf { it.isNotBlank() },
                                album.releaseYear?.toString(), io.github.segno_app.android.ui.offline.LocalOnPhone.current?.album(album.id)).joinToString(" · "), Modifier.padding(top = 2.dp), style = SegnoType.detail, color = Ink.secondary,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                if (state.results.songs.isNotEmpty()) stickyHeader(key = "heading-songs") { SearchHeading("Songs", backdrop) { origin[0] } }
                // Tracks: 56 dp rows, 40 dp cover (radius 4) and never a badge, `row` title, "artist · album", the duration at the right edge.
                items(state.results.songs, key = { "song-${it.id}" }) { song ->
                    Row(Modifier.fillMaxWidth().testTag("result-song-${song.id}").combinedClickable(onClick = { play(song) }, onLongClick = { menus?.track(song) },
                        onLongClickLabel = "Track actions").heightIn(min = 56.dp).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        CoverImage(fetcher, song.albumArtworkId, Modifier.size(40.dp).framedArt(40.dp), sizeClass = CoverClass.SMALL)
                        Column(Modifier.weight(1f).padding(start = 12.dp)) {
                            Match(song.title, state.query, accent, SegnoType.row)
                            Text(io.github.segno_app.core.library.artistAlbumLine(song.artistName, song.album),
                                style = SegnoType.detail, color = Ink.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        song.duration?.takeIf { it > 0 }?.let { seconds ->
                            TrackDuration(seconds.toLong(), Ink.secondary, Modifier.padding(start = 8.dp).testTag("result-song-duration-${song.id}"))
                        }
                    }
                }
            }
        }
    }
}

package io.github.segno_app.core.segno

import io.github.segno_app.core.model.Album
import io.github.segno_app.core.model.Artist
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** [IndexReader.albumList] without its letter runs (tests only). */
internal fun IndexReader.albums(sort: IndexSort): Flow<List<Album>> = albumList(sort).map { it.albums }

/** [IndexReader.artistList] without its letter runs (tests only). */
internal fun IndexReader.artists(): Flow<List<Artist>> = artistList().map { it.artists }

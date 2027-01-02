package io.github.segno_app.android.playback

import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import io.github.segno_app.core.model.Album
import io.github.segno_app.core.model.Song

/** Queue metadata shared by phone and Auto entry points. */
internal object QueueMediaItems {
    /** A known album decides alone: one without art stays without (AV-4: we draw our own picture rather than use the song's id). */
    fun coverArtId(song: Song, album: Album?): String? = if (album != null) album.artworkId else song.albumArtworkId

    fun from(song: Song, album: Album? = null, continuationAlbumId: String? = null): MediaItem =
        MediaItem.Builder().setMediaId("song/${song.id}").setMediaMetadata(
            MediaMetadata.Builder().setTitle(song.title).setArtist(song.artistName)
                .setAlbumTitle(album?.name ?: song.album).setAlbumArtist(album?.artistName ?: song.albumArtistName)
                .setReleaseYear(album?.releaseYear ?: song.year)
                .setDurationMs(song.lengthMs.takeIf { it > 0 }).setTrackNumber(song.track).setDiscNumber(song.discNumber)
                .setExtras(Bundle().apply {
                    // Absent when the album isn't known here (search, playlists): the player then asks the server.
                    album?.let { putInt("albumRating", it.userRating ?: 0) }
                    putString("formatName", song.suffix?.uppercase())
                    song.bitRate?.let { putInt("bitRate", it) }
                    song.bitDepth?.let { putInt("bitDepth", it) }
                    song.samplingRate?.let { putInt("sampleRate", it) }
                    song.size?.takeIf { it > 0 }?.let { putLong("sizeBytes", it) }
                    putString("coverArtId", coverArtId(song, album))
                    putString("albumId", song.albumId ?: album?.id)
                    song.discSubtitle?.takeIf { it.isNotBlank() }?.let { putString("discSubtitle", it) }
                    continuationAlbumId?.let { putString("albumContinuationId", it) }
                    putReplayGain(song.replayGain)
                }).build().let(MetadataGuard::guard)).build()
}

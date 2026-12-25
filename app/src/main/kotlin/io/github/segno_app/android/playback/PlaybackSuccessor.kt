package io.github.segno_app.android.playback

import androidx.media3.common.MediaItem
import androidx.media3.session.MediaController

internal const val SUCCESSOR_ENTRY_ID = "io.github.segno_app.playback.successorEntryId"

/** The adapter publishes controller policy by occurrence ID, safe across duplicate songs and edits. */
internal fun MediaController.resolvedSuccessor(): MediaItem? {
    // Segno Connect viewer: the engine is empty (no successor extra); the live queue's next item follows (repeat aside).
    val id = sessionExtras.getString(SUCCESSOR_ENTRY_ID)
        ?: return (currentMediaItemIndex + 1).takeIf { it in 0 until mediaItemCount && getMediaItemAt(0).mediaId.isNotEmpty() &&
            currentMediaItem?.mediaMetadata?.extras?.getString("queueEntryId") == null }?.let(::getMediaItemAt)
    return (0 until mediaItemCount).asSequence().map(::getMediaItemAt)
        .firstOrNull { it.mediaMetadata.extras?.getString("queueEntryId") == id }
}

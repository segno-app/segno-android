package io.github.segno_app.core.playback

/** The entry after the current one (tests only; playback itself asks for [PlaybackController.successorEntry]). */
internal val PlaybackController.nextEntry: QueueEntry? get() = currentIndex?.let { queue.getOrNull(it + 1) }

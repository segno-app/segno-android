package io.github.segno_app.android

import io.github.segno_app.android.ui.PlaybackSubject
import io.github.segno_app.android.ui.playbackSubject
import org.junit.Assert.*
import org.junit.Test

class PresentationRegressionTest {
    @Test fun playbackIdentityFollowsTheItemsArtworkLikeMacOS() {
        assertEquals(PlaybackSubject("album:a1", "c1"), playbackSubject("song/1", "a1", "c1"))
        assertEquals(PlaybackSubject("cover:c1", "c1"), playbackSubject("song/1", "", "c1"))
        assertEquals(PlaybackSubject("song/1", null), playbackSubject("song/1", null, null))
        assertEquals(PlaybackSubject(null, null), playbackSubject(null, null, null))
    }
}

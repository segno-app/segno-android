package io.github.segno_app.android.ui.library

import io.github.segno_app.core.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The playlist page writes its length as everywhere else (CollectionLength); no length, no part. */
class PlaylistDurationTest {
    private fun songs(vararg seconds: Int) = seconds.mapIndexed { i, s -> Song("s$i", "Song $i", duration = s) }
    @Test fun pageUsesTheOneFormat() {
        assertEquals("1h 32m", playlistDuration(songs(3000, 2520)))
        assertEquals("2h 0m", playlistDuration(songs(3600, 3600)))
        assertEquals("45m", playlistDuration(songs(2700)))
        assertEquals("1m", playlistDuration(songs(20)))
        assertNull(playlistDuration(emptyList()))
    }

    @Test fun talkBackHearsTheSameNumberSpelledOut() {
        assertEquals("1 hour 32 minutes", playlistDurationSpoken(songs(3000, 2520)))
        assertEquals("45 minutes", playlistDurationSpoken(songs(2700)))
        assertEquals("1 minute", playlistDurationSpoken(songs(20)))
        assertNull(playlistDurationSpoken(emptyList()))
    }
}

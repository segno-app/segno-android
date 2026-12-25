package io.github.segno_app.android.ui.library

import io.github.segno_app.core.library.AlbumSectionKind
import io.github.segno_app.core.model.AlbumListType

/** Segno's Highlights under the Mac's name (`HighlightsName.title`): Home's shelf and the Albums sort, so a rename is one line. */
const val BEST_NEW_TITLE = "Best New"

/**
 * The Albums tab's sorts: those the Mac's Albums browser has (`AlbumCollectionKind`), with its labels, in its
 * pill order and with its default, [ADDED]. [type] null: [BEST_NEW], Segno's own ranking `sort=highlights`, which has
 * no list type; the index reads it by `releaseKey` (BP-LIST-02). A saved sort that does not exist reads as the default.
 * [sections]: per-sort sections.
 */
enum class AlbumSort(val label: String, val type: AlbumListType?, val sections: AlbumSectionKind) {
    ADDED("Recently Added", AlbumListType.NEWEST, AlbumSectionKind.ADDED),
    RELEASED("Recent Releases", AlbumListType.RECENT_RELEASES, AlbumSectionKind.RELEASED),
    BEST_NEW(BEST_NEW_TITLE, null, AlbumSectionKind.HIGHLIGHTS),
    PLAYED("Recently Played", AlbumListType.RECENTLY_PLAYED, AlbumSectionKind.PLAYED),
    TITLE("Title", AlbumListType.ALPHABETICAL, AlbumSectionKind.TITLE);
    companion object {
        /** A stored sort's name; one that does not exist is the default. */
        fun named(name: String?): AlbumSort = entries.firstOrNull { it.name == name } ?: DEFAULT
        val DEFAULT = ADDED
    }
}

package io.github.segno_app.android.ui.common

import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import kotlin.math.roundToInt

/*
 * A11Y-1: the app's one way to describe things to TalkBack (design/spec.md "Accessibility"). Labels name the thing, never
 * the gesture; a row or cell is one stop; artwork, initials, separators and handles are decorative; a rating is one
 * adjustable control; every page announces itself and reads its header before its content.
 */

/**
 * TalkBack says [spoken] in place of the drawn text: a line with a collection length reads "1 hour 18 minutes", not
 * "1h 18m" (CollectionLength.spoken*). The drawing is unchanged; a merging parent reads it with its other texts.
 */
internal fun Modifier.spokenText(spoken: String): Modifier = semantics { text = AnnotatedString(spoken) }

/** A row or cell label built from its parts in a fixed order (title, artist, rating, duration, state); blanks are dropped. */
internal fun itemLabel(vararg parts: String?): String = parts.filterNot { it.isNullOrBlank() }.joinToString(", ")

/**
 * Artwork, initials, separators, drag handles, badges a row already says: drawn, never read. The node merges its own
 * children (so a parent row does not absorb its text) and is hidden from TalkBack; it stays in the test semantics tree.
 */
internal fun Modifier.decorative(): Modifier = semantics(mergeDescendants = true) { hideFromAccessibility() }

/**
 * A whole container scrolled under an opaque bar leaves TalkBack: hideFromAccessibility only hides the node it is set on, so
 * the controls inside (artist link, rating, Keep offline) would stay reachable. clearAndSetSemantics drops the subtree.
 */
internal val HiddenSubtree: Modifier = Modifier.clearAndSetSemantics { hideFromAccessibility() }

/** [HiddenSubtree] while [covered]. */
internal fun Modifier.hiddenWhen(covered: Boolean): Modifier = if (covered) then(HiddenSubtree) else this

/**
 * An album cell (Home shelves, Albums grid, artist Timeline, Search): a tap opens the album ("Open album"), a long-press its
 * sheet ("Album actions"). Its title and artist are read as they are, then the rating its badge shows ("Rated 3 of 5"); the
 * badge itself is not a stop.
 */
internal fun Modifier.albumCell(rating: Int, open: () -> Unit, menu: () -> Unit): Modifier = albumCell(albumCellState(rating), open, menu)

/** [albumCell] with the cell's own [state] words (the artist Timeline adds the year its row does not show). */
internal fun Modifier.albumCell(state: String?, open: () -> Unit, menu: () -> Unit): Modifier =
    (if (state != null) semantics { stateDescription = state } else this)
        .combinedClickable(onClick = open, onClickLabel = "Open album", onLongClick = menu, onLongClickLabel = "Album actions")

/** "3 of 5 stars" or "Not rated": the one way a rating is said. */
internal fun ratingState(rating: Int): String = if (rating <= 0) "Not rated" else "$rating of 5 stars"

/**
 * A rating as one adjustable control ("Album rating, 3 of 5 stars, slider"): swipe up/down changes it by one; [enabled] is
 * read when the change runs (a save may be in flight). No usage hint in the label and no percentage (the state replaces the
 * range value). [onClick] (with [clickLabel]) is the double-tap, e.g. the album header's "Rate album" editor.
 */
internal fun Modifier.ratingSemantics(label: String, rating: Int, enabled: () -> Boolean, rate: (Int) -> Unit,
    onClick: (() -> Unit)? = null, clickLabel: String? = null): Modifier = clearAndSetSemantics {
    rating(label, rating, enabled, rate, onClick, clickLabel)
}

/**
 * [ratingSemantics] for a row whose children must stay in the test tree (the sheet's star cells): the row merges, its
 * children are [decorative].
 */
internal fun Modifier.ratingRowSemantics(label: String, rating: Int, enabled: () -> Boolean, rate: (Int) -> Unit): Modifier =
    semantics(mergeDescendants = true) { rating(label, rating, enabled, rate, null, null) }

private fun SemanticsPropertyReceiver.rating(label: String, rating: Int, enabled: () -> Boolean, rate: (Int) -> Unit,
    onClick: (() -> Unit)?, clickLabel: String?) {
    contentDescription = label
    stateDescription = ratingState(rating)
    progressBarRangeInfo = ProgressBarRangeInfo(rating.toFloat(), 0f..5f, 4)
    setProgress { value -> if (!enabled()) false else { rate(value.roundToInt().coerceIn(0, 5)); true } }
    if (onClick != null) onClick(clickLabel) { onClick(); true }
}

/**
 * A page root: TalkBack announces [title] when the page appears (a pane change) and keeps the page's nodes together.
 * The page's header goes first with [pageHeader].
 */
internal fun Modifier.pageSemantics(title: String): Modifier = semantics { paneTitle = title; isTraversalGroup = true }

/** The page header (Back, title, menu, sort, density) is read before the content it is drawn over. */
internal fun Modifier.pageHeader(): Modifier = semantics { isTraversalGroup = true; traversalIndex = -1f }

/** "3 minutes 46 seconds" for a row label (TalkBack reads "3:46" as "three colon forty-six" on some voices). */
internal fun spokenDuration(seconds: Long?): String? {
    if (seconds == null || seconds < 0) return null
    val h = seconds / 3600; val m = seconds % 3600 / 60; val s = seconds % 60
    fun unit(n: Long, one: String) = "$n $one" + if (n == 1L) "" else "s"
    return listOfNotNull(if (h > 0) unit(h, "hour") else null, if (m > 0) unit(m, "minute") else null,
        if (s > 0 || (h == 0L && m == 0L)) unit(s, "second") else null).joinToString(" ")
}

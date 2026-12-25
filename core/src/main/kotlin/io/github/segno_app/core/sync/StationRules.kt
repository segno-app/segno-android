package io.github.segno_app.core.sync

/**
 * §10.1, BP-CONN-40: a DJ's queue is edited like any other (add, insert, move, remove, New queue); only Shuffle and
 * Repeat stay off while a station feeds the queue (Mac `PlayerController.swift` `editsLocked`).
 */
object StationRules {
    /** The modes a controller can switch on (`SHUFFLE_REMAINING`, the repeat mode). */
    enum class Edit { SHUFFLE, REPEAT_ON }

    /** While a station feeds the queue ([stationFeeds]) neither Shuffle nor Repeat is switched on. */
    fun allows(edit: Edit, stationFeeds: Boolean): Boolean = !stationFeeds
}

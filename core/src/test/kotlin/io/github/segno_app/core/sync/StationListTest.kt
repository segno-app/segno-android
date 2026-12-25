package io.github.segno_app.core.sync

import io.github.segno_app.core.model.Station
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** The stations list: a failed read keeps the last list; another session forgets it. Synthetic data only. */
class StationListTest {
    private val calm = Station("calm", "Calm")

    @Test fun aFailedReadKeepsTheLastListAndAnotherSessionForgetsIt() = runBlocking {
        val list = StationList()
        list.refresh("s1") { listOf(calm) }
        assertFalse(list.refresh("s1") { throw java.io.IOException("synthetic") })
        assertEquals(listOf(calm), list.stations.value)
        assertEquals("Calm", list.name("calm"))
        assertFalse(list.refresh("s2") { throw java.io.IOException("synthetic") })
        assertNull(list.stations.value)
    }
}

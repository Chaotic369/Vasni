package com.vani.app

import com.vani.app.assistant.ScreenQuery
import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenQueryTest {
    @Test
    fun skipsClockBatteryAndUiLabels() {
        assertEquals(
            "Mumbai weather today Rain expected",
            ScreenQuery.build(listOf("12:30", "85%", "Search", "Mumbai weather today", "Rain expected")),
        )
    }

    @Test
    fun emptyWhenNothingUseful() {
        assertEquals("", ScreenQuery.build(listOf("ok", "1", "   ")))
    }

    @Test
    fun capsTheWordCount() {
        assertEquals("a1 bb cc dd ee ff gg hh", ScreenQuery.build(listOf("a1 bb cc dd ee ff gg hh ii jj")))
    }

    @Test
    fun dropsDuplicateNeighbourWords() {
        assertEquals("Kheer recipe", ScreenQuery.build(listOf("Kheer Kheer recipe")))
    }
}

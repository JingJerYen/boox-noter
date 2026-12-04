package com.jingjeryen.booxnoter.pen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PenClockTest {

    /** The sample from a Go 10.3 (logs/pen-clock.txt, 2026-12-04). */
    private val tpFirst = 1796357535960L
    private val tpLast = 1796357536494L
    private val wall = 1796357536497L
    private val uptime = 4680571L

    @Test
    fun wallClockTimestampsGiveTheFirstPointExactly() {
        assertTrue(PenClock.isWallClock(tpLast, wall))
        assertEquals(tpFirst, PenClock.strokeStartWallMs(tpFirst, tpLast, wall))
    }

    @Test
    fun aSlowDeliveryDoesNotShiftTheStart() {
        // Handled 2 s late (main thread busy): the estimate would be 2 s late, the timestamp is not.
        assertEquals(tpFirst, PenClock.strokeStartWallMs(tpFirst, tpLast, wall + 2_000))
    }

    @Test
    fun anotherClockFallsBackToTheEstimate() {
        // A firmware stamping uptime: start = now - duration.
        val first = uptime - 534
        assertFalse(PenClock.isWallClock(uptime, wall))
        assertEquals(wall - 534, PenClock.strokeStartWallMs(first, uptime, wall))
    }
}

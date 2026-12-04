package com.jingjeryen.booxnoter.core.rec

import com.jingjeryen.booxnoter.core.Ids
import com.jingjeryen.booxnoter.core.StrokeBuilder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecSalvageTest {
    private val s = StrokeBuilder(3f, 0L).apply { add(1f, 1f, 0.5f, 0); add(9f, 9f, 0.5f, 10) }.build(Ids.next())

    @Test fun crashedMidSegment_runsToTheLastEvent() {
        val sum = RecSalvage.summarize(listOf(
            RecEvent.Start(0, 1L, "nb", 1),
            RecEvent.Resume(0, 0),
            RecEvent.StrokesAdded(1_000_000, 1, listOf(TimedStroke(900_000, s))),
            RecEvent.Pause(2_000_000),
            RecEvent.Resume(5_000_000, 1),
            RecEvent.Marker(6_000_000),
            RecEvent.AudioSync(8_000_000, 1, 144_000, 48_000),
        ))
        assertEquals(listOf(RecSalvage.Segment(0, 0, 2_000_000), RecSalvage.Segment(1, 5_000_000, 8_000_000)), sum.segments)
        assertEquals(5_000_000, sum.airUs)
        assertEquals(8_000_000, sum.durationUs)
        assertEquals(1, sum.markers)
        assertEquals(1, sum.inkEdits)
        assertTrue(RecSalvage.worthKeeping(sum))
    }

    @Test fun diedAsItStarted_isDebris() {
        val sum = RecSalvage.summarize(listOf(
            RecEvent.Start(0, 1L, "nb", 1),
            RecEvent.Resume(0, 0),
            RecEvent.AudioSync(1_000_000, 0, 48_000, 48_000),
        ))
        assertEquals(1_000_000, sum.airUs)
        assertFalse(RecSalvage.worthKeeping(sum))
        assertFalse(RecSalvage.worthKeeping(RecSalvage.summarize(emptyList())))
    }

    @Test fun longTalkWithoutInk_isKept() {
        val sum = RecSalvage.summarize(listOf(RecEvent.Resume(0, 0), RecEvent.AudioSync(12_000_000, 0, 576_000, 48_000)))
        assertTrue(RecSalvage.worthKeeping(sum))
    }
}

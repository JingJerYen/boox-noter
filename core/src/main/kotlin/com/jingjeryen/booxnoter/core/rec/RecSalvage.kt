package com.jingjeryen.booxnoter.core.rec

/**
 * What a recording that never reached [RecEvent.Stop] (the app was killed or crashed) still holds,
 * read back from its event log alone: the manifest of such a recording was written only at the
 * start, so it lists no audio segments and no duration.
 */
object RecSalvage {
    data class Segment(val index: Int, val startUs: Long, val endUs: Long)

    data class Summary(
        val segments: List<Segment>,
        /** On-air time: the sum of the segments. */
        val airUs: Long,
        /** Time of the last event that made it to disk. */
        val durationUs: Long,
        val markers: Int,
        /** Strokes drawn, erased or moved. */
        val inkEdits: Int,
    )

    /** A segment still open at the end runs to the last event written (audio sync comes every second). */
    fun summarize(events: List<RecEvent>): Summary {
        val segments = ArrayList<Segment>()
        var open: RecEvent.Resume? = null
        var markers = 0
        var ink = 0
        val end = events.maxOfOrNull { it.t } ?: 0L
        for (e in events) when (e) {
            is RecEvent.Resume -> { open?.let { segments += Segment(it.segment, it.t, e.t) }; open = e }
            is RecEvent.Pause, is RecEvent.Stop -> { open?.let { segments += Segment(it.segment, it.t, e.t) }; open = null }
            is RecEvent.Marker -> markers++
            is RecEvent.StrokesAdded, is RecEvent.StrokesRemoved, is RecEvent.StrokesReplaced -> ink++
            else -> Unit
        }
        open?.let { segments += Segment(it.segment, it.t, end) }
        return Summary(segments, segments.sumOf { it.endUs - it.startUs }, end, markers, ink)
    }

    /**
     * Worth keeping: something was written, or there are at least [MIN_AIR_US] of audio. Anything
     * less is the debris of a recording that died as it started.
     */
    fun worthKeeping(s: Summary): Boolean = s.inkEdits > 0 || s.airUs >= MIN_AIR_US

    const val MIN_AIR_US = 10_000_000L
}

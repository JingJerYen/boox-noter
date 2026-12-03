package com.jingjeryen.booxnoter.core.rec

import com.jingjeryen.booxnoter.core.Stroke

/**
 * One entry of a recording's event log (`events.bin`, SPEC §4.4).
 *
 * [t] is the event's time in microseconds since the recording started, on the device's monotonic
 * clock (`SystemClock.elapsedRealtimeNanos`, the same clock the audio sync points use). Everything
 * between a [Pause] and the next [Resume] happened off-air: a renderer jumps straight to its result.
 */
sealed interface RecEvent {
    val t: Long

    /** First event. [wallMs] is the wall-clock time at t = 0. */
    data class Start(override val t: Long, val wallMs: Long, val notebookId: String, val pageId: Long) : RecEvent

    /**
     * Strokes that appeared on [pageId]: freshly drawn (animate from [TimedStroke.startUs]) or
     * restored by undo (appear at [t]).
     */
    data class StrokesAdded(override val t: Long, val pageId: Long, val strokes: List<TimedStroke>) : RecEvent

    data class StrokesRemoved(override val t: Long, val pageId: Long, val ids: List<Long>) : RecEvent

    /** Same ids, new geometry (lasso move/scale/rotate, M3). */
    data class StrokesReplaced(override val t: Long, val pageId: Long, val strokes: List<TimedStroke>) : RecEvent

    data class PageShown(override val t: Long, val pageId: Long) : RecEvent

    data class PageAdded(
        override val t: Long, val pageId: Long, val width: Float, val height: Float,
        val background: String, val afterPageId: Long,
    ) : RecEvent

    data class BackgroundChanged(override val t: Long, val pageId: Long, val background: String) : RecEvent

    data class Pause(override val t: Long) : RecEvent

    /** On-air again; audio continues in segment [segment] (`audio_%03d`). */
    data class Resume(override val t: Long, val segment: Int) : RecEvent

    /** "Something to fix here" mark made while recording, without pausing. */
    data class Marker(override val t: Long) : RecEvent

    /**
     * Audio clock sync: at [t], audio segment [segment] had produced [framePosition] frames at
     * [sampleRate]. Written about once a second, so the cloud can correct drift between the clocks.
     */
    data class AudioSync(override val t: Long, val segment: Int, val framePosition: Long, val sampleRate: Int) : RecEvent

    data class Stop(override val t: Long) : RecEvent
}

/** A stroke with the session time (µs) its first point was drawn. */
data class TimedStroke(val startUs: Long, val stroke: Stroke)

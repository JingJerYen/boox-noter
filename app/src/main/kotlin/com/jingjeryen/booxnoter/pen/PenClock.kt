package com.jingjeryen.booxnoter.pen

/**
 * When a raw-drawing stroke started, on the wall clock (epoch ms), which is what Stroke.createdAt holds.
 *
 * Onyx TouchPoint.timestamp is wall-clock milliseconds (SPEC risk 3), settled on a Go 10.3 with
 * firmware 4.1.1. In `logs/pen-clock.txt` a stroke's last point was stamped 3 ms before the editor
 * handled it, while uptime and elapsedRealtime were about 1.8 × 10¹² ms away. So the first point's
 * timestamp is the stroke's start time.
 *
 * Another firmware might use a different clock. Then the last point is nowhere near now, and this
 * falls back to the old estimate: handling time minus the stroke's duration. That estimate is late
 * by however long delivery took.
 */
object PenClock {
    /** How far the last point may lie from now and still count as the same clock. */
    const val TOLERANCE_MS = 10_000L

    fun strokeStartWallMs(firstTs: Long, lastTs: Long, nowWallMs: Long): Long =
        if (isWallClock(lastTs, nowWallMs)) firstTs else nowWallMs - (lastTs - firstTs)

    fun isWallClock(lastTs: Long, nowWallMs: Long): Boolean = kotlin.math.abs(nowWallMs - lastTs) <= TOLERANCE_MS
}

package com.jingjeryen.booxnoter.core.rec

import com.jingjeryen.booxnoter.core.Stroke

/**
 * Rebuilds what the notebook looked like at any moment of a recording: the device preview and
 * the cloud renderer use the same rules (tools/booxnoter_rec.py mirrors them).
 *
 * Rules:
 * - A freshly drawn stroke grows point by point from its [TimedStroke.startUs], using its own
 *   per-point times, so the video shows the hand writing.
 * - A stroke added again later (undo restoring it) or moved appears whole at the event's time.
 * - Removals, page switches and backgrounds apply at the event's time.
 * - Air time is session time with the paused intervals cut out (what the video plays).
 *
 * @param initial page contents when recording started (from snapshot.sqlite), in drawing order.
 */
class Replay(
    val events: List<RecEvent>,
    initial: Map<Long, List<Stroke>>,
    initialBackgrounds: Map<Long, String> = emptyMap(),
) {
    private val initialPages: Map<Long, List<Stroke>> = initial

    /** On-air intervals of session time, in order: [start, end). */
    val segments: List<LongRange> = buildSegments()

    /** Total on-air duration (µs): the video length. */
    val airDurationUs: Long get() = segments.sumOf { it.last - it.first }

    /** Session time of every Marker, and the same instants in air time. */
    val markers: List<Long> get() = events.filterIsInstance<RecEvent.Marker>().map { it.t }

    /** First-time strokes: when each started being drawn and when its pen-up event arrived. */
    private val drawn: List<Drawn>
    private val backgrounds0 = initialBackgrounds

    private class Drawn(val pageId: Long, val stroke: Stroke, val startUs: Long, val committedAt: Long)

    init {
        val seen = HashSet<Long>()
        initialPages.values.forEach { list -> list.forEach { seen += it.id } }
        val d = ArrayList<Drawn>()
        for (e in events) if (e is RecEvent.StrokesAdded) {
            for (ts in e.strokes) if (seen.add(ts.stroke.id)) d += Drawn(e.pageId, ts.stroke, ts.startUs, e.t)
        }
        drawn = d
    }

    private fun buildSegments(): List<LongRange> {
        val out = ArrayList<LongRange>()
        var onAirSince: Long? = events.firstOrNull { it is RecEvent.Start }?.t ?: 0L
        var end = events.lastOrNull()?.t ?: 0L
        for (e in events) when (e) {
            is RecEvent.Pause -> { onAirSince?.let { if (e.t > it) out += it..e.t }; onAirSince = null }
            is RecEvent.Resume -> if (onAirSince == null) onAirSince = e.t
            is RecEvent.Stop -> { end = e.t; onAirSince?.let { if (e.t > it) out += it..e.t }; onAirSince = null }
            else -> Unit
        }
        onAirSince?.let { if (end > it) out += it..end }
        return out
    }

    /** Session time shown at video time [airUs]. Past the end: the end. */
    fun sessionTimeAt(airUs: Long): Long {
        var left = airUs
        for (s in segments) {
            val len = s.last - s.first
            if (left < len) return s.first + left
            left -= len
        }
        return segments.lastOrNull()?.last ?: 0L
    }

    /** Video time of session time [t] (paused time maps to the moment the pause began). */
    fun airTimeAt(t: Long): Long {
        var air = 0L
        for (s in segments) {
            if (t < s.first) return air
            if (t < s.last) return air + (t - s.first)
            air += s.last - s.first
        }
        return air
    }

    /** What is on screen at session time [t]. */
    data class Frame(
        val pageId: Long,
        val background: String?,
        /** Whole strokes on the shown page, in drawing order. */
        val strokes: List<Stroke>,
        /** Strokes on the shown page still being drawn at [t], cut to the points drawn so far. */
        val partial: List<Stroke>,
    )

    fun frameAt(t: Long): Frame {
        val pages = HashMap<Long, LinkedHashMap<Long, Stroke>>()
        for ((id, list) in initialPages) pages[id] = LinkedHashMap<Long, Stroke>().apply { list.forEach { put(it.id, it) } }
        val bgs = HashMap(backgrounds0)
        var shown = (events.firstOrNull() as? RecEvent.Start)?.pageId ?: initialPages.keys.firstOrNull() ?: 0L
        for (e in events) {
            if (e.t > t) break
            when (e) {
                is RecEvent.StrokesAdded -> {
                    val m = pages.getOrPut(e.pageId) { LinkedHashMap() }
                    e.strokes.forEach { m[it.stroke.id] = it.stroke }
                }
                is RecEvent.StrokesRemoved -> pages[e.pageId]?.let { m -> e.ids.forEach { m.remove(it) } }
                is RecEvent.StrokesReplaced -> pages[e.pageId]?.let { m -> e.strokes.forEach { if (m.containsKey(it.stroke.id)) m[it.stroke.id] = it.stroke } }
                is RecEvent.PageShown -> shown = e.pageId
                is RecEvent.PageAdded -> { pages.getOrPut(e.pageId) { LinkedHashMap() }; bgs[e.pageId] = e.background }
                is RecEvent.BackgroundChanged -> bgs[e.pageId] = e.background
                else -> Unit
            }
        }
        val partial = drawn.filter { it.pageId == shown && it.startUs <= t && t < it.committedAt }
            .mapNotNull { cut(it.stroke, ((t - it.startUs) / 1000).toInt()) }
        return Frame(shown, bgs[shown], pages[shown]?.values?.toList().orEmpty(), partial)
    }

    /** The stroke's points drawn within [elapsedMs] of its start; null when none yet. */
    private fun cut(s: Stroke, elapsedMs: Int): Stroke? {
        var n = 0
        while (n < s.size && s.ts[n] <= elapsedMs) n++
        if (n == 0) return null
        if (n == s.size) return s
        return Stroke(s.id, s.createdAt, s.width, s.xs.copyOf(n), s.ys.copyOf(n), s.ps.copyOf(n), s.ts.copyOf(n))
    }
}

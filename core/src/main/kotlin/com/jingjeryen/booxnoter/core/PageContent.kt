package com.jingjeryen.booxnoter.core

/**
 * The strokes of one page, in drawing order.
 *
 * Spatial queries are a linear scan with a bounding-box reject. A dense handwritten page
 * holds a few thousand strokes, and the scan costs well under a millisecond, so a spatial
 * index is not worth its complexity yet.
 */
class PageContent(val width: Float, val height: Float) {
    private val strokes = LinkedHashMap<Long, Stroke>()

    val all: Collection<Stroke> get() = strokes.values
    val count get() = strokes.size

    operator fun get(id: Long) = strokes[id]
    operator fun contains(id: Long) = strokes.containsKey(id)

    fun add(s: Stroke) { strokes[s.id] = s }
    fun addAll(list: Collection<Stroke>) = list.forEach(::add)
    fun remove(id: Long): Stroke? = strokes.remove(id)

    /** Replaces strokes in place, keeping each one's position in the drawing order. */
    fun replace(list: Collection<Stroke>) {
        for (s in list) if (strokes.containsKey(s.id)) strokes[s.id] = s
    }

    fun intersecting(box: Box): List<Stroke> = strokes.values.filter { it.bounds.intersects(box) }

    fun clear() = strokes.clear()
}

/** Generates stroke ids that are unique within a notebook without coordination. */
object Ids {
    private val rnd = java.security.SecureRandom()
    fun next(): Long {
        var v: Long
        do { v = rnd.nextLong() and Long.MAX_VALUE } while (v == 0L)
        return v
    }
}

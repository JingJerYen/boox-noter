package com.jingjeryen.booxnoter.core

import kotlin.math.max
import kotlin.math.pow

/**
 * One pencil stroke, in page coordinates.
 *
 * Points are stored as parallel primitive arrays (no per-point objects: a page can hold
 * hundreds of thousands of points). [ts] holds each point's time in milliseconds since
 * [createdAt] (epoch ms), so every stroke can be replayed in time.
 *
 * Immutable: editing operations create new instances (keeping [id] for transforms).
 */
class Stroke(
    val id: Long,
    val createdAt: Long,
    /** Nominal pencil width at full pressure, in page units. */
    val width: Float,
    val xs: FloatArray,
    val ys: FloatArray,
    /** Pressure, normalised to 0..1. */
    val ps: FloatArray,
    val ts: IntArray,
) {
    init {
        require(xs.size == ys.size && xs.size == ps.size && xs.size == ts.size) { "point arrays differ in length" }
        require(xs.isNotEmpty()) { "empty stroke" }
    }

    val size get() = xs.size

    /** Bounds of the drawn ink (centre line inflated by the maximum half width). */
    val bounds: Box by lazy { Box.of(xs, ys).inflate(PressureModel.maxHalfWidth(width)) }

    val durationMs: Int get() = ts[ts.size - 1]

    fun transformed(m: Affine): Stroke {
        val nx = FloatArray(size); val ny = FloatArray(size)
        for (i in 0 until size) {
            nx[i] = m.mapX(xs[i], ys[i]); ny[i] = m.mapY(xs[i], ys[i])
        }
        return Stroke(id, createdAt, width * m.scale, nx, ny, ps.copyOf(), ts.copyOf())
    }

    fun withId(newId: Long) = Stroke(newId, createdAt, width, xs, ys, ps, ts)

    override fun equals(other: Any?): Boolean =
        other is Stroke && id == other.id && createdAt == other.createdAt && width == other.width &&
            xs.contentEquals(other.xs) && ys.contentEquals(other.ys) && ps.contentEquals(other.ps) &&
            ts.contentEquals(other.ts)

    override fun hashCode() = id.hashCode()

    override fun toString() = "Stroke(id=$id, n=$size, bounds=$bounds)"
}

/** Growable buffer used while a stroke is being drawn. */
class StrokeBuilder(val width: Float, val createdAt: Long, capacity: Int = 256) {
    private var xs = FloatArray(capacity)
    private var ys = FloatArray(capacity)
    private var ps = FloatArray(capacity)
    private var ts = IntArray(capacity)
    var size = 0
        private set

    fun add(x: Float, y: Float, pressure: Float, tMs: Int) {
        if (size == xs.size) {
            val c = xs.size * 2
            xs = xs.copyOf(c); ys = ys.copyOf(c); ps = ps.copyOf(c); ts = ts.copyOf(c)
        }
        xs[size] = x; ys[size] = y; ps[size] = pressure.coerceIn(0f, 1f); ts[size] = max(0, tMs)
        size++
    }

    fun x(i: Int) = xs[i]
    fun y(i: Int) = ys[i]
    fun p(i: Int) = ps[i]

    fun xsView() = xs
    fun ysView() = ys

    fun build(id: Long): Stroke =
        Stroke(id, createdAt, width, xs.copyOf(size), ys.copyOf(size), ps.copyOf(size), ts.copyOf(size))
}

/**
 * Pressure → ink width. One curve for the whole app (live ink, page render, PDF, video)
 * so every renderer draws the same shape.
 */
object PressureModel {
    private const val MIN_FRACTION = 0.35f

    fun halfWidth(width: Float, pressure: Float): Float {
        val p = pressure.coerceIn(0f, 1f)
        return width * 0.5f * (MIN_FRACTION + (1f - MIN_FRACTION) * p.pow(0.8f))
    }

    fun maxHalfWidth(width: Float) = width * 0.5f
}

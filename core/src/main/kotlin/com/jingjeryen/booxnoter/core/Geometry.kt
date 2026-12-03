package com.jingjeryen.booxnoter.core

import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Axis-aligned rectangle in page coordinates. Immutable. */
data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width get() = right - left
    val height get() = bottom - top
    val isEmpty get() = right < left || bottom < top

    fun intersects(o: Box): Boolean =
        !isEmpty && !o.isEmpty && left <= o.right && o.left <= right && top <= o.bottom && o.top <= bottom

    fun contains(x: Float, y: Float) = x in left..right && y in top..bottom

    fun union(o: Box): Box = when {
        isEmpty -> o
        o.isEmpty -> this
        else -> Box(min(left, o.left), min(top, o.top), max(right, o.right), max(bottom, o.bottom))
    }

    fun inflate(d: Float) = if (isEmpty) this else Box(left - d, top - d, right + d, bottom + d)

    companion object {
        val EMPTY = Box(0f, 0f, -1f, -1f)

        fun of(xs: FloatArray, ys: FloatArray, n: Int = xs.size): Box {
            if (n == 0) return EMPTY
            var l = xs[0]; var t = ys[0]; var r = xs[0]; var b = ys[0]
            for (i in 1 until n) {
                val x = xs[i]; val y = ys[i]
                if (x < l) l = x
                if (x > r) r = x
                if (y < t) t = y
                if (y > b) b = y
            }
            return Box(l, t, r, b)
        }
    }
}

/** 2D affine transform: x' = a*x + c*y + tx ; y' = b*x + d*y + ty (same layout as android.graphics.Matrix). */
data class Affine(
    val a: Float = 1f, val b: Float = 0f,
    val c: Float = 0f, val d: Float = 1f,
    val tx: Float = 0f, val ty: Float = 0f,
) {
    fun mapX(x: Float, y: Float) = a * x + c * y + tx
    fun mapY(x: Float, y: Float) = b * x + d * y + ty

    /** Returns the transform that applies [this] first, then [next]. */
    fun then(next: Affine) = Affine(
        a = next.a * a + next.c * b,
        b = next.b * a + next.d * b,
        c = next.a * c + next.c * d,
        d = next.b * c + next.d * d,
        tx = next.a * tx + next.c * ty + next.tx,
        ty = next.b * tx + next.d * ty + next.ty,
    )

    /** Uniform scale factor (geometric mean of the axes); used to scale stroke widths. */
    val scale: Float get() = kotlin.math.sqrt(kotlin.math.abs(a * d - b * c))

    companion object {
        val IDENTITY = Affine()
        fun translate(dx: Float, dy: Float) = Affine(tx = dx, ty = dy)
        fun scale(s: Float, cx: Float, cy: Float) = Affine(a = s, d = s, tx = cx - s * cx, ty = cy - s * cy)
        fun rotate(rad: Float, cx: Float, cy: Float): Affine {
            val co = cos(rad); val si = sin(rad)
            return Affine(a = co, b = si, c = -si, d = co, tx = cx - co * cx + si * cy, ty = cy - si * cx - co * cy)
        }
    }
}

object Geo {
    /** Squared distance from point (px,py) to segment (ax,ay)-(bx,by). */
    fun distSqPointSegment(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
        val dx = bx - ax; val dy = by - ay
        val len2 = dx * dx + dy * dy
        var t = if (len2 == 0f) 0f else ((px - ax) * dx + (py - ay) * dy) / len2
        t = t.coerceIn(0f, 1f)
        val qx = ax + t * dx - px; val qy = ay + t * dy - py
        return qx * qx + qy * qy
    }

    /** Squared minimum distance between two segments. */
    fun distSqSegmentSegment(
        ax: Float, ay: Float, bx: Float, by: Float,
        cx: Float, cy: Float, dx: Float, dy: Float,
    ): Float {
        if (segmentsIntersect(ax, ay, bx, by, cx, cy, dx, dy)) return 0f
        return min(
            min(distSqPointSegment(ax, ay, cx, cy, dx, dy), distSqPointSegment(bx, by, cx, cy, dx, dy)),
            min(distSqPointSegment(cx, cy, ax, ay, bx, by), distSqPointSegment(dx, dy, ax, ay, bx, by)),
        )
    }

    private fun cross(ox: Float, oy: Float, ax: Float, ay: Float, bx: Float, by: Float) =
        (ax - ox) * (by - oy) - (ay - oy) * (bx - ox)

    fun segmentsIntersect(
        ax: Float, ay: Float, bx: Float, by: Float,
        cx: Float, cy: Float, dx: Float, dy: Float,
    ): Boolean {
        val d1 = cross(cx, cy, dx, dy, ax, ay)
        val d2 = cross(cx, cy, dx, dy, bx, by)
        val d3 = cross(ax, ay, bx, by, cx, cy)
        val d4 = cross(ax, ay, bx, by, dx, dy)
        return ((d1 > 0 && d2 < 0) || (d1 < 0 && d2 > 0)) && ((d3 > 0 && d4 < 0) || (d3 < 0 && d4 > 0))
    }

    /** Even-odd point-in-polygon test; polygon given as parallel coordinate arrays. */
    fun pointInPolygon(x: Float, y: Float, px: FloatArray, py: FloatArray, n: Int = px.size): Boolean {
        var inside = false
        var j = n - 1
        for (i in 0 until n) {
            val yi = py[i]; val yj = py[j]
            if ((yi > y) != (yj > y)) {
                val xCross = (px[j] - px[i]) * (y - yi) / (yj - yi) + px[i]
                if (x < xCross) inside = !inside
            }
            j = i
        }
        return inside
    }

    fun polylineLength(xs: FloatArray, ys: FloatArray, n: Int = xs.size): Float {
        var len = 0f
        for (i in 1 until n) len += hypot(xs[i] - xs[i - 1], ys[i] - ys[i - 1])
        return len
    }

    /**
     * Convex hull (Andrew's monotone chain). Returns hull vertices in counter-clockwise order
     * (in a y-up frame) as two parallel arrays.
     */
    fun convexHull(xs: FloatArray, ys: FloatArray, n: Int = xs.size): Pair<FloatArray, FloatArray> {
        if (n < 3) return xs.copyOf(n) to ys.copyOf(n)
        val idx = (0 until n).sortedWith(compareBy<Int>({ xs[it] }, { ys[it] }))
        val hull = IntArray(2 * n)
        var k = 0
        for (i in idx) {
            while (k >= 2 && cross(xs[hull[k - 2]], ys[hull[k - 2]], xs[hull[k - 1]], ys[hull[k - 1]], xs[i], ys[i]) <= 0) k--
            hull[k++] = i
        }
        val lower = k + 1
        for (ii in idx.size - 2 downTo 0) {
            val i = idx[ii]
            while (k >= lower && cross(xs[hull[k - 2]], ys[hull[k - 2]], xs[hull[k - 1]], ys[hull[k - 1]], xs[i], ys[i]) <= 0) k--
            hull[k++] = i
        }
        val m = k - 1
        return FloatArray(m) { xs[hull[it]] } to FloatArray(m) { ys[hull[it]] }
    }
}

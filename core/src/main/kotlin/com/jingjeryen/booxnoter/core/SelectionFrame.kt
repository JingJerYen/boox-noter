package com.jingjeryen.booxnoter.core

import kotlin.math.atan2
import kotlin.math.hypot

/**
 * The frame around a lasso selection (SPEC §3.4), in page coordinates: four corners (top-left,
 * top-right, bottom-right, bottom-left as first drawn), which stay a rotated rectangle under the
 * move, scale and rotate transforms. Handles and hit tests are derived from it; drawing is the
 * app's job.
 */
class SelectionFrame private constructor(private val xs: FloatArray, private val ys: FloatArray) {

    fun x(i: Int) = xs[i]
    fun y(i: Int) = ys[i]

    val centerX get() = (xs[0] + xs[1] + xs[2] + xs[3]) / 4f
    val centerY get() = (ys[0] + ys[1] + ys[2] + ys[3]) / 4f

    /** Axis-aligned box around the four corners. */
    val bounds: Box get() = Box.of(xs, ys)

    fun mapped(m: Affine) = SelectionFrame(
        FloatArray(4) { m.mapX(xs[it], ys[it]) },
        FloatArray(4) { m.mapY(xs[it], ys[it]) },
    )

    fun contains(x: Float, y: Float) = Geo.pointInPolygon(x, y, xs, ys)

    /** Index of the corner within [tolerance] of (x, y), or -1. */
    fun cornerAt(x: Float, y: Float, tolerance: Float): Int {
        var best = -1
        var bestD = tolerance
        for (i in 0 until 4) {
            val d = hypot(xs[i] - x, ys[i] - y)
            if (d <= bestD) { best = i; bestD = d }
        }
        return best
    }

    /** The rotate handle: [distance] beyond the middle of the top edge, away from the centre. */
    fun rotateHandle(distance: Float): Pair<Float, Float> {
        val mx = (xs[0] + xs[1]) / 2f; val my = (ys[0] + ys[1]) / 2f
        var nx = mx - centerX; var ny = my - centerY
        val len = hypot(nx, ny)
        if (len < 1e-3f) { nx = 0f; ny = -1f } else { nx /= len; ny /= len }
        return (mx + nx * distance) to (my + ny * distance)
    }

    companion object {
        /** Padding between the selected ink and the frame. */
        const val PAD = 12f

        fun around(strokes: Collection<Stroke>): SelectionFrame {
            val b = strokes.fold(Box.EMPTY) { acc, s -> acc.union(s.bounds) }.inflate(PAD)
            return SelectionFrame(floatArrayOf(b.left, b.right, b.right, b.left), floatArrayOf(b.top, b.top, b.bottom, b.bottom))
        }
    }
}

/** The transforms a selection drag produces: from where the finger or pen went down to where it is now. */
object SelectionDrag {
    const val MIN_SCALE = 0.1f
    const val MAX_SCALE = 10f

    fun move(x0: Float, y0: Float, x1: Float, y1: Float) = Affine.translate(x1 - x0, y1 - y0)

    /** Uniform scale about (cx, cy): the distance from the centre to the dragged point, now over then. */
    fun scale(cx: Float, cy: Float, x0: Float, y0: Float, x1: Float, y1: Float): Affine {
        val d0 = hypot(x0 - cx, y0 - cy)
        if (d0 < 1f) return Affine.IDENTITY
        val s = (hypot(x1 - cx, y1 - cy) / d0).coerceIn(MIN_SCALE, MAX_SCALE)
        return Affine.scale(s, cx, cy)
    }

    /** Rotation about (cx, cy) by the angle the dragged point turned through. */
    fun rotate(cx: Float, cy: Float, x0: Float, y0: Float, x1: Float, y1: Float): Affine {
        val a = atan2(y1 - cy, x1 - cx) - atan2(y0 - cy, x0 - cx)
        return Affine.rotate(a, cx, cy)
    }
}

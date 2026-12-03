package com.jingjeryen.booxnoter.core

import kotlin.math.hypot

/**
 * Turns a stroke into the shape every renderer draws: a chain of discs (one per kept point,
 * radius from [PressureModel]) joined by quads tangent to neighbouring discs.
 *
 * Drawing each disc and each quad as a separate same-orientation sub-path and filling with
 * the non-zero rule gives the exact union of the pieces: no gaps or holes at sharp turns,
 * which a single offset outline gets wrong on scribbles and cusps.
 */
object InkGeometry {
    /** Points closer than this (page units) to the last kept point are skipped. */
    const val MIN_STEP = 0.75f

    /**
     * Writes kept points as (x, y, radius) triples into a new array.
     * The last point is always kept so the stroke ends where the pen lifted.
     */
    fun discs(s: Stroke, minStep: Float = MIN_STEP): FloatArray {
        val out = FloatArray(s.size * 3)
        var k = 0
        var lx = 0f; var ly = 0f
        for (i in 0 until s.size) {
            val x = s.xs[i]; val y = s.ys[i]
            val last = i == s.size - 1
            if (k == 0 || last || hypot(x - lx, y - ly) >= minStep) {
                if (last && k > 0 && x == lx && y == ly) break
                out[k++] = x; out[k++] = y; out[k++] = PressureModel.halfWidth(s.width, s.ps[i])
                lx = x; ly = y
            }
        }
        return out.copyOf(k)
    }

    /**
     * Quad joining disc (x0,y0,r0) to disc (x1,y1,r1), as 8 floats (4 corners, consistent
     * orientation), or null when the discs coincide. Uses the perpendicular to the segment;
     * exact enough because neighbouring radii differ by a tiny amount.
     */
    fun joinQuad(x0: Float, y0: Float, r0: Float, x1: Float, y1: Float, r1: Float, out: FloatArray): Boolean {
        val dx = x1 - x0; val dy = y1 - y0
        val len = hypot(dx, dy)
        if (len < 1e-3f) return false
        val nx = -dy / len; val ny = dx / len
        out[0] = x0 + nx * r0; out[1] = y0 + ny * r0
        out[2] = x1 + nx * r1; out[3] = y1 + ny * r1
        out[4] = x1 - nx * r1; out[5] = y1 - ny * r1
        out[6] = x0 - nx * r0; out[7] = y0 - ny * r0
        return true
    }
}

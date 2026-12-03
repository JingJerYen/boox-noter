package com.jingjeryen.booxnoter.core

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * Scribble-to-erase: a dense back-and-forth stroke drawn over existing ink erases that ink.
 *
 * Inspired by Notable's scribble-to-erase (ethran/notable, GPLv3), with stricter rules
 * against accidental erasing (see SPEC.md §3.3):
 *
 *  1. Enough points, and a short pause since the previous stroke (fast handwriting is not a scribble).
 *  2. At least [Config.minReversals] direction reversals along either principal axis of the
 *     stroke, counted with hysteresis so jitter and small letter loops do not count.
 *  3. Dense: ink length ≥ [Config.lengthFactor] × (width + height) of the scribble.
 *  4. There must be ink underneath: only strokes with at least [Config.coverFraction] of their
 *     points inside the scribble's (slightly inflated) convex hull are erased. A scribble over
 *     blank paper is kept as ink.
 */
class ScribbleDetector(val config: Config = Config()) {

    data class Config(
        val minPoints: Int = 15,
        val minReversals: Int = 4,
        val lengthFactor: Float = 2.5f, // cursive handwriting measures ~2.0-2.3, scribbles ≥ 2.8 (tune on device)
        val graceMs: Long = 150,
        val coverFraction: Float = 0.5f,
        /** Inflates the hull so ink just under the scribble's edge still counts, in page units. */
        val hullPadding: Float = 6f,
        /** A reversal needs travel back of this fraction of the extent along that axis. */
        val reversalHysteresis: Float = 0.25f,
        /** ...and at least this many page units, so jitter never counts. */
        val minReversalTravel: Float = 6f,
    )

    /**
     * Returns the strokes to erase, or null when [candidate] is ordinary ink.
     * [msSincePreviousStroke] is the pause between the previous stroke's end and this one's start.
     */
    fun detect(candidate: Stroke, page: PageContent, msSincePreviousStroke: Long): List<Stroke>? {
        val c = config
        if (candidate.size < c.minPoints) return null
        if (msSincePreviousStroke < c.graceMs) return null

        val box = Box.of(candidate.xs, candidate.ys)
        if (box.width + box.height <= 0f) return null
        val length = Geo.polylineLength(candidate.xs, candidate.ys)
        if (length < c.lengthFactor * (box.width + box.height)) return null
        if (reversals(candidate.xs, candidate.ys) < c.minReversals) return null

        val (hx, hy) = Geo.convexHull(candidate.xs, candidate.ys)
        if (hx.size < 3) return null
        val pad2 = c.hullPadding * c.hullPadding
        val near = page.intersecting(box.inflate(c.hullPadding))
        val covered = near.filter { s ->
            if (s.id == candidate.id) return@filter false
            var inside = 0
            for (i in 0 until s.size) {
                if (insideOrNear(s.xs[i], s.ys[i], hx, hy, pad2)) inside++
            }
            inside >= c.coverFraction * s.size
        }
        return covered.ifEmpty { null }
    }

    /** Maximum reversal count along the two principal axes of the point cloud. */
    fun reversals(xs: FloatArray, ys: FloatArray): Int {
        val n = xs.size
        var mx = 0.0; var my = 0.0
        for (i in 0 until n) { mx += xs[i]; my += ys[i] }
        mx /= n; my /= n
        var cxx = 0.0; var cyy = 0.0; var cxy = 0.0
        for (i in 0 until n) {
            val dx = xs[i] - mx; val dy = ys[i] - my
            cxx += dx * dx; cyy += dy * dy; cxy += dx * dy
        }
        val theta = 0.5 * atan2(2 * cxy, cxx - cyy)
        val a = countAlong(xs, ys, cos(theta).toFloat(), sin(theta).toFloat())
        val b = countAlong(xs, ys, -sin(theta).toFloat(), cos(theta).toFloat())
        return max(a, b)
    }

    private fun countAlong(xs: FloatArray, ys: FloatArray, ux: Float, uy: Float): Int {
        val n = xs.size
        val u = FloatArray(n) { xs[it] * ux + ys[it] * uy }
        var lo = u[0]; var hi = u[0]
        for (v in u) { if (v < lo) lo = v; if (v > hi) hi = v }
        val h = max(config.reversalHysteresis * (hi - lo), config.minReversalTravel)
        var dir = 0
        var ext = u[0]
        var count = 0
        for (i in 1 until n) {
            val v = u[i]
            when (dir) {
                0 -> if (v - u[0] > h) { dir = 1; ext = v } else if (u[0] - v > h) { dir = -1; ext = v }
                1 -> if (v > ext) ext = v else if (ext - v > h) { count++; dir = -1; ext = v }
                else -> if (v < ext) ext = v else if (v - ext > h) { count++; dir = 1; ext = v }
            }
        }
        return count
    }

    private fun insideOrNear(x: Float, y: Float, hx: FloatArray, hy: FloatArray, pad2: Float): Boolean {
        if (Geo.pointInPolygon(x, y, hx, hy)) return true
        val m = hx.size
        for (i in 0 until m) {
            val j = (i + 1) % m
            if (Geo.distSqPointSegment(x, y, hx[i], hy[i], hx[j], hy[j]) <= pad2) return true
        }
        return false
    }
}

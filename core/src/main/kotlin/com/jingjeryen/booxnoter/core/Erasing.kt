package com.jingjeryen.booxnoter.core

/** Stroke eraser: whole strokes touched by the eraser path are removed. */
object StrokeEraser {
    /**
     * Strokes touched by the eraser segment (x0,y0)-(x1,y1) with the given radius.
     * Call once per incoming eraser point pair while the eraser moves.
     */
    fun hit(page: PageContent, x0: Float, y0: Float, x1: Float, y1: Float, radius: Float): List<Stroke> {
        val seg = Box(minOf(x0, x1), minOf(y0, y1), maxOf(x0, x1), maxOf(y0, y1)).inflate(radius)
        val result = ArrayList<Stroke>()
        for (s in page.intersecting(seg)) {
            val r = radius + PressureModel.maxHalfWidth(s.width)
            val r2 = r * r
            if (touches(s, x0, y0, x1, y1, r2)) result += s
        }
        return result
    }

    private fun touches(s: Stroke, x0: Float, y0: Float, x1: Float, y1: Float, r2: Float): Boolean {
        if (s.size == 1) return Geo.distSqPointSegment(s.xs[0], s.ys[0], x0, y0, x1, y1) <= r2
        for (i in 1 until s.size) {
            if (Geo.distSqSegmentSegment(s.xs[i - 1], s.ys[i - 1], s.xs[i], s.ys[i], x0, y0, x1, y1) <= r2) return true
        }
        return false
    }
}

/**
 * Partial eraser (SPEC §0, M3): removes only the parts of strokes under the eraser path. A stroke
 * cut in the middle becomes two pieces.
 *
 * Pieces get new ids and are created at the erase ([nowMs]), keeping their per-point times. Replay
 * treats a new id as freshly drawn from its start, so a piece "created" at the erase appears whole
 * at that moment instead of being drawn again.
 */
object PartialEraser {
    /** Pieces shorter than this many points are dropped (dust left at the eraser's edge). */
    const val MIN_POINTS = 2

    /** The edit for erasing along the path, or null when the path touches no stroke. */
    fun erase(
        page: PageContent, px: FloatArray, py: FloatArray, n: Int = px.size, radius: Float,
        nowMs: Long, newId: () -> Long = Ids::next,
    ): PageEdit.Swap? {
        if (n == 0) return null
        val pathBox = Box.of(px, py, n).inflate(radius)
        val removed = ArrayList<Stroke>()
        val added = ArrayList<Stroke>()
        for (s in page.intersecting(pathBox)) {
            val r = radius + PressureModel.maxHalfWidth(s.width)
            val near = pathBox.inflate(PressureModel.maxHalfWidth(s.width))
            val cut = BooleanArray(s.size)
            var any = false
            for (i in 0 until s.size) {
                if (near.contains(s.xs[i], s.ys[i]) && nearPath(s.xs[i], s.ys[i], px, py, n, r * r)) { cut[i] = true; any = true }
            }
            if (!any) continue
            removed += s
            var i = 0
            while (i < s.size) {
                if (cut[i]) { i++; continue }
                var j = i
                while (j < s.size && !cut[j]) j++
                if (j - i >= MIN_POINTS) added += piece(s, i, j, nowMs, newId())
                i = j
            }
        }
        return if (removed.isEmpty()) null else PageEdit.Swap(removed, added)
    }

    private fun nearPath(x: Float, y: Float, px: FloatArray, py: FloatArray, n: Int, r2: Float): Boolean {
        if (n == 1) return Geo.distSqPointSegment(x, y, px[0], py[0], px[0], py[0]) <= r2
        for (k in 1 until n) if (Geo.distSqPointSegment(x, y, px[k - 1], py[k - 1], px[k], py[k]) <= r2) return true
        return false
    }

    private fun piece(s: Stroke, from: Int, to: Int, nowMs: Long, id: Long): Stroke {
        val t0 = s.ts[from]
        return Stroke(
            id, nowMs, s.width,
            s.xs.copyOfRange(from, to), s.ys.copyOfRange(from, to), s.ps.copyOfRange(from, to),
            IntArray(to - from) { s.ts[from + it] - t0 },
        )
    }
}

/** Copies of strokes for pasting (copy/cut, then paste on this or another page). */
object StrokeCopies {
    /**
     * New ids, moved by ([dx], [dy]), created at the paste ([nowMs]) so a recording shows the pasted
     * ink appearing whole at the paste rather than being drawn (see [PartialEraser]).
     */
    fun forPaste(list: List<Stroke>, nowMs: Long, dx: Float = 0f, dy: Float = 0f, newId: () -> Long = Ids::next): List<Stroke> =
        list.map { s ->
            val m = if (dx == 0f && dy == 0f) s else s.transformed(Affine.translate(dx, dy))
            Stroke(newId(), nowMs, m.width, m.xs, m.ys, m.ps, m.ts)
        }
}

/** Lasso selection: a closed loop drawn with the lasso tool selects the strokes inside it. */
object Lasso {
    /** Fraction of a stroke's points that must lie inside the loop for it to be selected. */
    const val INSIDE_FRACTION = 0.6f

    fun select(page: PageContent, loopX: FloatArray, loopY: FloatArray, n: Int = loopX.size): List<Stroke> {
        if (n < 3) return emptyList()
        val loopBox = Box.of(loopX, loopY, n)
        return page.intersecting(loopBox).filter { s ->
            var inside = 0
            for (i in 0 until s.size) if (Geo.pointInPolygon(s.xs[i], s.ys[i], loopX, loopY, n)) inside++
            inside >= INSIDE_FRACTION * s.size
        }
    }
}

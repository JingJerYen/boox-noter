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

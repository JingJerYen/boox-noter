package com.jingjeryen.booxnoter.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Synthetic strokes for tests. Points are sampled every [step] page units along the path. */
object TestStrokes {
    fun polyline(vararg pts: Float, step: Float = 3f, width: Float = 3f, id: Long = Ids.next()): Stroke {
        val b = StrokeBuilder(width, createdAt = 1_000L)
        var t = 0
        for (k in 0 until pts.size / 2 - 1) {
            val x0 = pts[2 * k]; val y0 = pts[2 * k + 1]; val x1 = pts[2 * k + 2]; val y1 = pts[2 * k + 3]
            val len = kotlin.math.hypot(x1 - x0, y1 - y0)
            val n = maxOf(1, (len / step).toInt())
            for (i in 0 until n) {
                val f = i.toFloat() / n
                b.add(x0 + (x1 - x0) * f, y0 + (y1 - y0) * f, 0.6f, t); t += 8
            }
        }
        b.add(pts[pts.size - 2], pts[pts.size - 1], 0.6f, t)
        return b.build(id)
    }

    fun line(x0: Float, y0: Float, x1: Float, y1: Float) = polyline(x0, y0, x1, y1)

    /** Back-and-forth zigzag covering [x0,x1]×[y0,y1], sweeping vertically while moving right. */
    fun zigzag(x0: Float, y0: Float, x1: Float, y1: Float, passes: Int): Stroke {
        val pts = ArrayList<Float>()
        for (i in 0..passes) {
            val x = x0 + (x1 - x0) * i / passes
            pts += x; pts += if (i % 2 == 0) y0 else y1
        }
        return polyline(*pts.toFloatArray())
    }

    /** Cursive-like loops ("eeee"): progresses right with small loops. */
    fun cursive(x0: Float, y: Float, letters: Int, size: Float): Stroke {
        val pts = ArrayList<Float>()
        val steps = letters * 24
        for (i in 0..steps) {
            val a = 2 * PI * i / 24
            pts += (x0 + i * size / 24f + size * 0.4f * cos(a).toFloat())
            pts += (y - size * 0.4f * sin(a).toFloat())
        }
        return polyline(*pts.toFloatArray(), step = 1.5f)
    }

    fun page(vararg strokes: Stroke) = PageContent(1404f, 1872f).apply { strokes.forEach(::add) }
}

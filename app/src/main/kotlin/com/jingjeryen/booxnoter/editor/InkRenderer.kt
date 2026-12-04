package com.jingjeryen.booxnoter.editor

import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import com.jingjeryen.booxnoter.core.InkGeometry
import com.jingjeryen.booxnoter.core.PageLayout
import com.jingjeryen.booxnoter.core.Stroke

/** Page templates (SPEC §3.1). Stored by [key] in the page row. */
enum class Background(val key: String, val label: String) {
    BLANK("blank", "空白"),
    GRID("grid", "方格"),
    LINES("lines", "橫線"),
    DOTS("dots", "點陣"),

    /** Landscape recording page: 16:9 video frame on top, prompter strip below (SPEC §4.2). */
    RECORD(PageLayout.RECORD_BACKGROUND, "錄影框");

    /** Templates offered for ordinary (portrait) pages. */
    val forPortrait get() = this != RECORD

    companion object {
        fun of(key: String) = entries.firstOrNull { it.key == key } ?: BLANK
    }
}

/** Draws backgrounds and strokes in page coordinates (the caller sets the canvas matrix). */
object InkRenderer {
    private const val TITLE_BAND = PageLayout.TITLE_BAND

    private const val GRID = PageLayout.GRID
    private const val LINE_GAP = PageLayout.LINE_GAP

    private val ink = Paint().apply {
        color = 0xFF000000.toInt(); style = Paint.Style.FILL; isAntiAlias = true
    }
    private val rule = Paint().apply {
        color = 0xFFC8C8C8.toInt(); style = Paint.Style.STROKE; strokeWidth = 1.5f; isAntiAlias = false
    }
    private val dot = Paint().apply { color = 0xFFA0A0A0.toInt(); style = Paint.Style.FILL; isAntiAlias = true }
    private val band = Paint().apply {
        color = 0xFFB0B0B0.toInt(); style = Paint.Style.STROKE; strokeWidth = 2f
        pathEffect = DashPathEffect(floatArrayOf(12f, 10f), 0f)
    }

    // Scratch objects per thread: thumbnails render on the io thread while the editor renders on the UI thread.
    // (The Paints are only read after construction, which is thread-safe.)
    private val prompter = Paint().apply { color = 0xFFEDEDED.toInt(); style = Paint.Style.FILL }
    private val prompterText = Paint().apply {
        color = 0xFF8C8C8C.toInt(); textSize = 28f; isAntiAlias = true; textAlign = Paint.Align.RIGHT
    }
    private val frame = Paint().apply { color = 0xFF000000.toInt(); style = Paint.Style.STROKE; strokeWidth = 4f }
    private val hairFrame = Paint(frame).apply { strokeWidth = 0f }

    private val paths = ThreadLocal.withInitial { Path() }
    private val quads = ThreadLocal.withInitial { FloatArray(8) }

    /** Thumbnails: rules as 1-pixel hairlines, which stay evenly spaced when scaled far down. */
    private val hairRule = Paint(rule).apply { strokeWidth = 0f; color = 0xFFB4B4B4.toInt() }
    private val hairBand = Paint(band).apply { strokeWidth = 0f; pathEffect = null }

    fun drawBackground(c: Canvas, bg: Background, w: Float, h: Float, thumbnail: Boolean = false) {
        val rule = if (thumbnail) hairRule else rule
        val band = if (thumbnail) hairBand else band
        c.drawColor(0xFFFFFFFF.toInt())
        when (bg) {
            Background.BLANK -> Unit
            Background.GRID -> {
                var x = GRID; while (x < w) { c.drawLine(x, TITLE_BAND, x, h, rule); x += GRID }
                var y = TITLE_BAND + GRID; while (y < h) { c.drawLine(0f, y, w, y, rule); y += GRID }
            }
            Background.LINES -> {
                var y = TITLE_BAND + LINE_GAP; while (y < h) { c.drawLine(0f, y, w, y, rule); y += LINE_GAP }
            }
            Background.DOTS -> {
                var y = TITLE_BAND + GRID
                while (y < h) {
                    var x = GRID; while (x < w) { c.drawCircle(x, y, 2.2f, dot); x += GRID }
                    y += GRID
                }
            }
            Background.RECORD -> {
                // The prompter strip is shaded and labelled: it never appears in the video.
                c.drawRect(0f, PageLayout.FRAME_H, w, h, prompter)
                c.drawText("提詞區　不會出現在影片中", w - 24f, h - 24f, prompterText)
                c.drawRect(1f, 1f, w - 1f, PageLayout.FRAME_H, if (thumbnail) hairFrame else frame)
                return // no title-band line inside the video frame
            }
        }
        c.drawLine(0f, TITLE_BAND, w, TITLE_BAND, band)
    }

    fun drawStroke(c: Canvas, s: Stroke) {
        val path = paths.get()!!; val quad = quads.get()!!
        val d = InkGeometry.discs(s)
        path.rewind()
        var i = 0
        while (i < d.size) {
            // Same orientation for every piece (counter-clockwise on screen, see InkGeometry):
            // the non-zero fill is then the exact union.
            path.addCircle(d[i], d[i + 1], d[i + 2], Path.Direction.CCW)
            if (i >= 3 && InkGeometry.joinQuad(d[i - 3], d[i - 2], d[i - 1], d[i], d[i + 1], d[i + 2], quad)) {
                path.moveTo(quad[0], quad[1]); path.lineTo(quad[2], quad[3])
                path.lineTo(quad[4], quad[5]); path.lineTo(quad[6], quad[7]); path.close()
            }
            i += 3
        }
        c.drawPath(path, ink)
    }

    /** Draws one live segment while the pen moves (same shape as [drawStroke] produces). */
    fun drawSegment(c: Canvas, x0: Float, y0: Float, r0: Float, x1: Float, y1: Float, r1: Float) {
        val path = paths.get()!!; val quad = quads.get()!!
        c.drawCircle(x1, y1, r1, ink)
        if (InkGeometry.joinQuad(x0, y0, r0, x1, y1, r1, quad)) {
            path.rewind()
            path.moveTo(quad[0], quad[1]); path.lineTo(quad[2], quad[3])
            path.lineTo(quad[4], quad[5]); path.lineTo(quad[6], quad[7]); path.close()
            c.drawPath(path, ink)
        }
    }

    fun drawDot(c: Canvas, x: Float, y: Float, r: Float) = c.drawCircle(x, y, r, ink)
}

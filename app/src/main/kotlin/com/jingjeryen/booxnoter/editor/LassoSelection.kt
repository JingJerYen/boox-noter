package com.jingjeryen.booxnoter.editor

import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import com.jingjeryen.booxnoter.core.Affine
import com.jingjeryen.booxnoter.core.Box
import com.jingjeryen.booxnoter.core.SelectionDrag
import com.jingjeryen.booxnoter.core.SelectionFrame
import com.jingjeryen.booxnoter.core.Stroke
import kotlin.math.hypot

/**
 * A lasso selection on the shown page (SPEC §3.4): the selected strokes with a frame, four corner
 * handles (scale), a rotate handle and a row of large buttons. Pen or finger drags the selection.
 *
 * Page coordinates throughout. The canvas hides the selected strokes and calls [draw] to paint them
 * (moved by the drag in progress) with the frame. Each finished drag is one edit ([Actions.transformed]).
 * Sizes are in screen pixels converted with [scale], so handles stay large at any page size.
 */
class LassoSelection(
    strokes: List<Stroke>,
    private val pageWidth: Float,
    private val pageHeight: Float,
    private val scale: () -> Float,
    private val toPage: (Float, Float) -> FloatArray,
    private val redraw: (Box) -> Unit,
    private val actions: Actions,
) {
    interface Actions {
        /** A drag finished: [before] became [after] (same ids). */
        fun transformed(before: List<Stroke>, after: List<Stroke>)
        fun copy(strokes: List<Stroke>)
        fun cut(strokes: List<Stroke>)
        fun delete(strokes: List<Stroke>)
        /** Tapped outside or pressed 完成. */
        fun done()
    }

    private enum class Mode { NONE, MOVE, SCALE, ROTATE, OUTSIDE, BUTTON }

    private enum class Button(val label: String) { COPY("複製"), CUT("剪下"), DELETE("刪除"), DONE("完成") }

    var strokes: List<Stroke> = strokes; private set
    val ids: Set<Long> get() = strokes.mapTo(HashSet()) { it.id }

    private var frame = SelectionFrame.around(strokes)
    /** The drag in progress, applied on top of [strokes] and [frame]. */
    private var pending = Affine.IDENTITY
    private var moving: List<Stroke>? = null

    private var mode = Mode.NONE
    private var downX = 0f; private var downY = 0f
    private var pressed: Button? = null
    private var pointerId = -1

    private val main = Handler(Looper.getMainLooper())
    private var dirty = Box.EMPTY
    private var redrawScheduled = false
    private val flush = Runnable {
        redrawScheduled = false
        val d = dirty; dirty = Box.EMPTY
        if (!d.isEmpty) redraw(d)
    }

    private val px get() = 1f / (scale().takeIf { it > 0f } ?: 1f)

    // ---- geometry of the decorations ----

    private fun shownFrame() = if (pending == Affine.IDENTITY) frame else frame.mapped(pending)

    private fun rotateHandle(f: SelectionFrame) = f.rotateHandle(ROTATE_DISTANCE_PX * px)

    private fun buttonRects(f: SelectionFrame): List<Pair<Button, RectF>> {
        val w = BUTTON_W_PX * px; val h = BUTTON_H_PX * px; val gap = GAP_PX * px
        val total = Button.entries.size * w + (Button.entries.size - 1) * gap
        val b = f.bounds
        var top = b.bottom + GAP_PX * 2 * px
        if (top + h > pageHeight) top = b.top - GAP_PX * 2 * px - h - ROTATE_DISTANCE_PX * px - HANDLE_PX * px
        top = top.coerceIn(0f, (pageHeight - h).coerceAtLeast(0f))
        var left = (b.left + b.right) / 2f - total / 2f
        left = left.coerceIn(0f, (pageWidth - total).coerceAtLeast(0f))
        return Button.entries.mapIndexed { i, btn ->
            val l = left + i * (w + gap)
            btn to RectF(l, top, l + w, top + h)
        }
    }

    /** Everything this selection draws, for redrawing. */
    fun area(): Box {
        val f = shownFrame()
        var box = f.bounds
        val (hx, hy) = rotateHandle(f)
        val r = HANDLE_PX * px
        box = box.union(Box(hx - r, hy - r, hx + r, hy + r))
        for ((_, rect) in buttonRects(f)) box = box.union(Box(rect.left, rect.top, rect.right, rect.bottom))
        moving?.forEach { box = box.union(it.bounds) }
        strokes.forEach { box = box.union(it.bounds) }
        return box.inflate(HANDLE_PX * px + 4f)
    }

    // ---- drawing ----

    private val framePaint = Paint().apply {
        color = 0xFF000000.toInt(); style = Paint.Style.STROKE; isAntiAlias = true
    }
    private val handleFill = Paint().apply { color = 0xFF000000.toInt(); style = Paint.Style.FILL; isAntiAlias = true }
    private val buttonFill = Paint().apply { color = 0xFFFFFFFF.toInt(); style = Paint.Style.FILL }
    private val buttonEdge = Paint().apply { color = 0xFF000000.toInt(); style = Paint.Style.STROKE }
    private val buttonText = Paint().apply { color = 0xFF000000.toInt(); isAntiAlias = true; textAlign = Paint.Align.CENTER }
    private val path = Path()

    fun draw(c: Canvas) {
        val p = px
        (moving ?: strokes).forEach { InkRenderer.drawStroke(c, it) }
        val f = shownFrame()
        framePaint.strokeWidth = 3f * p
        framePaint.pathEffect = DashPathEffect(floatArrayOf(14f * p, 10f * p), 0f)
        path.rewind()
        path.moveTo(f.x(0), f.y(0)); for (i in 1 until 4) path.lineTo(f.x(i), f.y(i)); path.close()
        c.drawPath(path, framePaint)
        framePaint.pathEffect = null
        val h = HANDLE_PX * p / 2f
        for (i in 0 until 4) c.drawRect(f.x(i) - h, f.y(i) - h, f.x(i) + h, f.y(i) + h, handleFill)
        val (hx, hy) = rotateHandle(f)
        c.drawLine((f.x(0) + f.x(1)) / 2f, (f.y(0) + f.y(1)) / 2f, hx, hy, framePaint)
        c.drawCircle(hx, hy, h, handleFill)
        buttonEdge.strokeWidth = 3f * p
        buttonText.textSize = 30f * p
        for ((btn, r) in buttonRects(f)) {
            c.drawRect(r, buttonFill); c.drawRect(r, buttonEdge)
            c.drawText(btn.label, r.centerX(), r.centerY() + 11f * p, buttonText)
        }
    }

    // ---- touch ----

    /** Every touch on the canvas while the selection is shown. */
    fun onTouch(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointerId = ev.getPointerId(0)
                val (x, y) = toPage(ev.x, ev.y).let { it[0] to it[1] }
                downX = x; downY = y
                val f = frame
                pressed = buttonRects(f).firstOrNull { (_, r) -> r.contains(x, y) }?.first
                val tol = TOUCH_PX * px
                val (hx, hy) = rotateHandle(f)
                mode = when {
                    pressed != null -> Mode.BUTTON
                    hypot(x - hx, y - hy) <= tol -> Mode.ROTATE
                    f.cornerAt(x, y, tol) >= 0 -> Mode.SCALE
                    f.contains(x, y) -> Mode.MOVE
                    else -> Mode.OUTSIDE
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val i = ev.findPointerIndex(pointerId)
                if (i < 0) return true
                val (x, y) = toPage(ev.getX(i), ev.getY(i)).let { it[0] to it[1] }
                val f = frame
                val m = when (mode) {
                    Mode.MOVE -> SelectionDrag.move(downX, downY, x, y)
                    Mode.SCALE -> SelectionDrag.scale(f.centerX, f.centerY, downX, downY, x, y)
                    Mode.ROTATE -> SelectionDrag.rotate(f.centerX, f.centerY, downX, downY, x, y)
                    else -> null
                } ?: return true
                val before = area()
                pending = m
                moving = strokes.map { it.transformed(m) }
                invalidate(before.union(area()))
            }
            MotionEvent.ACTION_UP -> {
                val (x, y) = toPage(ev.x, ev.y).let { it[0] to it[1] }
                val tapped = hypot(x - downX, y - downY) < TAP_SLOP_PX * px
                when (mode) {
                    Mode.BUTTON -> {
                        val hit = buttonRects(frame).firstOrNull { (_, r) -> r.contains(x, y) }?.first
                        if (hit != null && hit == pressed) press(hit)
                    }
                    Mode.OUTSIDE -> if (tapped) actions.done()
                    Mode.MOVE, Mode.SCALE, Mode.ROTATE -> commit()
                    Mode.NONE -> Unit
                }
                mode = Mode.NONE; pressed = null; pointerId = -1
            }
            MotionEvent.ACTION_CANCEL -> {
                val before = area()
                pending = Affine.IDENTITY; moving = null
                mode = Mode.NONE; pressed = null; pointerId = -1
                invalidate(before.union(area()))
            }
        }
        return true
    }

    private fun commit() {
        val after = moving
        val m = pending
        if (after == null || m == Affine.IDENTITY) return
        val before = area()
        val old = strokes
        strokes = after
        frame = frame.mapped(m)
        pending = Affine.IDENTITY; moving = null
        actions.transformed(old, after)
        main.removeCallbacks(flush); redrawScheduled = false
        val d = dirty.union(before).union(area()); dirty = Box.EMPTY
        redraw(d)
    }

    private fun press(b: Button) = when (b) {
        Button.COPY -> actions.copy(strokes)
        Button.CUT -> actions.cut(strokes)
        Button.DELETE -> actions.delete(strokes)
        Button.DONE -> actions.done()
    }

    /** Redraws at most every [FRAME_MS] while dragging: e-ink cannot show more. */
    private fun invalidate(box: Box) {
        dirty = dirty.union(box)
        if (!redrawScheduled) { redrawScheduled = true; main.postDelayed(flush, FRAME_MS) }
    }

    fun dispose() { main.removeCallbacks(flush) }

    companion object {
        const val HANDLE_PX = 40f
        const val TOUCH_PX = 56f
        const val ROTATE_DISTANCE_PX = 80f
        const val BUTTON_W_PX = 150f
        const val BUTTON_H_PX = 80f
        const val GAP_PX = 12f
        const val TAP_SLOP_PX = 16f
        const val FRAME_MS = 60L
    }
}

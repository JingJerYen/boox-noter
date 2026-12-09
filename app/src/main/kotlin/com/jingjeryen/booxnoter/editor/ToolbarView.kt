package com.jingjeryen.booxnoter.editor

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup

/** Where the toolbar sits. Tapping the dock button cycles LEFT → TOP → RIGHT → BOTTOM. */
enum class Dock {
    LEFT, TOP, RIGHT, BOTTOM;

    val vertical get() = this == LEFT || this == RIGHT
    fun next() = entries[(ordinal + 1) % entries.size]
}

enum class Icon { DOCK, PEN, ERASER, LASSO, UNDO, REFRESH, PREV, NEXT, ADD_PAGE, CLEAR, PAGES, RECORD, MENU, PAUSE, RESUME, MARK, STOP }

/**
 * Always-visible toolbar with large, high-contrast buttons (SPEC §3.2). Selected tools are
 * drawn inverted (white on black): the clearest state on a monochrome e-ink panel.
 *
 * Buttons report raw touch down/up so the eraser button can act as a hold-to-erase modifier.
 */
@SuppressLint("ViewConstructor")
class ToolbarView(context: Context) : ViewGroup(context) {

    interface Listener {
        fun onButtonDown(icon: Icon)
        fun onButtonUp(icon: Icon, heldMs: Long)
    }

    var listener: Listener? = null
    var dock = Dock.LEFT
        set(v) { field = v; buttons.firstOrNull { it.icon == Icon.DOCK }?.invalidate(); requestLayout() }

    private val buttons = ArrayList<ToolButton>()

    init {
        setBackgroundColor(0xFFFFFFFF.toInt())
        setItems(EDIT_ITEMS)
    }

    /** Replaces the buttons (e.g. the recording set while recording). Unknown icons are ignored by the setters below. */
    fun setItems(items: List<Pair<Icon, String>>) {
        if (buttons.map { it.icon } == items.map { it.first }) return
        removeAllViews(); buttons.clear()
        for ((icon, label) in items) {
            val b = ToolButton(context, icon, label)
            buttons += b
            addView(b)
        }
        requestLayout(); invalidate()
    }

    fun setSelected(icon: Icon, selected: Boolean) {
        val b = buttons.firstOrNull { it.icon == icon } ?: return
        if (b.selectedState != selected) { b.selectedState = selected; changed(b) }
    }

    fun setLabel(icon: Icon, label: String) {
        val b = buttons.firstOrNull { it.icon == icon } ?: return
        if (b.label != label) { b.label = label; changed(b) }
    }

    fun setEnabledState(icon: Icon, enabled: Boolean) {
        val b = buttons.firstOrNull { it.icon == icon } ?: return
        if (b.enabledState != enabled) { b.enabledState = enabled; changed(b) }
    }

    private var pushPending = false

    /**
     * Redraws [b] and makes sure the panel shows it now: with the pen's raw drawing on, the BOOX
     * screen can be frozen and an ordinary view's frame waits there (the icon lagged though the
     * tool had changed). All changes of one pass go out in one forced frame.
     */
    private fun changed(b: ToolButton) {
        b.invalidate()
        if (pushPending || !com.jingjeryen.booxnoter.pen.Onyx.available) return
        pushPending = true
        com.jingjeryen.booxnoter.pen.Onyx.beginViewPost()
        // postOnAnimation runs before this frame's draw; the post inside it, after.
        postOnAnimation {
            post {
                pushPending = false
                com.jingjeryen.booxnoter.pen.Onyx.endForcedPost(this)
            }
        }
    }

    companion object {
        val EDIT_ITEMS = listOf(
            Icon.DOCK to "位置", Icon.PEN to "鉛筆", Icon.ERASER to "橡皮", Icon.LASSO to "套索",
            Icon.UNDO to "復原", Icon.REFRESH to "刷新", Icon.PREV to "上頁", Icon.NEXT to "下頁", Icon.ADD_PAGE to "加頁",
            Icon.CLEAR to "清頁", Icon.PAGES to "總覽", Icon.RECORD to "錄製", Icon.MENU to "選單",
        )

        /** While recording: the cut/marker/stop controls replace lasso, record and menu. */
        fun recordingItems(paused: Boolean) = listOf(
            Icon.DOCK to "位置", Icon.PEN to "鉛筆", Icon.ERASER to "橡皮", Icon.UNDO to "復原", Icon.REFRESH to "刷新",
            if (paused) Icon.RESUME to "繼續" else Icon.PAUSE to "暫停",
            Icon.MARK to "標記", Icon.STOP to "停止",
            Icon.PREV to "上頁", Icon.NEXT to "下頁", Icon.ADD_PAGE to "加頁", Icon.CLEAR to "清頁", Icon.PAGES to "總覽",
        )
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l; val h = b - t
        val n = buttons.size
        if (dock.vertical) {
            val step = h / n
            val size = minOf(w, step)
            val pad = (step - size) / 2
            buttons.forEachIndexed { i, btn ->
                val top = i * step + pad
                btn.layout((w - size) / 2, top, (w + size) / 2, top + size)
            }
        } else {
            val step = w / n
            val size = minOf(h, step)
            val pad = (step - size) / 2
            buttons.forEachIndexed { i, btn ->
                val left = i * step + pad
                btn.layout(left, (h - size) / 2, left + size, (h + size) / 2)
            }
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        // Separator between toolbar and page.
        val p = Paint().apply { color = 0xFF000000.toInt(); strokeWidth = 3f }
        val w = width.toFloat(); val h = height.toFloat()
        when (dock) {
            Dock.LEFT -> canvas.drawLine(w - 1.5f, 0f, w - 1.5f, h, p)
            Dock.RIGHT -> canvas.drawLine(1.5f, 0f, 1.5f, h, p)
            Dock.TOP -> canvas.drawLine(0f, h - 1.5f, w, h - 1.5f, p)
            Dock.BOTTOM -> canvas.drawLine(0f, 1.5f, w, 1.5f, p)
        }
    }

    @SuppressLint("ViewConstructor")
    inner class ToolButton(context: Context, val icon: Icon, var label: String) : View(context) {
        var selectedState = false
        var enabledState = true
        private var downAt = 0L

        private val fg = Paint().apply { isAntiAlias = true; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        private val fill = Paint().apply { isAntiAlias = true; style = Paint.Style.FILL }
        private val text = Paint().apply { isAntiAlias = true; textAlign = Paint.Align.CENTER }
        private val path = Path()

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downAt = ev.eventTime; listener?.onButtonDown(icon) }
                MotionEvent.ACTION_UP -> releaseLater(ev.eventTime - downAt)
                MotionEvent.ACTION_CANCEL -> releaseLater(Long.MAX_VALUE)
            }
            return true
        }

        /**
         * Reports the release after this touch event is dispatched. A release can swap the whole
         * button set ([setItems], e.g. record → recording controls); doing that while this button
         * is still dispatching its own touch left the toolbar with a null child on BOOX, and the
         * next layout pass crashed (NPE in ViewGroup.dispatchCollectViewAttributes).
         */
        private fun releaseLater(heldMs: Long) {
            val l = listener ?: return
            this@ToolbarView.post { l.onButtonUp(icon, heldMs) }
        }

        override fun onDraw(c: Canvas) {
            val s = width.toFloat()
            val black = 0xFF000000.toInt(); val white = 0xFFFFFFFF.toInt()
            val ink = if (!enabledState) 0xFF9A9A9A.toInt() else if (selectedState) white else black
            val inset = s * 0.06f
            if (selectedState) {
                fill.color = black
                c.drawRoundRect(RectF(inset, inset, s - inset, s - inset), s * 0.12f, s * 0.12f, fill)
            }
            fg.color = ink; fill.color = ink; text.color = ink
            fg.strokeWidth = s * 0.045f
            text.textSize = s * 0.2f
            // Icon in the upper 70 %, label below.
            c.save()
            c.translate(s * 0.2f, s * 0.08f)
            drawIcon(c, s * 0.6f)
            c.restore()
            c.drawText(label, s / 2, s * 0.9f, text)
        }

        /** Simple geometric icons drawn in a [u]×[u] box: crisp at any size, no assets. */
        private fun drawIcon(c: Canvas, u: Float) {
            val k = u / 24f
            fun x(v: Float) = v * k
            path.rewind()
            when (icon) {
                Icon.DOCK -> {
                    c.drawRect(x(3f), x(3f), x(21f), x(21f), fg)
                    val r = when (dock) {
                        Dock.LEFT -> RectF(x(3f), x(3f), x(9f), x(21f))
                        Dock.RIGHT -> RectF(x(15f), x(3f), x(21f), x(21f))
                        Dock.TOP -> RectF(x(3f), x(3f), x(21f), x(9f))
                        Dock.BOTTOM -> RectF(x(3f), x(15f), x(21f), x(21f))
                    }
                    c.drawRect(r, fill)
                }
                Icon.PEN -> {
                    path.moveTo(x(4f), x(20f)); path.lineTo(x(5.5f), x(15f)); path.lineTo(x(16f), x(4.5f))
                    path.lineTo(x(19.5f), x(8f)); path.lineTo(x(9f), x(18.5f)); path.close()
                    c.drawPath(path, fg)
                    c.drawLine(x(14f), x(6.5f), x(17.5f), x(10f), fg)
                }
                Icon.ERASER -> {
                    path.moveTo(x(3f), x(15f)); path.lineTo(x(12f), x(6f)); path.lineTo(x(19f), x(13f))
                    path.lineTo(x(12f), x(20f)); path.lineTo(x(8f), x(20f)); path.close()
                    c.drawPath(path, fg)
                    c.drawLine(x(7.5f), x(10.5f), x(14.5f), x(17.5f), fg)
                    c.drawLine(x(12f), x(20f), x(21f), x(20f), fg)
                }
                Icon.LASSO -> {
                    val dash = fg.pathEffect
                    fg.pathEffect = DashPathEffect(floatArrayOf(x(2.5f), x(2f)), 0f)
                    c.drawOval(RectF(x(3f), x(4f), x(21f), x(15f)), fg)
                    fg.pathEffect = dash
                    path.moveTo(x(7f), x(14f)); path.quadTo(x(5f), x(19f), x(9f), x(21f))
                    c.drawPath(path, fg)
                }
                Icon.UNDO -> {
                    path.moveTo(x(9f), x(5f)); path.lineTo(x(4f), x(10f)); path.lineTo(x(9f), x(15f))
                    c.drawPath(path, fg)
                    path.rewind()
                    path.moveTo(x(4f), x(10f)); path.lineTo(x(14f), x(10f))
                    path.cubicTo(x(22f), x(10f), x(22f), x(20f), x(14f), x(20f)); path.lineTo(x(10f), x(20f))
                    c.drawPath(path, fg)
                }
                Icon.REFRESH -> {
                    // Two arrows chasing each other round a circle.
                    val r = RectF(x(4f), x(4f), x(20f), x(20f))
                    c.drawArc(r, 200f, 140f, false, fg)
                    c.drawArc(r, 20f, 140f, false, fg)
                    path.moveTo(x(17.5f), x(3.5f)); path.lineTo(x(19.8f), x(8.6f)); path.lineTo(x(14.4f), x(8.8f))
                    path.moveTo(x(6.5f), x(20.5f)); path.lineTo(x(4.2f), x(15.4f)); path.lineTo(x(9.6f), x(15.2f))
                    c.drawPath(path, fg)
                }
                Icon.PREV, Icon.NEXT -> {
                    // Pages turn up/down in portrait; chevrons point accordingly.
                    if (icon == Icon.PREV) { path.moveTo(x(5f), x(15f)); path.lineTo(x(12f), x(8f)); path.lineTo(x(19f), x(15f)) }
                    else { path.moveTo(x(5f), x(9f)); path.lineTo(x(12f), x(16f)); path.lineTo(x(19f), x(9f)) }
                    c.drawPath(path, fg)
                }
                Icon.ADD_PAGE -> {
                    c.drawRect(x(5f), x(3f), x(19f), x(21f), fg)
                    c.drawLine(x(12f), x(8f), x(12f), x(16f), fg)
                    c.drawLine(x(8f), x(12f), x(16f), x(12f), fg)
                }
                Icon.CLEAR -> {
                    // A page with a cross: clear it (long-press: delete it).
                    c.drawRect(x(5f), x(3f), x(19f), x(21f), fg)
                    c.drawLine(x(8.5f), x(8.5f), x(15.5f), x(15.5f), fg)
                    c.drawLine(x(15.5f), x(8.5f), x(8.5f), x(15.5f), fg)
                }
                Icon.PAGES -> {
                    for (r in 0..1) for (col in 0..1) {
                        c.drawRect(x(3f + col * 10f), x(3f + r * 10f), x(11f + col * 10f), x(11f + r * 10f), fg)
                    }
                }
                Icon.RECORD -> {
                    c.drawCircle(x(12f), x(12f), x(9f), fg)
                    c.drawCircle(x(12f), x(12f), x(5f), fill)
                }
                Icon.PAUSE -> {
                    c.drawRect(x(6f), x(4f), x(10f), x(20f), fill)
                    c.drawRect(x(14f), x(4f), x(18f), x(20f), fill)
                }
                Icon.RESUME -> {
                    path.moveTo(x(7f), x(4f)); path.lineTo(x(20f), x(12f)); path.lineTo(x(7f), x(20f)); path.close()
                    c.drawPath(path, fill)
                }
                Icon.MARK -> {
                    path.moveTo(x(6f), x(3f)); path.lineTo(x(18f), x(3f)); path.lineTo(x(18f), x(21f))
                    path.lineTo(x(12f), x(16f)); path.lineTo(x(6f), x(21f)); path.close()
                    c.drawPath(path, fg)
                }
                Icon.STOP -> c.drawRect(x(5f), x(5f), x(19f), x(19f), fill)
                Icon.MENU -> {
                    for (i in 0..2) c.drawLine(x(4f), x(6f + i * 6f), x(20f), x(6f + i * 6f), fg)
                }
            }
        }
    }
}

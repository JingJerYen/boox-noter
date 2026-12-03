package com.jingjeryen.booxnoter.editor

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.jingjeryen.booxnoter.core.Box
import com.jingjeryen.booxnoter.core.PageContent
import kotlin.math.abs
import kotlin.math.min

/**
 * Shows one page, fitted into the view (SPEC §3.1), and turns touches into pen events in
 * page coordinates.
 *
 * The page is rendered into an offscreen bitmap; the surface only ever receives copies of
 * that bitmap (plus a small overlay), posted for the dirty area. This is the "fallback" input
 * path: plain MotionEvents, live ink drawn by us. On BOOX the Onyx raw-drawing path (M1b)
 * replaces the live ink but keeps this bitmap and these listener callbacks.
 */
@SuppressLint("ViewConstructor")
class PageCanvasView(context: Context) : SurfaceView(context), SurfaceHolder.Callback {

    interface Listener {
        fun onPenDown(x: Float, y: Float, pressure: Float, eventTimeMs: Long, eraserTip: Boolean)
        fun onPenMove(x: Float, y: Float, pressure: Float, eventTimeMs: Long)
        fun onPenUp(eventTimeMs: Long)
        /** The current stroke must be discarded (a second finger arrived). */
        fun onPenCancel()
        fun onTwoFingerTap()
    }

    var listener: Listener? = null

    /** Lets fingers write (emulator / non-pen devices). On BOOX only the pen writes. */
    var fingerDraws = false

    var pageWidth = 1404f; private set
    var pageHeight = 1872f; private set
    private var page: PageContent? = null
    private var background = Background.BLANK

    private var bitmap: Bitmap? = null
    private val bmpCanvas = Canvas()
    private val toView = Matrix()
    private val toPage = Matrix()
    private var surfaceReady = false

    private val outside = 0xFFE6E6E6.toInt()
    private val edge = Paint().apply { color = 0xFF000000.toInt(); style = Paint.Style.STROKE; strokeWidth = 2f }
    private val cursor = Paint().apply { color = 0xFF000000.toInt(); style = Paint.Style.STROKE; strokeWidth = 3f; isAntiAlias = true }
    private var cursorX = 0f; private var cursorY = 0f; private var cursorR = 0f

    init {
        holder.addCallback(this)
        setWillNotDraw(true)
    }

    fun setPage(content: PageContent, bg: Background) {
        page = content; background = bg
        pageWidth = content.width; pageHeight = content.height
        computeMatrix()
        renderAll()
        present(null)
    }

    fun setBackgroundTemplate(bg: Background) {
        background = bg
        renderAll(); present(null)
    }

    // ---- rendering ----

    private fun computeMatrix() {
        if (width == 0 || height == 0) return
        val s = min(width / pageWidth, height / pageHeight)
        val dx = (width - pageWidth * s) / 2f
        val dy = (height - pageHeight * s) / 2f
        toView.setScale(s, s); toView.postTranslate(dx, dy)
        toView.invert(toPage)
    }

    private fun ensureBitmap(): Boolean {
        if (width == 0 || height == 0) return false
        val b = bitmap
        if (b == null || b.width != width || b.height != height) {
            b?.recycle()
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bmpCanvas.setBitmap(it) }
        }
        return true
    }

    fun renderAll() {
        if (!ensureBitmap()) return
        bmpCanvas.save()
        bmpCanvas.drawColor(outside)
        bmpCanvas.concat(toView)
        bmpCanvas.clipRect(0f, 0f, pageWidth, pageHeight)
        InkRenderer.drawBackground(bmpCanvas, background, pageWidth, pageHeight)
        page?.all?.forEach { InkRenderer.drawStroke(bmpCanvas, it) }
        bmpCanvas.restore()
        bmpCanvas.save(); bmpCanvas.concat(toView)
        bmpCanvas.drawRect(0f, 0f, pageWidth, pageHeight, edge)
        bmpCanvas.restore()
    }

    /** Redraws the part of the page inside [box] (page coordinates) and posts it. */
    fun renderRegion(box: Box) {
        if (box.isEmpty || !ensureBitmap()) return
        val b = box.inflate(2f)
        bmpCanvas.save()
        bmpCanvas.concat(toView)
        bmpCanvas.clipRect(maxOf(0f, b.left), maxOf(0f, b.top), minOf(pageWidth, b.right), minOf(pageHeight, b.bottom))
        InkRenderer.drawBackground(bmpCanvas, background, pageWidth, pageHeight)
        page?.intersecting(b)?.forEach { InkRenderer.drawStroke(bmpCanvas, it) }
        bmpCanvas.restore()
        bmpCanvas.save(); bmpCanvas.concat(toView)
        bmpCanvas.drawRect(0f, 0f, pageWidth, pageHeight, edge)
        bmpCanvas.restore()
        present(viewRect(b))
    }

    /** Draws one live ink segment (page coordinates) and posts just that area. */
    fun liveSegment(x0: Float, y0: Float, r0: Float, x1: Float, y1: Float, r1: Float) {
        if (!ensureBitmap()) return
        bmpCanvas.save(); bmpCanvas.concat(toView)
        InkRenderer.drawSegment(bmpCanvas, x0, y0, r0, x1, y1, r1)
        bmpCanvas.restore()
        val r = maxOf(r0, r1) + 2f
        present(viewRect(Box(minOf(x0, x1) - r, minOf(y0, y1) - r, maxOf(x0, x1) + r, maxOf(y0, y1) + r)))
    }

    fun liveDot(x: Float, y: Float, r: Float) {
        if (!ensureBitmap()) return
        bmpCanvas.save(); bmpCanvas.concat(toView)
        InkRenderer.drawDot(bmpCanvas, x, y, r)
        bmpCanvas.restore()
        present(viewRect(Box(x - r - 2, y - r - 2, x + r + 2, y + r + 2)))
    }

    /** Eraser ring overlay (page coordinates); radius 0 hides it. */
    fun showCursor(x: Float, y: Float, r: Float) {
        val old = if (cursorR > 0) viewRect(Box(cursorX - cursorR, cursorY - cursorR, cursorX + cursorR, cursorY + cursorR).inflate(4f)) else null
        cursorX = x; cursorY = y; cursorR = r
        val now = if (r > 0) viewRect(Box(x - r, y - r, x + r, y + r).inflate(4f)) else null
        val dirty = when {
            old == null -> now
            now == null -> old
            else -> Rect(old).apply { union(now) }
        }
        if (dirty != null) present(dirty)
    }

    private fun viewRect(b: Box): Rect {
        val rf = RectF(b.left, b.top, b.right, b.bottom)
        toView.mapRect(rf)
        val r = Rect(); rf.roundOut(r); r.inset(-2, -2)
        return r
    }

    fun present(dirty: Rect?) {
        if (!surfaceReady) return
        val bmp = bitmap ?: return
        val c = (if (dirty != null) holder.lockCanvas(Rect(dirty)) else holder.lockCanvas()) ?: return
        try {
            c.drawBitmap(bmp, 0f, 0f, null)
            if (cursorR > 0) {
                c.save(); c.concat(toView)
                c.drawCircle(cursorX, cursorY, cursorR, cursor)
                c.restore()
            }
        } finally {
            holder.unlockCanvasAndPost(c)
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) { surfaceReady = true }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
        surfaceReady = true
        computeMatrix(); renderAll(); present(null)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) { surfaceReady = false }

    // ---- input ----

    private var penPointer = -1
    private var twoFingerStart = 0L
    private var twoFingerValid = false
    private var twoFingerX = FloatArray(2); private var twoFingerY = FloatArray(2)
    private val pt = FloatArray(2)

    private fun isPen(ev: MotionEvent, idx: Int): Boolean {
        val t = ev.getToolType(idx)
        return t == MotionEvent.TOOL_TYPE_STYLUS || t == MotionEvent.TOOL_TYPE_ERASER ||
            (fingerDraws && (t == MotionEvent.TOOL_TYPE_FINGER || t == MotionEvent.TOOL_TYPE_MOUSE))
    }

    private fun pressure(ev: MotionEvent, idx: Int, hist: Int = -1): Float {
        val t = ev.getToolType(idx)
        if (t != MotionEvent.TOOL_TYPE_STYLUS && t != MotionEvent.TOOL_TYPE_ERASER) return 0.6f
        return if (hist >= 0) ev.getHistoricalPressure(idx, hist) else ev.getPressure(idx)
    }

    private fun toPagePt(x: Float, y: Float): FloatArray { pt[0] = x; pt[1] = y; toPage.mapPoints(pt); return pt }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val l = listener ?: return true
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val idx = ev.actionIndex
                if (isPen(ev, idx)) {
                    penPointer = ev.getPointerId(idx)
                    val p = toPagePt(ev.getX(idx), ev.getY(idx))
                    l.onPenDown(p[0], p[1], pressure(ev, idx), ev.eventTime, ev.getToolType(idx) == MotionEvent.TOOL_TYPE_ERASER)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (ev.pointerCount == 2 && fingerCount(ev) == 2) {
                    if (penPointer != -1) { penPointer = -1; l.onPenCancel() }
                    twoFingerStart = ev.eventTime; twoFingerValid = true
                    for (i in 0 until 2) { twoFingerX[i] = ev.getX(i); twoFingerY[i] = ev.getY(i) }
                } else twoFingerValid = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (twoFingerValid && ev.pointerCount >= 2) {
                    for (i in 0 until 2) if (abs(ev.getX(i) - twoFingerX[i]) > 30 || abs(ev.getY(i) - twoFingerY[i]) > 30) twoFingerValid = false
                }
                val idx = if (penPointer == -1) -1 else ev.findPointerIndex(penPointer)
                if (idx >= 0) {
                    for (h in 0 until ev.historySize) {
                        val p = toPagePt(ev.getHistoricalX(idx, h), ev.getHistoricalY(idx, h))
                        l.onPenMove(p[0], p[1], pressure(ev, idx, h), ev.getHistoricalEventTime(h))
                    }
                    val p = toPagePt(ev.getX(idx), ev.getY(idx))
                    l.onPenMove(p[0], p[1], pressure(ev, idx), ev.eventTime)
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (ev.getPointerId(ev.actionIndex) == penPointer) { penPointer = -1; l.onPenUp(ev.eventTime) }
            }
            MotionEvent.ACTION_UP -> {
                if (penPointer != -1) { penPointer = -1; l.onPenUp(ev.eventTime) }
                if (twoFingerValid && ev.eventTime - twoFingerStart < 350) l.onTwoFingerTap()
                twoFingerValid = false
            }
            MotionEvent.ACTION_CANCEL -> {
                if (penPointer != -1) { penPointer = -1; l.onPenCancel() }
                twoFingerValid = false
            }
        }
        return true
    }

    private fun fingerCount(ev: MotionEvent): Int =
        (0 until ev.pointerCount).count { ev.getToolType(it) == MotionEvent.TOOL_TYPE_FINGER }
}

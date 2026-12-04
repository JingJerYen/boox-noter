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
import com.jingjeryen.booxnoter.core.Stroke
import com.jingjeryen.booxnoter.pen.Onyx
import kotlin.math.abs
import kotlin.math.min

/**
 * Shows one page and turns touches into pen events in page coordinates.
 *
 * The view covers the whole screen (so its pixels are screen pixels, as the Onyx SDK's limit and
 * exclude rects expect); the toolbar is a separate view on top. The page is fitted into
 * [contentArea], the part of the screen the toolbar leaves free (SPEC §3.1).
 *
 * The page is rendered into an offscreen bitmap. Changes reach the panel only through [show]:
 * on BOOX that is the raw-drawing controller (which decides when a post may run), elsewhere a
 * direct post. [write] is the one place that locks and posts the surface.
 */
@SuppressLint("ViewConstructor")
class PageCanvasView(context: Context) : SurfaceView(context), SurfaceHolder.Callback {

    /** Fallback (non-BOOX) pen input from MotionEvents. */
    interface Listener {
        fun onPenDown(x: Float, y: Float, pressure: Float, eventTimeMs: Long, eraserTip: Boolean)
        fun onPenMove(x: Float, y: Float, pressure: Float, eventTimeMs: Long)
        fun onPenUp(eventTimeMs: Long)
        /** The current stroke must be discarded (a second finger arrived). */
        fun onPenCancel()
        fun onTwoFingerTap()
    }

    interface SurfaceListener {
        fun onSurfaceReady()
        fun onSurfaceGone()
    }

    var listener: Listener? = null
    var surfaceListener: SurfaceListener? = null

    /** Lets fingers write (emulator / non-pen devices). */
    var fingerDraws = false

    /** On BOOX the Onyx SDK delivers the pen; MotionEvents from the stylus are then ignored here. */
    var stylusHandledElsewhere = false

    /**
     * Drawn over the background, under the ink, in page coordinates: e.g. the previous page's
     * thumbnail in a recording page's prompter strip. Not part of the page's content.
     */
    var decoration: ((Canvas) -> Unit)? = null

    /** Strokes not drawn from the page (a lasso selection draws them itself, in [overlay]). */
    var hiddenIds: Set<Long> = emptySet()

    /** Drawn over the ink, in page coordinates: the lasso selection with its frame and buttons. */
    var overlay: ((Canvas) -> Unit)? = null

    /** Gets every touch first (pen and finger) while set; returning true consumes it. */
    var touchInterceptor: ((MotionEvent) -> Boolean)? = null

    /** Sends a changed area (view pixels; null = all) to the panel. Replaced by the controller on BOOX. */
    var show: (Rect?) -> Unit = { write(it, force = false) }

    var pageWidth = 1404f; private set
    var pageHeight = 1872f; private set
    private var page: PageContent? = null
    private var background = Background.BLANK

    /** Part of this view not covered by the toolbar. */
    private val contentArea = Rect()

    private var bitmap: Bitmap? = null
    private val bmpCanvas = Canvas()
    private val toView = Matrix()
    private val toPage = Matrix()
    var surfaceReady = false; private set

    private val outside = 0xFFE6E6E6.toInt()
    private val edge = Paint().apply { color = 0xFF000000.toInt(); style = Paint.Style.STROKE; strokeWidth = 2f }
    private val cursor = Paint().apply { color = 0xFF000000.toInt(); style = Paint.Style.STROKE; strokeWidth = 3f; isAntiAlias = true }
    private var cursorX = 0f; private var cursorY = 0f; private var cursorR = 0f

    init {
        holder.addCallback(this)
        setWillNotDraw(true)
    }

    // ---- geometry ----

    /** Scale from page units to view pixels. */
    val scale: Float get() = toView.mapRadius(1f)

    fun setContentArea(r: Rect) {
        if (r == contentArea) return
        contentArea.set(r)
        computeMatrix()
        renderAll()
    }

    /** The page's rectangle on screen, clipped to the content area. */
    fun pageRectOnScreen(): Rect {
        val rf = RectF(0f, 0f, pageWidth, pageHeight)
        toView.mapRect(rf)
        val r = Rect(); rf.round(r)
        if (!r.intersect(contentArea)) r.setEmpty()
        return r
    }

    fun viewToPage(xs: FloatArray, ys: FloatArray) {
        val pt = FloatArray(2)
        for (i in xs.indices) { pt[0] = xs[i]; pt[1] = ys[i]; toPage.mapPoints(pt); xs[i] = pt[0]; ys[i] = pt[1] }
    }

    /** One view point in page coordinates. */
    fun toPage(x: Float, y: Float): FloatArray = floatArrayOf(x, y).also { toPage.mapPoints(it) }

    fun viewRect(b: Box): Rect {
        val rf = RectF(b.left, b.top, b.right, b.bottom)
        toView.mapRect(rf)
        val r = Rect(); rf.roundOut(r); r.inset(-2, -2)
        return r
    }

    private fun computeMatrix() {
        if (contentArea.isEmpty) return
        val s = min(contentArea.width() / pageWidth, contentArea.height() / pageHeight)
        val dx = contentArea.left + (contentArea.width() - pageWidth * s) / 2f
        val dy = contentArea.top + (contentArea.height() - pageHeight * s) / 2f
        toView.setScale(s, s); toView.postTranslate(dx, dy)
        toView.invert(toPage)
    }

    // ---- page content ----

    fun setPage(content: PageContent, bg: Background) {
        page = content; background = bg
        pageWidth = content.width; pageHeight = content.height
        computeMatrix()
        renderAll()
        show(null)
    }

    fun setBackgroundTemplate(bg: Background) {
        background = bg
        renderAll(); show(null)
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

    /** Re-renders the whole bitmap (not shown until [show]). */
    fun renderAll() {
        if (!ensureBitmap()) return
        bmpCanvas.drawColor(outside)
        if (contentArea.isEmpty) return
        bmpCanvas.save()
        bmpCanvas.concat(toView)
        bmpCanvas.clipRect(0f, 0f, pageWidth, pageHeight)
        InkRenderer.drawBackground(bmpCanvas, background, pageWidth, pageHeight)
        decoration?.invoke(bmpCanvas)
        page?.all?.forEach { if (it.id !in hiddenIds) InkRenderer.drawStroke(bmpCanvas, it) }
        overlay?.invoke(bmpCanvas)
        bmpCanvas.restore()
        drawEdge()
    }

    /** Re-renders [box] (page coordinates) into the bitmap; returns the view area to show. */
    fun renderRegionSilently(box: Box): Rect? {
        if (box.isEmpty || !ensureBitmap()) return null
        val b = box.inflate(2f)
        bmpCanvas.save()
        bmpCanvas.concat(toView)
        bmpCanvas.clipRect(maxOf(0f, b.left), maxOf(0f, b.top), minOf(pageWidth, b.right), minOf(pageHeight, b.bottom))
        InkRenderer.drawBackground(bmpCanvas, background, pageWidth, pageHeight)
        decoration?.invoke(bmpCanvas)
        page?.intersecting(b)?.forEach { if (it.id !in hiddenIds) InkRenderer.drawStroke(bmpCanvas, it) }
        overlay?.invoke(bmpCanvas)
        bmpCanvas.restore()
        drawEdge()
        return viewRect(b)
    }

    fun renderRegion(box: Box) { renderRegionSilently(box)?.let(show) }

    /** Adds one stroke to the bitmap without posting (the firmware already shows it); returns its view area. */
    fun drawStrokeSilently(s: Stroke): Rect? {
        if (!ensureBitmap()) return null
        bmpCanvas.save(); bmpCanvas.concat(toView)
        InkRenderer.drawStroke(bmpCanvas, s)
        bmpCanvas.restore()
        return viewRect(s.bounds)
    }

    private fun drawEdge() {
        bmpCanvas.save(); bmpCanvas.concat(toView)
        bmpCanvas.drawRect(0f, 0f, pageWidth, pageHeight, edge)
        bmpCanvas.restore()
    }

    // ---- fallback live ink ----

    /** Draws one live ink segment (page coordinates) and shows just that area. */
    fun liveSegment(x0: Float, y0: Float, r0: Float, x1: Float, y1: Float, r1: Float) {
        if (!ensureBitmap()) return
        bmpCanvas.save(); bmpCanvas.concat(toView)
        InkRenderer.drawSegment(bmpCanvas, x0, y0, r0, x1, y1, r1)
        bmpCanvas.restore()
        val r = maxOf(r0, r1) + 2f
        show(viewRect(Box(minOf(x0, x1) - r, minOf(y0, y1) - r, maxOf(x0, x1) + r, maxOf(y0, y1) + r)))
    }

    fun liveDot(x: Float, y: Float, r: Float) {
        if (!ensureBitmap()) return
        bmpCanvas.save(); bmpCanvas.concat(toView)
        InkRenderer.drawDot(bmpCanvas, x, y, r)
        bmpCanvas.restore()
        show(viewRect(Box(x - r - 2, y - r - 2, x + r + 2, y + r + 2)))
    }

    /** Eraser ring overlay for the fallback path (page coordinates); radius 0 hides it. */
    fun showCursor(x: Float, y: Float, r: Float) {
        val old = if (cursorR > 0) viewRect(Box(cursorX - cursorR, cursorY - cursorR, cursorX + cursorR, cursorY + cursorR).inflate(4f)) else null
        cursorX = x; cursorY = y; cursorR = r
        val now = if (r > 0) viewRect(Box(x - r, y - r, x + r, y + r).inflate(4f)) else null
        val dirty = when {
            old == null -> now
            now == null -> old
            else -> Rect(old).apply { union(now) }
        }
        if (dirty != null) show(dirty)
    }

    // ---- the surface ----

    /**
     * Locks the surface over [dirty] (null: all), draws the bitmap there and posts it. With [force]
     * the post is pushed to the panel even while raw drawing has the screen frozen. Returns whether
     * it was drawn and posted.
     */
    fun write(dirty: Rect?, force: Boolean): Boolean {
        if (!surfaceReady) return false
        val bmp = bitmap ?: return false
        val zone = dirty ?: Rect(0, 0, width, height)
        val c = try { holder.lockCanvas(Rect(zone)) } catch (e: RuntimeException) { null } ?: return false
        if (force) Onyx.beginForcedPost()
        val drawn = try {
            c.drawBitmap(bmp, 0f, 0f, null)
            if (cursorR > 0) {
                c.save(); c.concat(toView)
                c.drawCircle(cursorX, cursorY, cursorR, cursor)
                c.restore()
            }
            true
        } catch (e: RuntimeException) { false }
        val posted = try { holder.unlockCanvasAndPost(c); true } catch (e: IllegalStateException) { false }
        if (force) Onyx.endForcedPost(this)
        return drawn && posted
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        Onyx.prepareSurface(this)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
        surfaceReady = true
        computeMatrix(); renderAll()
        surfaceListener?.onSurfaceReady() ?: write(null, false)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        surfaceListener?.onSurfaceGone()
    }

    // ---- input ----

    private var penPointer = -1
    private var twoFingerStart = 0L
    private var twoFingerValid = false
    private val twoFingerX = FloatArray(2); private val twoFingerY = FloatArray(2)
    private val pt = FloatArray(2)

    private fun isPen(ev: MotionEvent, idx: Int): Boolean {
        val t = ev.getToolType(idx)
        if (t == MotionEvent.TOOL_TYPE_STYLUS || t == MotionEvent.TOOL_TYPE_ERASER) return !stylusHandledElsewhere
        return fingerDraws && (t == MotionEvent.TOOL_TYPE_FINGER || t == MotionEvent.TOOL_TYPE_MOUSE)
    }

    private fun pressure(ev: MotionEvent, idx: Int, hist: Int = -1): Float {
        val t = ev.getToolType(idx)
        if (t != MotionEvent.TOOL_TYPE_STYLUS && t != MotionEvent.TOOL_TYPE_ERASER) return 0.6f
        return if (hist >= 0) ev.getHistoricalPressure(idx, hist) else ev.getPressure(idx)
    }

    private fun toPagePt(x: Float, y: Float): FloatArray { pt[0] = x; pt[1] = y; toPage.mapPoints(pt); return pt }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        touchInterceptor?.let { if (it(ev)) return true }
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

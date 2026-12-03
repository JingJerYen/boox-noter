/*
 * Adapted from Notable (https://github.com/ethran/notable), editor/canvas/PenDevice.kt and
 * editor/canvas/OnyxInputHandler.kt, GPLv3.
 */
package com.jingjeryen.booxnoter.pen

import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import com.onyx.android.sdk.data.note.TouchPoint
import com.onyx.android.sdk.pen.RawInputCallback
import com.onyx.android.sdk.pen.TouchHelper
import com.onyx.android.sdk.pen.data.TouchPointList
import com.onyx.android.sdk.pen.style.StrokeStyle

/**
 * One finished pen gesture from the firmware, in host-view pixels. [ts] are TouchPoint timestamps
 * (milliseconds; which clock is still to be confirmed on the device — see SPEC risk 3).
 */
class RawGesture(val xs: FloatArray, val ys: FloatArray, val ps: FloatArray, val ts: LongArray) {
    val size get() = xs.size

    /** The screen area the firmware drew this gesture's track over, padded by [pad]. */
    fun trackArea(pad: Int): ScreenArea {
        var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
        for (i in 0 until size) {
            if (xs[i] < l) l = xs[i]; if (xs[i] > r) r = xs[i]
            if (ys[i] < t) t = ys[i]; if (ys[i] > b) b = ys[i]
        }
        return ScreenArea(l.toInt() - pad, t.toInt() - pad, r.toInt() + pad, b.toInt() + pad)
    }
}

/** What the editor receives from the Onyx pen. Always called on the main thread. */
interface OnyxPenListener {
    /** Pen touched down: the tool in use now applies to the whole gesture. */
    fun onGestureBegin(eraserTip: Boolean)
    fun onGesture(g: RawGesture, eraserTip: Boolean)
}

/** Live pen style the firmware draws while the pen moves. */
data class LiveStyle(val style: Int, val widthPx: Float, val color: Int) {
    companion object {
        fun pencil(widthPx: Float) = LiveStyle(StrokeStyle.PENCIL, widthPx, 0xFF000000.toInt())
        fun eraser(widthPx: Float) = LiveStyle(StrokeStyle.MARKER, widthPx, 0xFF888888.toInt())
    }
}

/**
 * The Onyx TouchHelper for one host view: [PenDevice] switches for [RawDrawingController], plus
 * pen events delivered to [listener]. The only class that talks to TouchHelper.
 *
 * @param area raw drawing's limit rect (the page on screen) and exclude rects (toolbar, buttons),
 *   in host-view pixels, read each time a session opens.
 */
class OnyxPen(
    private val hostView: View,
    private val listener: OnyxPenListener,
    private val area: () -> Pair<Rect, List<Rect>>,
) : PenDevice {
    private val main = Handler(Looper.getMainLooper())

    private val callback = object : RawInputCallback() {
        override fun onBeginRawDrawing(b: Boolean, p: TouchPoint?) { main.post { listener.onGestureBegin(false) } }
        override fun onEndRawDrawing(b: Boolean, p: TouchPoint?) = Unit
        override fun onRawDrawingTouchPointMoveReceived(p: TouchPoint?) = Unit
        override fun onRawDrawingTouchPointListReceived(list: TouchPointList?) { deliver(list, eraserTip = false) }

        override fun onBeginRawErasing(b: Boolean, p: TouchPoint?) { main.post { listener.onGestureBegin(true) } }
        override fun onEndRawErasing(b: Boolean, p: TouchPoint?) = Unit
        override fun onRawErasingTouchPointMoveReceived(p: TouchPoint?) = Unit
        override fun onRawErasingTouchPointListReceived(list: TouchPointList?) { deliver(list, eraserTip = true) }
    }

    private val helper: TouchHelper = TouchHelper.create(hostView, callback)

    /** Style applied whenever the pen comes on (after resetPenDefaults) or the tool changes. */
    var style: LiveStyle = LiveStyle.pencil(3f)

    private fun deliver(list: TouchPointList?, eraserTip: Boolean) {
        val pts = list?.points ?: return
        if (pts.isEmpty()) return
        val n = pts.size
        val max = Onyx.maxPressure
        val g = RawGesture(
            FloatArray(n) { pts[it].x }, FloatArray(n) { pts[it].y },
            FloatArray(n) { (pts[it].pressure / max).coerceIn(0f, 1f) }, LongArray(n) { pts[it].timestamp },
        )
        main.post { listener.onGesture(g, eraserTip) }
    }

    fun applyStyle() = timed("setStroke(${style.style}, ${style.widthPx})") {
        helper.setStrokeStyle(style.style)
        helper.setStrokeWidth(style.widthPx)
        helper.setStrokeColor(style.color)
    }

    override fun setDrawingEnabled(enabled: Boolean) = timed("setRawDrawingEnabled($enabled)") { helper.setRawDrawingEnabled(enabled) }
    override fun setRenderEnabled(enabled: Boolean) = timed("setRawDrawingRenderEnabled($enabled)") { helper.setRawDrawingRenderEnabled(enabled) }
    override fun setInputEnabled(enabled: Boolean) = timed("setRawInputReaderEnable($enabled)") { helper.setRawInputReaderEnable(enabled) }
    override fun resetPenDefaults() = timed("resetPenDefaultRawDrawing") { helper.resetPenDefaultRawDrawing() }

    override fun openSession() {
        val (limit, excludes) = area()
        val exclude = excludes.filter { !it.isEmpty }
        timed("openRawDrawing(limit=$limit, exclude=$exclude)") {
            helper.debugLog(false)
            // closeRawDrawing drops the host view; bind it again before every open (as Onyx's demo does).
            helper.bindHostView(hostView, callback)
            helper.setLimitRect(mutableListOf(limit)).setExcludeRect(exclude).openRawDrawing()
        }
    }

    override fun closeSession() = timed("closeRawDrawing") { helper.closeRawDrawing() }

    private inline fun timed(call: String, block: () -> Unit) {
        val start = System.nanoTime()
        try {
            block()
        } catch (t: Throwable) {
            Log.w(TAG, "$call failed: $t")
            return
        }
        Log.d(TAG, "$call: %.1f ms".format((System.nanoTime() - start) / 1e6))
    }

    companion object {
        private const val TAG = "RawDrawing"

        /** Null when this device has no usable Onyx pen. */
        fun createOrNull(hostView: View, listener: OnyxPenListener, area: () -> Pair<Rect, List<Rect>>): OnyxPen? {
            if (!Onyx.available) return null
            return try {
                OnyxPen(hostView, listener, area)
            } catch (t: Throwable) {
                Log.w(TAG, "TouchHelper.create failed: $t")
                null
            }
        }
    }
}

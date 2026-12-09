/*
 * Parts adapted from Notable (https://github.com/ethran/notable), editor/utils/einkHelper.kt and
 * editor/canvas/SurfaceWriter.kt, GPLv3.
 */
package com.jingjeryen.booxnoter.pen

import android.app.Application
import android.os.Build
import android.util.Log
import android.view.View
import com.onyx.android.sdk.api.device.epd.EpdController
import com.onyx.android.sdk.api.device.epd.UpdateMode
import com.onyx.android.sdk.rx.RxManager
import com.onyx.android.sdk.utils.DeviceInfoUtil
import com.onyx.android.sdk.utils.ResManager
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Every direct use of the Onyx device SDK outside the pen itself. Each call is guarded: the SDK is
 * unreliable across firmware versions, and none of it exists on non-BOOX devices.
 */
object Onyx {
    private const val TAG = "Onyx"

    /** A BOOX with the pen SDK on the classpath. */
    val available: Boolean by lazy {
        val maker = "ONYX".equals(Build.MANUFACTURER, true) || "ONYX".equals(Build.BRAND, true)
        maker && runCatching { Class.forName("com.onyx.android.sdk.pen.TouchHelper") }.isSuccess
    }

    /** Once, from Application.onCreate. */
    fun init(app: Application) {
        if (!available) return
        guard("hidden API exemption") { HiddenApiBypass.setHiddenApiExemptions("") }
        guard("RxManager") { RxManager.Builder.initAppContext(app) }
        guard("ResManager") { ResManager.init(app) }
    }

    val isColorDevice: Boolean by lazy {
        available && (guard("isColorDevice") { DeviceInfoUtil.isColorDevice() } ?: false)
    }

    /** Raw digitizer pressure maximum, to normalise TouchPoint.pressure to 0..1. */
    val maxPressure: Float by lazy {
        val m = if (available) guard("maxPressure") { EpdController.getMaxTouchPressure() } ?: 0f else 0f
        if (m > 0f) m else 4096f
    }

    /** The canvas view's refresh mode for handwriting; called when its surface is created. */
    fun prepareSurface(view: View) {
        if (!available) return
        val ok = guard("HAND_WRITING_REPAINT_MODE") { EpdController.setViewDefaultUpdateMode(view, UpdateMode.HAND_WRITING_REPAINT_MODE) } ?: false
        if (!ok) guard("REGAL") { EpdController.setViewDefaultUpdateMode(view, UpdateMode.REGAL) }
        guard("enablePost") { EpdController.enablePost(1) }
    }

    /**
     * enablePost(0)+enablePost(1) before a post forces it through to the panel even while raw
     * drawing has the screen frozen (a bare unlockCanvasAndPost is swallowed).
     */
    fun beginForcedPost() {
        guard("enablePost(0/1)") { EpdController.enablePost(0); EpdController.enablePost(1) }
    }

    /** Full-screen GC refresh: the black-white flash that clears ghosting. */
    fun fullRefresh(view: View) {
        if (!available) return
        guard("refreshScreen(GC)") { EpdController.refreshScreen(view, UpdateMode.GC) }
            ?: guard("repaintEveryThing(GC)") { EpdController.repaintEveryThing(UpdateMode.GC) }
    }

    /**
     * An ordinary view (the toolbar) changed while raw drawing may have the screen frozen: its next
     * frame would wait until something else unfreezes it, so a tapped button lagged behind. Opens
     * the gate like [beginForcedPost]; [endForcedPost] on the view once that frame is drawn.
     */
    fun beginViewPost() {
        if (!available) return
        beginForcedPost()
    }

    /** After a forced post: lets the EPD apply the pushed region. */
    fun endForcedPost(view: View) {
        guard("resetViewUpdateMode") { EpdController.resetViewUpdateMode(view) }
    }

    private inline fun <T> guard(what: String, block: () -> T): T? = try {
        block()
    } catch (t: Throwable) {
        Log.w(TAG, "$what failed: $t")
        null
    }
}

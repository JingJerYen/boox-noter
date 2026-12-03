/*
 * Ported from Notable (https://github.com/ethran/notable), editor/canvas/RawDrawingController.kt,
 * GPLv3. Simplified for fixed pages: no scrolling/zooming and no QuickNav previews.
 * The timing rules and the measured settle times are Notable's.
 */
package com.jingjeryen.booxnoter.pen

import kotlin.math.max
import kotlin.math.min

/** An area of the surface in screen pixels (Android's Rect, without the Android dependency). */
data class ScreenArea(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun union(o: ScreenArea) = ScreenArea(min(left, o.left), min(top, o.top), max(right, o.right), max(bottom, o.bottom))
    override fun toString() = "[$left,$top][$right,$bottom]"
}

/** The raw-drawing switches of one Onyx TouchHelper (see [OnyxPenDevice]). */
interface PenDevice {
    /** `setRawDrawingEnabled`: input and render together; false also clears the firmware layer. */
    fun setDrawingEnabled(enabled: Boolean)

    /** `isRawDrawingRenderEnabled =`. */
    fun setRenderEnabled(enabled: Boolean)

    /** `setRawInputReaderEnable`. */
    fun setInputEnabled(enabled: Boolean)

    /** `resetPenDefaultRawDrawing`. Clears the pen style, so it is configured again after. */
    fun resetPenDefaults()

    /** Binds the host view and opens a session over the current drawing area; render and input start off. */
    fun openSession()

    /** `closeRawDrawing`: every setter is a no-op until the next [openSession]. */
    fun closeSession()
}

/** Runs actions later on the main thread. */
interface MainTimer {
    val nowMillis: Long
    /** Runs [action] after [delayMillis]; the returned function cancels it. */
    fun schedule(delayMillis: Long, action: () -> Unit): () -> Unit
}

/**
 * Owns one canvas surface on BOOX: what the panel shows and whether the Onyx pen draws.
 * Events only record what is wanted and call [applyState]. Only [applyState] writes the surface or
 * switches the pen, so these rules hold whatever the order of events:
 *
 * - The pen is on or off as a whole (input and firmware render together), and no page write runs
 *   under it. A write while the pen is on turns it off; it comes back [postSettleMillis] after the
 *   last post (with less, the post is lost along with the firmware's ink — measured on a BOOX).
 * - An erase commit pushes the erased area and the strokes only the firmware shows, exits raw
 *   drawing, and keeps the pen off for [eraseSettleMillis].
 * - A failed write keeps its area stale and the pen off. It is retried every [RECOVERY_MS], at most
 *   [RECOVERY_ATTEMPTS] times, then the pen comes back anyway.
 * - Without a session nothing is written; a new session shows the whole page.
 *
 * @param drawingWanted whether the pen should draw now (window focused, no dialog open).
 * @param configurePen pen style for the current tool; run after every [PenDevice.resetPenDefaults].
 * @param postToSurface draws an area (null: all) of the page bitmap and posts it; returns whether
 *   it was posted. Forced: the post reaches the panel while raw drawing owns the screen.
 */
class RawDrawingController(
    private val pen: PenDevice,
    private val drawingWanted: () -> Boolean,
    private val configurePen: () -> Unit,
    private val postToSurface: (area: ScreenArea?, force: Boolean) -> Boolean,
    private val timer: MainTimer,
    private val postSettleMillis: () -> Long,
    private val eraseSettleMillis: (areaErase: Boolean) -> Long,
    private val log: (String) -> Unit = {},
    /** Full-panel refresh (a GC flash that clears e-ink ghosting); runs with the pen off. */
    private val panelRefresh: () -> Unit = {},
    private val panelRefreshSettleMillis: Long = 700,
) {
    private var sessionOpen = false

    /** The pen draws: input and render on (what the SDK was last told). */
    var enabled = false
        private set

    /** Page area not known to be on the panel; null: none. */
    private var pageStale: Stale? = null

    /** Strokes drawn since raw drawing was last exited: only the firmware shows them. */
    private var firmwareInk: ScreenArea? = null

    private var penOffUntil = 0L
    private var panelRefreshPending = false
    private var failures = 0
    private var failedThisPass = false
    private var cancelWake: (() -> Unit)? = null
    private val steps = mutableListOf<String>()

    // --- Events ---

    /** The surface was created or resized, or the toolbar moved: a new session over the new area. */
    fun rebuildSession() {
        pen.setDrawingEnabled(false)
        pen.closeSession()
        pen.openSession()
        sessionOpen = true
        enabled = false
        newSurface()
        steps += "session opened"
        applyState("session rebuilt")
    }

    /** The surface was destroyed. Nothing is written until [rebuildSession]. */
    fun closeSession() {
        pen.setDrawingEnabled(false)
        pen.closeSession()
        sessionOpen = false
        enabled = false
        newSurface()
        steps += "session closed"
        applyState("session closed")
    }

    /** [drawingWanted] may have changed (a dialog, focus): applies it and shows the whole page again. */
    fun drawingConditionsChanged() {
        markPage(Stale.Whole)
        applyState("drawing conditions changed")
    }

    /** The pen style should change (another tool): applied right away if the pen is on. */
    fun toolChanged() {
        if (enabled) configurePen()
    }

    /**
     * The user asked to clear ghosting: pen off, whole page posted, then a full-panel refresh,
     * and the pen comes back once that flash has settled.
     */
    fun refreshPanel() {
        panelRefreshPending = true
        markPage(Stale.Whole)
        applyState("panel refresh")
    }

    /** Shows [area] of the page (null: all of it). */
    fun showPage(area: ScreenArea?) {
        markPage(Stale.of(area))
        applyState("show page")
    }

    /**
     * Commits an erase over [area] (null: all): block input, push the erased area while frozen,
     * exit raw drawing (which clears the eraser track or scribble ink), and keep the pen off while
     * the panel settles. Call after the page bitmap is repainted.
     */
    fun commitErase(area: ScreenArea?, areaErase: Boolean) {
        if (enabled) {
            applyState("erase commit", PendingErase(area, eraseSettleMillis(areaErase)))
        } else {
            markPage(Stale.of(area))
            applyState("erase commit")
        }
    }

    /** A pen stroke over [area] is in the page bitmap. With the pen on, the firmware already shows it. */
    fun strokeDrawn(area: ScreenArea) {
        if (enabled) {
            firmwareInk = firmwareInk?.union(area) ?: area
        } else {
            markPage(Stale.Part(area))
            applyState("stroke")
        }
    }

    // --- Every write and every pen switch ---

    private fun applyState(trigger: String, erase: PendingErase? = null) {
        cancelWake?.invoke()
        cancelWake = null
        failedThisPass = false
        var wake: Long? = null
        if (sessionOpen) {
            erase?.let { commitPendingErase(it) }
            if (enabled && !penAllowed()) turnPenOff()
            if (enabled && pageStale != null) {
                turnPenOff()
                holdPenFor(postSettleMillis())
            }
            writePage()
            if (panelRefreshPending && pageStale == null && !enabled) {
                panelRefreshPending = false
                panelRefresh()
                holdPenFor(panelRefreshSettleMillis)
                steps += "panel refreshed"
            }
            val pageReadyOrRetriesExhausted = pageStale == null || failures > RECOVERY_ATTEMPTS
            if (!enabled && penAllowed() && pageReadyOrRetriesExhausted) turnPenOn()
            wake = scheduleWake()
        }
        if (steps.isNotEmpty()) {
            log("$trigger: ${steps.joinToString("; ")} -> ${state(wake)}")
            steps.clear()
        }
    }

    private fun penAllowed() = timer.nowMillis >= penOffUntil && drawingWanted()

    private fun commitPendingErase(erase: PendingErase) {
        val area = erase.area?.let { erased -> firmwareInk?.union(erased) ?: erased }
        pen.setInputEnabled(false)
        val pushed = write(area, force = true)
        if (!pushed) markPage(Stale.of(area))
        exitRawDrawing()
        holdPenFor(erase.settleMillis)
        steps += "erase commit ${area ?: "whole"} (${if (pushed) "pushed" else "push FAILED"}), settle ${erase.settleMillis} ms"
    }

    /** Freezes the render, shows the whole page, then exits raw drawing: no stroke blinks. */
    private fun turnPenOff() {
        pen.setRenderEnabled(false)
        markPage(Stale.Whole)
        writePage()
        exitRawDrawing()
        steps += "pen off"
    }

    private fun exitRawDrawing() {
        pen.setDrawingEnabled(false)
        enabled = false
        firmwareInk = null
    }

    private fun turnPenOn() {
        pen.resetPenDefaults()
        configurePen()
        pen.setInputEnabled(true)
        pen.setRenderEnabled(true)
        enabled = true
        steps += "pen on"
    }

    private fun writePage() {
        val stale = pageStale ?: return
        if (failedThisPass) return
        val afterFailure = failures > 0
        if (!write(stale.area, force = false)) {
            steps += "page post FAILED ${stale.area ?: "whole"}"
            return
        }
        pageStale = null
        if (afterFailure || timer.nowMillis < penOffUntil) holdPenFor(postSettleMillis())
        steps += "page posted ${stale.area ?: "whole"}"
    }

    private fun holdPenFor(millis: Long) {
        penOffUntil = max(penOffUntil, timer.nowMillis + millis)
    }

    private fun newSurface() {
        firmwareInk = null
        failures = 0
        markPage(Stale.Whole)
    }

    private fun write(area: ScreenArea?, force: Boolean): Boolean {
        val ok = postToSurface(area, force)
        if (ok) failures = 0
        else if (!failedThisPass) { failures++; failedThisPass = true }
        return ok
    }

    private fun markPage(stale: Stale) { pageStale = pageStale with stale }

    private fun scheduleWake(): Long? {
        val now = timer.nowMillis
        val holdEnd = penOffUntil.takeIf { it > now }
        val retryAt = (now + RECOVERY_MS).takeIf { pageStale != null && failures in 1..RECOVERY_ATTEMPTS }
        val next = listOfNotNull(holdEnd, retryAt).minOrNull() ?: return null
        cancelWake = timer.schedule(next - now) {
            cancelWake = null
            applyState("timer")
        }
        return next
    }

    private fun state(wake: Long?): String {
        val now = timer.nowMillis
        return "pen=${if (enabled) "on" else "off"}, wanted=${drawingWanted()}, hold=${max(0L, penOffUntil - now)} ms, " +
            "open=$sessionOpen, stale=${pageStale ?: "none"}, failures=$failures, wake=${wake?.let { "in ${it - now} ms" } ?: "none"}"
    }

    private class PendingErase(val area: ScreenArea?, val settleMillis: Long)

    private sealed interface Stale {
        val area: ScreenArea?

        data object Whole : Stale { override val area: ScreenArea? get() = null }
        data class Part(override val area: ScreenArea) : Stale

        companion object {
            fun of(area: ScreenArea?): Stale = area?.let { Part(it) } ?: Whole
        }
    }

    private infix fun Stale?.with(other: Stale): Stale = when {
        this == null -> other
        this is Stale.Part && other is Stale.Part -> Stale.Part(area.union(other.area))
        else -> Stale.Whole
    }

    companion object {
        const val RECOVERY_MS = 500L
        const val RECOVERY_ATTEMPTS = 5

        /** Notable's measurements: a post needs this long to reach the panel before the pen comes back. */
        fun postSettleMillis(colorDevice: Boolean): Long = if (colorDevice) 500 else 300

        /** Pen off after an erase commit: 150 ms for a stroke erase, 500 ms for area/scribble erase. */
        fun eraseSettleMillis(areaErase: Boolean): Long = if (areaErase) 500 else 150
    }
}

package com.jingjeryen.booxnoter.pen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Event sequences of the pen/surface controller against a fake pen, surface and clock. */
class RawDrawingControllerTest {

    private class FakeTimer : MainTimer {
        override var nowMillis = 1_000L
        private val pending = mutableListOf<Pair<Long, () -> Unit>>()
        override fun schedule(delayMillis: Long, action: () -> Unit): () -> Unit {
            val e = (nowMillis + delayMillis) to action
            pending += e
            return { pending.remove(e) }
        }
        fun advance(ms: Long) {
            val target = nowMillis + ms
            while (true) {
                val next = pending.filter { it.first <= target }.minByOrNull { it.first } ?: break
                pending.remove(next)
                nowMillis = next.first
                next.second()
            }
            nowMillis = target
        }
    }

    private val calls = mutableListOf<String>()
    private val posts = mutableListOf<String>()
    private var wanted = true
    private var surfaceOk = true
    private val timer = FakeTimer()

    private val pen = object : PenDevice {
        override fun setDrawingEnabled(enabled: Boolean) { calls += "drawing=$enabled" }
        override fun setRenderEnabled(enabled: Boolean) { calls += "render=$enabled" }
        override fun setInputEnabled(enabled: Boolean) { calls += "input=$enabled" }
        override fun resetPenDefaults() { calls += "reset" }
        override fun openSession() { calls += "open" }
        override fun closeSession() { calls += "close" }
    }

    private val c = RawDrawingController(
        pen = pen,
        drawingWanted = { wanted },
        configurePen = { calls += "configure" },
        postToSurface = { area, force ->
            posts += "${area ?: "whole"}${if (force) " forced" else ""}"
            surfaceOk
        },
        timer = timer,
        postSettleMillis = { 300 },
        eraseSettleMillis = { if (it) 500 else 150 },
        panelRefresh = { calls += "GC" },
        panelRefreshSettleMillis = 700,
    )

    private val a = ScreenArea(10, 10, 50, 50)

    @Test
    fun newSessionPostsPageThenEnablesPen() {
        c.rebuildSession()
        assertEquals(listOf("whole"), posts)
        assertTrue(c.enabled)
        assertEquals(listOf("reset", "configure", "input=true", "render=true"), calls.takeLast(4))
    }

    @Test
    fun strokeUnderPenIsNotPosted() {
        c.rebuildSession(); posts.clear()
        c.strokeDrawn(a)
        assertTrue(posts.isEmpty())
        assertTrue(c.enabled)
    }

    @Test
    fun pageChangeTurnsPenOffAndBackAfterSettle() {
        c.rebuildSession(); posts.clear(); calls.clear()
        c.showPage(null)
        assertFalse(c.enabled)
        assertEquals("render=false", calls.first())
        assertEquals(listOf("whole"), posts)
        timer.advance(299)
        assertFalse("pen must stay off until the post has settled", c.enabled)
        timer.advance(1)
        assertTrue(c.enabled)
    }

    @Test
    fun eraseCommitForcesPushOfErasedAreaAndFirmwareInk() {
        c.rebuildSession(); posts.clear(); calls.clear()
        c.strokeDrawn(ScreenArea(100, 100, 120, 120))
        c.commitErase(a, areaErase = false)
        assertEquals(listOf("[10,10][120,120] forced"), posts)
        assertEquals(listOf("input=false", "drawing=false"), calls.take(2))
        assertFalse(c.enabled)
        timer.advance(149); assertFalse(c.enabled)
        timer.advance(1); assertTrue(c.enabled)
    }

    @Test
    fun scribbleEraseSettlesLonger() {
        c.rebuildSession()
        c.commitErase(a, areaErase = true)
        timer.advance(499); assertFalse(c.enabled)
        timer.advance(1); assertTrue(c.enabled)
    }

    @Test
    fun dialogKeepsPenOff() {
        c.rebuildSession()
        wanted = false
        c.drawingConditionsChanged()
        assertFalse(c.enabled)
        timer.advance(10_000)
        assertFalse(c.enabled)
        wanted = true
        c.drawingConditionsChanged()
        timer.advance(300)
        assertTrue(c.enabled)
    }

    @Test
    fun failedWritesRetryThenGiveUpAndEnablePen() {
        surfaceOk = false
        c.rebuildSession()
        assertFalse(c.enabled)
        timer.advance(RawDrawingController.RECOVERY_MS * (RawDrawingController.RECOVERY_ATTEMPTS + 1))
        assertTrue("pen must not stay off forever", c.enabled)
        assertEquals(RawDrawingController.RECOVERY_ATTEMPTS + 1, posts.size)
    }

    @Test
    fun panelRefreshPostsPageThenFlashesWithPenOff() {
        c.rebuildSession(); posts.clear(); calls.clear()
        c.refreshPanel()
        // Pen off (render frozen, page posted, raw drawing exited) before the flash.
        assertEquals(listOf("render=false", "drawing=false", "GC"), calls)
        assertEquals(listOf("whole"), posts)
        timer.advance(699); assertFalse(c.enabled)
        timer.advance(1); assertTrue(c.enabled)
        assertEquals(1, calls.count { it == "GC" })
    }

    @Test
    fun closedSessionWritesNothing() {
        c.rebuildSession(); c.closeSession(); posts.clear()
        c.showPage(a)
        assertTrue(posts.isEmpty())
        assertFalse(c.enabled)
    }
}

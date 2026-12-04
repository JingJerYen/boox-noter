package com.jingjeryen.booxnoter.core

import com.jingjeryen.booxnoter.core.TestStrokes.line
import com.jingjeryen.booxnoter.core.TestStrokes.page
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PartialEraserTest {
    @Test
    fun cuttingTheMiddleLeavesTwoPieces() {
        val s = line(100f, 500f, 500f, 500f)
        val p = page(s)
        val edit = assertNotNull(PartialEraser.erase(p, floatArrayOf(300f, 300f), floatArrayOf(450f, 550f), radius = 10f, nowMs = 9_000L))
        assertEquals(listOf(s), edit.removed)
        assertEquals(2, edit.added.size)
        val (left, right) = edit.added.sortedBy { it.xs[0] }
        assertTrue(left.xs.last() < 300f - 10f && right.xs.first() > 300f + 10f)
        assertTrue(left.xs.first() <= 101f && right.xs.last() >= 499f)
        // New ids, created at the erase, own times start at 0.
        assertTrue(edit.added.none { it.id == s.id })
        assertTrue(edit.added.all { it.createdAt == 9_000L && it.ts[0] == 0 })
    }

    @Test
    fun undoRestoresTheWholeStroke() {
        val s = line(100f, 500f, 500f, 500f)
        val ed = PageEditor(page(s))
        ed.apply(PartialEraser.erase(ed.page, floatArrayOf(300f), floatArrayOf(500f), radius = 10f, nowMs = 1L)!!)
        assertEquals(2, ed.page.count)
        ed.undo()
        assertEquals(listOf(s.id), ed.page.all.map { it.id })
    }

    @Test
    fun erasingAnEndShortensTheStroke() {
        val s = line(100f, 500f, 500f, 500f)
        val edit = PartialEraser.erase(page(s), floatArrayOf(520f, 480f), floatArrayOf(500f, 500f), radius = 10f, nowMs = 1L)!!
        assertEquals(1, edit.added.size)
        assertTrue(edit.added[0].xs.last() < 470f && edit.added[0].xs.first() <= 101f)
    }

    @Test
    fun missingEverythingIsNoEdit() {
        assertNull(PartialEraser.erase(page(line(100f, 500f, 500f, 500f)), floatArrayOf(300f), floatArrayOf(800f), radius = 10f, nowMs = 1L))
    }

    @Test
    fun erasingAllOfAStrokeLeavesNoPieces() {
        val s = line(100f, 500f, 140f, 500f)
        val edit = PartialEraser.erase(page(s), floatArrayOf(90f, 150f), floatArrayOf(500f, 500f), radius = 10f, nowMs = 1L)!!
        assertEquals(listOf(s), edit.removed)
        assertTrue(edit.added.isEmpty())
    }
}

class StrokeCopiesTest {
    @Test
    fun pastedCopiesAreNewStrokesCreatedNow() {
        val s = line(100f, 100f, 200f, 100f)
        val c = StrokeCopies.forPaste(listOf(s), nowMs = 5_000L, dx = 30f, dy = 40f).single()
        assertTrue(c.id != s.id)
        assertEquals(5_000L, c.createdAt)
        assertEquals(130f, c.xs[0], 1e-3f); assertEquals(140f, c.ys[0], 1e-3f)
        assertEquals(s.width, c.width, 1e-6f)
        assertTrue(s.ts.contentEquals(c.ts))
    }
}

class SelectionFrameTest {
    private val strokes = listOf(line(100f, 100f, 300f, 100f), line(100f, 200f, 300f, 200f))

    @Test
    fun frameSurroundsTheSelectionWithPadding() {
        val f = SelectionFrame.around(strokes)
        val b = f.bounds
        assertTrue(b.left < 100f && b.right > 300f && b.top < 100f && b.bottom > 200f)
        assertTrue(f.contains(200f, 150f))
        assertTrue(!f.contains(500f, 150f))
        assertEquals(0, f.cornerAt(b.left + 3f, b.top - 3f, tolerance = 20f))
        assertEquals(-1, f.cornerAt(200f, 150f, tolerance = 20f))
    }

    @Test
    fun rotateHandleSitsAboveTheTopEdge() {
        val f = SelectionFrame.around(strokes)
        val (hx, hy) = f.rotateHandle(60f)
        assertEquals(f.centerX, hx, 0.5f)
        assertEquals(f.bounds.top - 60f, hy, 0.5f)
    }

    @Test
    fun dragsProduceTheExpectedTransforms() {
        val move = SelectionDrag.move(10f, 10f, 40f, 50f)
        assertEquals(130f, move.mapX(100f, 100f), 1e-3f); assertEquals(140f, move.mapY(100f, 100f), 1e-3f)

        // Dragging a corner twice as far from the centre doubles the size about the centre.
        val scale = SelectionDrag.scale(200f, 150f, 300f, 150f, 400f, 150f)
        assertEquals(2f, scale.scale, 1e-4f)
        assertEquals(200f, scale.mapX(200f, 150f), 1e-3f)

        // A quarter turn about the centre: the point to the right ends up below (y grows downward).
        val rot = SelectionDrag.rotate(200f, 150f, 300f, 150f, 200f, 250f)
        assertEquals(200f, rot.mapX(300f, 150f), 1e-2f); assertEquals(250f, rot.mapY(300f, 150f), 1e-2f)

        val f = SelectionFrame.around(strokes).mapped(rot)
        val (hx, hy) = f.rotateHandle(60f)
        assertTrue(abs(hy - f.centerY) < 1f && hx > f.centerX) // the top edge now faces right
    }

    @Test
    fun replaceKeepsIdsAndUndoes() {
        val ed = PageEditor(TestStrokes.page(*strokes.toTypedArray()))
        val m = SelectionDrag.move(0f, 0f, 50f, 0f)
        val after = strokes.map { it.transformed(m) }
        ed.apply(PageEdit.Replace(strokes, after))
        assertEquals(150f, ed.page[strokes[0].id]!!.xs[0], 1e-3f)
        ed.undo()
        assertEquals(100f, ed.page[strokes[0].id]!!.xs[0], 1e-3f)
    }
}

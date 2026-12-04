package com.jingjeryen.booxnoter

import android.content.Context
import android.content.Intent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ApplicationProvider
import com.jingjeryen.booxnoter.core.Box
import com.jingjeryen.booxnoter.editor.EditorActivity
import com.jingjeryen.booxnoter.editor.Icon
import com.jingjeryen.booxnoter.editor.PageCanvasView
import com.jingjeryen.booxnoter.storage.LibraryDb
import com.jingjeryen.booxnoter.storage.NotebookDb
import com.jingjeryen.booxnoter.storage.Storage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/** M3 on the fallback input path: lasso a stroke, drag it, then cut another in two with the partial eraser. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w1404dp-h1872dp-mdpi")
class LassoEditorTest {

    private fun flushIo() { App.io.submit {}.get(10, TimeUnit.SECONDS) }

    private fun EditorActivity.line(x0: Float, y0: Float, x1: Float, y1: Float, t0: Long) {
        onPenDown(x0, y0, 0.6f, t0, eraserTip = false)
        for (i in 1..20) onPenMove(x0 + (x1 - x0) * i / 20, y0 + (y1 - y0) * i / 20, 0.6f, t0 + i * 8L)
        onPenUp(t0 + 170)
    }

    private fun EditorActivity.loop(l: Float, t: Float, r: Float, b: Float, t0: Long) {
        val pts = listOf(l to t, r to t, r to b, l to b, l to t)
        onPenDown(l, t, 1f, t0, eraserTip = false)
        var time = t0
        for (k in 1 until pts.size) {
            val (xa, ya) = pts[k - 1]; val (xb, yb) = pts[k]
            for (j in 1..10) { time += 5; onPenMove(xa + (xb - xa) * j / 10, ya + (yb - ya) * j / 10, 1f, time) }
        }
        onPenUp(time + 5)
    }

    private fun findCanvas(v: View): PageCanvasView? = when (v) {
        is PageCanvasView -> v
        is ViewGroup -> (0 until v.childCount).firstNotNullOfOrNull { findCanvas(v.getChildAt(it)) }
        else -> null
    }

    private fun findPasteButton(v: View): android.widget.TextView? = when {
        v is android.widget.TextView && v.visibility == View.VISIBLE && v.text.startsWith("貼上") -> v
        v is ViewGroup -> (0 until v.childCount).firstNotNullOfOrNull { findPasteButton(v.getChildAt(it)) }
        else -> null
    }

    /** View coordinates of a page point. */
    private fun PageCanvasView.viewPoint(x: Float, y: Float): Pair<Float, Float> {
        val r = viewRect(Box(x, y, x, y))
        return r.exactCenterX() to r.exactCenterY()
    }

    private fun PageCanvasView.drag(x0: Float, y0: Float, x1: Float, y1: Float) {
        val (vx0, vy0) = viewPoint(x0, y0); val (vx1, vy1) = viewPoint(x1, y1)
        val down = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, vx0, vy0, 0)
        onTouchEvent(down)
        for (i in 1..5) {
            val ev = MotionEvent.obtain(0L, i * 20L, MotionEvent.ACTION_MOVE, vx0 + (vx1 - vx0) * i / 5, vy0 + (vy1 - vy0) * i / 5, 0)
            onTouchEvent(ev); ev.recycle()
        }
        val up = MotionEvent.obtain(0L, 120L, MotionEvent.ACTION_UP, vx1, vy1, 0)
        onTouchEvent(up)
        down.recycle(); up.recycle()
    }

    private fun strokes(id: String) = NotebookDb.open(Storage.notebookFile(id)).use { db -> db.pages().flatMap { db.strokes(it.id) } }

    @Test
    fun lassoMovesAStrokeAndPartialEraseSplitsAnother() {
        Storage.accessOverride = true
        LibraryDb.resetForTests() // a connection left open by another test's sandbox is unusable here
        ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("editor", Context.MODE_PRIVATE)
            .edit().putBoolean("partialEraser", true).commit()
        val nb = LibraryDb.get().create("lasso")
        val intent = Intent(ApplicationProvider.getApplicationContext(), EditorActivity::class.java)
            .putExtra(EditorActivity.EXTRA_ID, nb.id)
        val ctl = Robolectric.buildActivity(EditorActivity::class.java, intent).setup()
        val a = ctl.get()
        val canvas = findCanvas(a.window.decorView)!!

        a.line(200f, 400f, 600f, 400f, 1_000)
        a.line(200f, 800f, 600f, 800f, 2_000)
        flushIo()
        val first = strokes(nb.id).minByOrNull { it.ys[0] }!!

        // Lasso the first line, then drag it 100 units down.
        a.onButtonUp(Icon.LASSO, heldMs = 50)
        a.loop(150f, 350f, 650f, 450f, t0 = 3_000)
        canvas.drag(400f, 400f, 400f, 500f)
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        flushIo()
        val moved = strokes(nb.id).first { it.id == first.id }
        assertEquals(500f, moved.ys[0], 2f)
        assertEquals(2, strokes(nb.id).size)

        // Copy (the selection's 複製 button), then the paste button at the page's corner pastes a copy.
        assertTrue(findPasteButton(a.window.decorView) == null)
        val actionsField = EditorActivity::class.java.getDeclaredField("selectionActions").apply { isAccessible = true }
        val actions = actionsField.get(a) as com.jingjeryen.booxnoter.editor.LassoSelection.Actions
        actions.copy(listOf(moved))
        val paste = findPasteButton(a.window.decorView)!!
        assertEquals("貼上 1 筆", paste.text.toString())
        paste.performClick()
        flushIo()
        assertEquals(3, strokes(nb.id).size)
        a.onButtonUp(Icon.UNDO, heldMs = 50) // undo the paste
        flushIo()
        assertEquals(2, strokes(nb.id).size)
        paste.performLongClick() // forget the copy: the button goes away
        assertTrue(findPasteButton(a.window.decorView) == null)

        // Latch the eraser (ends the selection) and wipe across the middle of the second line.
        a.onButtonDown(Icon.ERASER); a.onButtonUp(Icon.ERASER, heldMs = 80)
        a.onPenDown(400f, 770f, 0.5f, 5_000, eraserTip = false)
        a.onPenMove(400f, 830f, 0.5f, 5_050)
        a.onPenUp(5_100)
        flushIo()
        val after = strokes(nb.id)
        assertEquals(3, after.size) // moved line + two halves
        assertTrue(after.count { it.ys[0] in 790f..810f } == 2)

        // One undo restores the whole second line.
        a.onButtonUp(Icon.UNDO, heldMs = 50)
        flushIo()
        assertEquals(2, strokes(nb.id).size)

        ShadowLooper.idleMainLooper(4, TimeUnit.SECONDS)
        ctl.pause().stop().destroy()
    }
}

package com.jingjeryen.booxnoter

import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.jingjeryen.booxnoter.editor.EditorActivity
import com.jingjeryen.booxnoter.editor.Icon
import com.jingjeryen.booxnoter.storage.LibraryDb
import com.jingjeryen.booxnoter.storage.NotebookDb
import com.jingjeryen.booxnoter.storage.Storage
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/**
 * End-to-end on the fallback input path: open a notebook, write, erase, scribble-erase, undo and
 * add a page through the editor's own callbacks, then check what reached the .bnote file.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w1404dp-h1872dp-mdpi")
class EditorSmokeTest {

    private fun flushIo() {
        App.io.submit {}.get(10, TimeUnit.SECONDS)
    }

    private fun EditorActivity.line(x0: Float, y0: Float, x1: Float, y1: Float, t0: Long) {
        onPenDown(x0, y0, 0.6f, t0, eraserTip = false)
        for (i in 1..20) onPenMove(x0 + (x1 - x0) * i / 20, y0 + (y1 - y0) * i / 20, 0.6f, t0 + i * 8L)
        onPenUp(t0 + 170)
    }

    private fun EditorActivity.zigzag(x0: Float, y0: Float, x1: Float, y1: Float, passes: Int, t0: Long) {
        onPenDown(x0, y0, 0.8f, t0, eraserTip = false)
        var t = t0
        for (k in 1..passes) {
            val xa = x0 + (x1 - x0) * (k - 1) / passes; val xb = x0 + (x1 - x0) * k / passes
            val ya = if (k % 2 == 1) y0 else y1; val yb = if (k % 2 == 1) y1 else y0
            for (j in 1..10) { t += 6; onPenMove(xa + (xb - xa) * j / 10, ya + (yb - ya) * j / 10, 0.8f, t) }
        }
        onPenUp(t + 5)
    }

    private fun strokeCount(id: String): Int = NotebookDb.open(Storage.notebookFile(id)).use { db -> db.pages().sumOf { db.strokes(it.id).size } }

    @Test
    fun writeEraseScribbleUndoAndAddPage() {
        Storage.accessOverride = true
        LibraryDb.resetForTests() // a connection left open by another test's sandbox is unusable here
        val nb = LibraryDb.get().create("smoke")
        val intent = Intent(ApplicationProvider.getApplicationContext(), EditorActivity::class.java)
            .putExtra(EditorActivity.EXTRA_ID, nb.id)
        val ctl = Robolectric.buildActivity(EditorActivity::class.java, intent).setup()
        val a = ctl.get()

        // Three strokes.
        a.line(200f, 400f, 600f, 400f, 1_000)
        a.line(200f, 600f, 600f, 600f, 2_000)
        a.line(200f, 800f, 600f, 800f, 3_000)
        flushIo()
        assertEquals(3, strokeCount(nb.id))

        // Hold-to-erase: press the eraser button, erase across the first line, release.
        a.onButtonDown(Icon.ERASER)
        a.onPenDown(400f, 380f, 0.5f, 4_000, eraserTip = false)
        a.onPenMove(400f, 420f, 0.5f, 4_050)
        a.onPenUp(4_100)
        a.onButtonUp(Icon.ERASER, heldMs = 900)
        flushIo()
        assertEquals(2, strokeCount(nb.id))

        // Back on the pencil: a scribble over the second line erases it.
        a.zigzag(190f, 570f, 610f, 630f, passes = 28, t0 = 6_000)
        flushIo()
        assertEquals(1, strokeCount(nb.id))

        // Undo brings it back; undo again brings back the erased first line.
        a.onButtonUp(Icon.UNDO, heldMs = 50)
        a.onButtonUp(Icon.UNDO, heldMs = 50)
        flushIo()
        assertEquals(3, strokeCount(nb.id))

        // New page; a stroke there; the notebook now has two pages.
        a.onButtonUp(Icon.ADD_PAGE, heldMs = 50)
        a.line(300f, 1000f, 700f, 1000f, 9_000)
        flushIo()
        NotebookDb.open(Storage.notebookFile(nb.id)).use { db ->
            val pages = db.pages()
            assertEquals(2, pages.size)
            assertEquals(1, db.strokes(pages[1].id).size)
            assertEquals(pages[1].id.toString(), db.meta("open_page"))
        }

        // Tap the eraser (latch), erase the new stroke, back to the pencil, write.
        a.onButtonDown(Icon.ERASER); a.onButtonUp(Icon.ERASER, heldMs = 80)
        a.onPenDown(500f, 980f, 0.5f, 10_000, eraserTip = false); a.onPenMove(500f, 1020f, 0.5f, 10_050); a.onPenUp(10_100)
        a.onButtonUp(Icon.PEN, heldMs = 80)
        a.line(300f, 1200f, 700f, 1200f, 11_000)
        flushIo()
        assertEquals(4, strokeCount(nb.id))

        ShadowLooper.idleMainLooper(4, TimeUnit.SECONDS)
        ctl.pause().stop().destroy()
    }

    @Test
    fun eraserModeByTap_clearPageAndDeletePage() {
        Storage.accessOverride = true
        LibraryDb.resetForTests()
        val nb = LibraryDb.get().create("clear")
        run {
            val intent = Intent(ApplicationProvider.getApplicationContext(), EditorActivity::class.java)
                .putExtra(EditorActivity.EXTRA_ID, nb.id)
            val ctl = Robolectric.buildActivity(EditorActivity::class.java, intent).setup()
            val a = ctl.get()
            val prefs = a.getSharedPreferences("editor", android.content.Context.MODE_PRIVATE)
            val start = prefs.getBoolean("partialEraser", false)

            // First tap picks up the eraser; each further tap flips 整筆擦 ↔ 局部擦, however long it is held.
            a.onButtonDown(Icon.ERASER); a.onButtonUp(Icon.ERASER, heldMs = 80)
            assertEquals(start, prefs.getBoolean("partialEraser", false))
            a.onButtonDown(Icon.ERASER); a.onButtonUp(Icon.ERASER, heldMs = 80)
            assertEquals(!start, prefs.getBoolean("partialEraser", false))
            a.onButtonDown(Icon.ERASER); a.onButtonUp(Icon.ERASER, heldMs = 900)
            assertEquals(start, prefs.getBoolean("partialEraser", false))
            // Holding it while erasing is hold-to-erase: no switch.
            a.onButtonDown(Icon.ERASER)
            a.onPenDown(900f, 1500f, 0.5f, 500, eraserTip = false); a.onPenUp(550)
            a.onButtonUp(Icon.ERASER, heldMs = 900)
            assertEquals(start, prefs.getBoolean("partialEraser", false))
            a.onButtonUp(Icon.PEN, heldMs = 50)

            // 清頁 removes everything; 復原 brings it all back.
            a.line(200f, 400f, 600f, 400f, 1_000)
            a.line(200f, 600f, 600f, 600f, 2_000)
            flushIo()
            a.onButtonUp(Icon.CLEAR, heldMs = 50)
            flushIo()
            assertEquals(0, strokeCount(nb.id))
            a.onButtonUp(Icon.UNDO, heldMs = 50)
            flushIo()
            assertEquals(2, strokeCount(nb.id))

            // Long-press 清頁 on a second page: confirm, and the page is gone.
            a.onButtonUp(Icon.ADD_PAGE, heldMs = 50)
            flushIo()
            a.onButtonUp(Icon.CLEAR, heldMs = 900)
            org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
                .getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            ShadowLooper.idleMainLooper() // the dialog delivers the click through the main looper
            flushIo()
            NotebookDb.open(Storage.notebookFile(nb.id)).use { db -> assertEquals(1, db.pages().size) }
            assertEquals(2, strokeCount(nb.id))

            // A second tap on the pencil picks the width; strokes written after it have that width.
            a.onButtonUp(Icon.PEN, heldMs = 50)
            org.robolectric.Shadows.shadowOf(org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(1) // 0.7 mm
            ShadowLooper.idleMainLooper()
            a.line(200f, 1000f, 600f, 1000f, 20_000)
            flushIo()
            val widths = NotebookDb.open(Storage.notebookFile(nb.id)).use { db -> db.strokes(db.pages().first().id).map { it.width } }
            // Rows come back in id order, not writing order: count instead.
            fun count(mm: Float) = widths.count { kotlin.math.abs(it - mm * 1404f / 210f) < 0.01f }
            assertEquals(widths.toString(), 2, count(0.5f)) // the default, kept by the older strokes
            assertEquals(widths.toString(), 1, count(0.7f))

            ShadowLooper.idleMainLooper(4, TimeUnit.SECONDS)
            ctl.pause().stop().destroy()
        }
    }
}

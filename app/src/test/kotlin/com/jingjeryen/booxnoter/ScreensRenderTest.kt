package com.jingjeryen.booxnoter

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.test.core.app.ApplicationProvider
import com.jingjeryen.booxnoter.core.Ids
import com.jingjeryen.booxnoter.core.Stroke
import com.jingjeryen.booxnoter.core.StrokeBuilder
import com.jingjeryen.booxnoter.library.LibraryActivity
import com.jingjeryen.booxnoter.pages.PagesActivity
import com.jingjeryen.booxnoter.storage.LibraryDb
import com.jingjeryen.booxnoter.storage.NotebookDb
import com.jingjeryen.booxnoter.storage.Storage
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.sin

/** Renders the library and the page overview to PNG (build/snapshots) for review, and checks tap-to-open. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w1404dp-h1872dp-mdpi")
class ScreensRenderTest {
    private val out = File("build/snapshots").apply { mkdirs() }

    @Before
    fun setUp() {
        Storage.accessOverride = true
        LibraryDb.resetForTests()
        Storage.root().deleteRecursively()
    }

    private fun settle() {
        repeat(6) {
            App.io.submit {}.get(10, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
        }
    }

    private fun snapshot(a: Activity, name: String) {
        val v = a.window.decorView
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(b))
        File(out, name).outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Wavy "handwriting" across a line. */
    private fun scrawl(x: Float, y: Float, len: Float, amp: Float = 14f): Stroke =
        StrokeBuilder(3.2f, 0L).apply {
            val n = (len / 3).toInt()
            for (i in 0..n) add(x + i * 3f, y + amp * sin(i / 4.0).toFloat(), 0.4f + 0.5f * (i % 20) / 20f, i * 8)
        }.build(Ids.next())

    private fun makeNotebook(): String {
        val nb = LibraryDb.get().create("電磁學筆記")
        NotebookDb.open(Storage.notebookFile(nb.id)).use { db ->
            val first = db.pages().single()
            val ids = mutableListOf(first.id)
            for (i in 2..7) ids += db.addPage(i.toDouble(), 1404f, 1872f, if (i % 2 == 0) "grid" else "lines").id
            ids.forEachIndexed { i, id ->
                val strokes = mutableListOf<Stroke>()
                if (i == 0 || i == 3) strokes += scrawl(80f, 75f, if (i == 0) 420f else 300f, amp = 22f) // chapter titles
                for (k in 0 until 6 + i) strokes += scrawl(80f, 260f + k * 140f, 600f + (k * 97 % 500))
                db.insertStrokes(id, strokes)
            }
            db.setTitleText(ids[3], "馬克士威方程")
        }
        return nb.id
    }

    @Test
    fun pageOverviewGroupsByChapterAndOpensTappedPage() {
        val id = makeNotebook()
        val intent = Intent(ApplicationProvider.getApplicationContext(), PagesActivity::class.java)
            .putExtra(PagesActivity.EXTRA_NOTEBOOK_ID, id)
        val ctl = Robolectric.buildActivity(PagesActivity::class.java, intent).setup()
        settle()
        snapshot(ctl.get(), "overview.png")

        // Tap the 5th page's cell: the activity returns that page.
        val cells = ArrayList<android.view.View>()
        fun collect(v: android.view.View) {
            if (v.javaClass.simpleName == "ThumbCell" && v.visibility == android.view.View.VISIBLE) cells += v
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) collect(v.getChildAt(i))
        }
        collect(ctl.get().window.decorView)
        val pageIds = NotebookDb.open(Storage.notebookFile(id)).use { db -> db.pages().map { it.id } }
        val fifth = cells.first { it.tag == pageIds[4] }
        fifth.performClick()
        val result = shadowOf(ctl.get()).resultIntent
        assertEquals(pageIds[4], result.getLongExtra(PagesActivity.EXTRA_PAGE_ID, 0L))
        ctl.pause().stop().destroy()
    }

    @Test
    fun selectMoveAndTapTargetReordersPages() {
        val id = makeNotebook()
        val before = NotebookDb.open(Storage.notebookFile(id)).use { db -> db.pages().map { it.id } }
        val intent = Intent(ApplicationProvider.getApplicationContext(), PagesActivity::class.java)
            .putExtra(PagesActivity.EXTRA_NOTEBOOK_ID, id)
        val ctl = Robolectric.buildActivity(PagesActivity::class.java, intent).setup()
        settle()
        val root = ctl.get().window.decorView
        fun views(): List<android.view.View> {
            val all = ArrayList<android.view.View>()
            fun walk(v: android.view.View) { all += v; if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i)) }
            walk(root); return all
        }
        fun cell(pageId: Long) = views().first { it.javaClass.simpleName == "ThumbCell" && it.tag == pageId }
        fun button(label: String) = views().first { it is android.widget.Button && it.text == label }

        // Select pages 5 and 6, choose 移動, tap page 2: they go before page 2.
        cell(before[4]).performLongClick()
        cell(before[5]).performClick()
        button("移動").performClick()
        cell(before[1]).performClick()
        settle()
        val after = NotebookDb.open(Storage.notebookFile(id)).use { db -> db.pages().map { it.id } }
        assertEquals(listOf(before[0], before[4], before[5], before[1], before[2], before[3], before[6]), after)
        snapshot(ctl.get(), "overview_after_move.png")
        ctl.pause().stop().destroy()
    }

    @Test
    fun libraryWithFoldersAndTags() {
        val lib = LibraryDb.get()
        val phys = lib.createFolder("物理", null)
        lib.createFolder("數學", null)
        lib.create("隨手筆記")
        makeNotebook().also { lib.moveNotebook(it, null) }
        val c = lib.create("量子力學 第一講", phys.id)
        lib.setTags(c.id, listOf(lib.tag("錄影").id, lib.tag("考試").id))
        val ctl = Robolectric.buildActivity(LibraryActivity::class.java).setup()
        settle()
        snapshot(ctl.get(), "library.png")
        ctl.pause().stop().destroy()
    }
}

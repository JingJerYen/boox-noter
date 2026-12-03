package com.jingjeryen.booxnoter

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import androidx.test.core.app.ApplicationProvider
import com.jingjeryen.booxnoter.core.PageLayout
import com.jingjeryen.booxnoter.core.rec.RecCodec
import com.jingjeryen.booxnoter.core.rec.RecEvent
import com.jingjeryen.booxnoter.core.rec.Replay
import com.jingjeryen.booxnoter.editor.EditorActivity
import com.jingjeryen.booxnoter.editor.Icon
import com.jingjeryen.booxnoter.storage.LibraryDb
import com.jingjeryen.booxnoter.storage.NotebookDb
import com.jingjeryen.booxnoter.storage.Storage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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

/** Recording through the real editor: the folder it leaves is what the cloud receives. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w1404dp-h1872dp-mdpi")
class RecordingTest {

    @Before
    fun setUp() {
        Storage.accessOverride = true
        LibraryDb.resetForTests()
        Storage.root().deleteRecursively()
        shadowOf(ApplicationProvider.getApplicationContext<Application>()).grantPermissions(Manifest.permission.RECORD_AUDIO)
    }

    private fun EditorActivity.line(x0: Float, y: Float, x1: Float, t0: Long) {
        onPenDown(x0, y, 0.6f, t0, eraserTip = false)
        for (i in 1..20) onPenMove(x0 + (x1 - x0) * i / 20, y, 0.6f, t0 + i * 8L)
        onPenUp(t0 + 170)
    }

    private fun settle() {
        App.io.submit {}.get(10, TimeUnit.SECONDS)
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun recordingLeavesAReadableSession() {
        val nb = LibraryDb.get().create("錄影測試")
        val intent = Intent(ApplicationProvider.getApplicationContext(), EditorActivity::class.java)
            .putExtra(EditorActivity.EXTRA_ID, nb.id)
        val ctl = Robolectric.buildActivity(EditorActivity::class.java, intent).setup()
        val a = ctl.get()

        a.line(200f, 400f, 600f, 1_000)                 // before recording: in the snapshot
        a.onButtonUp(Icon.RECORD, 50)
        a.line(200f, 600f, 600f, 2_000)                 // on air
        a.onButtonUp(Icon.MARK, 50)
        a.onButtonUp(Icon.PAUSE, 50)                    // cut point
        a.onButtonDown(Icon.ERASER)                     // off air: erase the first line
        a.onPenDown(400f, 380f, 0.5f, 4_000, eraserTip = false); a.onPenMove(400f, 420f, 0.5f, 4_050); a.onPenUp(4_100)
        a.onButtonUp(Icon.ERASER, heldMs = 900)
        a.onButtonUp(Icon.RESUME, 50)
        a.onButtonUp(Icon.ADD_PAGE, 50)                 // a new page while on air
        a.line(300f, 800f, 700f, 6_000)
        a.onButtonUp(Icon.STOP, 50)
        // Confirm "結束" in the dialog.
        val dlg = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
        dlg.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        ShadowLooper.idleMainLooper()
        settle()
        Thread.sleep(300) // the recorder's own writer thread
        settle()

        val dir = Storage.recordingsDir().listFiles()!!.single()
        assertTrue(File(dir, "snapshot.sqlite").exists())
        val manifest = JSONObject(File(dir, "manifest.json").readText())
        assertEquals(true, manifest.getBoolean("complete"))
        assertEquals(1, manifest.getInt("markers"))
        assertEquals(nb.id, manifest.getString("notebookId"))

        val read = RecCodec.read(File(dir, "events.bin").readBytes())
        assertTrue("log must end cleanly", read.clean)
        val kinds = read.events.map { it::class.simpleName }
        assertEquals(
            listOf("Start", "Resume", "StrokesAdded", "Marker", "Pause", "StrokesRemoved", "Resume", "PageAdded", "PageShown", "StrokesAdded", "Stop"),
            kinds.filter { it != "AudioSync" },
        )

        // The snapshot holds the page as it was at the start: one stroke.
        val snapshot = NotebookDb.open(File(dir, "snapshot.sqlite")).use { s -> s.pages().associate { it.id to s.strokes(it.id) } }
        assertEquals(1, snapshot.values.sumOf { it.size })

        // Replay: at the end, the second page shows its one stroke; air time excludes the pause.
        val rp = Replay(read.events, snapshot)
        val stop = read.events.last().t
        val last = rp.frameAt(stop)
        assertEquals((read.events.first { it is RecEvent.PageAdded } as RecEvent.PageAdded).pageId, last.pageId)
        assertEquals(1, last.strokes.size)
        assertTrue(rp.airDurationUs <= stop)
        // Kept for the Python reader's check (tools/booxnoter_rec.py).
        File("build/rec-sample").deleteRecursively()
        dir.copyRecursively(File("build/rec-sample"), overwrite = true)
        ctl.pause().stop().destroy()
    }

    @Test
    fun recordingPageTurnsTheScreenAndHasAFrame() {
        val nb = LibraryDb.get().create("橫式")
        val intent = Intent(ApplicationProvider.getApplicationContext(), EditorActivity::class.java)
            .putExtra(EditorActivity.EXTRA_ID, nb.id)
        val ctl = Robolectric.buildActivity(EditorActivity::class.java, intent).setup()
        val a = ctl.get()
        val m = EditorActivity::class.java.getDeclaredMethod("addRecordPage").apply { isAccessible = true }
        m.invoke(a)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, a.requestedOrientation)
        settle()
        NotebookDb.open(Storage.notebookFile(nb.id)).use { db ->
            val p = db.pages().last()
            assertEquals(PageLayout.RECORD_W, p.width)
            assertEquals(PageLayout.RECORD_BACKGROUND, p.background)
        }
        a.onButtonUp(Icon.PREV, 50)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, a.requestedOrientation)
        ctl.pause().stop().destroy()
    }
}

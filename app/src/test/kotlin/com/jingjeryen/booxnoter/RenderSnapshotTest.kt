package com.jingjeryen.booxnoter

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.jingjeryen.booxnoter.core.Ids
import com.jingjeryen.booxnoter.core.StrokeBuilder
import com.jingjeryen.booxnoter.editor.Background
import com.jingjeryen.booxnoter.editor.Dock
import com.jingjeryen.booxnoter.editor.Icon
import com.jingjeryen.booxnoter.editor.InkRenderer
import com.jingjeryen.booxnoter.editor.ToolbarView
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

/**
 * Renders the toolbar and a page of ink to PNG files in build/snapshots for visual review, and checks
 * that a stroke with sharp reversals is filled solid (no holes from mixed path orientation).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class RenderSnapshotTest {
    private val out = File("build/snapshots").apply { mkdirs() }

    private fun save(b: Bitmap, name: String) = File(out, name).outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }

    private fun renderView(v: View, w: Int, h: Int): Bitmap {
        v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        v.layout(0, 0, w, h)
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(b))
        return b
    }

    /**
     * The launcher icon as the system draws it: background and foreground layers (108-unit grid,
     * the outer 18 units on each side are the adaptive-icon bleed) under a rounded-square mask.
     * Also the README's icon (copied to docs/icon.png).
     */
    @Test
    fun launcherIcon() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val size = 512
        val full = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        // Draw the 108 grid's middle 72 units (the visible part) at full size.
        val c = Canvas(full)
        val scale = size / 72f
        c.scale(scale, scale); c.translate(-18f, -18f)
        for (id in listOf(R.drawable.ic_launcher_background, R.drawable.ic_launcher_foreground)) {
            val d = ctx.getDrawable(id)!!
            d.setBounds(0, 0, 108, 108)
            d.draw(c)
        }
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val oc = Canvas(out)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        oc.drawRoundRect(0f, 0f, size.toFloat(), size.toFloat(), size * 0.22f, size * 0.22f, paint)
        paint.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_IN)
        oc.drawBitmap(full, 0f, 0f, paint)
        save(out, "icon.png")
        // The page is white and the background black.
        assertEquals(0xFFFFFFFF.toInt(), out.getPixel((size * 0.4f).toInt(), (size * 0.8f).toInt()))
        assertEquals(0xFF000000.toInt(), out.getPixel(size / 10, size / 2))
    }

    @Test
    fun toolbarVerticalAndHorizontal() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val t = ToolbarView(ctx)
        t.setSelected(Icon.PEN, true)
        t.setEnabledState(Icon.PREV, false)
        t.setLabel(Icon.PAGES, "3/12")
        save(renderView(t, 150, 1872), "toolbar_left.png")
        t.dock = Dock.TOP
        save(renderView(t, 1404, 150), "toolbar_top.png")
    }

    @Test
    fun recordingPage() {
        val w = 1872; val h = 1404
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        InkRenderer.drawBackground(c, Background.RECORD, w.toFloat(), h.toFloat())
        // The previous page's thumbnail in the prompter strip, as the editor draws it.
        val prev = com.jingjeryen.booxnoter.pages.Thumbs.render(emptyList(), Background.LINES, 1404f, 1872f)
        val top = 1053f + 16f; val th = 1404f - 16f - top
        c.drawBitmap(prev, null, android.graphics.RectF(16f, top, 16f + th * 1404f / 1872f, top + th), null)
        val s = StrokeBuilder(3.2f, 0L).apply {
            for (i in 0..500) add(150f + i * 3f, 500f + 120f * sin(i / 25.0).toFloat(), 0.7f, i * 8)
        }.build(Ids.next())
        InkRenderer.drawStroke(c, s)
        save(b, "record_page.png")
    }

    @Test
    fun pageWithInk() {
        val w = 1404; val h = 1872
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        InkRenderer.drawBackground(c, Background.LINES, w.toFloat(), h.toFloat())
        // A wavy stroke with rising pressure.
        val s1 = StrokeBuilder(3.2f, 0L).apply {
            for (i in 0..400) add(100f + i * 3f, 400f + 40f * sin(i / 20.0).toFloat(), i / 400f, i * 8)
        }.build(Ids.next())
        // A dense scribble (sharp reversals) drawn thick to expose holes.
        val s2 = StrokeBuilder(24f, 0L).apply {
            var t = 0
            for (k in 0 until 12) for (j in 0..20) {
                val f = j / 20f
                val y = if (k % 2 == 0) 700f + 200f * f else 900f - 200f * f
                add(150f + k * 14f + f * 14f, y, 1f, t); t += 8
            }
        }.build(Ids.next())
        // A tight circle.
        val s3 = StrokeBuilder(6f, 0L).apply {
            for (i in 0..120) { val a = 2 * PI * i / 120; add(800f + 60f * kotlin.math.cos(a).toFloat(), 800f + 60f * sin(a).toFloat(), 0.7f, i * 8) }
        }.build(Ids.next())
        listOf(s1, s2, s3).forEach { InkRenderer.drawStroke(c, it) }
        save(b, "page_ink.png")

        // Inside the thick scribble every pixel along its centre line must be black.
        for (k in 0 until 12) for (j in 1..19) {
            val f = j / 20f
            val x = (150f + k * 14f + f * 14f).toInt()
            val y = (if (k % 2 == 0) 700f + 200f * f else 900f - 200f * f).toInt()
            assertEquals("hole at $x,$y", 0xFF000000.toInt(), b.getPixel(x, y))
        }
    }
}

package com.jingjeryen.booxnoter.pages

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.util.LruCache
import com.jingjeryen.booxnoter.core.Box
import com.jingjeryen.booxnoter.core.PageLayout
import com.jingjeryen.booxnoter.core.Stroke
import com.jingjeryen.booxnoter.editor.Background
import com.jingjeryen.booxnoter.editor.InkRenderer
import com.jingjeryen.booxnoter.storage.NotebookDb
import com.jingjeryen.booxnoter.storage.PageSummary
import java.io.File

/**
 * Page thumbnails and chapter-title crops (SPEC §3.6).
 *
 * Thumbnails are cached on disk (app cache dir, `thumbs/<notebook>/<page>.png`) and in memory.
 * A disk thumbnail is valid while its file is newer than the page's `updated_at`: the editor
 * writes it on the io thread after the page's own writes, so the overview opens instantly.
 * All rendering and disk work must run on [com.jingjeryen.booxnoter.App.io].
 */
object Thumbs {
    const val WIDTH = 400
    val HEIGHT = (WIDTH * PageLayout.PORTRAIT_H / PageLayout.PORTRAIT_W).toInt()

    /** Title crops are drawn at this height (the band's 150 page units). */
    /** Chapter title crops in the overview: height of the writing in px (was 80 for the whole band). */
    const val TITLE_HEIGHT = 130f
    private const val TITLE_MAX_SCALE = 2f
    private const val TITLE_MAX_WIDTH = 1500f

    private val memory = object : LruCache<String, Bitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    private fun dir(ctx: Context, notebookId: String) = File(ctx.cacheDir, "thumbs/$notebookId").apply { mkdirs() }
    private fun file(ctx: Context, notebookId: String, pageId: Long) = File(dir(ctx, notebookId), "$pageId.png")

    fun cached(pageId: Long, updatedAt: Long): Bitmap? = memory.get(key(pageId, updatedAt))

    private fun key(pageId: Long, updatedAt: Long) = "$pageId@$updatedAt"

    /** Thumbnail for [p], from memory, disk, or rendered from [db]. io thread. */
    fun load(ctx: Context, notebookId: String, db: NotebookDb, p: PageSummary): Bitmap {
        memory.get(key(p.id, p.updatedAt))?.let { return it }
        val f = file(ctx, notebookId, p.id)
        if (f.exists() && f.lastModified() >= p.updatedAt) {
            BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 })
                ?.let { memory.put(key(p.id, p.updatedAt), it); return it }
        }
        val bmp = render(db.strokes(p.id), Background.of(p.background), p.width, p.height)
        write(f, bmp)
        memory.put(key(p.id, p.updatedAt), bmp)
        return bmp
    }

    /** Called by the editor when it leaves a page: refreshes that page's thumbnail. io thread. */
    fun save(ctx: Context, notebookId: String, pageId: Long, strokes: List<Stroke>, bg: Background, w: Float, h: Float) {
        write(file(ctx, notebookId, pageId), render(strokes, bg, w, h))
    }

    fun forget(ctx: Context, notebookId: String, pageId: Long) {
        file(ctx, notebookId, pageId).delete()
    }

    fun render(strokes: List<Stroke>, bg: Background, w: Float, h: Float): Bitmap {
        val bmp = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.RGB_565)
        val c = Canvas(bmp)
        val s = minOf(WIDTH / w, HEIGHT / h)
        c.scale(s, s)
        InkRenderer.drawBackground(c, bg, w, h, thumbnail = true)
        for (st in strokes) InkRenderer.drawStroke(c, st)
        return bmp
    }

    /**
     * The handwritten chapter title: the title-band strokes, cropped to their horizontal extent.
     * Null when the band is empty. io thread.
     */
    fun title(db: NotebookDb, pageId: Long): Bitmap? {
        val k = "title:$pageId"
        memory.get(k)?.let { return it }
        val strokes = db.titleStrokes(pageId)
        if (strokes.isEmpty()) return null
        // Cropped to the writing itself (not the whole band, mostly empty), so the title reads large.
        val box = strokes.fold(Box.EMPTY) { b, st -> b.union(st.bounds) }
        val left = (box.left - 12f).coerceAtLeast(0f)
        val right = box.right + 12f
        val top = (box.top - 10f).coerceAtLeast(0f)
        val bottom = box.bottom + 10f
        // TITLE_HEIGHT px tall, but no more than TITLE_MAX_SCALE × the page size, and never wider than TITLE_MAX_WIDTH.
        val s = minOf(TITLE_HEIGHT / (bottom - top), TITLE_MAX_SCALE, TITLE_MAX_WIDTH / (right - left))
        val bmp = Bitmap.createBitmap(((right - left) * s).toInt().coerceAtLeast(1), ((bottom - top) * s).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(0xFFFFFFFF.toInt())
        c.scale(s, s); c.translate(-left, -top)
        for (st in strokes) InkRenderer.drawStroke(c, st)
        memory.put(k, bmp)
        return bmp
    }

    /** Drops cached title crops (the band may have changed). */
    fun forgetTitles() {
        memory.snapshot().keys.filter { it.startsWith("title:") }.forEach { memory.remove(it) }
    }

    private fun write(f: File, bmp: Bitmap) {
        runCatching {
            val tmp = File(f.path + ".tmp")
            tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            tmp.renameTo(f)
        }
    }
}

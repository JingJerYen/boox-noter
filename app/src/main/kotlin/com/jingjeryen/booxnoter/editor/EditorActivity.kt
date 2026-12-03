package com.jingjeryen.booxnoter.editor

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.TextView
import android.widget.Toast
import com.jingjeryen.booxnoter.App
import com.jingjeryen.booxnoter.core.Box
import com.jingjeryen.booxnoter.core.Ids
import com.jingjeryen.booxnoter.core.PageContent
import com.jingjeryen.booxnoter.core.PageEdit
import com.jingjeryen.booxnoter.core.PageEditor
import com.jingjeryen.booxnoter.core.PageListener
import com.jingjeryen.booxnoter.core.PressureModel
import com.jingjeryen.booxnoter.core.ScribbleDetector
import com.jingjeryen.booxnoter.core.Stroke
import com.jingjeryen.booxnoter.core.StrokeBuilder
import com.jingjeryen.booxnoter.core.StrokeEraser
import com.jingjeryen.booxnoter.storage.LibraryDb
import com.jingjeryen.booxnoter.storage.NotebookDb
import com.jingjeryen.booxnoter.storage.PageInfo
import com.jingjeryen.booxnoter.storage.Storage

/**
 * The notebook editor: one page on screen, toolbar docked on one side.
 *
 * Tools: pencil (with scribble-to-erase), stroke eraser (tap to latch, or hold the button with
 * the left hand while writing with the right), undo per page. Lasso, page overview and
 * recording are placeholders until their milestones (M3, M2, M4).
 */
class EditorActivity : Activity(), PageCanvasView.Listener, ToolbarView.Listener {

    private enum class Tool { PEN, ERASER }

    private lateinit var notebookId: String
    private lateinit var db: NotebookDb
    private lateinit var canvas: PageCanvasView
    private lateinit var toolbar: ToolbarView
    private lateinit var layout: EditorLayout
    private lateinit var undoChip: TextView
    private val main = Handler(Looper.getMainLooper())

    private var pages: MutableList<PageInfo> = mutableListOf()
    private var pageIndex = 0
    /** Loaded pages with their own undo history, most recently used last. */
    private val loaded = LinkedHashMap<Long, PageEditor>(8, 0.75f, true)
    private var editor: PageEditor? = null

    private var tool = Tool.PEN
    private var heldTool: Tool? = null     // tool to restore when the hold-to-erase button is released
    private var erasedWhileHeld = false

    private val penWidth = 3.2f
    private val eraserRadius = 14f
    private val scribble = ScribbleDetector()
    private var scribbleEnabled = true

    // Current pen gesture.
    private var builder: StrokeBuilder? = null
    private var strokeStartUptime = 0L
    private var lastX = 0f; private var lastY = 0f; private var lastR = 0f
    private var lastStrokeEndUptime = 0L
    /** Decided at pen-down: this gesture erases (eraser tool or eraser tip) rather than draws. */
    private var erasingGesture = false
    private val erasing = ArrayList<Stroke>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        notebookId = intent.getStringExtra(EXTRA_ID) ?: run { finish(); return }
        if (!Storage.hasAccess()) { finish(); return }
        db = NotebookDb.open(Storage.notebookFile(notebookId))

        val prefs = getSharedPreferences("editor", Context.MODE_PRIVATE)
        scribbleEnabled = prefs.getBoolean("scribble", true)

        canvas = PageCanvasView(this).apply {
            listener = this@EditorActivity
            fingerDraws = prefs.getBoolean("fingerDraws", !App.isOnyx)
        }
        toolbar = ToolbarView(this).apply {
            listener = this@EditorActivity
            dock = runCatching { Dock.valueOf(prefs.getString("dock", Dock.LEFT.name)!!) }.getOrDefault(Dock.LEFT)
        }
        undoChip = TextView(this).apply {
            text = "↶ 還原塗抹"
            textSize = 22f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.BLACK)
            gravity = Gravity.CENTER
            setPadding(36, 20, 36, 20)
            visibility = android.view.View.GONE
            setOnClickListener { undo(); hideUndoChip() }
        }
        layout = EditorLayout(this, toolbar, canvas, undoChip)
        setContentView(layout)
        enterImmersive()

        pages = db.pages().toMutableList()
        if (pages.isEmpty()) pages += db.addPage(1.0, NotebookDb.PAGE_W, NotebookDb.PAGE_H, Background.LINES.key)
        val open = db.meta("open_page")?.toLongOrNull()
        pageIndex = pages.indexOfFirst { it.id == open }.coerceAtLeast(0)
        showPage(pageIndex)
        refreshTools()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersive()
    }

    private fun enterImmersive() {
        window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onPause() {
        super.onPause()
        if (::db.isInitialized) {
            val count = pages.size
            App.io.execute { runCatching { LibraryDb.get().touch(notebookId, count) } }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::db.isInitialized) App.io.execute { db.close() }
    }

    // ---- pages ----

    private fun showPage(index: Int) {
        pageIndex = index.coerceIn(0, pages.size - 1)
        val info = pages[pageIndex]
        val ed = loaded[info.id] ?: run {
            val content = PageContent(info.width, info.height)
            content.addAll(db.strokes(info.id))
            PageEditor(content, persister(info.id))
        }
        loaded[info.id] = ed
        while (loaded.size > MAX_LOADED_PAGES) loaded.remove(loaded.keys.first())
        editor = ed
        canvas.setPage(ed.page, Background.of(info.background))
        val id = info.id
        App.io.execute { db.setMeta("open_page", id.toString()) }
        hideUndoChip()
        refreshTools()
    }

    private fun persister(pageId: Long) = object : PageListener {
        override fun onEdit(edit: PageEdit, isUndoOrRedo: Boolean) {
            App.io.execute {
                when (edit) {
                    is PageEdit.Add -> db.insertStrokes(pageId, edit.strokes)
                    is PageEdit.Remove -> db.deleteStrokes(pageId, edit.strokes.map { it.id })
                    is PageEdit.Replace -> db.updateStrokes(pageId, edit.after)
                }
            }
        }
    }

    private fun addPageAfterCurrent() {
        val cur = pages[pageIndex]
        val nextOrd = pages.getOrNull(pageIndex + 1)?.ord ?: (cur.ord + 2.0)
        // New page inherits the current page's template.
        val p = db.addPage((cur.ord + nextOrd) / 2.0, NotebookDb.PAGE_W, NotebookDb.PAGE_H, cur.background)
        pages.add(pageIndex + 1, p)
        showPage(pageIndex + 1)
    }

    private fun deleteCurrentPage() {
        if (pages.size <= 1) { toast("至少要保留一頁"); return }
        val p = pages.removeAt(pageIndex)
        loaded.remove(p.id)
        App.io.execute { db.deletePage(p.id) }
        showPage(pageIndex.coerceAtMost(pages.size - 1))
    }

    // ---- tools ----

    private fun refreshTools() {
        toolbar.setSelected(Icon.PEN, tool == Tool.PEN)
        toolbar.setSelected(Icon.ERASER, tool == Tool.ERASER)
        toolbar.setEnabledState(Icon.UNDO, editor?.canUndo == true)
        toolbar.setEnabledState(Icon.PREV, pageIndex > 0)
        toolbar.setEnabledState(Icon.NEXT, pageIndex < pages.size - 1)
        toolbar.setLabel(Icon.PAGES, "${pageIndex + 1}/${pages.size}")
    }

    override fun onButtonDown(icon: Icon) {
        if (icon == Icon.ERASER) {
            // Hold-to-erase: the eraser is active while the button is pressed.
            heldTool = tool
            erasedWhileHeld = false
            tool = Tool.ERASER
            refreshTools()
        }
    }

    override fun onButtonUp(icon: Icon, heldMs: Long) {
        when (icon) {
            Icon.ERASER -> {
                val before = heldTool ?: Tool.PEN
                heldTool = null
                tool = if (heldMs < TAP_MS && !erasedWhileHeld) {
                    // A tap toggles: pen ↔ eraser.
                    if (before == Tool.ERASER) Tool.PEN else Tool.ERASER
                } else before
                refreshTools()
            }
            Icon.PEN -> { tool = Tool.PEN; refreshTools() }
            Icon.DOCK -> {
                toolbar.dock = toolbar.dock.next()
                getSharedPreferences("editor", Context.MODE_PRIVATE).edit().putString("dock", toolbar.dock.name).apply()
                layout.requestLayout()
            }
            Icon.UNDO -> undo()
            Icon.PREV -> if (pageIndex > 0) showPage(pageIndex - 1)
            Icon.NEXT -> if (pageIndex < pages.size - 1) showPage(pageIndex + 1)
            Icon.ADD_PAGE -> addPageAfterCurrent()
            Icon.LASSO -> toast("套索：M3 實作")
            Icon.PAGES -> toast("頁面總覽：M2 實作")
            Icon.RECORD -> toast("錄製：M4 實作")
            Icon.MENU -> showMenu()
        }
    }

    private fun undo() {
        val e = editor?.undo() ?: return
        canvas.renderRegion(e.bounds)
        refreshTools()
    }

    private fun showMenu() {
        val info = pages[pageIndex]
        val items = mutableListOf<Pair<String, () -> Unit>>()
        for (bg in Background.entries) {
            val mark = if (bg.key == info.background) "● " else "○ "
            items += "${mark}背景：${bg.label}" to { setBackground(bg) }
        }
        items += (if (scribbleEnabled) "☑ 塗抹刪除" else "☐ 塗抹刪除") to {
            scribbleEnabled = !scribbleEnabled
            getSharedPreferences("editor", Context.MODE_PRIVATE).edit().putBoolean("scribble", scribbleEnabled).apply()
        }
        items += (if (canvas.fingerDraws) "☑ 手指可書寫" else "☐ 手指可書寫") to {
            canvas.fingerDraws = !canvas.fingerDraws
            getSharedPreferences("editor", Context.MODE_PRIVATE).edit().putBoolean("fingerDraws", canvas.fingerDraws).apply()
        }
        items += "刪除此頁" to {
            AlertDialog.Builder(this).setMessage("確定刪除第 ${pageIndex + 1} 頁？")
                .setPositiveButton("刪除") { _, _ -> deleteCurrentPage() }
                .setNegativeButton("取消", null).show()
        }
        items += "回到書庫" to { finish() }
        AlertDialog.Builder(this)
            .setItems(items.map { it.first }.toTypedArray()) { _, which -> items[which].second() }
            .show()
    }

    private fun setBackground(bg: Background) {
        val info = pages[pageIndex]
        pages[pageIndex] = info.copy(background = bg.key)
        App.io.execute { db.setBackground(info.id, bg.key) }
        canvas.setBackgroundTemplate(bg)
    }

    // ---- pen input ----

    override fun onPenDown(x: Float, y: Float, pressure: Float, eventTimeMs: Long, eraserTip: Boolean) {
        erasingGesture = eraserTip || tool == Tool.ERASER
        if (erasingGesture) {
            erasing.clear()
            lastX = x; lastY = y
            eraseAlong(x, y, x, y)
            return
        }
        strokeStartUptime = eventTimeMs
        val b = StrokeBuilder(penWidth, System.currentTimeMillis() - (SystemClock.uptimeMillis() - eventTimeMs))
        b.add(x, y, pressure, 0)
        builder = b
        lastX = x; lastY = y; lastR = PressureModel.halfWidth(penWidth, pressure)
        canvas.liveDot(x, y, lastR)
    }

    override fun onPenMove(x: Float, y: Float, pressure: Float, eventTimeMs: Long) {
        if (erasingGesture) {
            eraseAlong(lastX, lastY, x, y)
            lastX = x; lastY = y
            return
        }
        val b = builder ?: return
        b.add(x, y, pressure, (eventTimeMs - strokeStartUptime).toInt())
        val r = PressureModel.halfWidth(penWidth, pressure)
        canvas.liveSegment(lastX, lastY, lastR, x, y, r)
        lastX = x; lastY = y; lastR = r
    }

    override fun onPenUp(eventTimeMs: Long) {
        if (erasingGesture) {
            erasingGesture = false
            canvas.showCursor(0f, 0f, 0f)
            if (erasing.isNotEmpty()) {
                editor?.apply(PageEdit.Remove(erasing.toList()))
                erasing.clear()
            }
            lastStrokeEndUptime = eventTimeMs
            refreshTools()
            return
        }
        val b = builder ?: return
        builder = null
        val ed = editor ?: return
        val stroke = b.build(Ids.next())
        val pause = strokeStartUptime - lastStrokeEndUptime
        lastStrokeEndUptime = eventTimeMs

        val covered = if (scribbleEnabled) scribble.detect(stroke, ed.page, pause) else null
        if (covered != null) {
            ed.apply(PageEdit.Remove(covered))
            // Clear both the erased ink and the scribble's own live ink.
            canvas.renderRegion(covered.fold(stroke.bounds) { acc, s -> acc.union(s.bounds) })
            showUndoChip()
        } else {
            ed.apply(PageEdit.Add(listOf(stroke)))
        }
        refreshTools()
    }

    override fun onPenCancel() {
        val b = builder
        builder = null
        if (b != null && b.size > 0) {
            // Remove the discarded live ink.
            var box = Box.EMPTY
            for (i in 0 until b.size) box = box.union(Box(b.x(i), b.y(i), b.x(i), b.y(i)))
            canvas.renderRegion(box.inflate(penWidth))
        }
        if (erasing.isNotEmpty()) {
            editor?.apply(PageEdit.Remove(erasing.toList()))
            erasing.clear()
        }
        erasingGesture = false
        canvas.showCursor(0f, 0f, 0f)
        refreshTools()
    }

    override fun onTwoFingerTap() = undo()

    private fun eraseAlong(x0: Float, y0: Float, x1: Float, y1: Float) {
        val ed = editor ?: return
        if (heldTool != null) erasedWhileHeld = true
        val hits = StrokeEraser.hit(ed.page, x0, y0, x1, y1, eraserRadius)
        if (hits.isNotEmpty()) {
            // Remove right away for visual feedback; the whole gesture becomes one undo step on pen-up.
            var box = Box.EMPTY
            for (s in hits) { ed.page.remove(s.id); erasing += s; box = box.union(s.bounds) }
            canvas.renderRegion(box)
        }
        canvas.showCursor(x1, y1, eraserRadius)
    }

    // ---- undo chip after scribble-erase ----

    private val hideChip = Runnable { hideUndoChip() }

    private fun showUndoChip() {
        undoChip.visibility = android.view.View.VISIBLE
        main.removeCallbacks(hideChip)
        main.postDelayed(hideChip, 3000)
    }

    private fun hideUndoChip() {
        main.removeCallbacks(hideChip)
        if (::undoChip.isInitialized) undoChip.visibility = android.view.View.GONE
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        const val EXTRA_ID = "notebook_id"
        private const val TAP_MS = 300L
        private const val MAX_LOADED_PAGES = 6
    }
}

/** Places the toolbar on its docked side, the page canvas in the rest, the undo chip over the canvas. */
private class EditorLayout(
    context: Context,
    private val toolbar: ToolbarView,
    private val canvas: PageCanvasView,
    private val chip: TextView,
) : ViewGroup(context) {

    init {
        addView(canvas); addView(toolbar); addView(chip)
    }

    private val thickness get() = TOOLBAR_PX

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec); val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        val t = thickness
        val exact = { v: Int -> MeasureSpec.makeMeasureSpec(v, MeasureSpec.EXACTLY) }
        if (toolbar.dock.vertical) {
            toolbar.measure(exact(t), exact(h)); canvas.measure(exact(w - t), exact(h))
        } else {
            toolbar.measure(exact(w), exact(t)); canvas.measure(exact(w), exact(h - t))
        }
        chip.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(h, MeasureSpec.AT_MOST))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l; val h = b - t; val k = thickness
        when (toolbar.dock) {
            Dock.LEFT -> { toolbar.layout(0, 0, k, h); canvas.layout(k, 0, w, h) }
            Dock.RIGHT -> { toolbar.layout(w - k, 0, w, h); canvas.layout(0, 0, w - k, h) }
            Dock.TOP -> { toolbar.layout(0, 0, w, k); canvas.layout(0, k, w, h) }
            Dock.BOTTOM -> { toolbar.layout(0, h - k, w, h); canvas.layout(0, 0, w, h - k) }
        }
        // Chip: top centre of the canvas area, clear of the title band.
        val cw = chip.measuredWidth; val ch = chip.measuredHeight
        val cx = canvas.left + (canvas.width - cw) / 2
        val cy = canvas.top + 40
        chip.layout(cx, cy, cx + cw, cy + ch)
    }

    companion object {
        /** ≈12.7 mm on the 300 ppi Go 10.3 panel. */
        const val TOOLBAR_PX = 150
    }
}

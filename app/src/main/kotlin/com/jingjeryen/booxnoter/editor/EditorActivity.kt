package com.jingjeryen.booxnoter.editor

import android.app.Activity
import android.app.AlertDialog
import android.Manifest
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Paint
import android.graphics.RectF
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.TextView
import android.widget.Toast
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import com.jingjeryen.booxnoter.App
import com.jingjeryen.booxnoter.core.Box
import com.jingjeryen.booxnoter.core.Ids
import com.jingjeryen.booxnoter.core.Lasso
import com.jingjeryen.booxnoter.core.PartialEraser
import com.jingjeryen.booxnoter.storage.NotebookExport
import com.jingjeryen.booxnoter.drive.DriveSync
import com.jingjeryen.booxnoter.core.StrokeCopies
import com.jingjeryen.booxnoter.core.PageContent
import com.jingjeryen.booxnoter.core.PageEdit
import com.jingjeryen.booxnoter.core.PageEditor
import com.jingjeryen.booxnoter.core.PageListener
import com.jingjeryen.booxnoter.core.Chapters
import com.jingjeryen.booxnoter.core.PageLayout
import com.jingjeryen.booxnoter.core.PressureModel
import com.jingjeryen.booxnoter.core.ScribbleDetector
import com.jingjeryen.booxnoter.core.Stroke
import com.jingjeryen.booxnoter.core.StrokeBuilder
import com.jingjeryen.booxnoter.core.StrokeEraser
import com.jingjeryen.booxnoter.pages.PagesActivity
import com.jingjeryen.booxnoter.record.Recorder
import com.jingjeryen.booxnoter.pages.Thumbs
import com.jingjeryen.booxnoter.pen.LiveStyle
import com.jingjeryen.booxnoter.pen.MainTimer
import com.jingjeryen.booxnoter.pen.Onyx
import com.jingjeryen.booxnoter.pen.OnyxPen
import com.jingjeryen.booxnoter.pen.OnyxPenListener
import com.jingjeryen.booxnoter.pen.PenClock
import com.jingjeryen.booxnoter.pen.RawDrawingController
import com.jingjeryen.booxnoter.pen.RawGesture
import com.jingjeryen.booxnoter.pen.ScreenArea
import com.jingjeryen.booxnoter.storage.LibraryDb
import com.jingjeryen.booxnoter.storage.NotebookDb
import com.jingjeryen.booxnoter.storage.PageInfo
import com.jingjeryen.booxnoter.storage.Storage
import java.io.File

/**
 * The notebook editor: one page on screen, toolbar docked on one side.
 *
 * Two input paths share all editing logic:
 * - **BOOX** ([OnyxPen] + [RawDrawingController]): the firmware draws live ink with minimal
 *   latency and hands over each finished gesture; this class turns it into a stroke or an erase.
 * - **Fallback** (MotionEvents from [PageCanvasView]): live ink drawn by us; for the emulator and
 *   non-BOOX tablets.
 *
 * Tools: pencil (with scribble-to-erase), stroke eraser (tap to latch, or hold the button with the
 * left hand while writing with the right), undo per page. Lasso, page overview and recording are
 * placeholders until their milestones (M3, M2, M4).
 */
class EditorActivity : Activity(), PageCanvasView.Listener, ToolbarView.Listener, OnyxPenListener {

    private enum class Tool { PEN, ERASER, LASSO }

    private lateinit var notebookId: String
    private lateinit var db: NotebookDb
    private lateinit var canvas: PageCanvasView
    private lateinit var toolbar: ToolbarView
    private lateinit var layout: EditorLayout
    private lateinit var titleButton: TextView
    /** Shown at the page's bottom-right while something is copied (M3): tap pastes, long press forgets. */
    private lateinit var pasteButton: TextView
    private val main = Handler(Looper.getMainLooper())

    // BOOX raw drawing (null elsewhere).
    private var onyx: OnyxPen? = null
    private var raw: RawDrawingController? = null

    private var pages: MutableList<PageInfo> = mutableListOf()
    /** Pages whose title band has ink (they start chapters, SPEC §3.5). */
    private val titled = HashSet<Long>()
    /** Chapter names recognised or typed for titled pages. */
    private val titleTexts = HashMap<Long, String>()
    private var pageIndex = 0
    /** Loaded pages with their own undo history, most recently used last. */
    private val loaded = LinkedHashMap<Long, PageEditor>(8, 0.75f, true)
    private var editor: PageEditor? = null

    private var tool = Tool.PEN
    private var heldTool: Tool? = null     // tool to restore when the hold-to-erase button is released
    private var erasedWhileHeld = false

    /** Pen width in page units, chosen in millimetres on paper ([PEN_WIDTHS_MM], A4: the PDF's scale). */
    private var penWidthMm = DEFAULT_PEN_MM
    private val penWidth get() = penWidthMm * PageLayout.PORTRAIT_W / A4_WIDTH_MM
    private val eraserRadius = 14f
    private val scribble = ScribbleDetector()
    private var scribbleEnabled = true
    /** Eraser removes only the touched parts of strokes instead of whole strokes (M3). */
    private var partialEraser = false

    // Lasso (M3): the selection on the shown page, and what copy/cut put aside for pasting.
    private var selection: LassoSelection? = null
    private var clipboard: List<Stroke> = emptyList()
    private var clipboardPage = 0L
    private var lassoBuilder: StrokeBuilder? = null
    /** Fallback partial erase: the eraser's path, applied at pen-up. */
    private val erasePathX = ArrayList<Float>(); private val erasePathY = ArrayList<Float>()

    // Current fallback pen gesture.
    private var builder: StrokeBuilder? = null
    private var strokeStartUptime = 0L
    private var lastX = 0f; private var lastY = 0f; private var lastR = 0f
    private var lastStrokeEndUptime = 0L
    /** Decided at pen-down: this gesture erases (eraser tool or eraser tip) rather than draws. */
    private var erasingGesture = false
    private val erasing = ArrayList<Stroke>()

    // Current BOOX gesture.
    private var rawGestureErases = false
    private var lastRawEndTs = Long.MIN_VALUE / 2
    private var clockSamples = 0
    private var lastGestureScreen = "-"
    private var lastGesturePage = "-"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        notebookId = intent.getStringExtra(EXTRA_ID) ?: run { finish(); return }
        if (!Storage.hasAccess()) { finish(); return }
        db = NotebookDb.open(Storage.notebookFile(notebookId))

        val prefs = getSharedPreferences("editor", Context.MODE_PRIVATE)
        scribbleEnabled = prefs.getBoolean("scribble", true)
        partialEraser = prefs.getBoolean("partialEraser", false)
        // A width no longer offered (the first set started at 0.2 mm) falls back to the default.
        penWidthMm = prefs.getFloat("penWidthMm", DEFAULT_PEN_MM).takeIf { it in PEN_WIDTHS_MM } ?: DEFAULT_PEN_MM

        canvas = PageCanvasView(this).apply { listener = this@EditorActivity }
        toolbar = ToolbarView(this).apply {
            listener = this@EditorActivity
            dock = runCatching { Dock.valueOf(prefs.getString("dock", Dock.LEFT.name)!!) }.getOrDefault(Dock.LEFT)
        }
        titleButton = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 17f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(10, 0, 10, 0)
            setOnClickListener { recognizeTitle() }
        }
        pasteButton = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 20f
            maxLines = 1
            setTextColor(Color.WHITE)
            background = ColorDrawable(Color.BLACK)
            visibility = View.GONE
            setOnClickListener { paste() }
            setOnLongClickListener {
                clipboard = emptyList()
                updatePasteButton()
                toast("已清除複製的內容")
                true
            }
        }
        layout = EditorLayout(this, toolbar, canvas, titleButton, pasteButton) { content, _ -> onLayoutChanged(content) }
        setContentView(layout)
        enterImmersive()
        setUpPen(prefs.getBoolean("fingerDraws", !Onyx.available))

        pages = db.pages().toMutableList()
        if (pages.isEmpty()) pages += db.addPage(1.0, NotebookDb.PAGE_W, NotebookDb.PAGE_H, Background.LINES.key)
        reloadTitled()
        val open = db.meta("open_page")?.toLongOrNull()
        pageIndex = pages.indexOfFirst { it.id == open }.coerceAtLeast(0)
        showPage(pageIndex)
        refreshTools()
    }

    private fun setUpPen(fingerDraws: Boolean) {
        // The pen must not draw on the toolbar or the title button (fingers use those).
        val pen = OnyxPen.createOrNull(canvas, this) {
            canvas.pageRectOnScreen() to listOf(layout.toolbarRect(), layout.titleButtonRect(), layout.pasteButtonRect())
        }
        if (pen == null) {
            canvas.fingerDraws = fingerDraws
            return
        }
        onyx = pen
        canvas.stylusHandledElsewhere = true
        val controller = RawDrawingController(
            pen = pen,
            // A lasso selection takes pen and finger as ordinary touches: no raw drawing meanwhile.
            drawingWanted = { hasWindowFocus() && !isFinishing && selection == null },
            configurePen = { pen.style = liveStyle(); pen.applyStyle() },
            postToSurface = { area, force -> canvas.write(area?.let { Rect(it.left, it.top, it.right, it.bottom) }, force) },
            timer = HandlerTimer(main),
            postSettleMillis = { RawDrawingController.postSettleMillis(Onyx.isColorDevice) },
            eraseSettleMillis = RawDrawingController::eraseSettleMillis,
            log = { Log.d("RawDrawing", it) },
            panelRefresh = { Onyx.fullRefresh(canvas) },
        )
        raw = controller
        canvas.show = { r -> controller.showPage(r?.toArea()) }
        canvas.surfaceListener = object : PageCanvasView.SurfaceListener {
            override fun onSurfaceReady() = controller.rebuildSession()
            override fun onSurfaceGone() = controller.closeSession()
        }
    }

    private fun liveStyle(): LiveStyle {
        val s = canvas.scale.takeIf { it > 0f } ?: 1f
        return when (tool) {
            Tool.ERASER -> LiveStyle.eraser(2 * eraserRadius * s)
            Tool.LASSO -> LiveStyle.pencil(LASSO_WIDTH * s)
            Tool.PEN -> LiveStyle.pencil(penWidth * s)
        }
    }

    private fun onLayoutChanged(content: Rect) {
        canvas.setContentArea(content)
        val r = raw
        if (r != null) {
            // New drawing area (the toolbar moved): new session, which shows the whole page.
            if (canvas.surfaceReady) r.rebuildSession()
        } else {
            canvas.show(null)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersive()
        // Dialogs and menus take focus: the pen must not draw over them.
        raw?.drawingConditionsChanged()
    }

    private fun enterImmersive() {
        window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onStop() {
        super.onStop()
        // Leaving the editor (overview, screen off, another app) is a cut point.
        if (recorder?.state == Recorder.State.RECORDING) { recorder?.pause(); updateRecordingUi() }
    }

    override fun onPause() {
        super.onPause()
        saveThumbnail()
        // The overview draws chapter titles at this scale, so they look as written.
        pages.getOrNull(pageIndex)?.let { p ->
            if (p.width <= p.height && canvas.scale > 0f) {
                getSharedPreferences("editor", Context.MODE_PRIVATE).edit().putFloat("pageScale", canvas.scale).apply()
            }
        }
        if (::db.isInitialized) {
            val count = pages.size
            val app = applicationContext
            App.io.execute {
                runCatching { LibraryDb.get().touch(notebookId, count) }
                // Queued behind every stroke write, so the upload's snapshot has them all.
                DriveSync.schedule(app)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacksAndMessages(null)
        recorder?.stop(); recorder = null
        raw?.closeSession()
        if (::db.isInitialized) App.io.execute { db.close() }
    }

    // ---- pages ----

    private fun showPage(index: Int, saveLeavingThumbnail: Boolean = true) {
        endSelection(redraw = false)
        if (saveLeavingThumbnail) saveThumbnail()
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
        // Recording pages are landscape: turn the screen with them.
        val landscape = info.width > info.height
        val want = if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        if (requestedOrientation != want) requestedOrientation = want
        canvas.decoration = null
        canvas.setPage(ed.page, Background.of(info.background))
        if (info.background == PageLayout.RECORD_BACKGROUND) showPreviousPageInPrompter(pageIndex)
        val id = info.id
        recorder?.pageShown(id)
        App.io.execute { db.setMeta("open_page", id.toString()) }
        endUndoCue()
        refreshTools()
    }

    /** Refreshes the shown page's overview thumbnail, after its pending writes (same io queue). */
    private fun saveThumbnail() {
        val ed = editor ?: return
        val info = pages.getOrNull(pageIndex) ?: return
        if (ed.page !== loaded[info.id]?.page) return
        val strokes = ed.page.all.toList()
        val bg = Background.of(info.background)
        App.io.execute { runCatching { Thumbs.save(this, notebookId, info.id, strokes, bg, info.width, info.height) } }
    }

    private fun openOverview() {
        saveThumbnail()
        val id = pages.getOrNull(pageIndex)?.id ?: 0L
        @Suppress("DEPRECATION")
        startActivityForResult(
            Intent(this, PagesActivity::class.java)
                .putExtra(PagesActivity.EXTRA_NOTEBOOK_ID, notebookId)
                .putExtra(PagesActivity.EXTRA_PAGE_ID, id),
            REQ_PAGES,
        )
    }

    @Deprecated("Activity result API needs AndroidX; the platform callback is fine here.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PAGES) return
        // The overview may have reordered, deleted or moved pages: reload the list. Pages still
        // loaded keep their strokes and undo history (the overview never edits strokes).
        val wanted = data?.getLongExtra(PagesActivity.EXTRA_PAGE_ID, 0L) ?: 0L
        val current = pages.getOrNull(pageIndex)?.id
        pages = db.pages().toMutableList()
        loaded.keys.retainAll(pages.map { it.id }.toSet())
        reloadTitled()
        if (pages.isEmpty()) pages += db.addPage(1.0, NotebookDb.PAGE_W, NotebookDb.PAGE_H, Background.LINES.key)
        val idx = pages.indexOfFirst { it.id == wanted }.takeIf { it >= 0 }
            ?: pages.indexOfFirst { it.id == current }.takeIf { it >= 0 }
            ?: pageIndex.coerceAtMost(pages.size - 1)
        showPage(idx, saveLeavingThumbnail = false)
    }

    private fun reloadTitled() {
        titled.clear(); titleTexts.clear()
        for (p in db.pageSummaries()) {
            if (p.hasTitle) titled += p.id
            p.titleText?.let { titleTexts[p.id] = it }
        }
    }

    /** io thread only. */
    private var lastTouchMs = Long.MIN_VALUE / 2

    /**
     * io thread, after a write: marks the notebook changed in the library at most once a minute,
     * so the 15-minute Drive upload sees a notebook that is still open. Leaving it touches it too.
     */
    private fun markChanged(pageCount: Int) {
        val now = SystemClock.uptimeMillis()
        val wait = 60_000 - (now - lastTouchMs)
        if (wait > 0) {
            // Too soon: one more touch when the minute is up, so the last strokes count too.
            if (!touchQueued) {
                touchQueued = true
                main.postDelayed({ App.io.execute { touchQueued = false; lastTouchMs = Long.MIN_VALUE / 2; markChanged(pageCount) } }, wait)
            }
            return
        }
        lastTouchMs = now
        runCatching { LibraryDb.get().touch(notebookId, pageCount) }
    }

    /** io thread only: a trailing touch is waiting. */
    private var touchQueued = false

    private fun persister(pageId: Long) = object : PageListener {
        override fun onEdit(edit: PageEdit, isUndoOrRedo: Boolean) {
            // Keep the chapter state of this page current (title band written or erased).
            loaded[pageId]?.page?.let { if (PageLayout.hasTitle(it)) titled += pageId else titled -= pageId }
            recorder?.onEdit(pageId, edit)
            val count = pages.size
            App.io.execute {
                when (edit) {
                    is PageEdit.Add -> db.insertStrokes(pageId, edit.strokes)
                    is PageEdit.Remove -> db.deleteStrokes(pageId, edit.strokes.map { it.id })
                    is PageEdit.Replace -> db.updateStrokes(pageId, edit.after)
                    is PageEdit.Swap -> { db.deleteStrokes(pageId, edit.removed.map { it.id }); db.insertStrokes(pageId, edit.added) }
                }
                markChanged(count)
            }
        }
    }

    /** Adds a page after the current one: same size and template unless given. */
    private fun addPageAfterCurrent(width: Float? = null, height: Float? = null, background: String? = null) {
        val cur = pages[pageIndex]
        val nextOrd = pages.getOrNull(pageIndex + 1)?.ord ?: (cur.ord + 2.0)
        val p = db.addPage((cur.ord + nextOrd) / 2.0, width ?: cur.width, height ?: cur.height, background ?: cur.background)
        pages.add(pageIndex + 1, p)
        recorder?.pageAdded(p.id, p.width, p.height, p.background, cur.id)
        showPage(pageIndex + 1)
    }

    private fun addRecordPage() =
        addPageAfterCurrent(PageLayout.RECORD_W, PageLayout.RECORD_H, PageLayout.RECORD_BACKGROUND)

    /**
     * The previous page, small, at the left of a recording page's prompter strip: what was
     * written before stays in view while talking (SPEC §4.2). Not part of the page.
     */
    private fun showPreviousPageInPrompter(index: Int) {
        val prev = pages.getOrNull(index - 1) ?: return
        val strokes = loaded[prev.id]?.page?.all?.toList()
        App.io.execute {
            val bmp = runCatching {
                Thumbs.render(strokes ?: db.strokes(prev.id), Background.of(prev.background), prev.width, prev.height)
            }.getOrNull() ?: return@execute
            main.post {
                if (pages.getOrNull(pageIndex)?.id != pages.getOrNull(index)?.id) return@post
                val top = PageLayout.FRAME_H + 16f
                val h = PageLayout.RECORD_H - 16f - top
                val w = h * prev.width / prev.height
                val dst = RectF(16f, top, 16f + w, top + h)
                val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                val border = Paint().apply { style = Paint.Style.STROKE; color = Color.BLACK; strokeWidth = 2f }
                canvas.decoration = { c -> c.drawBitmap(bmp, null, dst, paint); c.drawRect(dst, border) }
                canvas.renderAll(); canvas.show(null)
            }
        }
    }

    /** 清頁: every stroke off this page in one edit, so 復原 brings them all back. */
    private fun clearPage() {
        endSelection()
        val ed = editor ?: return
        val all = ed.page.all.toList()
        if (all.isEmpty()) { toast("這頁已經是空的"); return }
        ed.apply(PageEdit.Remove(all))
        refreshPanel() // a full flash: a cleared page should leave no ghost behind
        refreshTools()
        toast("已清除這頁（按復原可以還原）")
    }

    /** Long-press on 清頁, or the menu. Not while recording: the event log has no page deletion. */
    private fun confirmDeletePage() {
        if (recorder != null) { toast("錄製中不能刪除頁面"); return }
        if (pages.size <= 1) { toast("至少要保留一頁"); return }
        AlertDialog.Builder(this).setMessage("刪除第 ${pageIndex + 1} 頁？\n\n整頁會被移除，無法復原。")
            .setPositiveButton("刪除") { _, _ -> deleteCurrentPage() }
            .setNegativeButton("取消", null).show()
    }

    /** Width only of strokes written from now on: each stroke keeps the width it was written with. */
    private fun showPenWidths() {
        val labels = PEN_WIDTHS_MM.map { w -> (if (w == penWidthMm) "● " else "○ ") + mm(w) + (PEN_WIDTH_NAMES[w]?.let { "（$it）" } ?: "") }
        AlertDialog.Builder(this).setTitle("筆的粗細（列印成 A4 時最粗處）")
            .setItems(labels.toTypedArray()) { _, which ->
                penWidthMm = PEN_WIDTHS_MM[which]
                getSharedPreferences("editor", Context.MODE_PRIVATE).edit().putFloat("penWidthMm", penWidthMm).apply()
                raw?.toolChanged()
            }
            .setNegativeButton("取消", null).show()
    }

    private fun mm(w: Float) = "%.1f mm".format(w)

    private fun togglePartialEraser() {
        partialEraser = !partialEraser
        getSharedPreferences("editor", Context.MODE_PRIVATE).edit().putBoolean("partialEraser", partialEraser).apply()
        refreshTools()
        toast(if (partialEraser) "局部擦：只擦掉碰到的部分" else "整筆擦：碰到就擦掉整筆")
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
        toolbar.setSelected(Icon.LASSO, tool == Tool.LASSO)
        toolbar.setLabel(Icon.ERASER, if (partialEraser) "局部擦" else "整筆擦")
        if (!undoCueActive) {
            toolbar.setSelected(Icon.UNDO, false)
            toolbar.setEnabledState(Icon.UNDO, editor?.canUndo == true)
        }
        toolbar.setEnabledState(Icon.PREV, pageIndex > 0)
        toolbar.setEnabledState(Icon.NEXT, pageIndex < pages.size - 1)
        // "§2 5/12": chapter 2, page 5 of 12. Shows at once when a title is written in the band.
        val chapters = Chapters.of(pages.map { it.id in titled })
        val chapter = chapters.getOrNull(Chapters.indexOfPage(chapters, pageIndex))?.number ?: 0
        val pos = "${pageIndex + 1}/${pages.size}"
        toolbar.setLabel(Icon.PAGES, if (chapter > 0) "§$chapter $pos" else pos)
        updateTitleButton()
    }

    private fun setTool(t: Tool) {
        endSelection()
        if (tool == t) { refreshTools(); return }
        tool = t
        refreshTools()
        raw?.toolChanged()
    }

    override fun onButtonDown(icon: Icon) {
        if (icon == Icon.ERASER) {
            // Hold-to-erase: the eraser is active while the button is pressed.
            heldTool = tool
            erasedWhileHeld = false
            setTool(Tool.ERASER)
        }
    }

    override fun onButtonUp(icon: Icon, heldMs: Long) {
        when (icon) {
            Icon.ERASER -> {
                val before = heldTool ?: Tool.PEN
                heldTool = null
                when {
                    // Hold-to-erase ends (or the touch was cancelled): back to the tool from before.
                    erasedWhileHeld || heldMs == Long.MAX_VALUE -> setTool(before)
                    // Pressed without erasing, already on the eraser: switch 整筆擦 ↔ 局部擦.
                    // (Back to writing is the 鉛筆 button.)
                    before == Tool.ERASER -> { togglePartialEraser(); setTool(Tool.ERASER) }
                    // From any other tool: pick up the eraser.
                    else -> setTool(Tool.ERASER)
                }
            }
            Icon.CLEAR -> if (heldMs in LONG_MS until Long.MAX_VALUE) confirmDeletePage() else clearPage()
            // Already writing: a second tap picks the width (as a second tap on the eraser picks its mode).
            Icon.PEN -> if (tool == Tool.PEN) showPenWidths() else setTool(Tool.PEN)
            Icon.DOCK -> {
                toolbar.dock = toolbar.dock.next()
                getSharedPreferences("editor", Context.MODE_PRIVATE).edit().putString("dock", toolbar.dock.name).apply()
                layout.requestLayout()
            }
            Icon.UNDO -> undo()
            Icon.REFRESH -> refreshPanel()
            Icon.PREV -> if (pageIndex > 0) showPage(pageIndex - 1)
            Icon.NEXT -> if (pageIndex < pages.size - 1) showPage(pageIndex + 1)
            Icon.ADD_PAGE -> addPageAfterCurrent()
            Icon.LASSO -> setTool(Tool.LASSO)
            Icon.PAGES -> openOverview()
            Icon.RECORD -> startRecording()
            Icon.PAUSE -> { recorder?.pause(); updateRecordingUi() }
            Icon.RESUME -> { recorder?.resume(); updateRecordingUi() }
            Icon.MARK -> { recorder?.marker(); flashMarker() }
            Icon.STOP -> confirmStopRecording()
            Icon.MENU -> showMenu()
        }
    }

    private fun undo() {
        endSelection()
        endUndoCue()
        val e = editor?.undo()
        if (e != null) canvas.renderRegion(e.bounds)
        refreshTools()
    }

    // ---- lasso selection (SPEC §3.4, M3) ----

    private fun startSelection(strokes: List<Stroke>) {
        endSelection()
        val info = pages.getOrNull(pageIndex) ?: return
        val sel = LassoSelection(
            strokes, info.width, info.height,
            scale = { canvas.scale },
            toPage = canvas::toPage,
            redraw = { box -> canvas.renderRegion(box) },
            actions = selectionActions,
        )
        selection = sel
        canvas.hiddenIds = sel.ids
        canvas.overlay = sel::draw
        canvas.touchInterceptor = sel::onTouch
        val area = sel.area()
        // On BOOX the pen goes off (drawingWanted is false now), which shows the whole page.
        canvas.renderRegionSilently(area)?.let { r -> if (raw == null) canvas.show(r) }
        raw?.drawingConditionsChanged()
    }

    /**
     * Drops the selection (its strokes stay where they are, or are gone if just deleted) and gives
     * the pen back. Without [redraw] the caller shows a whole new page anyway.
     */
    private fun endSelection(redraw: Boolean = true) {
        val sel = selection ?: return
        val area = sel.area()
        sel.dispose()
        selection = null
        canvas.hiddenIds = emptySet()
        canvas.overlay = null
        canvas.touchInterceptor = null
        if (!redraw) return
        canvas.renderRegionSilently(area)?.let { r -> if (raw == null) canvas.show(r) }
        raw?.drawingConditionsChanged()
    }

    private val selectionActions = object : LassoSelection.Actions {
        override fun transformed(before: List<Stroke>, after: List<Stroke>) {
            editor?.apply(PageEdit.Replace(before, after))
            canvas.hiddenIds = after.mapTo(HashSet()) { it.id }
            refreshTools()
        }

        override fun copy(strokes: List<Stroke>) {
            putOnClipboard(strokes)
            toast("已複製 ${strokes.size} 筆。到任何一頁按右下角的「貼上」")
        }

        override fun cut(strokes: List<Stroke>) {
            putOnClipboard(strokes)
            delete(strokes)
            toast("已剪下 ${strokes.size} 筆。到任何一頁按右下角的「貼上」")
        }

        override fun delete(strokes: List<Stroke>) {
            // Off the page first, so ending the selection redraws its area without them.
            editor?.apply(PageEdit.Remove(strokes))
            endSelection()
            refreshTools()
        }

        override fun done() = endSelection()
    }

    private fun putOnClipboard(strokes: List<Stroke>) {
        clipboard = strokes.toList()
        clipboardPage = pages.getOrNull(pageIndex)?.id ?: 0L
        updatePasteButton()
    }

    /**
     * Shows the paste button while something is copied. The pen must not draw on it, so a change
     * of visibility opens a new raw-drawing session with the new exclude rects (after layout).
     */
    private fun updatePasteButton() {
        val show = clipboard.isNotEmpty()
        pasteButton.text = "貼上 ${clipboard.size} 筆"
        val want = if (show) View.VISIBLE else View.GONE
        if (pasteButton.visibility == want) return
        pasteButton.visibility = want
        layout.requestLayout()
        val r = raw ?: return
        main.post { if (canvas.surfaceReady) r.rebuildSession() }
    }

    /**
     * Pastes the clipboard on the shown page as new strokes, selected so they can be moved at once.
     * On the page they came from (originals still there) the copy is offset so both stay visible.
     */
    private fun paste() {
        val ed = editor ?: return
        if (clipboard.isEmpty()) return
        val info = pages[pageIndex]
        val overlaps = info.id == clipboardPage && clipboard.any { it.id in ed.page }
        val off = if (overlaps) PASTE_OFFSET else 0f
        // Keep the pasted ink on the page (a landscape page is shorter than a portrait one).
        val b = clipboard.fold(Box.EMPTY) { acc, s -> acc.union(s.bounds) }
        val dx = (off + b.left).coerceIn(0f, (info.width - b.width).coerceAtLeast(0f)) - b.left
        val dy = (off + b.top).coerceIn(0f, (info.height - b.height).coerceAtLeast(0f)) - b.top
        val copies = StrokeCopies.forPaste(clipboard, System.currentTimeMillis(), dx, dy)
        ed.apply(PageEdit.Add(copies))
        canvas.renderRegionSilently(copies.fold(Box.EMPTY) { acc, s -> acc.union(s.bounds) })
        if (tool != Tool.LASSO) { tool = Tool.LASSO; raw?.toolChanged() }
        startSelection(copies)
        refreshTools()
    }

    // ---- PDF export (SPEC §6, M5) ----

    /**
     * Writes the whole notebook to Documents/BooxNoter/exports/<title>.pdf, with a bookmark per
     * chapter (its recognised or typed name, else "第 N 章"). Runs on the io queue, after every
     * pending stroke write, so the file has what is on screen.
     */
    private fun exportPdf() {
        saveThumbnail()
        val wait = AlertDialog.Builder(this).setMessage("匯出 PDF 中…").setCancelable(false).show()
        val title = runCatching { LibraryDb.get().get(notebookId)?.title }.getOrNull()?.ifBlank { null } ?: "筆記"
        App.io.execute {
            val result = runCatching { NotebookExport.pdf(db, title) }
            main.post {
                wait.dismiss()
                result.onSuccess { pdf ->
                    val f = pdf.file; val n = pdf.pages; val chapters = pdf.chapters
                    val size = if (f.length() < 1_000_000) "${(f.length() + 999) / 1000} KB" else "%.1f MB".format(f.length() / 1e6)
                    alert("已匯出 $n 頁、$chapters 個章節書籤（$size）。\n文件/BooxNoter/exports/${f.name}")
                }.onFailure { alert("匯出失敗：${it.message}") }
            }
        }
    }

    // ---- chapter title recognition (SPEC §3.5) ----

    private fun updateTitleButton() {
        if (!::titleButton.isInitialized) return
        val id = pages.getOrNull(pageIndex)?.id
        val text = id?.let { titleTexts[it] }
        val hasInk = id != null && id in titled
        val label = when {
            text != null -> "✎ $text"
            hasInk -> "辨識標題"
            else -> "標題"
        }
        if (titleButton.text != label) titleButton.text = label
        // Black when there is a handwritten title to recognise; outlined otherwise.
        val active = hasInk && text == null
        titleButton.setTextColor(if (active) Color.WHITE else Color.BLACK)
        titleButton.background = if (active) ColorDrawable(Color.BLACK)
        else LayerDrawable(arrayOf(ColorDrawable(Color.BLACK), ColorDrawable(Color.WHITE))).apply { setLayerInset(1, 2, 2, 2, 2) }
    }

    private fun recognizeTitle() {
        val info = pages.getOrNull(pageIndex) ?: return
        val page = editor?.page ?: return
        val strokes = page.all.filter(PageLayout::isTitleStroke)
        if (strokes.isEmpty()) {
            titleChoices(info.id, emptyList(), note = "先在頁面最上方的虛線以上寫標題，這一頁就會成為新章節。")
            return
        }
        TitleRecognizer.isModelReady { ready ->
            if (ready) runRecognition(info.id, strokes)
            else AlertDialog.Builder(this)
                .setTitle("下載辨識模型")
                .setMessage("第一次使用要下載繁體中文手寫辨識模型（約 20 MB），之後不用網路也能辨識。現在下載嗎？")
                .setPositiveButton("下載") { _, _ ->
                    val wait = AlertDialog.Builder(this).setMessage("下載中…").setCancelable(false).show()
                    TitleRecognizer.downloadModel { err ->
                        wait.dismiss()
                        if (err == null) runRecognition(info.id, strokes)
                        else AlertDialog.Builder(this).setMessage("下載失敗：${err.message}\n請確認網路，或稍後再試。")
                            .setPositiveButton("好", null).show()
                    }
                }
                .setNegativeButton("取消", null).show()
        }
    }

    private fun runRecognition(pageId: Long, strokes: List<Stroke>) {
        titleButton.text = "辨識中…"
        TitleRecognizer.recognize(strokes) { result ->
            updateTitleButton()
            result.onSuccess { titleChoices(pageId, it, note = null) }
                .onFailure { titleChoices(pageId, emptyList(), note = "辨識失敗：${it.message}") }
        }
    }

    /** Candidates to pick from, plus typing it yourself and clearing it. */
    private fun titleChoices(pageId: Long, candidates: List<String>, note: String?) {
        val current = titleTexts[pageId]
        val items = ArrayList<Pair<String, () -> Unit>>()
        for (c in candidates) items += c to { setTitleText(pageId, c) }
        items += "✎ 自己輸入…" to { typeTitle(pageId, candidates.firstOrNull() ?: current ?: "") }
        if (current != null) items += "清除文字標題" to { setTitleText(pageId, null) }
        val b = AlertDialog.Builder(this).setTitle(note ?: "選擇章節標題")
            .setItems(items.map { it.first }.toTypedArray()) { _, which -> items[which].second() }
            .setNegativeButton("取消", null)
        b.show()
    }

    private fun typeTitle(pageId: Long, initial: String) {
        val input = android.widget.EditText(this).apply { setText(initial); textSize = 24f; setSingleLine(); selectAll() }
        AlertDialog.Builder(this).setTitle("章節標題").setView(input)
            .setPositiveButton("確定") { _, _ -> setTitleText(pageId, input.text.toString()) }
            .setNegativeButton("取消", null).show()
    }

    private fun setTitleText(pageId: Long, text: String?) {
        val t = text?.trim()?.ifEmpty { null }
        if (t == null) titleTexts.remove(pageId) else titleTexts[pageId] = t
        App.io.execute { db.setTitleText(pageId, t) }
        updateTitleButton()
    }

    /** Clears e-ink ghosting: a full-panel flash on BOOX, a plain repaint elsewhere. */
    private fun refreshPanel() {
        canvas.renderAll()
        raw?.refreshPanel() ?: canvas.show(null)
    }

    private fun showDiagnostics() {
        val loc = IntArray(2).also { canvas.getLocationOnScreen(it) }
        val page = editor?.page
        val strokes = page?.all?.toList().orEmpty()
        val titleStrokes = strokes.filter(PageLayout::isTitleStroke)
        val minTop = strokes.minOfOrNull { it.bounds.top }
        val msg = buildString {
            appendLine("版本 ${com.jingjeryen.booxnoter.BuildConfig.VERSION_NAME}，Onyx 筆：${if (onyx != null) "有" else "無"}")
            appendLine("畫布在螢幕上的位置：(${loc[0]}, ${loc[1]})，大小 ${canvas.width}×${canvas.height}")
            appendLine("縮放 %.3f，頁面在螢幕上：%s".format(canvas.scale, canvas.pageRectOnScreen().toShortString()))
            appendLine("標題帶：頁面座標 y < ${PageLayout.TITLE_BAND.toInt()}")
            appendLine("本頁筆畫 ${strokes.size} 筆，算作標題的 ${titleStrokes.size} 筆")
            appendLine("最上面一筆的頂端：y = ${minTop?.let { "%.0f".format(it) } ?: "-"}")
            appendLine("有標題的頁：${pages.count { it.id in titled }} / ${pages.size}")
            appendLine("最後一筆的起點：螢幕 $lastGestureScreen → 頁面 $lastGesturePage")
        }
        AlertDialog.Builder(this).setTitle("診斷資訊").setMessage(msg).setPositiveButton("好", null).show()
    }

    /**
     * 選單: only what has no quicker way in. Pen width (second tap on 鉛筆), eraser mode (second tap
     * on 橡皮), paste (the button on the page), deleting a page (long-press 清頁) and going back
     * (the system back key) live where they are used.
     */
    private fun showMenu() {
        val info = pages[pageIndex]
        val title = runCatching { LibraryDb.get().get(notebookId)?.title }.getOrNull() ?: ""
        val recordings = runCatching { com.jingjeryen.booxnoter.record.RecordingsList.load(notebookId).size }.getOrDefault(0)
        MenuSheet.show(this) {
            header(title.ifEmpty { "筆記本" }, "第 ${pageIndex + 1} 頁，共 ${pages.size} 頁")
            if (info.width <= info.height) {
                section("這一頁的背景")
                tiles(Background.entries.filter { it.forPortrait }.map { bg ->
                    MenuSheet.Tile(bg.label, bg.key == info.background, { c, w, h ->
                        // A corner of a page at a readable scale, so the pattern shows.
                        val s = w / 420f
                        c.scale(s, s)
                        InkRenderer.drawBackground(c, bg, 420f, h / s)
                    }) { setBackground(bg) }
                })
            }
            section("這本筆記")
            row("匯出 PDF", "整本，含章節書籤") { exportPdf() }
            row("新增錄影頁", "橫式 16:9，接在這一頁後面") { addRecordPage() }
            row("錄影素材", if (recordings == 0) "還沒有" else "$recordings 份，可以播放或刪除") { showRecordings() }
            if (onyx == null) {
                row(if (canvas.fingerDraws) "手指可書寫：開" else "手指可書寫：關", "沒有 BOOX 筆時用") {
                    canvas.fingerDraws = !canvas.fingerDraws
                    getSharedPreferences("editor", Context.MODE_PRIVATE).edit().putBoolean("fingerDraws", canvas.fingerDraws).apply()
                }
            }
            footer("v${com.jingjeryen.booxnoter.BuildConfig.VERSION_NAME} · 診斷資訊") { showDiagnostics() }
        }
    }
    private fun setBackground(bg: Background) {
        val info = pages[pageIndex]
        pages[pageIndex] = info.copy(background = bg.key)
        App.io.execute { db.setBackground(info.id, bg.key) }
        recorder?.backgroundChanged(info.id, bg.key)
        canvas.setBackgroundTemplate(bg)
    }

    // ---- recording (SPEC §4) ----

    private var recorder: Recorder? = null
    private val tick = object : Runnable {
        override fun run() { updateRecordingUi(); if (recorder?.state == Recorder.State.RECORDING) main.postDelayed(this, 1000) }
    }

    private fun startRecording() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        val page = pages.getOrNull(pageIndex) ?: return
        saveThumbnail()
        val title = runCatching { LibraryDb.get().get(notebookId)?.title }.getOrNull() ?: ""
        recorder = Recorder.start(db, notebookId, title, page.id) { msg -> main.post { alert(msg) } }
        updateRecordingUi()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_MIC) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startRecording()
        else alert("錄製需要麥克風權限。請在系統設定裡允許 BooxNoter 使用麥克風。")
    }

    private fun confirmStopRecording() {
        val r = recorder ?: return
        AlertDialog.Builder(this).setMessage("結束這次錄製？")
            .setPositiveButton("結束") { _, _ ->
                r.stop()
                recorder = null
                updateRecordingUi()
                val app = applicationContext
                App.io.execute { DriveSync.schedule(app) } // after the recorder's snapshot, also on io
                val air = r.airUs() / 1_000_000
                alert("錄製完成，影片長度 %d:%02d。\n素材在：文件/BooxNoter/recordings/%s".format(air / 60, air % 60, r.dir.name))
            }
            .setNegativeButton("繼續錄", null).show()
    }

    /** Toolbar switches to the recording set while a recording exists; the pause button shows the time. */
    private fun updateRecordingUi() {
        val r = recorder
        main.removeCallbacks(tick)
        if (r == null || r.state == Recorder.State.STOPPED) {
            toolbar.setItems(ToolbarView.EDIT_ITEMS)
            refreshTools()
            return
        }
        val paused = r.state == Recorder.State.PAUSED
        toolbar.setItems(ToolbarView.recordingItems(paused))
        val s = r.airUs() / 1_000_000
        val time = "%d:%02d".format(s / 60, s % 60)
        if (paused) {
            toolbar.setLabel(Icon.RESUME, "繼續 $time")
            toolbar.setSelected(Icon.RESUME, true)
        } else {
            toolbar.setLabel(Icon.PAUSE, "● $time")
            main.postDelayed(tick, 1000)
        }
        refreshTools()
    }

    /** This notebook's recordings (SPEC §4.4.1): play, delete one or several. */
    private fun showRecordings() = com.jingjeryen.booxnoter.record.RecordingsList.show(this, notebookId)

    /** Brief visual confirmation of a marker on the toolbar. */
    private fun flashMarker() {
        toolbar.setSelected(Icon.MARK, true)
        main.postDelayed({ toolbar.setSelected(Icon.MARK, false) }, 600)
    }

    private fun alert(msg: String) {
        if (!isFinishing) AlertDialog.Builder(this).setMessage(msg).setPositiveButton("好", null).show()
    }

    // ---- BOOX pen (raw drawing) ----

    override fun onGestureBegin(eraserTip: Boolean) {
        // The tool at pen-down applies to the whole gesture, even if the hold-to-erase button is
        // released before the pen lifts.
        rawGestureErases = eraserTip || tool == Tool.ERASER
        if (rawGestureErases && heldTool != null) erasedWhileHeld = true
    }

    override fun onGesture(g: RawGesture, eraserTip: Boolean) {
        val ed = editor ?: return
        val r = raw ?: return
        if (g.size == 0) return
        val xs = g.xs.copyOf(); val ys = g.ys.copyOf()
        canvas.viewToPage(xs, ys)
        lastGestureScreen = "(%.0f, %.0f)".format(g.xs[0], g.ys[0])
        lastGesturePage = "(%.0f, %.0f)".format(xs[0], ys[0])
        val scale = canvas.scale.takeIf { it > 0f } ?: 1f
        logClock(g)

        if (tool == Tool.LASSO && !rawGestureErases && !eraserTip) {
            // The loop was drawn by the firmware only: clear it like an erase, then select.
            val picked = Lasso.select(ed.page, xs, ys)
            r.commitErase(g.trackArea(pad = (LASSO_WIDTH * scale).toInt() + 6), areaErase = true)
            if (picked.isNotEmpty()) startSelection(picked)
            return
        }

        if ((rawGestureErases || eraserTip) && partialEraser) {
            rawGestureErases = false
            var area = g.trackArea(pad = (eraserRadius * scale).toInt() + 6)
            PartialEraser.erase(ed.page, xs, ys, g.size, eraserRadius, System.currentTimeMillis())?.let { edit ->
                ed.apply(edit)
                canvas.renderRegionSilently(edit.bounds)?.let { area = area.union(it.toArea()) }
            }
            r.commitErase(area, areaErase = false)
            refreshTools()
            return
        }

        if (rawGestureErases || eraserTip) {
            rawGestureErases = false
            val hits = LinkedHashMap<Long, Stroke>()
            for (i in 0 until g.size) {
                val j = maxOf(0, i - 1)
                for (s in StrokeEraser.hit(ed.page, xs[j], ys[j], xs[i], ys[i], eraserRadius)) hits[s.id] = s
            }
            var area = g.trackArea(pad = (eraserRadius * scale).toInt() + 6)
            if (hits.isNotEmpty()) {
                ed.apply(PageEdit.Remove(hits.values.toList()))
                canvas.renderRegionSilently(hits.values.fold(Box.EMPTY) { b, s -> b.union(s.bounds) })?.let { area = area.union(it.toArea()) }
            }
            r.commitErase(area, areaErase = false)
            refreshTools()
            return
        }

        val t0 = g.ts[0]
        val b = StrokeBuilder(penWidth, PenClock.strokeStartWallMs(t0, g.ts[g.size - 1], System.currentTimeMillis()), g.size)
        for (i in 0 until g.size) b.add(xs[i], ys[i], g.ps[i], (g.ts[i] - t0).toInt())
        val stroke = b.build(Ids.next())
        val pause = t0 - lastRawEndTs
        lastRawEndTs = g.ts[g.size - 1]
        val track = g.trackArea(pad = (penWidth * scale).toInt() + 6)

        val covered = if (scribbleEnabled) scribble.detect(stroke, ed.page, pause) else null
        if (covered != null) {
            ed.apply(PageEdit.Remove(covered))
            var area = track
            canvas.renderRegionSilently(covered.fold(Box.EMPTY) { acc, s -> acc.union(s.bounds) })?.let { area = area.union(it.toArea()) }
            r.commitErase(area, areaErase = true)
            startUndoCue()
        } else {
            ed.apply(PageEdit.Add(listOf(stroke)))
            val drawn = canvas.drawStrokeSilently(stroke)
            r.strokeDrawn(drawn?.toArea()?.union(track) ?: track)
        }
        refreshTools()
    }

    /**
     * Records which clock Onyx TouchPoint.timestamp uses (SPEC risk 3): the first strokes of each
     * editor session are logged next to the system clocks, to Documents/BooxNoter/logs.
     */
    private fun logClock(g: RawGesture) {
        val now = System.currentTimeMillis()
        val last = g.ts[g.size - 1]
        // Every gesture, to logcat: how late it reached the editor, and whether its clock was trusted.
        Log.d("PenClock", "gesture n=${g.size} dur=${last - g.ts[0]} ms lag=${now - last} ms wall=${PenClock.isWallClock(last, now)}")
        if (clockSamples >= 10) return
        clockSamples++
        val line = "tpFirst=${g.ts[0]} tpLast=${g.ts[g.size - 1]} n=${g.size} uptime=${SystemClock.uptimeMillis()} " +
            "elapsed=${SystemClock.elapsedRealtime()} wall=${System.currentTimeMillis()}\n"
        App.io.execute { runCatching { File(Storage.logsDir(), "pen-clock.txt").appendText(line) } }
    }

    // ---- fallback pen (MotionEvents) ----

    override fun onPenDown(x: Float, y: Float, pressure: Float, eventTimeMs: Long, eraserTip: Boolean) {
        erasingGesture = eraserTip || tool == Tool.ERASER
        if (erasingGesture) {
            if (heldTool != null) erasedWhileHeld = true
            erasing.clear()
            lastX = x; lastY = y
            if (partialEraser) {
                erasePathX.clear(); erasePathY.clear(); erasePathX += x; erasePathY += y
                canvas.showCursor(x, y, eraserRadius)
            } else eraseAlong(x, y, x, y)
            return
        }
        if (tool == Tool.LASSO) {
            lassoBuilder = StrokeBuilder(LASSO_WIDTH, 0L).apply { add(x, y, 1f, 0) }
            lastX = x; lastY = y
            return
        }
        strokeStartUptime = eventTimeMs
        lastGesturePage = "(%.0f, %.0f)".format(x, y)
        val b = StrokeBuilder(penWidth, System.currentTimeMillis() - (SystemClock.uptimeMillis() - eventTimeMs))
        b.add(x, y, pressure, 0)
        builder = b
        lastX = x; lastY = y; lastR = PressureModel.halfWidth(penWidth, pressure)
        canvas.liveDot(x, y, lastR)
    }

    override fun onPenMove(x: Float, y: Float, pressure: Float, eventTimeMs: Long) {
        if (erasingGesture) {
            if (partialEraser) {
                erasePathX += x; erasePathY += y
                canvas.showCursor(x, y, eraserRadius)
            } else eraseAlong(lastX, lastY, x, y)
            lastX = x; lastY = y
            return
        }
        lassoBuilder?.let { lb ->
            lb.add(x, y, 1f, 0)
            canvas.liveSegment(lastX, lastY, LASSO_WIDTH / 2f, x, y, LASSO_WIDTH / 2f)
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
            if (partialEraser) {
                val ed = editor
                val edit = ed?.let {
                    PartialEraser.erase(it.page, erasePathX.toFloatArray(), erasePathY.toFloatArray(), radius = eraserRadius, nowMs = System.currentTimeMillis())
                }
                if (edit != null) { ed.apply(edit); canvas.renderRegion(edit.bounds) }
                erasePathX.clear(); erasePathY.clear()
            }
            if (erasing.isNotEmpty()) {
                editor?.apply(PageEdit.Remove(erasing.toList()))
                erasing.clear()
            }
            lastStrokeEndUptime = eventTimeMs
            refreshTools()
            return
        }
        lassoBuilder?.let { lb ->
            lassoBuilder = null
            val ed = editor ?: return
            val loop = lb.build(0L)
            canvas.renderRegion(loop.bounds.inflate(LASSO_WIDTH)) // clear the loop's live ink
            val picked = Lasso.select(ed.page, loop.xs, loop.ys)
            if (picked.isNotEmpty()) startSelection(picked)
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
            startUndoCue()
        } else {
            ed.apply(PageEdit.Add(listOf(stroke)))
        }
        refreshTools()
    }

    override fun onPenCancel() {
        lassoBuilder?.let { lb -> lassoBuilder = null; if (lb.size > 0) canvas.renderRegion(lb.build(0L).bounds.inflate(LASSO_WIDTH)) }
        erasePathX.clear(); erasePathY.clear()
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

    // ---- undo cue after scribble-erase: the undo button turns black for 3 s ----

    private var undoCueActive = false
    private val endCue = Runnable { endUndoCue() }

    private fun startUndoCue() {
        undoCueActive = true
        toolbar.setEnabledState(Icon.UNDO, true)
        toolbar.setSelected(Icon.UNDO, true)
        toolbar.setLabel(Icon.UNDO, "還原塗抹")
        main.removeCallbacks(endCue)
        main.postDelayed(endCue, 3000)
    }

    private fun endUndoCue() {
        main.removeCallbacks(endCue)
        if (!undoCueActive) return
        undoCueActive = false
        toolbar.setLabel(Icon.UNDO, "復原")
        refreshTools()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        const val EXTRA_ID = "notebook_id"
        private const val REQ_PAGES = 1
        private const val REQ_MIC = 2
        private const val LONG_MS = 600L
        private const val A4_WIDTH_MM = 210f
        private const val DEFAULT_PEN_MM = 0.5f
        private val PEN_WIDTHS_MM = listOf(0.5f, 0.7f, 0.9f)
        private val PEN_WIDTH_NAMES = mapOf(0.5f to "細", 0.7f to "中", 0.9f to "粗")
        private const val MAX_LOADED_PAGES = 6
        /** Live ink width of the lasso loop (page units). */
        private const val LASSO_WIDTH = 2f
        /** How far a paste onto its own page is shifted so it does not hide the original. */
        private const val PASTE_OFFSET = 40f
    }
}

private fun Rect.toArea() = ScreenArea(left, top, right, bottom)

private class HandlerTimer(private val handler: Handler) : MainTimer {
    override val nowMillis: Long get() = SystemClock.uptimeMillis()
    override fun schedule(delayMillis: Long, action: () -> Unit): () -> Unit {
        val r = Runnable(action)
        handler.postDelayed(r, delayMillis)
        return { handler.removeCallbacks(r) }
    }
}

/**
 * The page canvas covers the whole screen (its pixels are screen pixels, as the Onyx SDK expects);
 * the toolbar sits on top of it on its docked side. Reports the area left for the page.
 */
private class EditorLayout(
    context: Context,
    private val toolbar: ToolbarView,
    private val canvas: PageCanvasView,
    private val titleButton: TextView,
    private val pasteButton: TextView,
    private val onAreas: (content: Rect, toolbar: Rect) -> Unit,
) : ViewGroup(context) {

    private val lastContent = Rect()

    init {
        addView(canvas); addView(toolbar); addView(titleButton); addView(pasteButton)
    }

    /** The paste button's place: the page's bottom-right corner, on screen; empty while hidden. */
    fun pasteButtonRect(): Rect {
        if (pasteButton.visibility != View.VISIBLE) return Rect()
        val page = canvas.pageRectOnScreen()
        if (page.isEmpty) return Rect()
        val right = page.right - 16; val bottom = page.bottom - 16
        return Rect(right - PASTE_BUTTON_W, bottom - PASTE_BUTTON_H, right, bottom)
    }

    fun toolbarRect() = Rect(toolbar.left, toolbar.top, toolbar.right, toolbar.bottom)

    /** The title button's place: the right end of the page's title band, on screen. */
    fun titleButtonRect(): Rect {
        val page = canvas.pageRectOnScreen()
        if (page.isEmpty) return Rect()
        val band = (PageLayout.TITLE_BAND * canvas.scale).toInt()
        val h = (band * 0.62f).toInt()
        val w = TITLE_BUTTON_W
        val right = page.right - 12
        val top = page.top + (band - h) / 2
        return Rect(right - w, top, right, top + h)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec); val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        val exact = { v: Int -> MeasureSpec.makeMeasureSpec(v, MeasureSpec.EXACTLY) }
        canvas.measure(exact(w), exact(h))
        if (toolbar.dock.vertical) toolbar.measure(exact(TOOLBAR_PX), exact(h)) else toolbar.measure(exact(w), exact(TOOLBAR_PX))
        val tb = titleButtonRect()
        titleButton.measure(exact(maxOf(tb.width(), 1)), exact(maxOf(tb.height(), 1)))
        pasteButton.measure(exact(PASTE_BUTTON_W), exact(PASTE_BUTTON_H))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l; val h = b - t; val k = TOOLBAR_PX
        canvas.layout(0, 0, w, h)
        val content = when (toolbar.dock) {
            Dock.LEFT -> { toolbar.layout(0, 0, k, h); Rect(k, 0, w, h) }
            Dock.RIGHT -> { toolbar.layout(w - k, 0, w, h); Rect(0, 0, w - k, h) }
            Dock.TOP -> { toolbar.layout(0, 0, w, k); Rect(0, k, w, h) }
            Dock.BOTTOM -> { toolbar.layout(0, h - k, w, h); Rect(0, 0, w, h - k) }
        }
        if (content != lastContent) {
            lastContent.set(content)
            onAreas(content, toolbarRect())
        }
        // Placed after onAreas, which fits the page into the content area.
        val tb = titleButtonRect()
        if (titleButton.measuredWidth != tb.width() || titleButton.measuredHeight != tb.height()) {
            val exact = { v: Int -> MeasureSpec.makeMeasureSpec(maxOf(v, 1), MeasureSpec.EXACTLY) }
            titleButton.measure(exact(tb.width()), exact(tb.height()))
        }
        titleButton.layout(tb.left, tb.top, tb.right, tb.bottom)
        val pb = pasteButtonRect()
        if (!pb.isEmpty) pasteButton.layout(pb.left, pb.top, pb.right, pb.bottom)
    }

    companion object {
        /** ≈12.7 mm on the 300 ppi Go 10.3 panel. */
        const val TOOLBAR_PX = 150
        const val TITLE_BUTTON_W = 230
        const val PASTE_BUTTON_W = 260
        const val PASTE_BUTTON_H = 100
    }
}

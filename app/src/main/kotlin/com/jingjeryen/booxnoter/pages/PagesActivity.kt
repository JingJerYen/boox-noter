package com.jingjeryen.booxnoter.pages

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import com.jingjeryen.booxnoter.App
import com.jingjeryen.booxnoter.core.Chapter
import com.jingjeryen.booxnoter.core.Chapters
import com.jingjeryen.booxnoter.editor.Background
import com.jingjeryen.booxnoter.storage.LibraryDb
import com.jingjeryen.booxnoter.storage.NotebookDb
import com.jingjeryen.booxnoter.storage.PageSummary
import com.jingjeryen.booxnoter.storage.Storage

/**
 * Page overview (SPEC §3.6): thumbnails three per row, grouped by chapter under the chapter's
 * handwritten title. Tap a page to open it. Long-press to select pages, then delete them, move
 * them elsewhere in the notebook (tap the page they should go before), or move them to another
 * notebook. Reordering is select-then-tap instead of dragging: dragging is laggy on e-ink.
 *
 * Returns the chosen page id in [EXTRA_PAGE_ID]; the editor reloads the page list either way.
 */
class PagesActivity : Activity() {

    private enum class Mode { BROWSE, SELECT, PICK_TARGET }

    private sealed interface Row {
        data class Header(val chapter: Chapter, val titlePageId: Long?) : Row
        data class Cells(val indexes: IntArray) : Row
    }

    private lateinit var notebookId: String
    private var db: NotebookDb? = null
    private val main = Handler(Looper.getMainLooper())

    private var pages: List<PageSummary> = emptyList()
    private var rows: List<Row> = emptyList()
    private var currentPageId = 0L
    private var mode = Mode.BROWSE
    private val selected = LinkedHashSet<Long>()

    private lateinit var list: ListView
    private lateinit var adapter: RowsAdapter
    private lateinit var info: TextView
    private lateinit var actionBar: LinearLayout
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        notebookId = intent.getStringExtra(EXTRA_NOTEBOOK_ID) ?: run { finish(); return }
        currentPageId = intent.getLongExtra(EXTRA_PAGE_ID, 0L)
        setResult(RESULT_OK, Intent().putExtra(EXTRA_PAGE_ID, currentPageId))
        buildUi()
        App.io.execute {
            val d = NotebookDb.open(Storage.notebookFile(notebookId))
            db = d
            Thumbs.forgetTitles()
            reloadOnIo()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacksAndMessages(null)
        val d = db
        App.io.execute { d?.close() }
    }

    // ---- data ----

    /** Reads the page list (io thread) and shows it. */
    private fun reloadOnIo() {
        val d = db ?: return
        val ps = d.pageSummaries()
        main.post { show(ps) }
    }

    private fun show(ps: List<PageSummary>) {
        pages = ps
        val chapters = Chapters.of(ps.map { it.hasTitle })
        val r = ArrayList<Row>()
        for (ch in chapters) {
            r += Row.Header(ch, ch.titlePage?.let { ps[it].id })
            var i = ch.first
            while (i <= ch.last) {
                val n = minOf(COLUMNS, ch.last - i + 1)
                r += Row.Cells(IntArray(n) { i + it })
                i += n
            }
        }
        rows = r
        selected.retainAll(ps.map { it.id }.toSet())
        info.text = "共 ${ps.size} 頁 · ${chapters.count { it.number > 0 }} 章"
        adapter.notifyDataSetChanged()
        updateBars()
        // Start where the current page is.
        val idx = ps.indexOfFirst { it.id == currentPageId }
        if (idx >= 0) {
            val row = rows.indexOfFirst { it is Row.Cells && idx in it.indexes }
            if (row >= 0 && list.firstVisiblePosition == 0) list.setSelection(maxOf(0, row - 1))
        }
    }

    // ---- UI ----

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE) }

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(24, 16, 24, 16)
        }
        top += button("← 返回") { finish() }
        info = TextView(this).apply {
            textSize = 24f; setTextColor(Color.BLACK); setPadding(32, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        top += info
        // Paging buttons: e-ink is clearer jumping a screen than scrolling.
        top += button("▲") { list.scrollListBy(-(list.height * 0.85f).toInt()) }
        top += button("▼") { list.scrollListBy((list.height * 0.85f).toInt()) }
        root += top
        root += divider()

        adapter = RowsAdapter()
        list = ListView(this).apply {
            adapter = this@PagesActivity.adapter
            divider = null
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root += list

        actionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(24, 16, 24, 16); setBackgroundColor(Color.WHITE)
        }
        status = TextView(this).apply {
            textSize = 22f; setTextColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        root += divider()
        root += actionBar
        setContentView(root)
        updateBars()
    }

    private fun updateBars() {
        actionBar.removeAllViews()
        actionBar += status
        when (mode) {
            Mode.BROWSE -> {
                status.text = "點一頁開啟 · 長按選取"
            }
            Mode.SELECT -> {
                status.text = "已選 ${selected.size} 頁"
                actionBar += button("移動") { if (selected.isNotEmpty()) { mode = Mode.PICK_TARGET; updateBars() } }
                actionBar += button("搬到…") { if (selected.isNotEmpty()) moveToNotebook() }
                actionBar += button("刪除") { if (selected.isNotEmpty()) confirmDelete() }
                actionBar += button("取消") { exitSelection() }
            }
            Mode.PICK_TARGET -> {
                status.text = "點一頁：選取的 ${selected.size} 頁會移到它前面"
                actionBar += button("放到最後") { moveSelectedBefore(null) }
                actionBar += button("取消") { mode = Mode.SELECT; updateBars() }
            }
        }
    }

    private fun exitSelection() {
        mode = Mode.BROWSE
        selected.clear()
        updateBars()
        adapter.notifyDataSetChanged()
    }

    private fun onCellTap(p: PageSummary) {
        when (mode) {
            Mode.BROWSE -> {
                setResult(RESULT_OK, Intent().putExtra(EXTRA_PAGE_ID, p.id))
                finish()
            }
            Mode.SELECT -> {
                if (!selected.remove(p.id)) selected += p.id
                if (selected.isEmpty()) mode = Mode.BROWSE
                updateBars(); adapter.notifyDataSetChanged()
            }
            Mode.PICK_TARGET -> if (p.id !in selected) moveSelectedBefore(p.id)
        }
    }

    private fun onCellLongPress(p: PageSummary) {
        if (mode == Mode.PICK_TARGET) return
        mode = Mode.SELECT
        selected += p.id
        updateBars(); adapter.notifyDataSetChanged()
    }

    // ---- operations (disk work on the io thread, then reload) ----

    private fun moveSelectedBefore(targetId: Long?) {
        val moving = pages.map { it.id }.filter { it in selected }
        val rest = pages.map { it.id }.filter { it !in selected }.toMutableList()
        val at = targetId?.let { rest.indexOf(it) }?.takeIf { it >= 0 } ?: rest.size
        rest.addAll(at, moving)
        mode = Mode.SELECT
        App.io.execute { db?.reorder(rest); reloadOnIo() }
    }

    private fun confirmDelete() {
        AlertDialog.Builder(this).setMessage("確定刪除選取的 ${selected.size} 頁？此動作無法復原。")
            .setPositiveButton("刪除") { _, _ ->
                val ids = selected.toList()
                val all = ids.size == pages.size
                exitSelection()
                App.io.execute {
                    val d = db ?: return@execute
                    d.deletePages(ids)
                    // A notebook always keeps one page.
                    if (all) d.addPage(1.0, NotebookDb.PAGE_W, NotebookDb.PAGE_H, Background.LINES.key)
                    ids.forEach { Thumbs.forget(this, notebookId, it) }
                    LibraryDb.get().touch(notebookId, d.pages().size)
                    reloadOnIo()
                }
            }
            .setNegativeButton("取消", null).show()
    }

    private fun moveToNotebook() {
        val others = LibraryDb.get().list().filter { it.id != notebookId }
        val labels = (listOf("＋ 新增筆記本") + others.map { it.title }).toTypedArray()
        AlertDialog.Builder(this).setTitle("搬到哪一本筆記本？")
            .setItems(labels) { _, which ->
                val targetId = if (which == 0) {
                    LibraryDb.get().create("新筆記本", LibraryDb.get().get(notebookId)?.folderId).id.also { newId ->
                        // A new notebook starts with one empty page; drop it so the moved pages are all it has.
                        App.io.execute { NotebookDb.open(Storage.notebookFile(newId)).use { nb -> nb.deletePages(nb.pages().map { it.id }) } }
                    }
                } else others[which - 1].id
                val ids = pages.map { it.id }.filter { it in selected }
                val all = ids.size == pages.size
                exitSelection()
                App.io.execute {
                    val d = db ?: return@execute
                    NotebookDb.open(Storage.notebookFile(targetId)).use { target ->
                        d.movePagesTo(target, ids)
                        LibraryDb.get().touch(targetId, target.pages().size)
                    }
                    if (all) d.addPage(1.0, NotebookDb.PAGE_W, NotebookDb.PAGE_H, Background.LINES.key)
                    ids.forEach { Thumbs.forget(this, notebookId, it) }
                    LibraryDb.get().touch(notebookId, d.pages().size)
                    reloadOnIo()
                }
            }
            .setNegativeButton("取消", null).show()
    }

    // ---- list ----

    private inner class RowsAdapter : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getViewTypeCount() = 2
        override fun getItemViewType(position: Int) = if (rows[position] is Row.Header) 0 else 1
        override fun isEnabled(position: Int) = false

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View = when (val r = rows[position]) {
            is Row.Header -> header(convertView as? LinearLayout ?: newHeader(), r)
            is Row.Cells -> cells(convertView as? LinearLayout ?: newCellRow(), r)
        }
    }

    /** A chapter header: the handwritten title, large, on its own line; "第 n 章 · 頁" under it. */
    /** The editor's page scale (px per page unit, saved by the editor), so a title looks as written. */
    private val titleScale by lazy {
        getSharedPreferences("editor", MODE_PRIVATE).getFloat("pageScale", 0f).takeIf { it > 0f }
            ?: (resources.displayMetrics.widthPixels * 0.92f / com.jingjeryen.booxnoter.core.PageLayout.PORTRAIT_W)
    }
    private val titleMaxWidth by lazy { resources.displayMetrics.widthPixels - 80f }

    private fun newHeader() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(32, 36, 32, 8)
        addView(ImageView(this@PagesActivity).apply { adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_START })
        addView(TextView(this@PagesActivity).apply { textSize = 20f; setTextColor(Color.DKGRAY); setPadding(4, 6, 0, 0) })
    }

    private fun header(v: LinearLayout, r: Row.Header): View {
        val img = v.getChildAt(0) as ImageView
        val label = v.getChildAt(1) as TextView
        val ch = r.chapter
        val range = if (ch.pageCount == 1) "第 ${ch.first + 1} 頁" else "第 ${ch.first + 1}–${ch.last + 1} 頁"
        val name = if (ch.number > 0) pages.getOrNull(ch.first)?.titleText else null
        label.text = when {
            ch.number == 0 -> "（未分章）· $range"
            name != null -> "第 ${ch.number} 章　$name　· $range"
            else -> "第 ${ch.number} 章 · $range"
        }
        label.textSize = if (name != null) 24f else 20f
        label.setTextColor(if (name != null) Color.BLACK else Color.DKGRAY)
        label.typeface = if (ch.number == 0) Typeface.DEFAULT else Typeface.DEFAULT_BOLD
        img.setImageBitmap(null)
        img.visibility = if (r.titlePageId == null) View.GONE else View.VISIBLE
        val pid = r.titlePageId ?: return v
        img.tag = pid
        App.io.execute {
            val bmp = db?.let { Thumbs.title(it, pid, titleScale, titleMaxWidth) }
            main.post {
                if (img.tag != pid) return@post
                // Exactly the bitmap's pixels: an ImageView would scale it by the screen density.
                img.layoutParams = LinearLayout.LayoutParams(bmp?.width ?: 0, bmp?.height ?: 0)
                img.scaleType = ImageView.ScaleType.FIT_XY
                img.setImageBitmap(bmp)
            }
        }
        return v
    }

    private fun newCellRow() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(16, 8, 16, 8)
        repeat(COLUMNS) {
            addView(ThumbCell(this@PagesActivity), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun cells(v: LinearLayout, r: Row.Cells): View {
        for (k in 0 until COLUMNS) {
            val cell = v.getChildAt(k) as ThumbCell
            if (k >= r.indexes.size) { cell.visibility = View.INVISIBLE; cell.setOnClickListener(null); cell.setOnLongClickListener(null); continue }
            val idx = r.indexes[k]
            val p = pages[idx]
            cell.visibility = View.VISIBLE
            cell.bind(idx + 1, p.id == currentPageId, p.id in selected, Thumbs.cached(p.id, p.updatedAt))
            cell.tag = p.id
            cell.setOnClickListener { onCellTap(p) }
            cell.setOnLongClickListener { onCellLongPress(p); true }
            if (Thumbs.cached(p.id, p.updatedAt) == null) {
                App.io.execute {
                    val d = db ?: return@execute
                    val bmp = runCatching { Thumbs.load(this, notebookId, d, p) }.getOrNull()
                    main.post { if (cell.tag == p.id) cell.setBitmap(bmp) }
                }
            }
        }
        return v
    }

    // ---- small helpers ----

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; textSize = 22f; isAllCaps = false
        setTextColor(Color.WHITE); setBackgroundColor(Color.BLACK)
        setPadding(28, 16, 28, 16); stateListAnimator = null
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = 16 }
        setOnClickListener { onClick() }
    }

    private fun divider() = View(this).apply {
        setBackgroundColor(Color.BLACK)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 2)
    }

    private operator fun LinearLayout.plusAssign(v: View) = addView(v)

    companion object {
        const val EXTRA_NOTEBOOK_ID = "notebook_id"
        const val EXTRA_PAGE_ID = "page_id"
        const val COLUMNS = 3
    }
}

/** One thumbnail: page image, page number, thick frame for the current page, black corner tick when selected. */
private class ThumbCell(context: Context) : View(context) {
    private var number = 0
    private var current = false
    private var picked = false
    private var bmp: Bitmap? = null
    private val frame = Paint().apply { style = Paint.Style.STROKE; color = Color.BLACK; isAntiAlias = true }
    private val fill = Paint().apply { color = Color.BLACK; isAntiAlias = true }
    private val text = Paint().apply { color = Color.BLACK; textAlign = Paint.Align.CENTER; isAntiAlias = true; textSize = 30f }
    private val white = Paint().apply { color = Color.WHITE; textAlign = Paint.Align.CENTER; isAntiAlias = true; textSize = 30f; isFakeBoldText = true }
    private val placeholder = Paint().apply { color = 0xFFF0F0F0.toInt() }
    private val scaled = Paint(Paint.FILTER_BITMAP_FLAG)

    fun bind(number: Int, current: Boolean, picked: Boolean, bmp: Bitmap?) {
        this.number = number; this.current = current; this.picked = picked; this.bmp = bmp
        invalidate()
    }

    fun setBitmap(b: Bitmap?) { bmp = b; invalidate() }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val imgW = w - 2 * PAD
        val imgH = imgW * Thumbs.HEIGHT / Thumbs.WIDTH
        setMeasuredDimension(w, imgH + 2 * PAD + LABEL)
    }

    override fun onDraw(c: Canvas) {
        val imgW = width - 2 * PAD
        val imgH = imgW * Thumbs.HEIGHT / Thumbs.WIDTH
        val r = RectF(PAD.toFloat(), PAD.toFloat(), (PAD + imgW).toFloat(), (PAD + imgH).toFloat())
        val b = bmp
        if (b != null) c.drawBitmap(b, null, r, scaled) else c.drawRect(r, placeholder)
        frame.strokeWidth = if (current) 8f else 2f
        c.drawRect(r, frame)
        c.drawText("$number", width / 2f, r.bottom + LABEL - 12f, text)
        if (picked) {
            // Big black corner badge with a tick: unmistakable on a monochrome panel.
            val cx = r.right - 36f; val cy = r.top + 36f
            c.drawCircle(cx, cy, 30f, fill)
            c.drawText("✓", cx, cy + 11f, white)
            frame.strokeWidth = 6f
            c.drawRect(r.left + 6f, r.top + 6f, r.right - 6f, r.bottom - 6f, frame)
        }
    }

    companion object {
        const val PAD = 12
        const val LABEL = 44
    }
}

package com.jingjeryen.booxnoter.library

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.jingjeryen.booxnoter.BuildConfig
import com.jingjeryen.booxnoter.drive.DriveAuth
import com.jingjeryen.booxnoter.drive.DriveState
import com.jingjeryen.booxnoter.drive.DriveSync
import com.jingjeryen.booxnoter.editor.EditorActivity
import com.jingjeryen.booxnoter.storage.FolderInfo
import com.jingjeryen.booxnoter.storage.LibraryDb
import com.jingjeryen.booxnoter.storage.NotebookInfo
import com.jingjeryen.booxnoter.storage.Storage
import com.jingjeryen.booxnoter.storage.TagInfo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The library: folders (any depth, with a breadcrumb path), notebooks and tags.
 * Tapping a tag shows every notebook with that tag, whatever its folder. Long-press a notebook or
 * folder for rename / move / tags / delete. The map page (M6) will add a hand-drawn way to organise.
 */
class LibraryActivity : Activity() {

    private val lib get() = LibraryDb.get()
    private val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.TAIWAN)

    /** Folder being shown (null: top level). */
    private var folderId: String? = null
    /** Tag filter (null: browse by folder). */
    private var tagId: Long? = null

    private lateinit var crumbs: LinearLayout
    private lateinit var tagRow: LinearLayout
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        folderId = savedInstanceState?.getString("folder")
        tagId = savedInstanceState?.getLong("tag", -1L)?.takeIf { it >= 0 }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("folder", folderId)
        out.putLong("tag", tagId ?: -1L)
    }

    override fun onResume() {
        super.onResume()
        if (!Storage.hasAccess()) showPermissionScreen() else { showLibrary(); DriveSync.schedule(this) }
    }

    // ---- Google Drive (SPEC §7) ----

    /** Connect, or see the last upload and upload now / disconnect. */
    private fun showDrive() {
        val state = DriveState.load(this)
        val what = "只在 Wi-Fi 下上傳：筆記本（.bnote 和 PDF）、錄影素材、當機日誌，放在 Google Drive 的「BooxNoter」資料夾。只能存取本 app 自己建立的檔案。"
        if (!state.connected) {
            AlertDialog.Builder(this).setTitle("Google Drive").setMessage(what)
                .setPositiveButton("連接 Google Drive") { _, _ -> connectDrive() }
                .setNegativeButton("取消", null).show()
            return
        }
        val last = if (state.lastRunAt > 0) dateFmt.format(Date(state.lastRunAt)) else "還沒上傳過"
        val status = buildString {
            append("已連接。$what\n\n上次：$last")
            if (state.lastResult.isNotEmpty()) append("\n").append(state.lastResult)
            if (state.lastError.isNotEmpty()) append("\n⚠ ").append(state.lastError)
        }
        AlertDialog.Builder(this).setTitle("Google Drive").setMessage(status)
            .setPositiveButton("立即上傳") { _, _ -> DriveSync.schedule(this); toastLike("已排入上傳，連上 Wi-Fi 就會開始。稍後再打開這裡看結果。") }
            .setNeutralButton("中斷連接") { _, _ ->
                DriveSync.cancel(this)
                DriveState.load(this).apply { connected = false; save() }
            }
            .setNegativeButton("關閉", null).show()
    }

    private fun connectDrive() {
        DriveAuth.connect(this) { result ->
            result.onSuccess {
                DriveState.load(this).apply { connected = true; save() }
                DriveSync.schedule(this)
                toastLike("已連接 Google Drive，連上 Wi-Fi 就會開始上傳。")
            }.onFailure {
                toastLike("連接失敗：${it.message}\n\n若顯示錯誤代碼 10（DEVELOPER_ERROR），通常是 Google Cloud 的 Android 用戶端還沒建立，或套件名稱、SHA-1 不符。")
            }
        }
    }

    @Deprecated("Activity result API needs AndroidX; the platform callback is fine here.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        DriveAuth.onActivityResult(this, requestCode, data)
    }

    @Deprecated("Platform back handling; no AndroidX.")
    override fun onBackPressed() {
        when {
            tagId != null -> { tagId = null; refresh() }
            folderId != null -> { folderId = lib.folder(folderId!!)?.parentId; refresh() }
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    private fun showPermissionScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(80, 80, 80, 80)
        }
        root += text("BooxNoter 把筆記存在「文件/BooxNoter」，解除安裝也不會遺失。\n\n請允許「所有檔案存取權」。", 26f)
        root += bigButton("前往設定") {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        }
        setContentView(root)
    }

    private fun showLibrary() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 40, 48, 24)
            setBackgroundColor(Color.WHITE)
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header += text("BooxNoter", 38f, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        header += bigButton("錄影") { com.jingjeryen.booxnoter.record.RecordingsList.show(this, null) }
        header += bigButton("雲端") { showDrive() }
        header += bigButton("＋ 資料夾") { promptText("新增資料夾", "") { lib.createFolder(it, folderId); refresh() } }
        header += bigButton("＋ 筆記本") {
            promptText("新增筆記本", "") { title -> openNotebook(lib.create(title, folderId)) }
        }
        root += header
        root += text("v${BuildConfig.VERSION_NAME}", 16f).apply { setTextColor(Color.DKGRAY) }

        crumbs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, 24, 0, 8) }
        root += HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(crumbs) }
        tagRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, 8, 0, 16) }
        root += HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(tagRow) }
        root += rule()

        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root += ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(list)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        setContentView(root)
        refresh()
    }

    private fun refresh() {
        if (!::list.isInitialized) return
        // A folder deleted elsewhere: fall back to the top level.
        if (folderId != null && lib.folder(folderId!!) == null) folderId = null
        val tags = lib.tags()
        if (tagId != null && tags.none { it.id == tagId }) tagId = null

        crumbs.removeAllViews()
        val tid = tagId
        if (tid != null) {
            crumbs += crumb("書庫", bold = false) { tagId = null; refresh() }
            crumbs += text("  ›  ", 24f)
            crumbs += crumb("標籤：${tags.first { it.id == tid }.name}", bold = true) {}
        } else {
            crumbs += crumb("書庫", bold = folderId == null) { folderId = null; refresh() }
            for (f in lib.path(folderId)) {
                crumbs += text("  ›  ", 24f)
                crumbs += crumb(f.name, bold = f.id == folderId) { folderId = f.id; refresh() }
            }
        }

        tagRow.removeAllViews()
        if (tags.isNotEmpty()) {
            tagRow += text("標籤 ", 20f).apply { setTextColor(Color.DKGRAY) }
            for (t in tags) tagRow += chip(t.name, selected = t.id == tagId) { tagId = if (tagId == t.id) null else t.id; refresh() }
        }

        list.removeAllViews()
        val folders = if (tid == null) lib.foldersIn(folderId) else emptyList()
        val books = if (tid != null) lib.notebooksTagged(tid) else lib.notebooksIn(folderId)
        for (f in folders) list += folderRow(f)
        for (b in books) list += notebookRow(b)
        if (folders.isEmpty() && books.isEmpty()) {
            list += text(if (tid != null) "\n沒有筆記本使用這個標籤。" else "\n這裡還沒有東西。按右上角「＋ 筆記本」或「＋ 資料夾」。", 24f)
        }
    }

    // ---- rows ----

    private fun folderRow(f: FolderInfo): View = row {
        val count = lib.notebookCountUnder(f.id)
        addView(text("▸ ${f.name}", 30f, bold = true))
        addView(text("資料夾 · $count 本筆記本", 20f).apply { setTextColor(Color.DKGRAY) })
        setOnClickListener { folderId = f.id; refresh() }
        setOnLongClickListener { folderMenu(f); true }
    }

    private fun notebookRow(b: NotebookInfo): View = row {
        addView(text(b.title, 30f))
        val tags = lib.tagsOf(b.id)
        val where = if (tagId != null) lib.path(b.folderId).joinToString(" › ") { it.name }.ifEmpty { "書庫" } + " · " else ""
        val tagText = if (tags.isEmpty()) "" else " · " + tags.joinToString(" ") { "#${it.name}" }
        addView(text("$where${b.pageCount} 頁 · ${dateFmt.format(Date(b.updatedAt))}$tagText", 20f).apply { setTextColor(Color.DKGRAY) })
        setOnClickListener { openNotebook(b) }
        setOnLongClickListener { notebookMenu(b); true }
    }

    private inline fun row(build: LinearLayout.() -> Unit): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(24, 30, 24, 30)
        background = LayerDrawable(arrayOf(ColorDrawable(Color.BLACK), ColorDrawable(Color.WHITE))).apply { setLayerInset(1, 0, 0, 0, 2) }
        build()
    }

    // ---- menus ----

    private fun notebookMenu(b: NotebookInfo) {
        AlertDialog.Builder(this).setTitle(b.title)
            .setItems(arrayOf("重新命名", "移到資料夾…", "標籤…", "刪除")) { _, which ->
                when (which) {
                    0 -> promptText("重新命名", b.title) { lib.rename(b.id, it); refresh() }
                    1 -> pickFolder("移到哪個資料夾？", exclude = null) { lib.moveNotebook(b.id, it); refresh() }
                    2 -> editTags(b)
                    3 -> AlertDialog.Builder(this).setMessage("確定刪除「${b.title}」？此動作無法復原。")
                        .setPositiveButton("刪除") { _, _ -> lib.delete(b.id); refresh() }
                        .setNegativeButton("取消", null).show()
                }
            }.show()
    }

    private fun folderMenu(f: FolderInfo) {
        AlertDialog.Builder(this).setTitle(f.name)
            .setItems(arrayOf("重新命名", "移到資料夾…", "刪除資料夾（內容移到上一層）")) { _, which ->
                when (which) {
                    0 -> promptText("重新命名", f.name) { lib.renameFolder(f.id, it); refresh() }
                    1 -> pickFolder("移到哪個資料夾？", exclude = f.id) {
                        if (!lib.moveFolder(f.id, it)) toastLike("不能把資料夾移到它自己裡面")
                        refresh()
                    }
                    2 -> AlertDialog.Builder(this).setMessage("刪除資料夾「${f.name}」？裡面的筆記本和子資料夾會移到上一層，不會被刪除。")
                        .setPositiveButton("刪除") { _, _ -> lib.deleteFolder(f.id); refresh() }
                        .setNegativeButton("取消", null).show()
                }
            }.show()
    }

    /** Folder tree as an indented list; [exclude] hides a folder and everything under it. */
    private fun pickFolder(title: String, exclude: String?, onPick: (String?) -> Unit) {
        val all = lib.folders()
        val out = ArrayList<Pair<String, String?>>()
        out += "（書庫最上層）" to null
        fun walk(parent: String?, depth: Int) {
            for (f in all.filter { it.parentId == parent }) {
                if (f.id == exclude) continue
                out += ("　".repeat(depth) + "▸ " + f.name) to f.id
                walk(f.id, depth + 1)
            }
        }
        walk(null, 1)
        AlertDialog.Builder(this).setTitle(title)
            .setItems(out.map { it.first }.toTypedArray()) { _, which -> onPick(out[which].second) }
            .setNegativeButton("取消", null).show()
    }

    private fun editTags(b: NotebookInfo) {
        val all = lib.tags()
        val mine = lib.tagsOf(b.id).map { it.id }.toMutableSet()
        val names = all.map { it.name }.toTypedArray()
        val checked = BooleanArray(all.size) { all[it].id in mine }
        AlertDialog.Builder(this).setTitle("「${b.title}」的標籤")
            .setMultiChoiceItems(names, checked) { _, i, on -> if (on) mine += all[i].id else mine -= all[i].id }
            .setPositiveButton("確定") { _, _ -> lib.setTags(b.id, mine); refresh() }
            .setNeutralButton("＋ 新標籤") { _, _ ->
                promptText("新標籤", "") { name ->
                    val t: TagInfo = lib.tag(name.removePrefix("#"))
                    lib.setTags(b.id, mine + t.id); refresh()
                }
            }
            .setNegativeButton("取消", null).show()
    }

    private fun promptText(title: String, initial: String, onOk: (String) -> Unit) {
        val input = EditText(this).apply { setText(initial); textSize = 26f; setSingleLine() }
        AlertDialog.Builder(this).setTitle(title).setView(input)
            .setPositiveButton("確定") { _, _ ->
                onOk(input.text.toString().trim().ifEmpty { "未命名 ${dateFmt.format(Date())}" })
            }
            .setNegativeButton("取消", null).show()
    }

    private fun toastLike(msg: String) = AlertDialog.Builder(this).setMessage(msg).setPositiveButton("好", null).show()

    private fun openNotebook(b: NotebookInfo) {
        startActivity(Intent(this, EditorActivity::class.java).putExtra(EditorActivity.EXTRA_ID, b.id))
    }

    // ---- widgets ----

    private fun text(s: String, size: Float, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(Color.BLACK)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun crumb(label: String, bold: Boolean, onClick: () -> Unit) = text(label, 24f, bold).apply {
        setPadding(4, 12, 4, 12)
        setOnClickListener { onClick() }
    }

    private fun chip(label: String, selected: Boolean, onClick: () -> Unit) = TextView(this).apply {
        text = "#$label"; textSize = 20f
        setTextColor(if (selected) Color.WHITE else Color.BLACK)
        background = if (selected) ColorDrawable(Color.BLACK)
        else LayerDrawable(arrayOf(ColorDrawable(Color.BLACK), ColorDrawable(Color.WHITE))).apply { setLayerInset(1, 2, 2, 2, 2) }
        setPadding(24, 10, 24, 10)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = 16 }
        setOnClickListener { onClick() }
    }

    private fun bigButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; textSize = 22f; isAllCaps = false
        setTextColor(Color.WHITE); setBackgroundColor(Color.BLACK)
        setPadding(32, 20, 32, 20)
        stateListAnimator = null
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = 16 }
        setOnClickListener { onClick() }
    }

    private fun rule() = View(this).apply {
        setBackgroundColor(Color.BLACK)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 2)
    }

    private operator fun LinearLayout.plusAssign(v: View) = addView(v)
}

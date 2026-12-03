package com.jingjeryen.booxnoter.library

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.jingjeryen.booxnoter.BuildConfig
import com.jingjeryen.booxnoter.editor.EditorActivity
import com.jingjeryen.booxnoter.storage.LibraryDb
import com.jingjeryen.booxnoter.storage.NotebookInfo
import com.jingjeryen.booxnoter.storage.Storage
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Notebook list. Folders, tags and the map page arrive in M2/M6. */
class LibraryActivity : Activity() {

    private lateinit var list: LinearLayout
    private val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.TAIWAN)

    override fun onResume() {
        super.onResume()
        if (!Storage.hasAccess()) showPermissionScreen() else showLibrary()
    }

    private fun showPermissionScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(80, 80, 80, 80)
        }
        root += text("BooxNoter 把筆記存在「文件/BooxNoter」，解除安裝也不會遺失。\n\n請允許「所有檔案存取權」。", 26f)
        root += bigButton("前往設定") {
            startActivity(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")),
            )
        }
        setContentView(root)
    }

    private fun showLibrary() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 24)
            setBackgroundColor(Color.WHITE)
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header += text("BooxNoter", 40f, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        header += bigButton("＋ 新增筆記本") { promptTitle("新增筆記本", "") { title -> openNotebook(LibraryDb.get().create(title)) } }
        root += header
        root += text("v${BuildConfig.VERSION_NAME}", 16f).apply { setTextColor(Color.DKGRAY) }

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
        list.removeAllViews()
        val books = LibraryDb.get().list()
        if (books.isEmpty()) list += text("\n還沒有筆記本。按右上角「＋ 新增筆記本」。", 24f)
        for (b in books) list += row(b)
    }

    private fun row(b: NotebookInfo): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(24, 32, 24, 32)
        addView(text(b.title, 30f, bold = true))
        addView(text("${b.pageCount} 頁 · ${dateFmt.format(Date(b.updatedAt))}", 20f).apply { setTextColor(Color.DKGRAY) })
        setOnClickListener { openNotebook(b) }
        setOnLongClickListener { notebookMenu(b); true }
        // Divider
        background = android.graphics.drawable.LayerDrawable(
            arrayOf(android.graphics.drawable.ColorDrawable(Color.BLACK), android.graphics.drawable.ColorDrawable(Color.WHITE)),
        ).apply { setLayerInset(1, 0, 0, 0, 2) }
    }

    private fun notebookMenu(b: NotebookInfo) {
        AlertDialog.Builder(this).setTitle(b.title)
            .setItems(arrayOf("重新命名", "刪除")) { _, which ->
                when (which) {
                    0 -> promptTitle("重新命名", b.title) { LibraryDb.get().rename(b.id, it); refresh() }
                    1 -> AlertDialog.Builder(this).setMessage("確定刪除「${b.title}」？此動作無法復原。")
                        .setPositiveButton("刪除") { _, _ -> LibraryDb.get().delete(b.id); refresh() }
                        .setNegativeButton("取消", null).show()
                }
            }.show()
    }

    private fun promptTitle(title: String, initial: String, onOk: (String) -> Unit) {
        val input = EditText(this).apply { setText(initial); textSize = 26f; setSingleLine() }
        AlertDialog.Builder(this).setTitle(title).setView(input)
            .setPositiveButton("確定") { _, _ ->
                val t = input.text.toString().trim().ifEmpty { "未命名 ${dateFmt.format(Date())}" }
                onOk(t)
            }
            .setNegativeButton("取消", null).show()
    }

    private fun openNotebook(b: NotebookInfo) {
        startActivity(Intent(this, EditorActivity::class.java).putExtra(EditorActivity.EXTRA_ID, b.id))
    }

    private fun text(s: String, size: Float, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(Color.BLACK)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun bigButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; textSize = 24f; isAllCaps = false
        setTextColor(Color.WHITE); setBackgroundColor(Color.BLACK)
        setPadding(40, 24, 40, 24)
        stateListAnimator = null
        setOnClickListener { onClick() }
    }

    private operator fun LinearLayout.plusAssign(v: View) = addView(v)
}

package com.jingjeryen.booxnoter.record

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import com.jingjeryen.booxnoter.storage.LibraryDb
import com.jingjeryen.booxnoter.storage.Storage
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The recordings list (SPEC §4.4.1): one notebook's from the editor menu, or every one from the
 * library. Tap one to play or delete it; 「多選刪除…」 deletes several at once. Deleting here never
 * touches the copies already uploaded to Drive. The recording in progress can be neither.
 */
object RecordingsList {
    class Item(val dir: File, val manifest: JSONObject) {
        val notebookId: String get() = manifest.optString("notebookId")
        val active: Boolean get() = Recorder.activeDir?.path == dir.path
        val bytes: Long by lazy { dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } }
    }

    /** Newest first; [notebookId] null means every notebook's. */
    fun load(notebookId: String?, root: File = Storage.recordingsDir()): List<Item> =
        root.listFiles { f -> f.isDirectory && f.name.startsWith("rec_") }.orEmpty()
            .mapNotNull { dir ->
                val m = runCatching { JSONObject(File(dir, "manifest.json").readText()) }.getOrNull() ?: return@mapNotNull null
                Item(dir, m).takeIf { notebookId == null || it.notebookId == notebookId }
            }
            .sortedByDescending { it.dir.name }

    /** "12/04 16:20 · 0:04 · 1 段 · 0 標記 · 0.4 MB", with the notebook first when [notebook] is given. */
    fun label(item: Item, notebook: String? = null): String {
        val m = item.manifest
        val air = m.optLong("airDurationUs") / 1_000_000
        val segs = m.optJSONObject("audio")?.optJSONArray("segments")?.length() ?: 0
        val state = when {
            item.active || !m.optBoolean("complete") -> "（錄製中）"
            m.optBoolean("recovered") -> "（中斷後救回）"
            else -> ""
        }
        val fmt = SimpleDateFormat("MM/dd HH:mm", Locale.TAIWAN)
        val line = "%s · %d:%02d · %d 段 · %d 標記 · %s%s".format(
            fmt.format(Date(m.optLong("startedAtWallMs"))), air / 60, air % 60, segs, m.optInt("markers"), size(item.bytes), state,
        )
        return if (notebook == null) line else "$notebook · $line"
    }

    private fun size(bytes: Long) = if (bytes < 1_000_000) "%d KB".format(bytes / 1000) else "%.1f MB".format(bytes / 1e6)

    /** The notebook's current title (the manifest keeps the one it had when recorded). */
    private fun titleOf(item: Item): String =
        runCatching { LibraryDb.get().get(item.notebookId)?.title }.getOrNull()
            ?: item.manifest.optString("notebookTitle").ifEmpty { "（已刪除的筆記本）" }

    fun show(activity: Activity, notebookId: String?) {
        if (activity.isFinishing) return
        val items = load(notebookId)
        if (items.isEmpty()) {
            AlertDialog.Builder(activity)
                .setMessage(if (notebookId == null) "還沒有錄影素材。" else "這本筆記本還沒有錄影素材。")
                .setPositiveButton("好", null).show()
            return
        }
        val labels = items.map { label(it, if (notebookId == null) titleOf(it) else null) }
        val title = if (notebookId == null) "全部錄影素材（${items.size} 份，${size(items.sumOf { it.bytes })}）" else "錄影素材（${items.size} 份）"
        AlertDialog.Builder(activity).setTitle(title)
            .setItems(labels.toTypedArray()) { _, which -> showOne(activity, notebookId, items[which], labels[which]) }
            .setNeutralButton("多選刪除…") { _, _ -> pickToDelete(activity, notebookId, items, labels) }
            .setNegativeButton("關閉", null).show()
    }

    private fun showOne(activity: Activity, notebookId: String?, item: Item, label: String) {
        if (item.active) {
            AlertDialog.Builder(activity).setMessage("這份還在錄製中，結束錄製後才能播放或刪除。")
                .setPositiveButton("好") { _, _ -> show(activity, notebookId) }.show()
            return
        }
        AlertDialog.Builder(activity).setTitle(label)
            .setItems(arrayOf("▶ 播放", "刪除")) { _, action ->
                if (action == 0) {
                    activity.startActivity(Intent(activity, ReplayActivity::class.java).putExtra(ReplayActivity.EXTRA_DIR, item.dir.path))
                } else {
                    confirmDelete(activity, notebookId, listOf(item))
                }
            }
            .setNegativeButton("返回") { _, _ -> show(activity, notebookId) }.show()
    }

    private fun pickToDelete(activity: Activity, notebookId: String?, all: List<Item>, allLabels: List<String>) {
        val idx = all.indices.filter { !all[it].active }
        if (idx.isEmpty()) { show(activity, notebookId); return }
        val items = idx.map { all[it] }
        val checked = BooleanArray(items.size)
        val dialog = AlertDialog.Builder(activity).setTitle("選擇要刪除的錄影素材")
            .setMultiChoiceItems(idx.map { allLabels[it] }.toTypedArray(), checked) { d, _, _ ->
                (d as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).text = deleteLabel(checked.count { it })
            }
            .setPositiveButton(deleteLabel(0)) { _, _ ->
                val chosen = items.filterIndexed { i, _ -> checked[i] }
                if (chosen.isEmpty()) show(activity, notebookId) else confirmDelete(activity, notebookId, chosen)
            }
            .setNeutralButton("全選", null)
            .setNegativeButton("返回") { _, _ -> show(activity, notebookId) }
            .create()
        dialog.setOnShowListener {
            // 全選 / 全不選 without closing the dialog.
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { b ->
                val all = checked.any { !it }
                for (i in checked.indices) { checked[i] = all; dialog.listView.setItemChecked(i, all) }
                (b as android.widget.Button).text = if (all) "全不選" else "全選"
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).text = deleteLabel(checked.count { it })
            }
        }
        dialog.show()
    }

    private fun deleteLabel(n: Int) = if (n == 0) "刪除" else "刪除 $n 份"

    private fun confirmDelete(activity: Activity, notebookId: String?, items: List<Item>) {
        val what = if (items.size == 1) items[0].dir.name else "${items.size} 份錄影素材"
        AlertDialog.Builder(activity)
            .setMessage("刪除$what（共 ${size(items.sumOf { it.bytes })}）？\n\n刪除後無法復原。已經上傳到 Google Drive 的不會被刪。")
            .setPositiveButton("刪除") { _, _ ->
                delete(items)
                show(activity, notebookId)
            }
            .setNegativeButton("取消") { _, _ -> show(activity, notebookId) }.show()
    }

    /** Deletes [items], never the one being recorded; returns how many went. */
    fun delete(items: List<Item>): Int = items.count { !it.active && it.dir.deleteRecursively() }
}

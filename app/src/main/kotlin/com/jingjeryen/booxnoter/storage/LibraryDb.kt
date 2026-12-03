package com.jingjeryen.booxnoter.storage

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import java.util.UUID

data class NotebookInfo(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val pageCount: Int,
    val folderId: String? = null,
)

data class FolderInfo(val id: String, val name: String, val parentId: String?)

data class TagInfo(val id: Long, val name: String)

/**
 * library.sqlite: folders, notebooks and tags. Each notebook's content lives in its own .bnote
 * file ([NotebookDb]).
 *
 * ```sql
 * folder(id TEXT PRIMARY KEY, parent_id TEXT, name TEXT, created_at INTEGER)    -- parent_id NULL = top level
 * notebook(id TEXT PRIMARY KEY, title TEXT, created_at, updated_at, page_count, folder_id TEXT)
 * tag(id INTEGER PRIMARY KEY, name TEXT UNIQUE)
 * notebook_tag(notebook_id TEXT, tag_id INTEGER, PRIMARY KEY(notebook_id, tag_id))
 * ```
 * All calls are cheap and run on the caller's thread.
 */
class LibraryDb private constructor(private val db: SQLiteDatabase) {

    // ---- notebooks ----

    private fun notebooks(where: String?, args: Array<String>?): List<NotebookInfo> = db.rawQuery(
        "SELECT id, title, created_at, updated_at, page_count, folder_id FROM notebook" +
            (where?.let { " WHERE $it" } ?: "") + " ORDER BY updated_at DESC", args,
    ).use { c ->
        buildList {
            while (c.moveToNext()) add(NotebookInfo(c.getString(0), c.getString(1), c.getLong(2), c.getLong(3), c.getInt(4), c.getString(5)))
        }
    }

    fun list(): List<NotebookInfo> = notebooks(null, null)

    /** Notebooks directly inside [folderId] (null: top level). */
    fun notebooksIn(folderId: String?): List<NotebookInfo> =
        if (folderId == null) notebooks("folder_id IS NULL", null) else notebooks("folder_id=?", arrayOf(folderId))

    /** Notebooks carrying [tagId], in any folder. */
    fun notebooksTagged(tagId: Long): List<NotebookInfo> =
        notebooks("id IN (SELECT notebook_id FROM notebook_tag WHERE tag_id=?)", arrayOf(tagId.toString()))

    fun get(id: String): NotebookInfo? = notebooks("id=?", arrayOf(id)).firstOrNull()

    fun create(title: String, folderId: String? = null): NotebookInfo {
        val now = System.currentTimeMillis()
        val info = NotebookInfo(UUID.randomUUID().toString(), title, now, now, 1, folderId)
        NotebookDb.create(Storage.notebookFile(info.id), info.id, title).close()
        db.insertOrThrow("notebook", null, ContentValues().apply {
            put("id", info.id); put("title", title); put("created_at", now); put("updated_at", now)
            put("page_count", 1); put("folder_id", folderId)
        })
        return info
    }

    fun rename(id: String, title: String) {
        db.update("notebook", ContentValues().apply { put("title", title) }, "id=?", arrayOf(id))
        NotebookDb.open(Storage.notebookFile(id)).use { it.setMeta("title", title) }
    }

    fun touch(id: String, pageCount: Int) {
        db.update("notebook", ContentValues().apply {
            put("updated_at", System.currentTimeMillis()); put("page_count", pageCount)
        }, "id=?", arrayOf(id))
    }

    fun moveNotebook(id: String, folderId: String?) {
        db.update("notebook", ContentValues().apply { put("folder_id", folderId) }, "id=?", arrayOf(id))
    }

    /** Deletes the notebook and its file. */
    fun delete(id: String) {
        db.delete("notebook_tag", "notebook_id=?", arrayOf(id))
        db.delete("notebook", "id=?", arrayOf(id))
        val f = Storage.notebookFile(id)
        listOf(f, java.io.File(f.path + "-wal"), java.io.File(f.path + "-shm")).forEach { it.delete() }
    }

    // ---- folders ----

    fun folders(): List<FolderInfo> = db.rawQuery("SELECT id, name, parent_id FROM folder ORDER BY name COLLATE NOCASE", null).use { c ->
        buildList { while (c.moveToNext()) add(FolderInfo(c.getString(0), c.getString(1), c.getString(2))) }
    }

    fun foldersIn(parentId: String?): List<FolderInfo> = folders().filter { it.parentId == parentId }

    fun folder(id: String): FolderInfo? = folders().firstOrNull { it.id == id }

    /** [id] and its ancestors, top level first. */
    fun path(id: String?): List<FolderInfo> {
        val all = folders().associateBy { it.id }
        val out = ArrayList<FolderInfo>()
        var cur = id?.let(all::get)
        while (cur != null && out.none { it.id == cur!!.id }) { out.add(0, cur); cur = cur.parentId?.let(all::get) }
        return out
    }

    fun createFolder(name: String, parentId: String?): FolderInfo {
        val f = FolderInfo(UUID.randomUUID().toString(), name, parentId)
        db.insertOrThrow("folder", null, ContentValues().apply {
            put("id", f.id); put("name", name); put("parent_id", parentId); put("created_at", System.currentTimeMillis())
        })
        return f
    }

    fun renameFolder(id: String, name: String) {
        db.update("folder", ContentValues().apply { put("name", name) }, "id=?", arrayOf(id))
    }

    /** Moves [id] under [parentId]; refused (false) if that would put a folder inside itself. */
    fun moveFolder(id: String, parentId: String?): Boolean {
        if (parentId != null && path(parentId).any { it.id == id }) return false
        db.update("folder", ContentValues().apply { put("parent_id", parentId) }, "id=?", arrayOf(id))
        return true
    }

    /** Deletes the folder; its notebooks and subfolders move up to its parent (nothing is lost). */
    fun deleteFolder(id: String) {
        val parent = folder(id)?.parentId
        db.beginTransaction()
        try {
            db.update("notebook", ContentValues().apply { put("folder_id", parent) }, "folder_id=?", arrayOf(id))
            db.update("folder", ContentValues().apply { put("parent_id", parent) }, "parent_id=?", arrayOf(id))
            db.delete("folder", "id=?", arrayOf(id))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    /** Number of notebooks in the folder and all its subfolders. */
    fun notebookCountUnder(id: String): Int {
        val all = folders()
        val ids = HashSet<String>().apply { add(id) }
        var grew = true
        while (grew) { grew = false; for (f in all) if (f.parentId in ids && ids.add(f.id)) grew = true }
        return list().count { it.folderId in ids }
    }

    // ---- tags ----

    fun tags(): List<TagInfo> = db.rawQuery("SELECT id, name FROM tag ORDER BY name COLLATE NOCASE", null).use { c ->
        buildList { while (c.moveToNext()) add(TagInfo(c.getLong(0), c.getString(1))) }
    }

    fun tagsOf(notebookId: String): List<TagInfo> = db.rawQuery(
        "SELECT t.id, t.name FROM tag t JOIN notebook_tag nt ON nt.tag_id = t.id WHERE nt.notebook_id=? ORDER BY t.name COLLATE NOCASE",
        arrayOf(notebookId),
    ).use { c -> buildList { while (c.moveToNext()) add(TagInfo(c.getLong(0), c.getString(1))) } }

    /** Returns the tag named [name], creating it if needed. */
    fun tag(name: String): TagInfo {
        tags().firstOrNull { it.name == name }?.let { return it }
        val id = db.insertOrThrow("tag", null, ContentValues().apply { put("name", name) })
        return TagInfo(id, name)
    }

    fun setTags(notebookId: String, tagIds: Collection<Long>) {
        db.beginTransaction()
        try {
            db.delete("notebook_tag", "notebook_id=?", arrayOf(notebookId))
            for (t in tagIds) db.insertWithOnConflict("notebook_tag", null, ContentValues().apply {
                put("notebook_id", notebookId); put("tag_id", t)
            }, SQLiteDatabase.CONFLICT_IGNORE)
            // Tags no notebook uses any more are removed.
            db.execSQL("DELETE FROM tag WHERE id NOT IN (SELECT tag_id FROM notebook_tag)")
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    companion object {
        private const val VERSION = 2

        @Volatile private var instance: LibraryDb? = null

        fun get(): LibraryDb = instance ?: synchronized(this) {
            instance ?: open().also { instance = it }
        }

        /** Tests: forget the open database (its file may be gone). */
        fun resetForTests() = synchronized(this) { instance = null }

        private fun open(): LibraryDb {
            val db = SQLiteDatabase.openOrCreateDatabase(Storage.libraryFile(), null)
            db.enableWriteAheadLogging()
            migrate(db)
            return LibraryDb(db)
        }

        private fun migrate(db: SQLiteDatabase) {
            if (db.version >= VERSION) return
            db.beginTransaction()
            try {
                if (db.version < 1) {
                    db.execSQL(
                        """CREATE TABLE notebook(
                            id TEXT PRIMARY KEY,
                            title TEXT NOT NULL,
                            created_at INTEGER NOT NULL,
                            updated_at INTEGER NOT NULL,
                            page_count INTEGER NOT NULL DEFAULT 0)""",
                    )
                }
                if (db.version < 2) {
                    db.execSQL("ALTER TABLE notebook ADD COLUMN folder_id TEXT")
                    db.execSQL("CREATE TABLE folder(id TEXT PRIMARY KEY, parent_id TEXT, name TEXT NOT NULL, created_at INTEGER NOT NULL)")
                    db.execSQL("CREATE TABLE tag(id INTEGER PRIMARY KEY, name TEXT NOT NULL UNIQUE)")
                    db.execSQL("CREATE TABLE notebook_tag(notebook_id TEXT NOT NULL, tag_id INTEGER NOT NULL, PRIMARY KEY(notebook_id, tag_id))")
                }
                db.version = VERSION
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }
}

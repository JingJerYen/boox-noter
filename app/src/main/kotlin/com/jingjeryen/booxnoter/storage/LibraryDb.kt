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
)

/**
 * library.sqlite: the list of notebooks (folders and tags arrive in M2).
 * Each notebook's content lives in its own .bnote file ([NotebookDb]).
 */
class LibraryDb private constructor(private val db: SQLiteDatabase) {

    fun list(): List<NotebookInfo> = db.rawQuery(
        "SELECT id, title, created_at, updated_at, page_count FROM notebook ORDER BY updated_at DESC", null,
    ).use { c ->
        buildList {
            while (c.moveToNext()) add(NotebookInfo(c.getString(0), c.getString(1), c.getLong(2), c.getLong(3), c.getInt(4)))
        }
    }

    fun get(id: String): NotebookInfo? = list().firstOrNull { it.id == id }

    fun create(title: String): NotebookInfo {
        val now = System.currentTimeMillis()
        val info = NotebookInfo(UUID.randomUUID().toString(), title, now, now, 1)
        NotebookDb.create(Storage.notebookFile(info.id), info.id, title).close()
        db.insertOrThrow("notebook", null, ContentValues().apply {
            put("id", info.id); put("title", title); put("created_at", now); put("updated_at", now); put("page_count", 1)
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

    /** Deletes the notebook and its file. */
    fun delete(id: String) {
        db.delete("notebook", "id=?", arrayOf(id))
        val f = Storage.notebookFile(id)
        listOf(f, java.io.File(f.path + "-wal"), java.io.File(f.path + "-shm")).forEach { it.delete() }
    }

    companion object {
        private const val VERSION = 1

        @Volatile private var instance: LibraryDb? = null

        fun get(): LibraryDb = instance ?: synchronized(this) {
            instance ?: open().also { instance = it }
        }

        private fun open(): LibraryDb {
            val db = SQLiteDatabase.openOrCreateDatabase(Storage.libraryFile(), null)
            db.enableWriteAheadLogging()
            if (db.version < 1) {
                db.execSQL(
                    """CREATE TABLE notebook(
                        id TEXT PRIMARY KEY,
                        title TEXT NOT NULL,
                        created_at INTEGER NOT NULL,
                        updated_at INTEGER NOT NULL,
                        page_count INTEGER NOT NULL DEFAULT 0)""",
                )
                db.version = VERSION
            }
            return LibraryDb(db)
        }
    }
}

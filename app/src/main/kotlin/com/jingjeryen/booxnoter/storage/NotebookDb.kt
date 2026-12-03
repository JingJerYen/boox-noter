package com.jingjeryen.booxnoter.storage

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.jingjeryen.booxnoter.core.Ids
import com.jingjeryen.booxnoter.core.Stroke
import com.jingjeryen.booxnoter.core.StrokeCodec
import java.io.Closeable
import java.io.File

data class PageInfo(
    val id: Long,
    val ord: Double,
    val width: Float,
    val height: Float,
    val background: String,
)

/**
 * One notebook = one SQLite file (`<uuid>.bnote`). Readable by any SQLite client, so cloud
 * tools can use Python's sqlite3 directly. Schema (user_version = 1):
 *
 * ```sql
 * meta(key TEXT PRIMARY KEY, value TEXT)          -- format, id, title, created_at, open_page
 * page(id INTEGER PRIMARY KEY, ord REAL, width REAL, height REAL, background TEXT,
 *      created_at INTEGER, updated_at INTEGER)
 * stroke(id INTEGER PRIMARY KEY, page_id INTEGER, created_at INTEGER, width REAL,
 *        left REAL, top REAL, right REAL, bottom REAL, data BLOB)  -- data: StrokeCodec v1
 * ```
 * Not thread-safe by itself: callers use it from the single [com.jingjeryen.booxnoter.App.io] thread,
 * except for the initial load.
 */
class NotebookDb private constructor(private val db: SQLiteDatabase) : Closeable {

    fun meta(key: String): String? =
        db.rawQuery("SELECT value FROM meta WHERE key=?", arrayOf(key)).use { if (it.moveToFirst()) it.getString(0) else null }

    fun setMeta(key: String, value: String) {
        db.insertWithOnConflict("meta", null, ContentValues().apply { put("key", key); put("value", value) }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun pages(): List<PageInfo> = db.rawQuery("SELECT id, ord, width, height, background FROM page ORDER BY ord", null).use { c ->
        buildList { while (c.moveToNext()) add(PageInfo(c.getLong(0), c.getDouble(1), c.getFloat(2), c.getFloat(3), c.getString(4))) }
    }

    fun addPage(ord: Double, width: Float, height: Float, background: String): PageInfo {
        val now = System.currentTimeMillis()
        val p = PageInfo(Ids.next(), ord, width, height, background)
        db.insertOrThrow("page", null, ContentValues().apply {
            put("id", p.id); put("ord", ord); put("width", width); put("height", height); put("background", background)
            put("created_at", now); put("updated_at", now)
        })
        return p
    }

    fun setBackground(pageId: Long, background: String) {
        db.update("page", ContentValues().apply { put("background", background); put("updated_at", System.currentTimeMillis()) }, "id=?", arrayOf(pageId.toString()))
    }

    fun deletePage(pageId: Long) = tx {
        db.delete("stroke", "page_id=?", arrayOf(pageId.toString()))
        db.delete("page", "id=?", arrayOf(pageId.toString()))
    }

    fun strokes(pageId: Long): List<Stroke> =
        db.rawQuery("SELECT id, created_at, width, data FROM stroke WHERE page_id=? ORDER BY rowid", arrayOf(pageId.toString())).use { c ->
            buildList {
                while (c.moveToNext()) add(StrokeCodec.decode(c.getLong(0), c.getLong(1), c.getFloat(2), c.getBlob(3)))
            }
        }

    fun insertStrokes(pageId: Long, list: List<Stroke>) = tx {
        for (s in list) {
            db.insertWithOnConflict("stroke", null, values(pageId, s), SQLiteDatabase.CONFLICT_REPLACE)
        }
        touchPage(pageId)
    }

    fun updateStrokes(pageId: Long, list: List<Stroke>) = insertStrokes(pageId, list)

    fun deleteStrokes(pageId: Long, ids: List<Long>) = tx {
        for (id in ids) db.delete("stroke", "id=?", arrayOf(id.toString()))
        touchPage(pageId)
    }

    private fun values(pageId: Long, s: Stroke) = ContentValues().apply {
        put("id", s.id); put("page_id", pageId); put("created_at", s.createdAt); put("width", s.width)
        val b = s.bounds
        put("left", b.left); put("top", b.top); put("right", b.right); put("bottom", b.bottom)
        put("data", StrokeCodec.encode(s))
    }

    private fun touchPage(pageId: Long) {
        db.execSQL("UPDATE page SET updated_at=? WHERE id=?", arrayOf<Any>(System.currentTimeMillis(), pageId))
    }

    private inline fun tx(block: () -> Unit) {
        db.beginTransaction()
        try { block(); db.setTransactionSuccessful() } finally { db.endTransaction() }
    }

    override fun close() = db.close()

    companion object {
        const val FORMAT = "1"
        const val PAGE_W = 1404f
        const val PAGE_H = 1872f

        fun open(file: File): NotebookDb {
            val db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
            db.enableWriteAheadLogging()
            return NotebookDb(db)
        }

        fun create(file: File, id: String, title: String): NotebookDb {
            val db = SQLiteDatabase.openOrCreateDatabase(file, null)
            db.enableWriteAheadLogging()
            db.execSQL("CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            db.execSQL(
                """CREATE TABLE page(
                    id INTEGER PRIMARY KEY, ord REAL NOT NULL, width REAL NOT NULL, height REAL NOT NULL,
                    background TEXT NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)""",
            )
            db.execSQL(
                """CREATE TABLE stroke(
                    id INTEGER PRIMARY KEY, page_id INTEGER NOT NULL, created_at INTEGER NOT NULL, width REAL NOT NULL,
                    left REAL NOT NULL, top REAL NOT NULL, right REAL NOT NULL, bottom REAL NOT NULL, data BLOB NOT NULL)""",
            )
            db.execSQL("CREATE INDEX stroke_page ON stroke(page_id)")
            db.version = 1
            val nb = NotebookDb(db)
            nb.setMeta("format", FORMAT)
            nb.setMeta("id", id)
            nb.setMeta("title", title)
            nb.setMeta("created_at", System.currentTimeMillis().toString())
            nb.addPage(1.0, PAGE_W, PAGE_H, "lines")
            return nb
        }
    }
}

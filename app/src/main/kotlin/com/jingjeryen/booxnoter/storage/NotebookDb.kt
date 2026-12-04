package com.jingjeryen.booxnoter.storage

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.jingjeryen.booxnoter.core.Ids
import com.jingjeryen.booxnoter.core.PageLayout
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

/** A page as the overview needs it: no strokes, but whether its title band has ink. */
data class PageSummary(
    val id: Long,
    val width: Float,
    val height: Float,
    val background: String,
    val updatedAt: Long,
    val hasTitle: Boolean,
    /** Chapter name recognised from (or typed for) the title band; null if never set. */
    val titleText: String? = null,
)

/**
 * One notebook = one SQLite file (`<uuid>.bnote`). Readable by any SQLite client, so cloud
 * tools can use Python's sqlite3 directly. Schema (user_version = 2):
 *
 * ```sql
 * meta(key TEXT PRIMARY KEY, value TEXT)          -- format, id, title, created_at, open_page
 * page(id INTEGER PRIMARY KEY, ord REAL, width REAL, height REAL, background TEXT,
 *      created_at INTEGER, updated_at INTEGER, title_text TEXT)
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

    /** All pages in order, with the title-band flag (same rule as PageLayout.isTitleStroke). */
    fun pageSummaries(): List<PageSummary> = db.rawQuery(
        "SELECT p.id, p.width, p.height, p.background, p.updated_at, " +
            "EXISTS(SELECT 1 FROM stroke s WHERE s.page_id = p.id AND (s.top + s.bottom) / 2 < $TITLE_BAND_SQL), " +
            "p.title_text FROM page p ORDER BY p.ord",
        null,
    ).use { c ->
        buildList { while (c.moveToNext()) add(PageSummary(c.getLong(0), c.getFloat(1), c.getFloat(2), c.getString(3), c.getLong(4), c.getInt(5) != 0, c.getString(6))) }
    }

    fun titleText(pageId: Long): String? =
        db.rawQuery("SELECT title_text FROM page WHERE id=?", arrayOf(pageId.toString())).use { if (it.moveToFirst()) it.getString(0) else null }

    /** Sets (or clears, with null/blank) the chapter name of a page. */
    fun setTitleText(pageId: Long, text: String?) {
        db.update("page", ContentValues().apply { put("title_text", text?.trim()?.ifEmpty { null }) }, "id=?", arrayOf(pageId.toString()))
    }

    /** The strokes in a page's title band (the chapter's handwritten title). */
    fun titleStrokes(pageId: Long): List<Stroke> = db.rawQuery(
        "SELECT id, created_at, width, data FROM stroke WHERE page_id=? AND (top + bottom) / 2 < $TITLE_BAND_SQL ORDER BY rowid",
        arrayOf(pageId.toString()),
    ).use { c ->
        buildList { while (c.moveToNext()) add(StrokeCodec.decode(c.getLong(0), c.getLong(1), c.getFloat(2), c.getBlob(3))) }
    }

    /** Sets the page order to [ids] (every page id, in the new order). */
    fun reorder(ids: List<Long>) = tx {
        ids.forEachIndexed { i, id ->
            db.update("page", ContentValues().apply { put("ord", (i + 1).toDouble()) }, "id=?", arrayOf(id.toString()))
        }
    }

    fun deletePages(ids: Collection<Long>) = tx {
        for (id in ids) {
            db.delete("stroke", "page_id=?", arrayOf(id.toString()))
            db.delete("page", "id=?", arrayOf(id.toString()))
        }
    }

    /**
     * Moves pages [ids] (in that order) to the end of [target], strokes included, then deletes them
     * here. Copies first and deletes only after the target has committed, so a failure never loses a page.
     */
    fun movePagesTo(target: NotebookDb, ids: List<Long>) {
        val byId = pages().associateBy { it.id }
        var ord = (target.pages().maxOfOrNull { it.ord } ?: 0.0) + 1.0
        target.tx {
            for (id in ids) {
                val p = byId[id] ?: continue
                val copy = target.addPage(ord, p.width, p.height, p.background)
                target.setTitleText(copy.id, titleText(id))
                ord += 1.0
                for (s in strokes(id)) target.db.insertOrThrow("stroke", null, values(copy.id, s))
            }
        }
        deletePages(ids)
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

    private inline fun tx(crossinline block: () -> Unit) {
        db.beginTransaction()
        try { block(); db.setTransactionSuccessful() } finally { db.endTransaction() }
    }

    /** A consistent copy of the whole notebook at this moment (SQLite VACUUM INTO). */
    fun snapshotTo(file: File) {
        file.delete()
        db.execSQL("VACUUM INTO ?", arrayOf<Any>(file.path))
    }

        override fun close() = db.close()

    companion object {
        const val FORMAT = "1"
        /**
         * The band limit written into the SQL. Never bind it: rawQuery binds arguments as TEXT, and
         * SQLite orders every number before every text, so `x < '150.0'` would always be true.
         */
        private val TITLE_BAND_SQL = PageLayout.TITLE_BAND.toDouble().toString()

        const val PAGE_W = PageLayout.PORTRAIT_W
        const val PAGE_H = PageLayout.PORTRAIT_H

        /** Schema version (user_version). 2: page.title_text. */
        private const val VERSION = 2

        private fun migrate(db: SQLiteDatabase) {
            if (db.version >= VERSION) return
            db.beginTransaction()
            try {
                if (db.version < 2) db.execSQL("ALTER TABLE page ADD COLUMN title_text TEXT")
                db.version = VERSION
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }

        fun open(file: File): NotebookDb {
            val db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
            db.enableWriteAheadLogging()
            migrate(db)
            return NotebookDb(db)
        }

        /** A recording's snapshot.sqlite: read only, no WAL files left next to it. */
        fun openReadOnly(file: File): NotebookDb =
            NotebookDb(SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY))

        fun create(file: File, id: String, title: String): NotebookDb {
            val db = SQLiteDatabase.openOrCreateDatabase(file, null)
            db.enableWriteAheadLogging()
            db.execSQL("CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            db.execSQL(
                """CREATE TABLE page(
                    id INTEGER PRIMARY KEY, ord REAL NOT NULL, width REAL NOT NULL, height REAL NOT NULL,
                    background TEXT NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL,
                    title_text TEXT)""",
            )
            db.execSQL(
                """CREATE TABLE stroke(
                    id INTEGER PRIMARY KEY, page_id INTEGER NOT NULL, created_at INTEGER NOT NULL, width REAL NOT NULL,
                    left REAL NOT NULL, top REAL NOT NULL, right REAL NOT NULL, bottom REAL NOT NULL, data BLOB NOT NULL)""",
            )
            db.execSQL("CREATE INDEX stroke_page ON stroke(page_id)")
            db.version = VERSION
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

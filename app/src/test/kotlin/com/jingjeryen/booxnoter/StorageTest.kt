package com.jingjeryen.booxnoter

import android.database.sqlite.SQLiteDatabase
import com.jingjeryen.booxnoter.core.Ids
import com.jingjeryen.booxnoter.core.StrokeBuilder
import com.jingjeryen.booxnoter.storage.LibraryDb
import com.jingjeryen.booxnoter.storage.NotebookDb
import com.jingjeryen.booxnoter.storage.Storage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StorageTest {

    @Before
    fun setUp() {
        Storage.accessOverride = true
        LibraryDb.resetForTests()
        Storage.root().deleteRecursively()
    }

    private fun line(y: Float) = StrokeBuilder(3f, 0L).apply { for (i in 0..20) add(100f + i * 10f, y, 0.5f, i * 8) }.build(Ids.next())

    @Test
    fun migratesVersion1Library() {
        // A library.sqlite as M1 wrote it.
        SQLiteDatabase.openOrCreateDatabase(Storage.libraryFile(), null).use { db ->
            db.execSQL("CREATE TABLE notebook(id TEXT PRIMARY KEY, title TEXT NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, page_count INTEGER NOT NULL DEFAULT 0)")
            db.execSQL("INSERT INTO notebook VALUES('old', 'Old notes', 1, 2, 3)")
            db.version = 1
        }
        val lib = LibraryDb.get()
        val old = lib.get("old")!!
        assertEquals("Old notes", old.title)
        assertNull(old.folderId)
        assertEquals(listOf("old"), lib.notebooksIn(null).map { it.id })
        lib.createFolder("物理", null)
        assertEquals(1, lib.folders().size)
    }

    @Test
    fun foldersNestMoveAndDeleteSafely() {
        val lib = LibraryDb.get()
        val phys = lib.createFolder("物理", null)
        val em = lib.createFolder("電磁學", phys.id)
        val waves = lib.createFolder("波動", em.id)
        val nb = lib.create("馬克士威方程", em.id)
        assertEquals(listOf("物理", "電磁學", "波動"), lib.path(waves.id).map { it.name })
        assertEquals(1, lib.notebookCountUnder(phys.id))

        // A folder cannot go inside its own subtree.
        assertFalse(lib.moveFolder(phys.id, waves.id))
        assertTrue(lib.moveFolder(waves.id, null))
        assertNull(lib.folder(waves.id)!!.parentId)

        // Deleting a folder moves its contents up; nothing is lost.
        lib.deleteFolder(em.id)
        assertEquals(phys.id, lib.get(nb.id)!!.folderId)
        assertEquals(setOf("物理", "波動"), lib.folders().map { it.name }.toSet())
        assertTrue(Storage.notebookFile(nb.id).exists())
    }

    @Test
    fun tagsFilterAcrossFoldersAndUnusedTagsVanish() {
        val lib = LibraryDb.get()
        val f = lib.createFolder("A", null)
        val a = lib.create("a", f.id)
        val b = lib.create("b", null)
        val exam = lib.tag("考試")
        val video = lib.tag("影片")
        lib.setTags(a.id, listOf(exam.id, video.id))
        lib.setTags(b.id, listOf(exam.id))
        assertEquals(setOf("a", "b"), lib.notebooksTagged(exam.id).map { it.title }.toSet())
        assertEquals(listOf("a"), lib.notebooksTagged(video.id).map { it.title })
        lib.setTags(a.id, listOf(exam.id))
        assertEquals(listOf("考試"), lib.tags().map { it.name })
        lib.delete(b.id)
        assertEquals(listOf("a"), lib.notebooksTagged(exam.id).map { it.title })
    }

    @Test
    fun titleTextMigratesPersistsAndMovesWithItsPage() {
        val lib = LibraryDb.get()
        val nb = lib.create("t")
        val f = Storage.notebookFile(nb.id)
        // Make it look like a notebook written before title_text existed (schema 1).
        SQLiteDatabase.openDatabase(f.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("CREATE TABLE page_old AS SELECT id, ord, width, height, background, created_at, updated_at FROM page")
            db.execSQL("DROP TABLE page"); db.execSQL("ALTER TABLE page_old RENAME TO page")
            db.version = 1
        }
        val other = lib.create("other")
        NotebookDb.open(f).use { db ->
            val p = db.pages().single()
            assertNull(db.titleText(p.id))
            db.insertStrokes(p.id, listOf(line(70f)))
            db.setTitleText(p.id, "  電磁學  ")
            assertEquals("電磁學", db.pageSummaries().single().titleText)
            NotebookDb.open(Storage.notebookFile(other.id)).use { o ->
                db.movePagesTo(o, listOf(p.id))
                assertEquals("電磁學", o.pageSummaries().last().titleText)
            }
            db.setTitleText(db.addPage(5.0, 1404f, 1872f, "lines").id, " ")
            assertNull(db.pageSummaries().single().titleText)
        }
    }

    @Test
    fun pageSummariesReorderAndMoveBetweenNotebooks() {
        val lib = LibraryDb.get()
        val src = lib.create("src")
        val dst = lib.create("dst")
        NotebookDb.open(Storage.notebookFile(src.id)).use { s ->
            val p1 = s.pages().single()
            val p2 = s.addPage(2.0, 1404f, 1872f, "grid")
            val p3 = s.addPage(3.0, 1404f, 1872f, "dots")
            s.insertStrokes(p1.id, listOf(line(70f), line(400f)))   // titled
            s.insertStrokes(p2.id, listOf(line(500f)))              // body only
            s.insertStrokes(p3.id, listOf(line(60f)))               // titled
            assertEquals(listOf(true, false, true), s.pageSummaries().map { it.hasTitle })
            assertEquals(1, s.titleStrokes(p1.id).size)

            s.reorder(listOf(p3.id, p1.id, p2.id))
            assertEquals(listOf(p3.id, p1.id, p2.id), s.pages().map { it.id })

            NotebookDb.open(Storage.notebookFile(dst.id)).use { d ->
                s.movePagesTo(d, listOf(p2.id, p3.id))
                val moved = d.pages()
                assertEquals(3, moved.size) // its own first page + the two moved ones, at the end
                assertEquals(listOf("grid", "dots"), moved.drop(1).map { it.background })
                assertEquals(1, d.strokes(moved[1].id).size)
                assertEquals(true, d.pageSummaries()[2].hasTitle)
            }
            assertEquals(listOf(p1.id), s.pages().map { it.id })
            assertEquals(2, s.strokes(p1.id).size)
        }
    }
}

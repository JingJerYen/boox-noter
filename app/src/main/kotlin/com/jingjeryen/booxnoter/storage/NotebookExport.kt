package com.jingjeryen.booxnoter.storage

import com.jingjeryen.booxnoter.core.Chapters
import com.jingjeryen.booxnoter.core.PdfBookmark
import com.jingjeryen.booxnoter.core.PdfExport
import com.jingjeryen.booxnoter.core.PdfPage
import java.io.File

/** Whole-notebook exports, shared by the editor's menu and the Drive upload. */
object NotebookExport {
    class Pdf(val file: File, val pages: Int, val chapters: Int)

    /**
     * Writes the notebook in [db] to [dir]/<title>.pdf (SPEC §6), with a bookmark per titled chapter
     * (its recognised or typed name, else "第 N 章"). Written to a temporary file first, so a reader
     * or an upload never sees half a PDF. Call on the thread that owns [db].
     */
    fun pdf(db: NotebookDb, title: String, dir: File = Storage.exportsDir()): Pdf {
        val infos = db.pages()
        val summaries = db.pageSummaries().associateBy { it.id }
        val pages = infos.map { PdfPage(it.width, it.height, it.background, db.strokes(it.id)) }
        val marks = Chapters.of(infos.map { summaries[it.id]?.hasTitle == true })
            .filter { it.titlePage != null }
            .map { c -> PdfBookmark(summaries[infos[c.first].id]?.titleText ?: "第 ${c.number} 章", c.first) }
        val file = File(dir, Storage.safeFileName(title) + ".pdf")
        val tmp = File(file.path + ".tmp")
        tmp.outputStream().buffered().use { PdfExport.write(it, title, pages, marks) }
        file.delete()
        check(tmp.renameTo(file)) { "cannot rename ${tmp.name}" }
        return Pdf(file, infos.size, marks.size)
    }
}

package com.jingjeryen.booxnoter.core

/** Fixed page geometry shared by the editor, thumbnails, PDF export and the cloud tools. */
object PageLayout {
    const val PORTRAIT_W = 1404f
    const val PORTRAIT_H = 1872f

    /**
     * Recording page (SPEC §4.2): landscape, with the 16:9 video frame on top
     * (0, 0, [RECORD_W], [FRAME_H]) and the prompter strip below it, which is not in the video.
     */
    const val RECORD_W = 1872f
    const val RECORD_H = 1404f
    const val FRAME_H = 1053f
    const val RECORD_BACKGROUND = "record"

    /** Height of the chapter title band at the top of every page (SPEC §3.5), in page units. */
    const val TITLE_BAND = 150f

    /** Template spacing (page units), shared by the screen renderer and the PDF export. */
    const val GRID = 60f
    const val LINE_GAP = 70f

    /**
     * A stroke belongs to the title band when the centre of its bounds lies inside the band.
     * The same rule is used in SQL on the stored bounds columns: `(top + bottom) / 2 < TITLE_BAND`.
     */
    fun isTitleStroke(s: Stroke): Boolean = (s.bounds.top + s.bounds.bottom) / 2f < TITLE_BAND

    fun hasTitle(page: PageContent): Boolean = page.all.any(::isTitleStroke)
}

/**
 * A run of pages: starts at a page with ink in its title band and lasts until the next such page
 * (SPEC §3.5). Pages before the first titled page form an untitled chapter ([titlePage] = null).
 *
 * [first] and [last] are page indexes (inclusive). [number] counts titled chapters from 1; the
 * untitled leading chapter has number 0.
 */
data class Chapter(val number: Int, val first: Int, val last: Int, val titlePage: Int?) {
    val pageCount get() = last - first + 1
}

object Chapters {
    /** Splits pages into chapters given, for each page in order, whether its title band has ink. */
    fun of(hasTitle: List<Boolean>): List<Chapter> {
        if (hasTitle.isEmpty()) return emptyList()
        val out = ArrayList<Chapter>()
        var start = 0
        var number = if (hasTitle[0]) 1 else 0
        for (i in 1 until hasTitle.size) {
            if (hasTitle[i]) {
                out += Chapter(number, start, i - 1, if (number == 0) null else start)
                start = i
                number++
            }
        }
        out += Chapter(number, start, hasTitle.size - 1, if (number == 0) null else start)
        return out
    }

    /** Index of the chapter containing page [pageIndex]. */
    fun indexOfPage(chapters: List<Chapter>, pageIndex: Int): Int =
        chapters.indexOfFirst { pageIndex in it.first..it.last }
}

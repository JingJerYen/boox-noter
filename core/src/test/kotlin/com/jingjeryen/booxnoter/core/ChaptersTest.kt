package com.jingjeryen.booxnoter.core

import com.jingjeryen.booxnoter.core.TestStrokes.line
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChaptersTest {
    @Test
    fun titledPagesStartChapters() {
        val ch = Chapters.of(listOf(true, false, false, true, false))
        assertEquals(listOf(Chapter(1, 0, 2, 0), Chapter(2, 3, 4, 3)), ch)
    }

    @Test
    fun leadingUntitledPagesFormChapterZero() {
        val ch = Chapters.of(listOf(false, false, true, false))
        assertEquals(listOf(Chapter(0, 0, 1, null), Chapter(1, 2, 3, 2)), ch)
        assertEquals(1, Chapters.indexOfPage(ch, 3))
        assertEquals(0, Chapters.indexOfPage(ch, 1))
    }

    @Test
    fun noTitlesIsOneUntitledChapter() {
        assertEquals(listOf(Chapter(0, 0, 2, null)), Chapters.of(listOf(false, false, false)))
        assertEquals(emptyList(), Chapters.of(emptyList()))
    }

    @Test
    fun everyPageTitled() {
        val ch = Chapters.of(listOf(true, true, true))
        assertEquals(3, ch.size)
        assertTrue(ch.all { it.pageCount == 1 })
    }

    @Test
    fun titleStrokeRule() {
        assertTrue(PageLayout.isTitleStroke(line(100f, 60f, 500f, 80f)))       // written in the band
        assertFalse(PageLayout.isTitleStroke(line(100f, 300f, 500f, 300f)))    // body text
        // Starts in the band but mostly below it (a long vertical line): not a title.
        assertFalse(PageLayout.isTitleStroke(line(200f, 100f, 200f, 900f)))
        val p = TestStrokes.page(line(100f, 300f, 500f, 300f))
        assertFalse(PageLayout.hasTitle(p))
        p.add(line(100f, 70f, 300f, 70f))
        assertTrue(PageLayout.hasTitle(p))
    }
}

package com.jingjeryen.booxnoter.core

import com.jingjeryen.booxnoter.core.TestStrokes.line
import java.io.ByteArrayOutputStream
import java.util.zip.Inflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PdfExportTest {

    private fun pdf(pages: List<PdfPage>, marks: List<PdfBookmark> = emptyList(), title: String = "筆記"): String {
        val out = ByteArrayOutputStream()
        PdfExport.write(out, title, pages, marks)
        return String(out.toByteArray(), Charsets.ISO_8859_1)
    }

    private fun portrait(vararg s: Stroke) = PdfPage(1404f, 1872f, "lines", s.toList())

    /** Every object the xref table lists starts exactly at its offset. */
    private fun assertXrefIsExact(doc: String) {
        assertTrue(doc.startsWith("%PDF-1.4\n"))
        assertTrue(doc.endsWith("%%EOF\n"))
        val startxref = Regex("startxref\n(\\d+)\n%%EOF\n$").find(doc)!!.groupValues[1].toInt()
        assertTrue(doc.startsWith("xref\n", startxref))
        val lines = doc.substring(startxref).lines()
        val count = lines[1].split(" ")[1].toInt()
        for (n in 1 until count) {
            val off = lines[2 + n].substring(0, 10).toInt()
            assertTrue(doc.startsWith("$n 0 obj\n", off), "object $n not at $off")
        }
        assertTrue(Regex("/Size $count ").containsMatchIn(doc))
    }

    private fun inflatedStreams(doc: String): List<String> {
        val bytes = doc.toByteArray(Charsets.ISO_8859_1)
        return Regex("/Length (\\d+) >>\nstream\n").findAll(doc).map { m ->
            val len = m.groupValues[1].toInt()
            val start = m.range.last + 1
            val inf = Inflater(); inf.setInput(bytes, start, len)
            val buf = ByteArray(1 shl 20); val n = inf.inflate(buf); inf.end()
            String(buf, 0, n, Charsets.ISO_8859_1)
        }.toList()
    }

    @Test
    fun pagesBookmarksAndSharedTemplates() {
        val pages = listOf(
            portrait(line(100f, 300f, 500f, 300f), line(100f, 400f, 500f, 420f)),
            portrait(line(100f, 300f, 500f, 300f)),
            PdfPage(1872f, 1404f, "record", listOf(line(200f, 200f, 800f, 200f))),
        )
        val doc = pdf(pages, listOf(PdfBookmark("第一章", 0), PdfBookmark("錄影", 2)))
        assertXrefIsExact(doc)
        assertEquals(3, Regex("/Type /Page ").findAll(doc).count())
        assertTrue(doc.contains("/Count 3 >>"))
        // Two templates (lines portrait, record landscape), shared by the pages that use them.
        assertEquals(2, Regex("/Subtype /Form").findAll(doc).count())
        // Outline with both chapters; titles as UTF-16BE hex.
        assertTrue(doc.contains("/Type /Outlines") && doc.contains("/Count 2 >>"))
        assertTrue(doc.contains(PdfExport.text("第一章")) && doc.contains(PdfExport.text("錄影")))
        assertTrue(doc.contains("/PageMode /UseOutlines"))
        // Portrait pages are A4 wide; the landscape page is as wide as a portrait page is tall.
        assertTrue(doc.contains("/MediaBox [0 0 595 793.33]"))
        assertTrue(doc.contains("/MediaBox [0 0 793.33 595]"))
        // Page content: page units through one cm, the template, then round-capped polylines.
        val streams = inflatedStreams(doc)
        val page = streams.first { it.contains("/Bg Do") }
        assertTrue(page.startsWith("q 0.423789 0 0 -0.423789 0 793.33 cm\n/Bg Do\n0 G 1 J 1 j\n"))
        assertTrue(Regex("[\\d.]+ w 100 300 m( [\\d.]+ [\\d.]+ l)+ S\n").containsMatchIn(page))
        assertTrue(streams.any { it.contains("[12 10] 0 d") }) // title band line in the lines template
    }

    @Test
    fun noBookmarksMeansNoOutline() {
        val doc = pdf(listOf(portrait()))
        assertXrefIsExact(doc)
        assertTrue(!doc.contains("/Outlines"))
    }

    @Test
    fun aDotIsAZeroLengthLine() {
        val b = StrokeBuilder(3.2f, 0L); b.add(50f, 60f, 1f, 0)
        val s = StringBuilder(); PdfExport.appendStroke(s, b.build(1L))
        assertEquals("3.2 w 50 60 m 50 60 l S\n", s.toString())
    }

    @Test
    fun widthChangesSplitTheStrokeIntoRuns() {
        val b = StrokeBuilder(3.2f, 0L)
        for (i in 0..40) b.add(100f + i * 5f, 100f, if (i < 20) 0f else 1f, i * 8)
        val s = StringBuilder(); PdfExport.appendStroke(s, b.build(1L))
        val runs = s.lines().filter { it.isNotEmpty() }
        assertEquals(2, runs.size)
        assertTrue(runs[0].startsWith("1.2 w 100 100 m") && runs[1].startsWith("3.2 w 200 100 m"))
        assertTrue(runs[0].endsWith("200 100 l S")) // the runs meet: no gap
    }

    @Test
    fun numbersHaveNoExponentOrTrailingZeros() {
        assertEquals("0", PdfExport.num(0f)); assertEquals("0", PdfExport.num(-0.01f))
        assertEquals("12.5", PdfExport.num(12.5f)); assertEquals("-3.2", PdfExport.num(-3.2f))
        assertEquals("1404", PdfExport.num(1404.04f)); assertEquals("0.000001", PdfExport.num(0.000001f, 6))
        assertEquals("<FEFF7B468A18>", PdfExport.text("筆記")) // 筆 U+7B46, 記 U+8A18
    }
}

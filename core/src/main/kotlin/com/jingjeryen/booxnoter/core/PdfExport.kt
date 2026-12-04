package com.jingjeryen.booxnoter.core

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.zip.Deflater
import kotlin.math.roundToInt

/** One page to export: its size (page units), template key and strokes in drawing order. */
class PdfPage(val width: Float, val height: Float, val background: String, val strokes: List<Stroke>)

/** A chapter bookmark (PDF outline entry) pointing at page [pageIndex]. */
class PdfBookmark(val title: String, val pageIndex: Int)

/**
 * A small vector PDF writer for notebooks (SPEC §6), instead of Android's PdfDocument: it can
 * write chapter bookmarks, and the files stay small.
 *
 * - Each stroke is drawn as round-capped polylines, split where its pressure width changes by a
 *   step of [WIDTH_STEP]: the same ink shape as on screen, robust at cusps and scribbles, and
 *   two numbers per point.
 * - Each page has one Flate-compressed content stream in page units (y down, through one `cm`).
 * - Templates are Form XObjects, written once and shared by every page with that template.
 * - Pages keep the screen's proportions; the portrait width is A4's 595 pt.
 */
object PdfExport {
    /** PDF points per page unit: a portrait page is 595 pt (A4) wide. */
    const val PT_PER_UNIT = 595f / PageLayout.PORTRAIT_W

    /** Line widths are rounded to this many page units; runs break where the rounded width changes. */
    const val WIDTH_STEP = 0.2f

    /** Points closer than this (page units) to the last kept one are skipped. */
    const val MIN_STEP = 1.0f

    fun write(out: OutputStream, title: String, pages: List<PdfPage>, bookmarks: List<PdfBookmark> = emptyList()) {
        require(pages.isNotEmpty()) { "no pages" }
        val doc = Doc()
        val catalog = doc.reserve(); val pagesObj = doc.reserve(); val info = doc.reserve()

        // Templates: one form per (background, size).
        val forms = HashMap<Triple<String, Float, Float>, Int>()
        for (p in pages) {
            val key = Triple(p.background, p.width, p.height)
            if (key !in forms) {
                val body = background(p.background, p.width, p.height)
                val n = doc.reserve()
                doc.stream(n, "/Type /XObject /Subtype /Form /BBox [0 0 ${num(p.width)} ${num(p.height)}]", body)
                forms[key] = n
            }
        }

        val pageObjs = pages.map { doc.reserve() }
        pages.forEachIndexed { i, p ->
            val content = doc.reserve()
            doc.stream(content, "", pageContent(p))
            val w = p.width * PT_PER_UNIT; val h = p.height * PT_PER_UNIT
            val form = forms.getValue(Triple(p.background, p.width, p.height))
            doc.obj(
                pageObjs[i],
                "<< /Type /Page /Parent $pagesObj 0 R /MediaBox [0 0 ${num(w, 2)} ${num(h, 2)}] " +
                    "/Resources << /XObject << /Bg $form 0 R >> >> /Contents $content 0 R >>",
            )
        }
        doc.obj(pagesObj, "<< /Type /Pages /Kids [${pageObjs.joinToString(" ") { "$it 0 R" }}] /Count ${pages.size} >>")

        val marks = bookmarks.filter { it.pageIndex in pages.indices }
        var outlines = 0
        if (marks.isNotEmpty()) {
            outlines = doc.reserve()
            val items = marks.map { doc.reserve() }
            marks.forEachIndexed { i, m ->
                val links = buildString {
                    if (i > 0) append(" /Prev ${items[i - 1]} 0 R")
                    if (i < items.size - 1) append(" /Next ${items[i + 1]} 0 R")
                }
                doc.obj(items[i], "<< /Title ${text(m.title)} /Parent $outlines 0 R$links /Dest [${pageObjs[m.pageIndex]} 0 R /Fit] >>")
            }
            doc.obj(outlines, "<< /Type /Outlines /First ${items.first()} 0 R /Last ${items.last()} 0 R /Count ${items.size} >>")
        }
        val outlineRef = if (outlines != 0) " /Outlines $outlines 0 R /PageMode /UseOutlines" else ""
        doc.obj(catalog, "<< /Type /Catalog /Pages $pagesObj 0 R$outlineRef >>")
        doc.obj(info, "<< /Title ${text(title)} /Producer (BooxNoter) >>")
        doc.writeTo(out, root = catalog, info = info)
    }

    // ---- page content ----

    private fun pageContent(p: PdfPage): ByteArray {
        val s = StringBuilder(64 * 1024)
        val k = PT_PER_UNIT
        // Page units, y down: x' = k x, y' = H - k y.
        s.append("q ").append(num(k, 6)).append(" 0 0 ").append(num(-k, 6)).append(" 0 ").append(num(p.height * k, 2)).append(" cm\n")
        s.append("/Bg Do\n")
        s.append("0 G 1 J 1 j\n")
        for (st in p.strokes) appendStroke(s, st)
        s.append("Q\n")
        return s.toString().toByteArray(Charsets.ISO_8859_1)
    }

    /** Polylines of equal rounded width; each run starts where the previous one ended. */
    internal fun appendStroke(s: StringBuilder, st: Stroke) {
        val d = InkGeometry.discs(st, MIN_STEP)
        val n = d.size / 3
        if (n == 0) return
        fun width(i: Int) = (2f * d[3 * i + 2] / WIDTH_STEP).roundToInt() * WIDTH_STEP
        var runWidth = width(0)
        s.append(num(runWidth)).append(" w ").append(num(d[0])).append(' ').append(num(d[1])).append(" m")
        var segments = 0
        for (i in 1 until n) {
            s.append(' ').append(num(d[3 * i])).append(' ').append(num(d[3 * i + 1])).append(" l")
            segments++
            val w = width(i)
            if (w != runWidth && i < n - 1) {
                s.append(" S\n")
                runWidth = w
                s.append(num(w)).append(" w ").append(num(d[3 * i])).append(' ').append(num(d[3 * i + 1])).append(" m")
                segments = 0
            }
        }
        // A dot (or a run that is only its start point): a zero-length line, which round caps draw as a disc.
        if (segments == 0) s.append(' ').append(num(d[3 * (n - 1)])).append(' ').append(num(d[3 * (n - 1) + 1])).append(" l")
        s.append(" S\n")
    }

    // ---- templates (same look as InkRenderer.drawBackground) ----

    private fun background(bg: String, w: Float, h: Float): ByteArray {
        val s = StringBuilder()
        val band = PageLayout.TITLE_BAND
        when (bg) {
            "grid" -> {
                s.append("0.784 G 1.5 w\n")
                var x = PageLayout.GRID; while (x < w) { line(s, x, band, x, h); x += PageLayout.GRID }
                var y = band + PageLayout.GRID; while (y < h) { line(s, 0f, y, w, y); y += PageLayout.GRID }
            }
            "lines" -> {
                s.append("0.784 G 1.5 w\n")
                var y = band + PageLayout.LINE_GAP; while (y < h) { line(s, 0f, y, w, y); y += PageLayout.LINE_GAP }
            }
            "dots" -> {
                // Round-capped zero-length lines: one disc per dot.
                s.append("0.627 G 4.4 w 1 J\n")
                var y = band + PageLayout.GRID
                while (y < h) {
                    var x = PageLayout.GRID
                    while (x < w) { s.append(num(x)).append(' ').append(num(y)).append(" m ").append(num(x)).append(' ').append(num(y)).append(" l S\n"); x += PageLayout.GRID }
                    y += PageLayout.GRID
                }
            }
            PageLayout.RECORD_BACKGROUND -> {
                s.append("0.929 g 0 ").append(num(PageLayout.FRAME_H)).append(' ').append(num(w)).append(' ').append(num(h - PageLayout.FRAME_H)).append(" re f\n")
                s.append("0 G 4 w 1 1 ").append(num(w - 2f)).append(' ').append(num(PageLayout.FRAME_H - 1f)).append(" re S\n")
                return s.toString().toByteArray(Charsets.ISO_8859_1) // no title-band line inside the video frame
            }
        }
        s.append("0.69 G 2 w [12 10] 0 d\n")
        line(s, 0f, band, w, band)
        s.append("[] 0 d\n")
        return s.toString().toByteArray(Charsets.ISO_8859_1)
    }

    private fun line(s: StringBuilder, x0: Float, y0: Float, x1: Float, y1: Float) {
        s.append(num(x0)).append(' ').append(num(y0)).append(" m ").append(num(x1)).append(' ').append(num(y1)).append(" l S\n")
    }

    // ---- formatting ----

    /** A number with at most [decimals] decimals, no exponent, no trailing zeros. */
    internal fun num(v: Float, decimals: Int = 1): String {
        var scale = 1L; repeat(decimals) { scale *= 10 }
        val r = Math.round(v.toDouble() * scale)
        val neg = r < 0
        val a = kotlin.math.abs(r)
        val ip = a / scale; var fp = a % scale
        val sb = StringBuilder()
        if (neg && a != 0L) sb.append('-')
        sb.append(ip)
        if (fp != 0L) {
            var digits = decimals
            while (fp % 10 == 0L) { fp /= 10; digits-- }
            sb.append('.').append(fp.toString().padStart(digits, '0'))
        }
        return sb.toString()
    }

    /** A text string: UTF-16BE with a byte-order mark, as hex (any language, no escaping). */
    internal fun text(t: String): String {
        val sb = StringBuilder("<FEFF")
        for (b in t.toByteArray(Charsets.UTF_16BE)) sb.append("%02X".format(b.toInt() and 0xFF))
        return sb.append('>').toString()
    }

    // ---- file structure ----

    private class Doc {
        private val bodies = HashMap<Int, ByteArray>()
        private var next = 1

        fun reserve(): Int = next++

        fun obj(n: Int, dict: String) { bodies[n] = dict.toByteArray(Charsets.ISO_8859_1) }

        fun stream(n: Int, dictEntries: String, data: ByteArray) {
            val z = deflate(data)
            val head = "<< $dictEntries /Filter /FlateDecode /Length ${z.size} >>\nstream\n".replace("<<  /", "<< /")
            val b = ByteArrayOutputStream(z.size + head.length + 20)
            b.write(head.toByteArray(Charsets.ISO_8859_1)); b.write(z); b.write("\nendstream".toByteArray(Charsets.ISO_8859_1))
            bodies[n] = b.toByteArray()
        }

        fun writeTo(out: OutputStream, root: Int, info: Int) {
            val count = next - 1
            val offsets = LongArray(count + 1)
            var pos = 0L
            fun put(b: ByteArray) { out.write(b); pos += b.size }
            put("%PDF-1.4\n%".toByteArray(Charsets.ISO_8859_1)); put(byteArrayOf(0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), '\n'.code.toByte()))
            for (n in 1..count) {
                val body = bodies[n] ?: error("object $n not written")
                offsets[n] = pos
                put("$n 0 obj\n".toByteArray(Charsets.ISO_8859_1)); put(body); put("\nendobj\n".toByteArray(Charsets.ISO_8859_1))
            }
            val xref = pos
            val x = StringBuilder("xref\n0 ${count + 1}\n0000000000 65535 f \n")
            for (n in 1..count) x.append(offsets[n].toString().padStart(10, '0')).append(" 00000 n \n")
            x.append("trailer\n<< /Size ${count + 1} /Root $root 0 R /Info $info 0 R >>\nstartxref\n$xref\n%%EOF\n")
            put(x.toString().toByteArray(Charsets.ISO_8859_1))
            out.flush()
        }

        private fun deflate(data: ByteArray): ByteArray {
            val d = Deflater(Deflater.BEST_COMPRESSION)
            d.setInput(data); d.finish()
            val out = ByteArrayOutputStream(data.size / 3 + 64)
            val buf = ByteArray(16 * 1024)
            while (!d.finished()) out.write(buf, 0, d.deflate(buf))
            d.end()
            return out.toByteArray()
        }
    }
}

package com.jingjeryen.booxnoter.core

import com.jingjeryen.booxnoter.core.TestStrokes.line
import com.jingjeryen.booxnoter.core.TestStrokes.page
import com.jingjeryen.booxnoter.core.TestStrokes.zigzag
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StrokeCodecTest {
    @Test
    fun roundTripWithinQuantisation() {
        val b = StrokeBuilder(3.2f, 1_700_000_000_000L)
        val rnd = java.util.Random(1)
        var t = 0
        repeat(500) {
            b.add(rnd.nextFloat() * 1404f, rnd.nextFloat() * 1872f, rnd.nextFloat(), t)
            t += rnd.nextInt(12)
        }
        val s = b.build(42L)
        val bytes = StrokeCodec.encode(s)
        val d = StrokeCodec.decode(42L, s.createdAt, s.width, bytes)
        assertEquals(s.size, d.size)
        for (i in 0 until s.size) {
            assertTrue(abs(s.xs[i] - d.xs[i]) <= 0.05f + 1e-4f)
            assertTrue(abs(s.ys[i] - d.ys[i]) <= 0.05f + 1e-4f)
            assertTrue(abs(s.ps[i] - d.ps[i]) <= 0.5f / 1023f + 1e-6f)
            assertEquals(s.ts[i], d.ts[i])
        }
    }

    @Test
    fun handwritingIsCompact() {
        // A realistic stroke moves a few units per sample: about 4-5 bytes per point.
        val s = TestStrokes.cursive(100f, 300f, letters = 6, size = 40f)
        val bytes = StrokeCodec.encode(s)
        assertTrue(bytes.size < s.size * 6, "encoded ${bytes.size} bytes for ${s.size} points")
    }
}

class StrokeEraserTest {
    @Test
    fun hitsOnlyTouchedStrokes() {
        val a = line(100f, 100f, 400f, 100f)
        val b = line(100f, 300f, 400f, 300f)
        val p = page(a, b)
        val hit = StrokeEraser.hit(p, 250f, 80f, 250f, 120f, radius = 5f)
        assertEquals(listOf(a.id), hit.map { it.id })
    }

    @Test
    fun crossingWithoutSharedSampleStillHits() {
        val a = line(100f, 100f, 400f, 100f)
        val hit = StrokeEraser.hit(page(a), 250f, 0f, 250f, 200f, radius = 1f)
        assertEquals(1, hit.size)
    }
}

class LassoTest {
    @Test
    fun selectsStrokesMostlyInside() {
        val inside = line(120f, 150f, 280f, 150f)
        val outside = line(500f, 150f, 700f, 150f)
        val half = line(250f, 250f, 450f, 250f) // ~25 % inside
        val p = page(inside, outside, half)
        val lx = floatArrayOf(100f, 300f, 300f, 100f)
        val ly = floatArrayOf(100f, 100f, 300f, 300f)
        assertEquals(setOf(inside.id), Lasso.select(p, lx, ly).map { it.id }.toSet())
    }
}

class ScribbleDetectorTest {
    private val det = ScribbleDetector()

    @Test
    fun scribbleOverWordErasesIt() {
        val word = TestStrokes.cursive(200f, 400f, letters = 4, size = 40f)
        val scribble = zigzag(190f, 370f, 380f, 430f, passes = 14)
        val res = det.detect(scribble, page(word), msSincePreviousStroke = 800)
        assertNotNull(res)
        assertEquals(listOf(word.id), res.map { it.id })
    }

    @Test
    fun scribbleOverBlankPaperIsInk() {
        val farAway = line(100f, 1500f, 600f, 1500f)
        val scribble = zigzag(190f, 370f, 380f, 430f, passes = 14)
        assertNull(det.detect(scribble, page(farAway), 800))
    }

    @Test
    fun neighbourJustTouchedIsKept() {
        val word = TestStrokes.cursive(200f, 400f, letters = 4, size = 40f)
        // A long line below the word: the scribble touches only a small part of it.
        val longLine = line(100f, 440f, 900f, 440f)
        val scribble = zigzag(190f, 370f, 380f, 445f, passes = 14)
        val res = det.detect(scribble, page(word, longLine), 800)
        assertNotNull(res)
        assertEquals(listOf(word.id), res.map { it.id })
    }

    @Test
    fun cursiveHandwritingOverInkIsNotAScribble() {
        // Writing a word on top of existing ink (e.g. correcting by overwriting).
        val old = TestStrokes.cursive(200f, 400f, letters = 4, size = 40f)
        val newWriting = TestStrokes.cursive(200f, 400f, letters = 4, size = 40f)
        assertNull(det.detect(newWriting, page(old), 800))
    }

    @Test
    fun fewSweepsAreNotAScribble() {
        val word = TestStrokes.cursive(200f, 400f, letters = 4, size = 40f)
        val zig = zigzag(190f, 370f, 380f, 430f, passes = 3) // "N"-like, 2 reversals
        assertNull(det.detect(zig, page(word), 800))
    }

    @Test
    fun fastFollowUpStrokeIsNotAScribble() {
        val word = TestStrokes.cursive(200f, 400f, letters = 4, size = 40f)
        val scribble = zigzag(190f, 370f, 380f, 430f, passes = 14)
        assertNull(det.detect(scribble, page(word), msSincePreviousStroke = 60))
    }

    @Test
    fun shortScribbleOverOneLetterErasesIt() {
        val letter = TestStrokes.cursive(200f, 400f, letters = 1, size = 40f)
        val scribble = zigzag(185f, 370f, 255f, 430f, passes = 6)
        assertNotNull(det.detect(scribble, page(letter), 800))
    }

    @Test
    fun horizontalScribbleAlsoWorks() {
        val word = TestStrokes.cursive(200f, 400f, letters = 2, size = 40f)
        // Sweeps left-right while drifting down.
        val pts = ArrayList<Float>()
        for (i in 0..12) { pts += if (i % 2 == 0) 185f else 300f; pts += 370f + i * 5f }
        val scribble = TestStrokes.polyline(*pts.toFloatArray())
        val res = det.detect(scribble, page(word), 800)
        assertNotNull(res)
    }
}

class PageEditorTest {
    @Test
    fun undoRedoRoundTrip() {
        val p = PageContent(1404f, 1872f)
        val log = ArrayList<String>()
        val ed = PageEditor(p, object : PageListener {
            override fun onEdit(edit: PageEdit, isUndoOrRedo: Boolean) { log += edit::class.simpleName + ":" + isUndoOrRedo }
        })
        val a = line(0f, 0f, 10f, 10f)
        val b = line(20f, 20f, 30f, 30f)
        ed.apply(PageEdit.Add(listOf(a)))
        ed.apply(PageEdit.Add(listOf(b)))
        ed.apply(PageEdit.Remove(listOf(a)))
        assertEquals(setOf(b.id), p.all.map { it.id }.toSet())
        ed.undo()
        assertEquals(setOf(a.id, b.id), p.all.map { it.id }.toSet())
        ed.undo(); ed.undo()
        assertEquals(0, p.count)
        ed.redo()
        assertEquals(setOf(a.id), p.all.map { it.id }.toSet())
        assertEquals(listOf("Add:false", "Add:false", "Remove:false", "Add:true", "Remove:true", "Remove:true", "Add:true"), log)
    }

    @Test
    fun transformKeepsIdAndUndoes() {
        val p = PageContent(1404f, 1872f)
        val ed = PageEditor(p)
        val a = line(0f, 0f, 10f, 0f)
        ed.apply(PageEdit.Add(listOf(a)))
        val moved = a.transformed(Affine.translate(100f, 50f))
        ed.apply(PageEdit.Replace(listOf(a), listOf(moved)))
        assertEquals(100f, p[a.id]!!.xs[0], 1e-4f)
        ed.undo()
        assertEquals(0f, p[a.id]!!.xs[0], 1e-4f)
    }

    @Test
    fun historyIsBounded() {
        val ed = PageEditor(PageContent(10f, 10f), maxUndo = 3)
        repeat(5) { ed.apply(PageEdit.Add(listOf(line(0f, 0f, 1f, 1f)))) }
        var n = 0
        while (ed.undo() != null) n++
        assertEquals(3, n)
    }
}

class GeometryTest {
    @Test
    fun affineComposition() {
        val m = Affine.translate(10f, 0f).then(Affine.scale(2f, 0f, 0f))
        assertEquals(22f, m.mapX(1f, 0f), 1e-4f)
        val r = Affine.rotate((Math.PI / 2).toFloat(), 0f, 0f)
        assertEquals(0f, r.mapX(1f, 0f), 1e-4f)
        assertEquals(1f, r.mapY(1f, 0f), 1e-4f)
    }

    @Test
    fun joinQuadsShareOneOrientation() {
        // Renderers add discs with the same orientation as these quads (counter-clockwise on a
        // y-down screen, i.e. negative shoelace area); mixing orientations would punch holes.
        val q = FloatArray(8)
        for (deg in 0 until 360 step 15) {
            val a = Math.toRadians(deg.toDouble())
            assertTrue(InkGeometry.joinQuad(0f, 0f, 2f, (10 * kotlin.math.cos(a)).toFloat(), (10 * kotlin.math.sin(a)).toFloat(), 2f, q))
            var area = 0f
            for (i in 0 until 4) {
                val j = (i + 1) % 4
                area += q[2 * i] * q[2 * j + 1] - q[2 * j] * q[2 * i + 1]
            }
            assertTrue(area < 0f, "deg=$deg area=$area")
        }
    }

    @Test
    fun discsKeepEndpoints() {
        val s = line(0f, 0f, 100f, 0f)
        val d = InkGeometry.discs(s)
        assertEquals(0f, d[0]); assertEquals(100f, d[d.size - 3])
    }
}

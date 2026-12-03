package com.jingjeryen.booxnoter.core.rec

import com.jingjeryen.booxnoter.core.Ids
import com.jingjeryen.booxnoter.core.Stroke
import com.jingjeryen.booxnoter.core.StrokeBuilder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecTest {
    /** A horizontal stroke of [n] points, 10 ms apart. */
    private fun stroke(y: Float, n: Int = 11, id: Long = Ids.next()): Stroke =
        StrokeBuilder(3f, 0L).apply { for (i in 0 until n) add(100f + i * 10f, y, 0.5f, i * 10) }.build(id)

    private fun log(vararg e: RecEvent): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(RecCodec.header()); e.forEach { out.write(RecCodec.encode(it)) }
        return out.toByteArray()
    }

    private val a = stroke(300f)
    private val b = stroke(500f)
    private val all = listOf(
        RecEvent.Start(0, 1_700_000_000_000, "nb-uuid", 7),
        RecEvent.Resume(0, 0),
        RecEvent.AudioSync(1_000_000, 0, 48_000, 48_000),
        RecEvent.StrokesAdded(1_200_000, 7, listOf(TimedStroke(1_100_000, a))),
        RecEvent.Marker(1_500_000),
        RecEvent.Pause(2_000_000),
        RecEvent.StrokesRemoved(2_500_000, 7, listOf(a.id)),
        RecEvent.PageAdded(2_600_000, 8, 1872f, 1404f, "record", 7),
        RecEvent.BackgroundChanged(2_700_000, 8, "grid"),
        RecEvent.PageShown(2_800_000, 8),
        RecEvent.Resume(3_000_000, 1),
        RecEvent.StrokesAdded(3_300_000, 8, listOf(TimedStroke(3_200_000, b))),
        RecEvent.StrokesReplaced(3_400_000, 8, listOf(TimedStroke(3_200_000, b))),
        RecEvent.Stop(4_000_000),
    )

    @Test
    fun everyEventRoundTrips() {
        val r = RecCodec.read(log(*all.toTypedArray()))
        assertTrue(r.clean)
        assertEquals(all.size, r.events.size)
        for ((x, y) in all.zip(r.events)) {
            assertEquals(x::class, y::class)
            assertEquals(x.t, y.t)
        }
        val added = r.events[3] as RecEvent.StrokesAdded
        assertEquals(1_100_000, added.strokes[0].startUs)
        assertEquals(a.id, added.strokes[0].stroke.id)
        assertEquals(a.size, added.strokes[0].stroke.size)
        assertEquals("record", (r.events[7] as RecEvent.PageAdded).background)
    }

    @Test
    fun truncatedTailKeepsEverythingBefore() {
        val bytes = log(*all.toTypedArray())
        val cut = RecCodec.read(bytes.copyOf(bytes.size - 3))
        assertFalse(cut.clean)
        assertEquals(all.size - 1, cut.events.size)
    }

    @Test
    fun corruptRecordStopsReading() {
        val bytes = log(*all.take(4).toTypedArray())
        bytes[bytes.size - 10] = (bytes[bytes.size - 10] + 1).toByte() // inside the last record
        val r = RecCodec.read(bytes)
        assertFalse(r.clean)
        assertEquals(3, r.events.size)
    }

    @Test
    fun airTimeSkipsPauses() {
        val rp = Replay(all, mapOf(7L to emptyList()))
        // On air 0–2 s and 3–4 s.
        assertEquals(listOf(0L..2_000_000L, 3_000_000L..4_000_000L), rp.segments)
        assertEquals(3_000_000, rp.airDurationUs)
        assertEquals(3_000_000, rp.sessionTimeAt(2_000_000))
        assertEquals(3_500_000, rp.sessionTimeAt(2_500_000))
        assertEquals(2_000_000, rp.airTimeAt(2_600_000)) // paused time shows the pause instant
        assertEquals(listOf(1_500_000L), rp.markers)
    }

    @Test
    fun strokesGrowWhileDrawnAndOffAirEditsJumpAtResume() {
        val old = stroke(100f)
        val rp = Replay(all, mapOf(7L to listOf(old)), mapOf(7L to "lines"))

        val before = rp.frameAt(1_000_000)
        assertEquals(7, before.pageId)
        assertEquals(listOf(old.id), before.strokes.map { it.id })
        assertTrue(before.partial.isEmpty())

        // 50 ms into stroke a: 6 of its 11 points (t = 0..50 ms).
        val mid = rp.frameAt(1_150_000)
        assertEquals(6, mid.partial.single().size)
        assertEquals("lines", mid.background)

        val done = rp.frameAt(1_300_000)
        assertEquals(setOf(old.id, a.id), done.strokes.map { it.id }.toSet())
        assertTrue(done.partial.isEmpty())

        // During the pause a is erased, a page is added and shown: visible right after resume.
        val afterResume = rp.frameAt(rp.sessionTimeAt(2_000_001))
        assertEquals(8, afterResume.pageId)
        assertEquals("grid", afterResume.background)
        assertTrue(afterResume.strokes.isEmpty())

        val end = rp.frameAt(4_000_000)
        assertEquals(listOf(b.id), end.strokes.map { it.id })
    }

    /**
     * Writes [all] as a recording folder plus what Kotlin's Replay shows at a few air times, so
     * tools/test_booxnoter_rec.py can check the Python reader gives the same answers.
     */
    @Test
    fun writesCrossLanguageFixture() {
        val dir = java.io.File("build/rec-fixture").apply { deleteRecursively(); mkdirs() }
        java.io.File(dir, "events.bin").writeBytes(log(*all.toTypedArray()))
        val old = stroke(100f, id = 4242)
        val rp = Replay(all, mapOf(7L to listOf(old)), mapOf(7L to "lines"))
        val sb = StringBuilder("[")
        for ((i, air) in listOf(0L, 1_050_000L, 1_150_000L, 1_999_999L, 2_000_001L, 2_250_000L, 2_999_999L).withIndex()) {
            val f = rp.frameAt(rp.sessionTimeAt(air))
            val pts = (f.strokes + f.partial).sumOf { it.size }
            if (i > 0) sb.append(',')
            sb.append("{\"air\":$air,\"page\":${f.pageId},\"strokes\":${f.strokes.size + f.partial.size},\"points\":$pts}")
        }
        sb.append(']')
        java.io.File(dir, "expected.json").writeText(sb.toString())
        // The initial stroke, for the Python side to put into its snapshot.
        java.io.File(dir, "initial_stroke.bin").writeBytes(com.jingjeryen.booxnoter.core.StrokeCodec.encode(old))
        assertEquals(3_000_000, rp.airDurationUs)
    }

    @Test
    fun undoRestoredStrokeAppearsWholeNotAnimated() {
        val s = stroke(300f)
        val ev = listOf(
            RecEvent.Start(0, 0, "n", 1),
            RecEvent.StrokesAdded(1_200_000, 1, listOf(TimedStroke(1_100_000, s))),
            RecEvent.StrokesRemoved(2_000_000, 1, listOf(s.id)),
            RecEvent.StrokesAdded(3_000_000, 1, listOf(TimedStroke(1_100_000, s))), // undo
            RecEvent.Stop(4_000_000),
        )
        val rp = Replay(ev, mapOf(1L to emptyList()))
        assertTrue(rp.frameAt(2_500_000).strokes.isEmpty())
        assertTrue(rp.frameAt(2_500_000).partial.isEmpty())
        assertEquals(1, rp.frameAt(3_000_000).strokes.size)
    }
}

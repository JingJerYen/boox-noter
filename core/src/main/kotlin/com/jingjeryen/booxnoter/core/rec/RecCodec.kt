package com.jingjeryen.booxnoter.core.rec

import com.jingjeryen.booxnoter.core.Stroke
import com.jingjeryen.booxnoter.core.StrokeCodec
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

/**
 * Binary format of `events.bin` (version 1). Little-endian. Append-only, so a crash loses at most
 * the unflushed tail, and a reader stops cleanly at the first incomplete or corrupt record.
 *
 * ```
 * file    := "BNREC" u8(version=1) record*
 * record  := u32 len  u8 type  body  u32 crc32(type ++ body)      len = 1 + |body|
 * body    := fields below; v = unsigned LEB128 varint, z = zigzag varint, f = f32, s = v-length UTF-8
 *  1 Start            v t, v wallMs, s notebookId, v pageId
 *  2 StrokesAdded     v t, v pageId, v n, n × stroke
 *  3 StrokesRemoved   v t, v pageId, v n, n × v id
 *  4 StrokesReplaced  v t, v pageId, v n, n × stroke
 *  5 PageShown        v t, v pageId
 *  6 PageAdded        v t, v pageId, f width, f height, s background, v afterPageId (0: none)
 *  7 Background       v t, v pageId, s background
 *  8 Pause            v t
 *  9 Resume           v t, v segment
 * 10 Marker           v t
 * 11 AudioSync        v t, v segment, v framePosition, v sampleRate
 * 12 Stop             v t
 * stroke  := v id, z startUs, f width, v len, len bytes of StrokeCodec v1 (x, y, pressure, ms per point)
 * ```
 * Unknown record types are skipped (forward compatible). tools/booxnoter_rec.py reads this format.
 */
object RecCodec {
    val MAGIC = byteArrayOf('B'.code.toByte(), 'N'.code.toByte(), 'R'.code.toByte(), 'E'.code.toByte(), 'C'.code.toByte())
    const val VERSION = 1

    fun header(): ByteArray = MAGIC + byteArrayOf(VERSION.toByte())

    /** One framed record, ready to append. */
    fun encode(e: RecEvent): ByteArray {
        val b = Buf()
        val type = when (e) {
            is RecEvent.Start -> { b.v(e.t); b.v(e.wallMs); b.s(e.notebookId); b.v(e.pageId); 1 }
            is RecEvent.StrokesAdded -> { b.v(e.t); b.v(e.pageId); b.v(e.strokes.size.toLong()); e.strokes.forEach { b.stroke(it) }; 2 }
            is RecEvent.StrokesRemoved -> { b.v(e.t); b.v(e.pageId); b.v(e.ids.size.toLong()); e.ids.forEach { b.v(it) }; 3 }
            is RecEvent.StrokesReplaced -> { b.v(e.t); b.v(e.pageId); b.v(e.strokes.size.toLong()); e.strokes.forEach { b.stroke(it) }; 4 }
            is RecEvent.PageShown -> { b.v(e.t); b.v(e.pageId); 5 }
            is RecEvent.PageAdded -> { b.v(e.t); b.v(e.pageId); b.f(e.width); b.f(e.height); b.s(e.background); b.v(e.afterPageId); 6 }
            is RecEvent.BackgroundChanged -> { b.v(e.t); b.v(e.pageId); b.s(e.background); 7 }
            is RecEvent.Pause -> { b.v(e.t); 8 }
            is RecEvent.Resume -> { b.v(e.t); b.v(e.segment.toLong()); 9 }
            is RecEvent.Marker -> { b.v(e.t); 10 }
            is RecEvent.AudioSync -> { b.v(e.t); b.v(e.segment.toLong()); b.v(e.framePosition); b.v(e.sampleRate.toLong()); 11 }
            is RecEvent.Stop -> { b.v(e.t); 12 }
        }
        val payload = byteArrayOf(type.toByte()) + b.bytes()
        val crc = CRC32().apply { update(payload) }.value
        val out = ByteArrayOutputStream(payload.size + 8)
        out.write(u32(payload.size.toLong())); out.write(payload); out.write(u32(crc))
        return out.toByteArray()
    }

    /** Result of reading a log: every intact record, and whether the file ended mid-record or corrupt. */
    data class ReadResult(val events: List<RecEvent>, val clean: Boolean, val version: Int)

    fun read(data: ByteArray): ReadResult {
        require(data.size >= 6 && data.copyOf(5).contentEquals(MAGIC)) { "not a BooxNoter recording" }
        val version = data[5].toInt() and 0xFF
        require(version == VERSION) { "unsupported recording version $version" }
        val events = ArrayList<RecEvent>()
        var pos = 6
        while (pos < data.size) {
            if (pos + 4 > data.size) return ReadResult(events, false, version)
            val len = readU32(data, pos).toInt()
            if (len < 1 || pos + 4 + len + 4 > data.size) return ReadResult(events, false, version)
            val payload = data.copyOfRange(pos + 4, pos + 4 + len)
            val crc = readU32(data, pos + 4 + len)
            if (CRC32().apply { update(payload) }.value != crc) return ReadResult(events, false, version)
            val e = runCatching { decode(payload) }.getOrElse { return ReadResult(events, false, version) }
            e?.let(events::add)
            pos += 4 + len + 4
        }
        return ReadResult(events, true, version)
    }

    private fun decode(p: ByteArray): RecEvent? {
        val r = Reader(p, 1)
        return when (p[0].toInt() and 0xFF) {
            1 -> RecEvent.Start(r.v(), r.v(), r.s(), r.v())
            2 -> { val t = r.v(); val page = r.v(); RecEvent.StrokesAdded(t, page, List(r.v().toInt()) { r.stroke() }) }
            3 -> { val t = r.v(); val page = r.v(); RecEvent.StrokesRemoved(t, page, List(r.v().toInt()) { r.v() }) }
            4 -> { val t = r.v(); val page = r.v(); RecEvent.StrokesReplaced(t, page, List(r.v().toInt()) { r.stroke() }) }
            5 -> RecEvent.PageShown(r.v(), r.v())
            6 -> RecEvent.PageAdded(r.v(), r.v(), r.f(), r.f(), r.s(), r.v())
            7 -> RecEvent.BackgroundChanged(r.v(), r.v(), r.s())
            8 -> RecEvent.Pause(r.v())
            9 -> RecEvent.Resume(r.v(), r.v().toInt())
            10 -> RecEvent.Marker(r.v())
            11 -> RecEvent.AudioSync(r.v(), r.v().toInt(), r.v(), r.v().toInt())
            12 -> RecEvent.Stop(r.v())
            else -> null // a newer writer's record type: skip
        }
    }

    private fun u32(v: Long) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())

    private fun readU32(d: ByteArray, at: Int): Long =
        (d[at].toLong() and 0xFF) or ((d[at + 1].toLong() and 0xFF) shl 8) or
            ((d[at + 2].toLong() and 0xFF) shl 16) or ((d[at + 3].toLong() and 0xFF) shl 24)

    private class Buf {
        private val out = ByteArrayOutputStream()
        fun bytes(): ByteArray = out.toByteArray()
        fun v(value: Long) {
            require(value >= 0) { "negative varint $value" }
            var x = value
            while (x and 0x7FL.inv() != 0L) { out.write(((x and 0x7F) or 0x80).toInt()); x = x ushr 7 }
            out.write(x.toInt())
        }
        fun z(value: Long) = v((value shl 1) xor (value shr 63))
        fun f(value: Float) { val i = java.lang.Float.floatToIntBits(value); out.write(byteArrayOf(i.toByte(), (i shr 8).toByte(), (i shr 16).toByte(), (i shr 24).toByte())) }
        fun s(value: String) { val b = value.toByteArray(Charsets.UTF_8); v(b.size.toLong()); out.write(b) }
        fun stroke(ts: TimedStroke) {
            v(ts.stroke.id); z(ts.startUs); f(ts.stroke.width)
            val blob = StrokeCodec.encode(ts.stroke)
            v(blob.size.toLong()); out.write(blob)
        }
    }

    private class Reader(val d: ByteArray, var pos: Int) {
        fun v(): Long {
            var shift = 0; var result = 0L
            while (true) {
                require(pos < d.size) { "truncated record" }
                val b = d[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
                require(shift < 64) { "varint too long" }
            }
        }
        fun z(): Long { val u = v(); return (u ushr 1) xor -(u and 1) }
        fun f(): Float {
            require(pos + 4 <= d.size) { "truncated record" }
            val i = (d[pos].toInt() and 0xFF) or ((d[pos + 1].toInt() and 0xFF) shl 8) or
                ((d[pos + 2].toInt() and 0xFF) shl 16) or ((d[pos + 3].toInt() and 0xFF) shl 24)
            pos += 4
            return java.lang.Float.intBitsToFloat(i)
        }
        fun s(): String {
            val n = v().toInt()
            require(pos + n <= d.size) { "truncated record" }
            return String(d, pos, n, Charsets.UTF_8).also { pos += n }
        }
        fun stroke(): TimedStroke {
            val id = v(); val start = z(); val width = f()
            val n = v().toInt()
            require(pos + n <= d.size) { "truncated record" }
            val blob = d.copyOfRange(pos, pos + n); pos += n
            // createdAt is not stored; the start time (startUs) is what replay needs.
            val s: Stroke = StrokeCodec.decode(id, 0L, width, blob)
            return TimedStroke(start, s)
        }
    }
}

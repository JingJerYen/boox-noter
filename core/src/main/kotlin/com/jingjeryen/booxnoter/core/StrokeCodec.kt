package com.jingjeryen.booxnoter.core

import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * Compact binary encoding of a stroke's points (the `data` BLOB in a notebook file).
 *
 * Layout (version 1):
 * ```
 * u8      version = 1
 * varint  n                      point count
 * n ×     zigzag-varint dx       x quantised to 1/10 page unit, delta from previous point
 * n ×     zigzag-varint dy       same for y
 * n ×     zigzag-varint dp       pressure quantised to 0..1023, delta
 * n ×     varint        dt       milliseconds since previous point (first: since createdAt)
 * ```
 * Columns are stored one after another (all x, then all y, ...): similar values sit
 * together, which compresses better if the file is later zipped.
 *
 * Width, id and createdAt are columns of the stroke row, not part of this blob.
 * A cloud-side Python reader lives in tools/ (planned) and must follow this spec.
 */
object StrokeCodec {
    const val VERSION = 1
    const val XY_SCALE = 10f
    const val P_SCALE = 1023f

    fun encode(s: Stroke): ByteArray {
        val out = ByteArrayOutputStream(s.size * 5 + 8)
        out.write(VERSION)
        writeVarint(out, s.size.toLong())
        var prev = 0
        for (i in 0 until s.size) { val q = (s.xs[i] * XY_SCALE).roundToInt(); writeVarint(out, zigzag(q - prev)); prev = q }
        prev = 0
        for (i in 0 until s.size) { val q = (s.ys[i] * XY_SCALE).roundToInt(); writeVarint(out, zigzag(q - prev)); prev = q }
        prev = 0
        for (i in 0 until s.size) { val q = (s.ps[i] * P_SCALE).roundToInt(); writeVarint(out, zigzag(q - prev)); prev = q }
        prev = 0
        for (i in 0 until s.size) { val t = s.ts[i]; writeVarint(out, (t - prev).coerceAtLeast(0).toLong()); prev = t }
        return out.toByteArray()
    }

    fun decode(id: Long, createdAt: Long, width: Float, data: ByteArray): Stroke {
        val r = Reader(data)
        val v = r.u8()
        require(v == VERSION) { "unsupported stroke encoding v$v" }
        val n = r.varint().toInt()
        require(n in 1..10_000_000) { "bad point count $n" }
        val xs = FloatArray(n); val ys = FloatArray(n); val ps = FloatArray(n); val ts = IntArray(n)
        var acc = 0
        for (i in 0 until n) { acc += unzigzag(r.varint()); xs[i] = acc / XY_SCALE }
        acc = 0
        for (i in 0 until n) { acc += unzigzag(r.varint()); ys[i] = acc / XY_SCALE }
        acc = 0
        for (i in 0 until n) { acc += unzigzag(r.varint()); ps[i] = acc / P_SCALE }
        acc = 0
        for (i in 0 until n) { acc += r.varint().toInt(); ts[i] = acc }
        return Stroke(id, createdAt, width, xs, ys, ps, ts)
    }

    private fun zigzag(v: Int): Long = ((v shl 1) xor (v shr 31)).toLong() and 0xFFFFFFFFL
    private fun unzigzag(v: Long): Int { val u = v.toInt(); return (u ushr 1) xor -(u and 1) }

    private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (v and 0x7FL.inv() != 0L) {
            out.write(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
        out.write(v.toInt())
    }

    private class Reader(val b: ByteArray) {
        var pos = 0
        fun u8(): Int {
            require(pos < b.size) { "truncated stroke data" }
            return b[pos++].toInt() and 0xFF
        }
        fun varint(): Long {
            var shift = 0; var result = 0L
            while (true) {
                val byte = u8()
                result = result or ((byte and 0x7F).toLong() shl shift)
                if (byte and 0x80 == 0) return result
                shift += 7
                require(shift < 64) { "varint too long" }
            }
        }
    }
}

package com.fearmikey.camera.domain.model

import java.io.ByteArrayOutputStream

/**
 * ICC profile segments (APP2 "ICC_PROFILE") in JPEG bytes, pure so it is unit-tested (JpegIccTest).
 * Rich color uses it for camera JPEGs saved byte for byte: a Display P3 capture whose JPEG has no
 * profile would otherwise be read as sRGB by every viewer.
 */
object JpegIcc {
    private const val SOI = 0xD8
    private const val SOS = 0xDA
    private const val EOI = 0xD9
    private const val APP0 = 0xE0
    private const val APP1 = 0xE1
    private const val APP2 = 0xE2
    private val ICC_ID = "ICC_PROFILE\u0000".toByteArray(Charsets.US_ASCII)

    /** One marker segment: [marker] (the byte after 0xFF) and its whole bytes [start, end). */
    data class Segment(val marker: Int, val start: Int, val end: Int)

    /** The header segments up to (not including) SOS; empty when [jpeg] isn't a JPEG. */
    fun segments(jpeg: ByteArray): List<Segment> {
        if (jpeg.size < 4 || u(jpeg, 0) != 0xFF || u(jpeg, 1) != SOI) return emptyList()
        val out = ArrayList<Segment>()
        var i = 2
        while (i + 4 <= jpeg.size) {
            if (u(jpeg, i) != 0xFF) return out
            val marker = u(jpeg, i + 1)
            if (marker == 0xFF) { i++; continue } // fill byte
            if (marker == SOS || marker == EOI) return out
            val length = (u(jpeg, i + 2) shl 8) or u(jpeg, i + 3)
            if (length < 2 || i + 2 + length > jpeg.size) return out
            out += Segment(marker, i, i + 2 + length)
            i += 2 + length
        }
        return out
    }

    private fun isIcc(jpeg: ByteArray, s: Segment): Boolean {
        if (s.marker != APP2 || s.end - s.start < 4 + ICC_ID.size) return false
        for (k in ICC_ID.indices) if (jpeg[s.start + 4 + k] != ICC_ID[k]) return false
        return true
    }

    fun hasIccProfile(jpeg: ByteArray): Boolean = segments(jpeg).any { isIcc(jpeg, it) }

    /** The ICC APP2 segments of [jpeg] (whole segments, marker included), in order. */
    fun iccSegments(jpeg: ByteArray): List<ByteArray> =
        segments(jpeg).filter { isIcc(jpeg, it) }.map { jpeg.copyOfRange(it.start, it.end) }

    /**
     * [jpeg] with its ICC segments replaced by [icc] (from [iccSegments] of another JPEG),
     * placed after the leading APP0 (JFIF) / APP1 (EXIF, XMP) segments, where readers expect
     * them. Returns [jpeg] unchanged when it isn't a JPEG or [icc] is empty.
     */
    fun withIccSegments(jpeg: ByteArray, icc: List<ByteArray>): ByteArray {
        val segs = segments(jpeg)
        if (segs.isEmpty() || icc.isEmpty()) return jpeg
        var insertAt = 2
        for (s in segs) {
            if (s.marker == APP0 || s.marker == APP1 || isIcc(jpeg, s)) insertAt = s.end else break
        }
        val drop = segs.filter { isIcc(jpeg, it) }
        val out = ByteArrayOutputStream(jpeg.size + icc.sumOf { it.size })
        var pos = 0
        fun copyTo(end: Int) {
            var p = pos
            for (d in drop) {
                if (d.start >= end) break
                if (d.end <= p) continue
                if (d.start > p) out.write(jpeg, p, d.start - p)
                p = maxOf(p, d.end)
            }
            if (end > p) out.write(jpeg, p, end - p)
            pos = end
        }
        copyTo(insertAt)
        icc.forEach { out.write(it) }
        copyTo(jpeg.size)
        return out.toByteArray()
    }

    private fun u(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
}

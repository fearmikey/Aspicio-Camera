package com.fearmikey.camera.domain.model

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream

/**
 * Small JPEG structure helpers for rewriting a saved photo's pixels while keeping its
 * metadata (Underwater mode's photo fallback, UnderwaterPhoto). Pure Kotlin, unit-tested in
 * JpegSpliceTest.
 */
object JpegSplice {

    /** One marker segment before the image data: [marker] (0xE0..0xEF = APPn, 0xFE = COM ...) and its bytes [start] until [end] (exclusive). */
    class Segment(val marker: Int, val start: Int, val end: Int)

    /** The segments from SOI up to (not including) the first SOS; null if [jpeg] isn't a well-formed JPEG header. */
    fun headerSegments(jpeg: ByteArray): List<Segment>? {
        if (jpeg.size < 4 || u8(jpeg, 0) != 0xFF || u8(jpeg, 1) != 0xD8) return null
        val list = mutableListOf<Segment>()
        var pos = 2
        while (true) {
            if (pos + 4 > jpeg.size || u8(jpeg, pos) != 0xFF) return null
            val marker = u8(jpeg, pos + 1)
            if (marker == 0xDA) return list
            val length = (u8(jpeg, pos + 2) shl 8) or u8(jpeg, pos + 3)
            if (length < 2 || pos + 2 + length > jpeg.size) return null
            list += Segment(marker, pos, pos + 2 + length)
            pos += 2 + length
        }
    }

    /**
     * Everything before the first SOS of the JPEG in [input] (SOI and the marker segments), so a
     * photo's metadata can be looked at without loading its picture; null if it isn't well-formed.
     */
    fun readHeader(input: InputStream): ByteArray? {
        val data = DataInputStream(input)
        val header = ByteArrayOutputStream()
        fun keep(short: Int) { header.write(short shr 8); header.write(short and 0xFF) }
        try {
            val soi = data.readUnsignedShort()
            if (soi != 0xFFD8) return null
            keep(soi)
            while (true) {
                val marker = data.readUnsignedShort()
                if (marker == 0xFFDA) return header.toByteArray()
                val length = data.readUnsignedShort()
                if (marker shr 8 != 0xFF || length < 2) return null
                keep(marker)
                keep(length)
                header.write(ByteArray(length - 2).also { data.readFully(it) })
            }
        } catch (e: EOFException) {
            return null
        }
    }

    /**
     * Where the JPEG that starts [jpeg] ends (just past its EOI), following the scans (also
     * progressive ones), or null when it can't be followed. Anything after it is extra data:
     * a gain map, a depth photo's items, a motion photo's video.
     */
    fun imageEnd(jpeg: ByteArray): Int? {
        val header = headerSegments(jpeg) ?: return null
        var pos = header.lastOrNull()?.end ?: 2
        while (pos + 1 < jpeg.size) {
            if (u8(jpeg, pos) != 0xFF) return null
            val marker = u8(jpeg, pos + 1)
            when {
                marker == 0xD9 -> return pos + 2
                marker == 0xFF -> { pos++; continue } // fill byte
                marker in 0xD0..0xD7 || marker == 0x01 -> { pos += 2; continue }
            }
            if (pos + 4 > jpeg.size) return null
            val length = (u8(jpeg, pos + 2) shl 8) or u8(jpeg, pos + 3)
            if (length < 2) return null
            pos += 2 + length
            if (marker == 0xDA) {
                // Entropy-coded data until the next marker that isn't a stuffed 0x00 or a restart.
                while (true) {
                    if (pos + 1 >= jpeg.size) return null
                    if (u8(jpeg, pos) == 0xFF) {
                        val next = u8(jpeg, pos + 1)
                        if (next != 0x00 && next !in 0xD0..0xD7 && next != 0xFF) break
                    }
                    pos++
                }
            }
        }
        return null
    }

    /**
     * Whether rewriting [jpeg]'s pixels would break something it carries beyond one plain
     * image: data after the image (gain map, depth items, video), an MPF index (APP2 "MPF") or
     * an extended XMP block that may describe such data. Unreadable structure counts as true.
     */
    fun hasExtraImages(jpeg: ByteArray): Boolean {
        val header = headerSegments(jpeg) ?: return true
        val end = imageEnd(jpeg) ?: return true
        if (end != jpeg.size) return true
        return header.any { s ->
            (s.marker == 0xE2 && startsWith(jpeg, s.start + 4, "MPF\u0000")) ||
                (s.marker == 0xE1 && startsWith(jpeg, s.start + 4, "http://ns.adobe.com/xmp/extension/"))
        }
    }

    /**
     * [original]'s metadata with [reencoded]'s pixels: SOI, [original]'s APPn and COM segments
     * (EXIF, XMP, ICC profile, in their order), then everything of [reencoded] from its first
     * non-APPn segment (tables, frame, scans, EOI). Null if either isn't a readable JPEG.
     * Both must be the same picture size and orientation; the ICC profile kept is
     * [original]'s, so [reencoded] must be encoded in the same color space.
     */
    fun replaceImage(original: ByteArray, reencoded: ByteArray): ByteArray? {
        val meta = headerSegments(original) ?: return null
        val newHeader = headerSegments(reencoded) ?: return null
        val firstImageSegment = newHeader.firstOrNull { !isMetadata(it.marker) }?.start
            ?: newHeader.lastOrNull()?.end ?: 2
        val out = ByteArrayOutputStream(original.size + reencoded.size)
        out.write(original, 0, 2)
        for (s in meta) if (isMetadata(s.marker)) out.write(original, s.start, s.end - s.start)
        out.write(reencoded, firstImageSegment, reencoded.size - firstImageSegment)
        return out.toByteArray()
    }

    private fun isMetadata(marker: Int) = marker in 0xE0..0xEF || marker == 0xFE

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF

    private fun startsWith(b: ByteArray, at: Int, prefix: String): Boolean =
        at + prefix.length <= b.size && prefix.indices.all { b[at + it] == prefix[it].code.toByte() }
}

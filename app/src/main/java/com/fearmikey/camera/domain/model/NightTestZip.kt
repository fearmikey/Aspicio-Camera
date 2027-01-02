package com.fearmikey.camera.domain.model

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.Inflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The file "Save Night test data" writes (debug builds only, see NightTestData): the frames of one
 * Night burst as the merge got them, what the camera said about them, and the photo. Read back by
 * tools/night-harness/replay.py. Plain JVM code (NightTestZipTest).
 *
 * Frames are lossless (I420, each byte minus the average of its left and upper neighbor, Huffman
 * coded) as long as they fit an equal share of [maxFrameBytes]; one that doesn't is a JPEG, which
 * changes its noise a little. info.txt says which.
 */
class NightTestZip(
    file: File,
    private val width: Int,
    private val height: Int,
    /** NV21 frame and quality to JPEG (YuvImage on the phone). */
    private val jpeg: (ByteArray, Int) -> ByteArray,
    private val maxFrameBytes: Long = MAX_FRAME_BYTES,
) : Closeable {
    private val zip = ZipOutputStream(file.outputStream().buffered(1 shl 16)).apply { setLevel(Deflater.NO_COMPRESSION) }
    private var frameBytes = 0L

    /** Adds the frame [i420]; [remaining]: how many frames are still to come, this one included. Returns how it is stored. */
    fun addFrame(index: Int, i420: ByteArray, remaining: Int): String {
        val share = (maxFrameBytes - frameBytes).coerceAtLeast(0L) / remaining.coerceAtLeast(1)
        val lossless = encode(i420, width, height, share.toInt())
        if (lossless != null) return entry("frame_%02d.i420d".format(Locale.US, index), lossless, "lossless")
        val nv21 = toNv21(i420, width, height)
        var picture = ByteArray(0)
        for (quality in JPEG_QUALITIES) {
            picture = jpeg(nv21, quality)
            if (picture.size <= share) return entry("frame_%02d.jpg".format(Locale.US, index), picture, "jpeg $quality")
        }
        // Better a frame less than a file too large to send.
        return if (frameBytes + picture.size <= maxFrameBytes) {
            entry("frame_%02d.jpg".format(Locale.US, index), picture, "jpeg ${JPEG_QUALITIES.last()}")
        } else {
            "left out, no room"
        }
    }

    private fun entry(name: String, bytes: ByteArray, kind: String): String {
        add(name, bytes)
        frameBytes += bytes.size
        return "$name ($kind, ${bytes.size} bytes)"
    }

    fun add(name: String, bytes: ByteArray) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(bytes)
        zip.closeEntry()
    }

    override fun close() = zip.close()

    companion object {
        const val MAX_FRAME_BYTES = 52_000_000L
        private val JPEG_QUALITIES = listOf(95, 88, 75)

        /** Whether [file] in the cache was left by a recording that never finished; [writing]: names of those still at work. */
        fun isLeftover(file: String, writing: Set<String>): Boolean =
            file.startsWith("night_") && (file.endsWith(".zip.tmp") || file.endsWith(".raw.tmp")) && writing.none { file.startsWith("$it.") }

        fun i420Size(width: Int, height: Int): Int = width * height + 2 * ((width / 2) * (height / 2))

        /** Copies the planes of a YUV_420_888 frame into [out], without padding: Y, U, V. */
        fun pack(
            y: ByteBuffer, u: ByteBuffer, v: ByteBuffer,
            yRowStride: Int, uvRowStride: Int, uvPixelStride: Int,
            width: Int, height: Int, out: ByteArray,
        ) {
            val luma = y.duplicate()
            for (row in 0 until height) {
                luma.position(row * yRowStride)
                luma.get(out, row * width, width)
            }
            var at = width * height
            val half = width / 2
            val line = ByteArray(uvRowStride)
            for (plane in listOf(u, v)) {
                val source = plane.duplicate()
                for (row in 0 until height / 2) {
                    source.position(row * uvRowStride)
                    // The last row may end right after its last value.
                    source.get(line, 0, minOf((half - 1) * uvPixelStride + 1, source.remaining()))
                    if (uvPixelStride == 1) {
                        System.arraycopy(line, 0, out, at, half)
                    } else {
                        for (i in 0 until half) out[at + i] = line[i * uvPixelStride]
                    }
                    at += half
                }
            }
        }

        /** Like [pack], but only [crop] (even position and size) of the picture. */
        fun packCrop(
            y: ByteBuffer, u: ByteBuffer, v: ByteBuffer, yRowStride: Int, uvRowStride: Int, uvPixelStride: Int, crop: NightTestSeries.Crop,
        ): ByteArray {
            val out = ByteArray(i420Size(crop.width, crop.height))
            val luma = y.duplicate()
            for (row in 0 until crop.height) {
                luma.position((crop.y + row) * yRowStride + crop.x)
                luma.get(out, row * crop.width, crop.width)
            }
            var at = crop.width * crop.height
            for (plane in listOf(u, v)) for (row in 0 until crop.height / 2) {
                val start = (crop.y / 2 + row) * uvRowStride + crop.x / 2 * uvPixelStride
                for (i in 0 until crop.width / 2) out[at++] = plane.get(start + i * uvPixelStride)
            }
            return out
        }

        /** [i420] compressed without loss, or null when it takes more than [most] bytes. */
        fun encode(i420: ByteArray, width: Int, height: Int, most: Int): ByteArray? {
            val deflater = Deflater(Deflater.BEST_SPEED).apply { setStrategy(Deflater.HUFFMAN_ONLY) }
            try {
                val out = ByteArrayOutputStream(1 shl 20)
                val buffer = ByteArray(1 shl 16)
                val line = ByteArray(width)
                var finishing = false
                // The first call may only apply the strategy and return nothing: ask for the state instead.
                fun drain(): Boolean {
                    while (!deflater.finished() && !(deflater.needsInput() && !finishing)) {
                        val n = deflater.deflate(buffer)
                        if (out.size() + n > most) return false
                        out.write(buffer, 0, n)
                    }
                    return true
                }
                forEachRow(width, height) { start, length, first ->
                    for (i in 0 until length) {
                        line[i] = (i420[start + i] - predict(i420, start, length, first, i)).toByte()
                    }
                    deflater.setInput(line, 0, length)
                    if (!drain()) return null
                }
                deflater.finish()
                finishing = true
                return if (drain()) out.toByteArray() else null
            } finally {
                deflater.end()
            }
        }

        fun decode(bytes: ByteArray, width: Int, height: Int): ByteArray {
            val out = ByteArray(i420Size(width, height))
            val inflater = Inflater()
            try {
                inflater.setInput(bytes)
                var at = 0
                while (at < out.size) {
                    val n = inflater.inflate(out, at, out.size - at)
                    check(n > 0) { "Frame is cut off" }
                    at += n
                }
            } finally {
                inflater.end()
            }
            forEachRow(width, height) { start, length, first ->
                for (i in 0 until length) out[start + i] = (out[start + i] + predict(out, start, length, first, i)).toByte()
            }
            return out
        }

        fun toNv21(i420: ByteArray, width: Int, height: Int): ByteArray {
            val out = ByteArray(i420.size)
            val luma = width * height
            val chroma = (width / 2) * (height / 2)
            System.arraycopy(i420, 0, out, 0, luma)
            for (i in 0 until chroma) {
                out[luma + 2 * i] = i420[luma + chroma + i]
                out[luma + 2 * i + 1] = i420[luma + i]
            }
            return out
        }

        /** Rows of the three planes: start, length, whether it is its plane's first. */
        private inline fun forEachRow(width: Int, height: Int, row: (Int, Int, Boolean) -> Unit) {
            var start = 0
            for (plane in 0..2) {
                val length = if (plane == 0) width else width / 2
                for (r in 0 until if (plane == 0) height else height / 2) {
                    row(start, length, r == 0)
                    start += length
                }
            }
        }

        private fun predict(data: ByteArray, start: Int, length: Int, first: Boolean, i: Int): Int {
            val left = if (i > 0) data[start + i - 1].toInt() and 0xFF else 0
            val up = if (first) 0 else data[start + i - length].toInt() and 0xFF
            return (left + up) shr 1
        }
    }
}

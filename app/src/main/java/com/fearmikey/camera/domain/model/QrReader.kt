package com.fearmikey.camera.domain.model

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.NotFoundException
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.ResultPoint
import com.google.zxing.common.BitMatrix
import com.google.zxing.common.DetectorResult
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.common.PerspectiveTransform
import com.google.zxing.multi.qrcode.QRCodeMultiReader
import com.google.zxing.multi.qrcode.detector.MultiDetector
import com.google.zxing.qrcode.decoder.Decoder

/**
 * QR codes read with ZXing. It reads printed codes that OpenCV finds nothing in (a drink bottle's, on the owner's
 * phone) and light codes on dark; OpenCV in turn reads pale ones better, so CodeDecoder asks both. Not used for
 * product barcodes: there ZXing missed more than OpenCV and now and then gave a wrong number.
 * ZXing takes every code for flat. On a cup its rows sag, half a module is enough to misread them, so a code that is
 * found but not readable is read again along curved rows and columns.
 * Works on plain pixels, unit-tested. Any thread.
 */
object QrReader {
    private val hints = mapOf(DecodeHintType.TRY_HARDER to true)

    /**
     * ZXing reports the centers of the three corner squares. The code reaches further out: 1.4 times for the
     * smallest codes, 1.15 for large ones.
     */
    private const val REACH = 1.3f

    /** How far the middle of the code's columns moves across and that of its rows moves down, in modules. */
    private val BENDS = listOf(0.4f, -0.4f, 0.8f, -0.8f).let { sizes -> sizes.map { 0f to it } + sizes.map { it to 0f } }

    /** A code's timing rows alternate dark and light; a reading with more wrong ones than one in this many is noise. */
    private const val TIMING_ERRORS = 6

    /** The codes in a [width] x [height] picture ([pixels]: ARGB, row by row), dark on light or light on dark. */
    fun read(pixels: IntArray, width: Int, height: Int): List<ScannedCode> {
        val picture = RGBLuminanceSource(width, height, pixels)
        return find(picture, width, height).ifEmpty { find(picture.invert(), width, height) }
    }

    private fun find(picture: LuminanceSource, width: Int, height: Int): List<ScannedCode> {
        val bitmap = BinaryBitmap(HybridBinarizer(picture))
        // Not found: no corner squares either. An empty result: there are some, but nothing could be read.
        val results = try {
            QRCodeMultiReader().decodeMultiple(bitmap, hints).map { it.text to it.resultPoints }
        } catch (e: NotFoundException) {
            return emptyList()
        }.ifEmpty { readBent(bitmap.blackMatrix) }
        return results.filter { (text, _) -> text.isNotBlank() }.distinctBy { (text, _) -> text }
            .map { (text, points) -> ScannedCode(text, CodeFormat.QR_CODE, corners(points, width, height)) }
    }

    private fun readBent(picture: BitMatrix): List<Pair<String, Array<ResultPoint>>> {
        val codes = try {
            MultiDetector(picture).detectMulti(hints)
        } catch (e: ReaderException) {
            return emptyList()
        }
        return codes.mapNotNull { code -> bentText(picture, code)?.let { it to code.points } }
    }

    private fun bentText(picture: BitMatrix, code: DetectorResult): String? {
        // The fourth point is the small square near the bottom right. Without it that corner is only a guess.
        if (code.points.size < 4) return null
        val (bottomLeft, topLeft, topRight, alignment) = code.points
        val size = code.bits.width
        val far = size - 3.5f
        val toPicture = PerspectiveTransform.quadrilateralToQuadrilateral(
            3.5f, 3.5f, far, 3.5f, far - 3, far - 3, 3.5f, far,
            topLeft.x, topLeft.y, topRight.x, topRight.y, alignment.x, alignment.y, bottomLeft.x, bottomLeft.y,
        )
        for ((across, down) in BENDS) {
            val bits = sample(picture, toPicture, size, across, down)
            if (!hasTiming(bits)) continue
            try {
                return Decoder().decode(bits, hints).text
            } catch (e: ReaderException) {
                // Next bend.
            }
        }
        return null
    }

    /** The code's modules, along rows and columns that bend most in the middle and not at the corner squares. */
    private fun sample(picture: BitMatrix, toPicture: PerspectiveTransform, size: Int, across: Float, down: Float): BitMatrix {
        val bits = BitMatrix(size)
        val middle = size / 2f
        val point = FloatArray(2)
        for (row in 0 until size) for (column in 0 until size) {
            val x = column + 0.5f
            val y = row + 0.5f
            val u = (x - middle) / (middle - 3.5f)
            val v = (y - middle) / (middle - 3.5f)
            point[0] = x + across * (1 - v * v)
            point[1] = y + down * (1 - u * u)
            toPicture.transformPoints(point)
            val px = point[0].toInt()
            val py = point[1].toInt()
            if (px in 0 until picture.width && py in 0 until picture.height && picture[px, py]) bits.set(column, row)
        }
        return bits
    }

    /** Whether the row and the column between the corner squares alternate, as in every QR code. */
    private fun hasTiming(bits: BitMatrix): Boolean {
        val between = 8..bits.width - 9
        val wrong = between.sumOf { i ->
            val dark = i % 2 == 0
            (if (bits[i, 6] != dark) 1 else 0) + (if (bits[6, i] != dark) 1 else 0)
        }
        return wrong * TIMING_ERRORS <= between.count() * 2
    }

    /** Around the code from the top left, normalized; empty without a position. */
    private fun corners(resultPoints: Array<ResultPoint>?, width: Int, height: Int): List<Float> {
        val points = resultPoints?.filterNotNull().orEmpty()
        if (points.size < 3) return emptyList()
        val (bottomLeft, topLeft, topRight) = points
        val x = (bottomLeft.x + topRight.x) / 2
        val y = (bottomLeft.y + topRight.y) / 2
        fun out(px: Float, py: Float) = listOf(
            ((x + (px - x) * REACH) / width).coerceIn(0f, 1f), ((y + (py - y) * REACH) / height).coerceIn(0f, 1f),
        )
        return out(topLeft.x, topLeft.y) + out(topRight.x, topRight.y) +
            out(2 * x - topLeft.x, 2 * y - topLeft.y) + out(bottomLeft.x, bottomLeft.y)
    }
}

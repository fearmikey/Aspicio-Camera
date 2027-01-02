package com.fearmikey.camera.domain.model

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QrReaderTest {
    private val width = 720
    private val height = 640
    private val dark = 0xFF202020.toInt()
    private val light = 0xFFE0E0E0.toInt()

    private fun picture(ground: Int) = IntArray(width * height) { ground }

    /** Draws a code of [text], [size] pixels wide with its margin, at [left], [top]. */
    private fun IntArray.draw(text: String, left: Int, top: Int, size: Int, ink: Int = dark, paper: Int = light) = apply {
        val code = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.CHARACTER_SET to "UTF-8"))
        for (y in 0 until size) for (x in 0 until size) this[(top + y) * width + left + x] = if (code[x, y]) ink else paper
    }

    @Test
    fun readsACode_andSaysWhereItIs() {
        val code = QrReader.read(picture(0xFF808080.toInt()).draw("https://example.com/a?b=1", 300, 200, 240), width, height).single()
        assertEquals("https://example.com/a?b=1", code.text)
        assertEquals(CodeFormat.QR_CODE, code.format)
        val x = code.corners.filterIndexed { i, _ -> i % 2 == 0 }.map { it * width }
        val y = code.corners.filterIndexed { i, _ -> i % 2 == 1 }.map { it * height }
        assertEquals(420f, x.average().toFloat(), 4f)
        assertEquals(320f, y.average().toFloat(), 4f)
        // Top left, top right, bottom right, bottom left; inside the white margin.
        assertTrue(x[0] < x[1] && x[3] < x[2] && y[0] < y[3] && y[1] < y[2])
        assertTrue(x.min() > 300 && x.max() < 540 && x.max() - x.min() > 150)
    }

    @Test
    fun readsLightOnDark() {
        val code = QrReader.read(picture(dark).draw("light", 100, 100, 260, ink = light, paper = dark), width, height)
        assertEquals(listOf("light"), code.map { it.text })
    }

    @Test
    fun readsSeveral_andKeepsOtherAlphabets() {
        val codes = QrReader.read(picture(light).draw("one", 20, 40, 260).draw("Gr\u00fc\u00dfe \u4f60\u597d", 400, 320, 260), width, height)
        assertEquals(setOf("one", "Gr\u00fc\u00dfe \u4f60\u597d"), codes.map { it.text }.toSet())
    }

    /** Printed on a cup and seen from above: rows sag by [sag] of the code's size, or columns with [onItsSide]. */
    private fun bent(text: String, sag: Float, onItsSide: Boolean = false): IntArray {
        val size = 300
        val flat = IntArray(size * size)
        val code = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
        for (y in 0 until size) for (x in 0 until size) flat[y * size + x] = if (code[x, y]) dark else light
        return picture(0xFF808080.toInt()).also { out ->
            for (y in 0 until size) for (x in 0 until size) {
                val u = ((if (onItsSide) y else x) - size / 2f) / (size / 2f)
                val shift = (sag * size * (1 - u * u)).toInt()
                val fromX = if (onItsSide) x - shift else x
                val fromY = if (onItsSide) y else y - shift
                if (fromX in 0 until size && fromY in 0 until size) out[(150 + y) * width + 200 + x] = flat[fromY * size + fromX]
            }
        }
    }

    @Test
    fun readsACodeOnACup() {
        val text = "https://example.com/on-a-cup"
        for (sag in listOf(0.04f, -0.04f)) for (onItsSide in listOf(false, true)) {
            val code = QrReader.read(bent(text, sag, onItsSide), width, height).singleOrNull()
            assertEquals("sag $sag, on its side: $onItsSide", text, code?.text)
            assertEquals(8, code?.corners?.size)
        }
    }

    @Test
    fun findsNothingWhereThereIsNothing() {
        assertEquals(emptyList<ScannedCode>(), QrReader.read(picture(light), width, height))
        val stripes = IntArray(width * height) { if (it % width / 9 % 2 == 0) dark else light }
        assertEquals(emptyList<ScannedCode>(), QrReader.read(stripes, width, height))
    }
}

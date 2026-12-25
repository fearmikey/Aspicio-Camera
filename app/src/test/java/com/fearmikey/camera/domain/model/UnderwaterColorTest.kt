package com.fearmikey.camera.domain.model

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class UnderwaterColorTest {

    /** The made-up sensor of AstroTest: camera RGB = A * XYZ, slightly different at the two illuminants. */
    private val camA = doubleArrayOf(0.9, 0.3, -0.1, -0.2, 1.1, 0.15, 0.05, -0.1, 0.8)
    private val camD65 = doubleArrayOf(0.85, 0.32, -0.08, -0.25, 1.15, 0.12, 0.03, -0.12, 0.85)

    private fun forwardFor(cm: DoubleArray): DoubleArray {
        val base = KelvinWhiteBalance.inv(cm)!!
        val d50 = doubleArrayOf(0.96422, 1.0, 0.82521)
        val k = KelvinWhiteBalance.mulVec(KelvinWhiteBalance.inv(base)!!, d50)
        return KelvinWhiteBalance.mul(base, KelvinWhiteBalance.diag(k))
    }

    private fun argb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    private fun r(p: Int) = p shr 16 and 0xFF
    private fun g(p: Int) = p shr 8 and 0xFF
    private fun b(p: Int) = p and 0xFF

    @Test
    fun correctionAfterSavingWinsOverEditableBlur() {
        // Only then: with Underwater off or done by the camera, the depth is saved as set.
        assertFalse(UnderwaterColor.savesPortraitDepth(editableBlur = true, underwater = true, inCamera = false))
        assertTrue(UnderwaterColor.savesPortraitDepth(editableBlur = true, underwater = true, inCamera = true))
        assertTrue(UnderwaterColor.savesPortraitDepth(editableBlur = true, underwater = false, inCamera = false))
        assertTrue(UnderwaterColor.savesPortraitDepth(editableBlur = true, underwater = false, inCamera = true))
        for (underwater in listOf(true, false)) for (inCamera in listOf(true, false)) {
            assertFalse(UnderwaterColor.savesPortraitDepth(editableBlur = false, underwater, inCamera))
            // Never both: a photo with depth is one the correction would skip.
            assertFalse(
                UnderwaterColor.savesPortraitDepth(true, underwater, inCamera) &&
                    UnderwaterColor.correctsSavedPhoto(underwater, inCamera)
            )
        }
    }

    @Test
    fun waterWhiteIsBlueGreen() {
        val xyz = UnderwaterColor.waterWhiteXyz()
        val x = xyz[0] / xyz.sum()
        val y = xyz[1] / xyz.sum()
        // D65 is (0.3127, 0.3290); water moves the white toward cyan (lower x).
        assertTrue("x=$x", x < 0.29)
        assertEquals(1.0, xyz[1], 1e-12)
        assertTrue(y > 0.30)
    }

    @Test
    fun cameraWhiteBalanceTurnsWaterLightNeutral() {
        for (fm in listOf(true, false)) {
            val cal1 = KelvinWhiteBalance.Calibration(2856.0, camA, if (fm) forwardFor(camA) else null, null)
            val cal2 = KelvinWhiteBalance.Calibration(6504.0, camD65, if (fm) forwardFor(camD65) else null, null)
            val wb = UnderwaterColor.cameraWhiteBalance(cal1, cal2)
            assertNotNull(wb)
            wb!!
            assertTrue(wb.gains.all { it >= 1.0 && it <= UnderwaterColor.MAX_GAIN })
            // What the sensor sees from a white surface under the water-filtered light.
            val w1 = KelvinWhiteBalance.weight1(UnderwaterColor.WATER_KELVIN, cal1.kelvin, cal2.kelvin)
            val cm = DoubleArray(9) { w1 * cal1.colorMatrix[it] + (1 - w1) * cal2.colorMatrix[it] }
            val neutral = KelvinWhiteBalance.mulVec(cm, UnderwaterColor.waterWhiteXyz())
            val balanced = DoubleArray(3) { neutral[it] * wb.gains[it] }
            assertEquals(balanced[0], balanced[1], 1e-9)
            assertEquals(balanced[2], balanced[1], 1e-9)
            val rgb = KelvinWhiteBalance.mulVec(wb.transform, balanced)
            // Neutral (equal channels) up to the brightness the min-gain lift adds.
            assertEquals(rgb[0], rgb[1], 2e-3 * rgb[1])
            assertEquals(rgb[2], rgb[1], 2e-3 * rgb[1])
        }
    }

    @Test
    fun cameraPathBoostsRedMoreThanDaylightDoes() {
        val cal1 = KelvinWhiteBalance.Calibration(2856.0, camA, forwardFor(camA), null)
        val cal2 = KelvinWhiteBalance.Calibration(6504.0, camD65, forwardFor(camD65), null)
        val water = UnderwaterColor.cameraWhiteBalance(cal1, cal2)!!
        val day = KelvinWhiteBalance.solve(6500.0, cal1, cal2)!!
        // This made-up sensor's channels overlap a lot (XYZ-like), so the shift is milder than
        // the water's own 0.45 red: about 1.4x more red relative to blue than for daylight.
        assertTrue(water.gains[0] / water.gains[2] > 1.25 * day.gains[0] / day.gains[2])
    }

    @Test
    fun softwarePathPullsABlueGreenPictureTowardGray() {
        // A gray card seen underwater: red weak, blue strong.
        val px = IntArray(1000) { argb(60, 150, 170) }
        val adj = UnderwaterColor.measure(px)
        assertEquals(1.0, adj.redFromGreen, 0.0)
        UnderwaterColor.restore(px, adj)
        val p = px[0]
        val spread = maxOf(r(p), g(p), b(p)) - minOf(r(p), g(p), b(p))
        assertTrue("restored ${r(p)},${g(p)},${b(p)}", spread <= 6)
        assertEquals(0xFF, p ushr 24)
    }

    @Test
    fun softwarePathLeavesANeutralPictureAlone() {
        val px = IntArray(100) { i -> argb(40 + i, 40 + i, 40 + i) }
        val before = px.copyOf()
        val adj = UnderwaterColor.measure(px)
        assertEquals(0.0, adj.redFromGreen, 0.0)
        adj.gains.forEach { assertEquals(1.0, it, 1e-9) }
        UnderwaterColor.restore(px, adj)
        for (i in px.indices) {
            assertTrue(abs(r(px[i]) - r(before[i])) <= 1 && abs(b(px[i]) - b(before[i])) <= 1)
        }
    }

    @Test
    fun softwareGainsAreBounded() {
        val px = IntArray(100) { argb(0, 200, 255) } // no red at all
        val adj = UnderwaterColor.measure(px)
        adj.gains.forEach { assertTrue(it in UnderwaterColor.MIN_SOFT_GAIN..UnderwaterColor.MAX_SOFT_GAIN) }
    }

    @Test
    fun restoreKeepsAlpha() {
        val px = intArrayOf((0x80 shl 24) or (50 shl 16) or (120 shl 8) or 160)
        UnderwaterColor.restore(px, UnderwaterColor.Adjustment(1.0, doubleArrayOf(2.0, 1.0, 0.8)))
        assertEquals(0x80, px[0] ushr 24)
        assertTrue(r(px[0]) > 50)
    }

    @Test
    fun previewMatrixLiftsRedAndKeepsAlpha() {
        val m = UnderwaterColor.previewMatrix()
        assertEquals(20, m.size)
        assertTrue(m[0] + m[1] > 1.2f) // red row: gain on red plus green's share
        assertEquals(1f, m[6], 1e-6f) // green unchanged
        assertTrue(m[12] < 1f) // blue toned down
        assertArrayEquals(floatArrayOf(0f, 0f, 0f, 1f, 0f), m.copyOfRange(15, 20), 0f)
    }
}

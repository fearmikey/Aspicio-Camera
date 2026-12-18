package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewfinderMappingTest {

    private fun assertRect(expected: NormRect, actual: NormRect, eps: Float = 1e-4f) {
        assertEquals("left", expected.left, actual.left, eps)
        assertEquals("top", expected.top, actual.top, eps)
        assertEquals("right", expected.right, actual.right, eps)
        assertEquals("bottom", expected.bottom, actual.bottom, eps)
    }

    @Test
    fun sensorToCropUsesTheCropRegion() {
        // Digital zoom through SCALER_CROP_REGION: the middle quarter of a 4000x3000 array.
        val r = ViewfinderMapping.sensorToCrop(1500, 1125, 2500, 1875, 1000, 750, 3000, 2250)
        assertRect(NormRect(0.25f, 0.25f, 0.75f, 0.75f), r)
    }

    @Test
    fun streamAreaCropsToTheStreamAspect() {
        // 16:9 preview from a 4:3 array: full width, the middle 75% of the height.
        assertRect(NormRect(0f, 0.125f, 1f, 0.875f), ViewfinderMapping.streamArea(4000, 3000, 1920, 1080))
        // 4:3 stream from a 4:3 array: everything.
        assertRect(NormRect(0f, 0f, 1f, 1f), ViewfinderMapping.streamArea(4000, 3000, 1440, 1080))
        // 1:1 stream: the middle 75% of the width.
        assertRect(NormRect(0.125f, 0f, 0.875f, 1f), ViewfinderMapping.streamArea(4000, 3000, 1080, 1080))
    }

    @Test
    fun rotationsMoveATopLeftBoxClockwise() {
        val tl = NormRect(0f, 0f, 0.2f, 0.1f)
        assertRect(NormRect(0.9f, 0f, 1f, 0.2f), ViewfinderMapping.rotate(tl, 90))
        assertRect(NormRect(0.8f, 0.9f, 1f, 1f), ViewfinderMapping.rotate(tl, 180))
        assertRect(NormRect(0f, 0.8f, 0.1f, 1f), ViewfinderMapping.rotate(tl, 270))
        assertRect(tl, ViewfinderMapping.rotate(tl, 0))
        assertRect(tl, ViewfinderMapping.rotate(ViewfinderMapping.rotate(tl, 90), 270))
    }

    private fun geometry(orientation: Int, front: Boolean, previewW: Int = 1440, previewH: Int = 1080) =
        ViewfinderMapping.Geometry(4000, 3000, previewW, previewH, orientation, front)

    /** A face in the sensor's top-left corner, for each sensor orientation and facing. */
    @Test
    fun sensorCornerLandsWhereThePreviewShowsIt() {
        val face = NormRect(0f, 0f, 0.25f, 0.2f) // crop-normalized, sensor orientation
        // Back camera, sensor turned 90: the sensor's top-left is the view's top-right.
        assertRect(NormRect(0.8f, 0f, 1f, 0.25f), ViewfinderMapping.cropToView(face, geometry(90, false), 300f, 400f))
        // 270 (some back cameras): bottom-left.
        assertRect(NormRect(0f, 0.75f, 0.2f, 1f), ViewfinderMapping.cropToView(face, geometry(270, false), 300f, 400f))
        // Front camera at 270 (the usual one), mirrored: bottom-right.
        assertRect(NormRect(0.8f, 0.75f, 1f, 1f), ViewfinderMapping.cropToView(face, geometry(270, true), 300f, 400f))
        // Front at 90, mirrored: top-left.
        assertRect(NormRect(0f, 0f, 0.2f, 0.25f), ViewfinderMapping.cropToView(face, geometry(90, true), 300f, 400f))
        // 0 and 180 (landscape-mounted sensors): in a 4:3 landscape view.
        assertRect(NormRect(0f, 0f, 0.25f, 0.2f), ViewfinderMapping.cropToView(face, geometry(0, false), 400f, 300f))
        assertRect(NormRect(0.75f, 0.8f, 1f, 1f), ViewfinderMapping.cropToView(face, geometry(180, false), 400f, 300f))
    }

    @Test
    fun sixteenByNinePreviewCutsTheSensorSides() {
        // 16:9 preview in a 9:16 view: the sensor's top and bottom 12.5% are not in the stream
        // (they become the view's right and left edges after the 90 degree turn).
        val g = geometry(90, false, 1920, 1080)
        val center = NormRect(0.45f, 0.45f, 0.55f, 0.55f)
        // The sensor's short side is cut to 75%, so a box grows by 1/0.75 across the view.
        assertRect(NormRect(0.5f - 0.05f / 0.75f, 0.45f, 0.5f + 0.05f / 0.75f, 0.55f), ViewfinderMapping.cropToView(center, g, 900f, 1600f))
        val sensorTopBand = NormRect(0.5f, 0.125f, 0.6f, 0.25f)
        // y 0.125..0.25 in the crop -> 0..1/6 in the stream -> after 90 cw: x from 1-1/6 to 1.
        val v = ViewfinderMapping.cropToView(sensorTopBand, g, 900f, 1600f)
        assertEquals(1f - 1f / 6f, v.left, 1e-4f)
        assertEquals(1f, v.right, 1e-4f)
        assertEquals(0.5f, v.top, 1e-4f)
        assertEquals(0.6f, v.bottom, 1e-4f)
    }

    @Test
    fun fillCenterCropsTheOverflow() {
        // A 3:4 upright stream in a 9:16 view: scaled to the height, the sides overflow.
        val r = ViewfinderMapping.streamToView(NormRect(0f, 0f, 1f, 1f), 3, 4, 900f, 1600f)
        val shown = (3f / 4f) / (9f / 16f) // 1.333 view widths
        assertEquals(0.5f - shown / 2, r.left, 1e-4f)
        assertEquals(0.5f + shown / 2, r.right, 1e-4f)
        assertEquals(0f, r.top, 1e-4f)
        assertEquals(1f, r.bottom, 1e-4f)
    }

    @Test
    fun extendedZoomScalesAroundTheCenter() {
        val r = ViewfinderMapping.streamToView(NormRect(0.4f, 0.4f, 0.6f, 0.6f), 3, 4, 300f, 400f, extendedZoom = 2f)
        assertRect(NormRect(0.3f, 0.3f, 0.7f, 0.7f), r)
    }

    @Test
    fun analysisFrameMapsThroughTheSharedCropRegion() {
        // 4:3 analysis (1280x960 -> upright 960x1280) with a 16:9 preview, back camera at 90.
        val g = geometry(90, false, 1920, 1080)
        // The analysis frame's center stays the view's center.
        val c = ViewfinderMapping.analysisToView(NormRect(0.4f, 0.4f, 0.6f, 0.6f), 960, 1280, g, 900f, 1600f)
        assertEquals(0.5f, (c.left + c.right) / 2, 1e-4f)
        assertEquals(0.5f, (c.top + c.bottom) / 2, 1e-4f)
        // It is wider than the preview: its width maps to 1/0.75 view widths, its height to 1.
        val all = ViewfinderMapping.analysisToView(NormRect(0f, 0f, 1f, 1f), 960, 1280, g, 900f, 1600f)
        assertEquals(1f / 0.75f, all.right - all.left, 1e-4f)
        assertEquals(1f, all.bottom - all.top, 1e-4f)
        // Same aspect ratio everywhere: identity.
        val same = ViewfinderMapping.analysisToView(NormRect(0.1f, 0.2f, 0.3f, 0.5f), 960, 1280, geometry(90, false), 300f, 400f)
        assertRect(NormRect(0.1f, 0.2f, 0.3f, 0.5f), same)
    }

    @Test
    fun analysisFrameOnTheFrontCameraIsMirrored() {
        val g = geometry(270, true)
        val r = ViewfinderMapping.analysisToView(NormRect(0.1f, 0.2f, 0.3f, 0.5f), 960, 1280, g, 300f, 400f)
        assertRect(NormRect(0.7f, 0.2f, 0.9f, 0.5f), r)
        // Matches the fallback (old HUD behavior) when the aspect ratios agree.
        assertRect(r, ViewfinderMapping.analysisToViewApprox(NormRect(0.1f, 0.2f, 0.3f, 0.5f), 960, 1280, true, 300f, 400f))
    }

    @Test
    fun allOrientationsRoundTripTheSensorCenterAndKeepBoxesOrdered() {
        for (o in listOf(0, 90, 180, 270)) for (front in listOf(false, true)) for (p in listOf(1440 to 1080, 1920 to 1080)) {
            val g = geometry(o, front, p.first, p.second)
            val v = ViewfinderMapping.cropToView(NormRect(0.3f, 0.35f, 0.6f, 0.65f), g, 300f, 400f)
            assertTrue("ordered $o $front $p", v.left < v.right && v.top < v.bottom)
            val c = ViewfinderMapping.cropToView(NormRect(0.5f, 0.5f, 0.5f, 0.5f), g, 300f, 400f)
            assertEquals(0.5f, c.left, 1e-4f)
            assertEquals(0.5f, c.top, 1e-4f)
        }
    }
}

class FaceBoxShapeTest {
    private fun close(e: Float, a: Float) = org.junit.Assert.assertEquals(e, a, 1e-4f)

    @Test
    fun uprightFaceGrowsToTheWholeFaceAndMovesUp() {
        // Eyes-to-mouth rect 0.4..0.6 x 0.4..0.5 in a 1000 x 2000 view (200 x 200 px).
        val d = FaceBoxShape.drawnFace(NormRect(0.4f, 0.4f, 0.6f, 0.5f), 1000f, 2000f, 0)
        close(0.5f - 0.145f, d.left); close(0.5f + 0.145f, d.right) // 1.45 x 200 px wide
        val h = 1.6f * 200f
        val cy = 900f - 0.1f * h
        close((cy - h / 2) / 2000f, d.top); close((cy + h / 2) / 2000f, d.bottom)
        // It reaches above the rect (forehead) and a little below it (chin).
        assertTrue(d.top < 0.4f - 0.04f && d.bottom > 0.5f)
    }

    @Test
    fun sidewaysPhoneGrowsAlongTheHeadsAxis() {
        // Same face with the phone turned: head toward the view's right (90).
        val r = NormRect(0.45f, 0.45f, 0.55f, 0.55f)
        val right = FaceBoxShape.drawnFace(r, 1000f, 1000f, 90)
        close(1.6f * 100f / 1000f, right.right - right.left) // face height along x
        close(1.45f * 100f / 1000f, right.bottom - right.top)
        assertTrue("shifted right", (right.left + right.right) / 2 > 0.5f)
        val left = FaceBoxShape.drawnFace(r, 1000f, 1000f, 270)
        assertTrue("shifted left", (left.left + left.right) / 2 < 0.5f)
        val down = FaceBoxShape.drawnFace(r, 1000f, 1000f, 180)
        assertTrue("upside down: shifted down", (down.top + down.bottom) / 2 > 0.5f)
    }
}

package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The palm timer's faces from the camera's face detection must reach PalmTriggerPolicy as the
 * same head boxes, in the same world-upright coordinates, as FaceLocator's: every case builds a
 * face from its eyes (what FaceLocator sees), produces the camera's face rectangle for it in
 * sensor coordinates (inverse of the analysis stream's crop and rotation), and checks the boxes
 * and the policy's decisions agree.
 */
class CameraFaceBoxesTest {

    private fun assertRect(msg: String, e: NormRect, a: NormRect, eps: Float = 1e-4f) {
        assertEquals("$msg left", e.left, a.left, eps)
        assertEquals("$msg top", e.top, a.top, eps)
        assertEquals("$msg right", e.right, a.right, eps)
        assertEquals("$msg bottom", e.bottom, a.bottom, eps)
    }

    /** A face as the camera reports it (upright face rectangle) for eyes at mid, [eye] px apart. */
    private fun faceRectFromEyes(midX: Float, midY: Float, eye: Float, w: Int, h: Int): NormRect {
        val fw = CameraFaceBoxes.FACE_WIDTH_PER_EYE * eye
        val fh = fw * 0.85f // eyes to mouth: a bit less tall than wide
        val top = midY - CameraFaceBoxes.EYE_LINE * fh
        return NormRect((midX - fw / 2) / w, top / h, (midX + fw / 2) / w, (top + fh) / h)
    }

    /** Upright analysis-frame rect -> crop-region normalized, sensor orientation (the camera's view). */
    private fun uprightToCrop(r: NormRect, cropW: Int, cropH: Int, bufW: Int, bufH: Int, rotation: Int): NormRect {
        val inBuffer = ViewfinderMapping.rotate(r, 360 - rotation)
        return ViewfinderMapping.streamToCrop(inBuffer, ViewfinderMapping.streamArea(cropW, cropH, bufW, bufH))
    }

    private data class Setup(val name: String, val cropW: Int, val cropH: Int, val bufW: Int, val bufH: Int, val rotation: Int)

    /**
     * Rotation = image rotation + device rotation: back cameras (sensor 90; 270 on some phones)
     * and front cameras (270; 90 on some) with the phone upright, sideways and upside down; 4:3
     * and 16:9 analysis streams (1280 x 960 for the palm timer, 1280 x 720 with QR scanning) from
     * a 4:3 sensor and a 16:9 crop.
     */
    private val setups = buildList {
        val streams = listOf(1280 to 960, 1280 to 720)
        val crops = listOf(4000 to 3000, 4000 to 2250)
        for (rotation in listOf(0, 90, 180, 270)) for ((bw, bh) in streams) for ((cw, ch) in crops) {
            add(Setup("rot $rotation buf ${bw}x$bh crop ${cw}x$ch", cw, ch, bw, bh, rotation))
        }
    }

    @Test
    fun cameraFacesBecomeFaceLocatorHeadBoxesInEveryOrientation() {
        for (s in setups) {
            val turned = s.rotation % 180 != 0
            val w = if (turned) s.bufH else s.bufW
            val h = if (turned) s.bufW else s.bufH
            // A person left of center, eyes 60 px apart, in the upright analysis frame.
            val midX = 0.35f * w
            val midY = 0.4f * h
            val eye = 60f
            val expected = CameraFaceBoxes.headBoxFromEyes(midX, midY, eye, w, h)
            val cameraFace = uprightToCrop(faceRectFromEyes(midX, midY, eye, w, h), s.cropW, s.cropH, s.bufW, s.bufH, s.rotation)
            val boxes = CameraFaceBoxes.toUprightHeadBoxes(listOf(cameraFace), s.cropW, s.cropH, s.bufW, s.bufH, s.rotation)
            assertEquals(s.name, 1, boxes.size)
            assertRect(s.name, expected, boxes[0])
        }
    }

    @Test
    fun drawnFaceAndPolicyFaceAgreeOnTheFaceWidth() {
        // The overlays draw FaceBoxShape.DRAW_WIDTH x the camera's rectangle; the policy gets
        // FaceLocator's head box (2.4 eye distances) from the same rectangle: the same width.
        val rect = NormRect(0.40f, 0.40f, 0.52f, 0.48f)
        val policy = CameraFaceBoxes.headBoxFromFaceRect(rect, 1000, 1000)
        val drawn = FaceBoxShape.drawnFace(rect, 1000f, 1000f, 0)
        assertEquals(drawn.width, policy.width, 1e-4f)
        assertEquals("same center x", rect.centerX, policy.centerX, 1e-4f)
        // FaceLocator's box spans brow to below the chin: it starts above the rectangle.
        assertTrue(policy.top < rect.top && policy.bottom > rect.bottom)
    }

    @Test
    fun backCameraSensorCornerTurnsUpright() {
        // Sensor at 90 (most back cameras), phone upright: the sensor's top-left is the upright
        // frame's top-right. Face rect 0..0.22 x 0..0.2 of a 4:3 crop, 4:3 stream.
        val face = NormRect(0f, 0f, 0.2f, 0.22f)
        val box = CameraFaceBoxes.toUprightHeadBoxes(listOf(NormRect(0.05f, 0.05f, 0.2f, 0.22f)), 4000, 3000, 1280, 960, 90)[0]
        assertTrue("right half: $box", box.centerX > 0.5f)
        assertTrue("top half: $box", box.centerY < 0.5f)
        // Front camera at 270: the analysis frame is not mirrored, so it's the bottom-left.
        val front = CameraFaceBoxes.toUprightHeadBoxes(listOf(NormRect(0.05f, 0.05f, 0.2f, 0.22f)), 4000, 3000, 1280, 960, 270)[0]
        assertTrue("left half: $front", front.centerX < 0.5f)
        assertTrue("bottom half: $front", front.centerY > 0.5f)
        assertTrue(face.width > 0)
    }

    @Test
    fun largestFirstSmallAndOffStreamFacesDropped() {
        // 16:9 stream from a 4:3 crop: the crop's top and bottom 12.5% are not in the frame.
        val big = NormRect(0.40f, 0.40f, 0.55f, 0.60f)
        val small = NormRect(0.10f, 0.40f, 0.15f, 0.47f) // a third of the big one: background person
        val medium = NormRect(0.70f, 0.40f, 0.80f, 0.53f) // two thirds: kept
        val offStream = NormRect(0.40f, 0.0f, 0.60f, 0.10f) // only in the sensor's cut-off band
        val boxes = CameraFaceBoxes.toUprightHeadBoxes(listOf(medium, small, offStream, big), 4000, 3000, 1280, 720, 0)
        assertEquals(2, boxes.size)
        assertTrue("largest first", boxes[0].width > boxes[1].width)
        assertTrue(boxes[0].centerX < 0.6f && boxes[1].centerX > 0.6f)
    }

    @Test
    fun policyDecidesTheSameWithEitherSource() {
        for (s in listOf(setups.first(), setups.first { it.rotation == 90 && it.bufH == 720 }, setups.last())) {
            val turned = s.rotation % 180 != 0
            val w = if (turned) s.bufH else s.bufW
            val h = if (turned) s.bufW else s.bufH
            val eye = 0.05f * w
            val locator = CameraFaceBoxes.headBoxFromEyes(0.4f * w, 0.35f * h, eye, w, h)
            val camera = CameraFaceBoxes.toUprightHeadBoxes(
                listOf(uprightToCrop(faceRectFromEyes(0.4f * w, 0.35f * h, eye, w, h), s.cropW, s.cropH, s.bufW, s.bufH, s.rotation)),
                s.cropW, s.cropH, s.bufW, s.bufH, s.rotation,
            )
            // A palm beside the face, held for a second at 15 analyzed frames a second.
            val palm = PalmCandidate(
                score = 0.8f,
                palm = NormRect(0.6f, 0.3f, 0.7f, 0.38f), hand = NormRect(0.58f, 0.2f, 0.72f, 0.4f),
                centerX = 0.65f, centerY = 0.34f, palmPx = 0.1f * w, upright = 0.95f, open = true,
            )
            val a = PalmTriggerPolicy()
            val b = PalmTriggerPolicy()
            for (i in 0 until 15) {
                val t = i * 67L
                val da = a.update(t, listOf(palm), listOf(locator), w, h)
                val db = b.update(t, listOf(palm), camera, w, h)
                assertEquals("${s.name} frame $i", da, db)
            }
            val ra = PalmRegions.regions(locator, w, h)
            val rb = PalmRegions.regions(camera[0], w, h)
            assertEquals(ra.size, rb.size)
            ra.zip(rb).forEach { (x, y) -> assertRect("${s.name} region", x, y) }
        }
    }

    @Test
    fun historyMatchesTheNearestResultAndRejectsStaleOnes() {
        val ms = 1_000_000L
        val h = CameraFaceHistory()
        val face = listOf(NormRect(0.4f, 0.4f, 0.5f, 0.5f))
        assertNull("nothing yet", h.facesFor(0))
        for (i in 0 until 10) h.add(CameraFaceHistory.Sample(1000 * ms + i * 33 * ms, face, 4000, 3000))
        val hit = h.facesFor(1000 * ms + 70 * ms)
        assertNotNull(hit)
        assertEquals(1000 * ms + 66 * ms, hit!!.timestampNs)
        // 100+ ms from every result: stale.
        assertNull(h.facesFor(1000 * ms + 9 * 33 * ms + 120 * ms))
        // The camera keeps reporting results but no faces: after a second the analyzer searches itself.
        var t = 1000 * ms + 10 * 33 * ms
        while (t < 2500 * ms) {
            h.add(CameraFaceHistory.Sample(t, emptyList(), 4000, 3000))
            if (t - (1000 * ms + 9 * 33 * ms) < 900 * ms) assertNotNull("recent face: an empty result counts", h.facesFor(t))
            t += 33 * ms
        }
        assertNull("quiet for over a second", h.facesFor(t - 33 * ms))
        h.clear()
        assertNull(h.facesFor(t))
    }
}

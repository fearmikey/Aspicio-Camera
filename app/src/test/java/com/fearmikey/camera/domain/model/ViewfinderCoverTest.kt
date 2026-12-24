package com.fearmikey.camera.domain.model

import com.fearmikey.camera.domain.model.ViewfinderCover.Grab
import com.fearmikey.camera.domain.model.ViewfinderCover.Held
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewfinderCoverTest {
    private val first = Held(capture = 1, sharp = true)

    @Test
    fun aPressTakesTheRunningViewfinder() {
        assertEquals(Grab.SHARP, ViewfinderCover.onCapture(1, streaming = true, held = null))
        assertEquals(Grab.KEEP, ViewfinderCover.onCapture(1, streaming = true, held = first))
        // The stream stopped before the press was handled: the view still holds that picture.
        assertEquals(Grab.SHARP, ViewfinderCover.onStreamStopped(1, wasStreaming = true, held = null))
        assertEquals(Grab.KEEP, ViewfinderCover.onStreamStopped(1, wasStreaming = true, held = first))
    }

    @Test
    fun noRawFrameFromPressToViewfinder() {
        // The capture, then the wait for CameraX: opaque and over the live view all the way.
        for (capture in listOf(1, null)) {
            assertTrue(ViewfinderCover.opaque(capture, streaming = false, held = first))
            assertTrue(ViewfinderCover.aboveLiveView(capture, first, recording = false, upright = true))
        }
        assertTrue(ViewfinderCover.opaque(1, streaming = true, held = first))
        assertTrue(ViewfinderCover.sharp(1, first))
        // Then it fades out over the viewfinder.
        assertFalse(ViewfinderCover.opaque(null, streaming = true, held = first))
        assertFalse(ViewfinderCover.sharp(null, first))
    }

    @Test
    fun aSecondShotNeverShowsTheFirstOnesPicture() {
        // Before the viewfinder is back: a soft one of its own, no raw frames either.
        assertFalse(ViewfinderCover.sharp(2, first))
        assertEquals(Grab.SOFT, ViewfinderCover.onCapture(2, streaming = false, held = first))
        val soft = Held(2, sharp = false)
        assertEquals(Grab.KEEP, ViewfinderCover.onCapture(2, streaming = false, held = soft))
        assertFalse(ViewfinderCover.sharp(2, soft))
        assertTrue(ViewfinderCover.opaque(2, streaming = false, held = soft))
        assertTrue(ViewfinderCover.aboveLiveView(2, soft, recording = false, upright = true))
        // The viewfinder comes back after all, or the first frame is still fading out.
        assertEquals(Grab.SHARP, ViewfinderCover.onCapture(2, streaming = true, held = soft))
        assertEquals(Grab.SHARP, ViewfinderCover.onCapture(2, streaming = true, held = first))
        assertFalse(ViewfinderCover.opaque(2, streaming = true, held = first))
    }

    @Test
    fun neverOverARecording() {
        assertFalse(ViewfinderCover.aboveLiveView(null, first, recording = true, upright = true))
        // Nor after it, when CameraX still has to start.
        val held = ViewfinderCover.forRecording(first)
        assertFalse(ViewfinderCover.aboveLiveView(null, held, recording = false, upright = true))
        assertFalse(ViewfinderCover.sharp(null, held))
    }

    @Test
    fun ordinaryTransitionsStayUnderTheLiveView() {
        assertEquals(Grab.KEEP, ViewfinderCover.onCapture(null, streaming = true, held = null))
        assertEquals(Grab.SOFT, ViewfinderCover.onStreamStopped(null, wasStreaming = true, held = null))
        val held = Held(null, sharp = false)
        assertEquals(Grab.KEEP, ViewfinderCover.onStreamStopped(null, wasStreaming = true, held = held))
        assertTrue(ViewfinderCover.opaque(null, streaming = false, held = held))
        assertFalse(ViewfinderCover.aboveLiveView(null, held, recording = false, upright = true))
        assertFalse(ViewfinderCover.aboveLiveView(1, held, recording = false, upright = false))
    }
}

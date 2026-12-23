package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Test

class EmptyRecordingTest {
    private val noPicture = "No video saved: the camera sent no picture"

    @Test fun `a frozen camera is named`() {
        assertEquals(noPicture, EmptyRecording.message(recordedMs = 8_000, frames = 0))
        assertEquals(noPicture, EmptyRecording.message(recordedMs = 1_000, frames = 0))
    }

    @Test fun `a quick tap is too short, with or without a frame`() {
        assertEquals("Video too short", EmptyRecording.message(recordedMs = 150, frames = 0))
        assertEquals("Video too short", EmptyRecording.message(recordedMs = 300, frames = 9))
    }
}

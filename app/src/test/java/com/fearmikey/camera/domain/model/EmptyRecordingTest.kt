package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Test

class EmptyRecordingTest {
    @Test fun `a frozen camera is named`() {
        assertEquals(CaptureProblem.VIDEO_EMPTY, EmptyRecording.problem(recordedMs = 8_000, frames = 0))
        assertEquals(CaptureProblem.VIDEO_EMPTY, EmptyRecording.problem(recordedMs = 1_000, frames = 0))
    }

    @Test fun `a quick tap is too short, with or without a frame`() {
        assertEquals(CaptureProblem.VIDEO_TOO_SHORT, EmptyRecording.problem(recordedMs = 150, frames = 0))
        assertEquals(CaptureProblem.VIDEO_TOO_SHORT, EmptyRecording.problem(recordedMs = 300, frames = 9))
    }
}

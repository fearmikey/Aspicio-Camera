package com.fearmikey.camera.ui.camera

import com.fearmikey.camera.domain.model.CapturePhase
import com.fearmikey.camera.domain.model.CaptureStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The state the dial, the seconds and the stop button's ring share. How it runs: NightHoldTest. */
class NightCountdownTest {

    @Test
    fun runsFromTheTouch_andStartsOverForTheNextCapture() {
        val touch = System.nanoTime()
        val countdown = NightCountdown()
        countdown.start(1, CaptureStage(CapturePhase.METERING, 5000, touch, 4500))
        assertEquals(5000f, countdown.totalMs, 0f)
        assertTrue(countdown.remainingMs < 5000f) // the first frame already moved
        val stage = CaptureStage(CapturePhase.EXPOSING, 4000, touch + 1_000_000_000L, 3000)
        countdown.advance(touch + 1_000_000_000L, stage)
        assertEquals(4000f, countdown.remainingMs, 1f)
        assertEquals(0.2f, countdown.progress, 1e-3f)
        // The frames are in: gone within the dial's fade.
        countdown.advance(touch + 1_300_000_000L, CaptureStage(CapturePhase.PROCESSING))
        assertEquals(0f, countdown.remainingMs, 0f)
        assertEquals(1f, countdown.progress, 0f)
        assertTrue(countdown.finished)

        countdown.start(2, CaptureStage(CapturePhase.METERING, 3000, System.nanoTime(), 0))
        assertEquals(3000f, countdown.totalMs, 0f)
        assertFalse(countdown.finished)
    }

    @Test
    fun countsDownFromMeteringButNotWithoutAnEstimate() {
        assertTrue(CaptureStage(CapturePhase.METERING, 3000).countsDown())
        assertFalse(CaptureStage(CapturePhase.METERING).countsDown())
        assertTrue(CaptureStage(CapturePhase.EXPOSING, 100).countsDown())
        assertFalse(CaptureStage(CapturePhase.PROCESSING).countsDown())
        assertFalse(null.countsDown())
    }

    @Test
    fun aStepThatRunsLongLeavesTheRestAlone() {
        val stage = CaptureStage(CapturePhase.METERING, 5000, atNs = 0L, floorMs = 4500)
        assertEquals(4800f, stage.leftMs(200_000_000L), 0f)
        // The step is 1 s late: half of that is added to what comes after it.
        assertEquals(5000f, stage.leftMs(1_500_000_000L), 0f)
    }
}

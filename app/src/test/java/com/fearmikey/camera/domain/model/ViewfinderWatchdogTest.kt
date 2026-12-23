package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FreezeWatchTest {
    private val watch = FreezeWatch()
    private var frames = 100L

    /** Restarts asked for during [ticks]; [perTick] new frames each. */
    private fun run(ticks: Int, perTick: Int, watching: Boolean = true) =
        (1..ticks).count { frames += perTick; watch.tick(frames, watching) }

    @Test
    fun aDeadCameraIsRestartedOnceAndNotAgain() {
        run(10, 15)
        assertEquals(0, run(FreezeWatch.STILL_TICKS - 1, 0))
        assertEquals(1, run(1, 0))
        assertEquals("no loop", 0, run(1_000, 0))
    }

    @Test
    fun aCameraThatDiesAgainAndAgainIsNotRestartedInALoop() {
        run(10, 15)
        assertEquals(1, (1..5).sumOf { run(20, 0) + run(5, 15) })
        run(FreezeWatch.REARM_TICKS, 15)
        assertEquals("after half a minute of frames it may help again", 1, run(20, 0))
    }

    @Test
    fun slowCamerasAreNotFrozen() {
        // One frame every two seconds.
        assertEquals(0, (1..100).sumOf { run(3, 0) + run(1, 1) })
    }

    @Test
    fun nothingHappensDuringARecordingAndTheCountStartsAfterIt() {
        run(10, 15)
        assertEquals(0, run(200, 0, watching = false))
        assertEquals(0, run(FreezeWatch.STILL_TICKS - 1, 0))
        assertEquals(1, run(1, 0))
    }

    @Test
    fun beforeTheFirstFrameItIsTheOtherWatchdogsJob() {
        frames = 0
        assertEquals(0, run(100, 0))
    }
}

class ViewfinderWatchdogTest {
    private val stall = ViewfinderWatchdog.STALL_MS

    @Test
    fun restartsAStuckViewfinderAfterTheStallTime() {
        assertFalse(ViewfinderWatchdog.shouldRestart(streaming = false, expected = true, stalledMs = stall - 1, restartsSoFar = 0))
        assertTrue(ViewfinderWatchdog.shouldRestart(streaming = false, expected = true, stalledMs = stall, restartsSoFar = 0))
    }

    @Test
    fun neverRestartsAStreamingOrUnexpectedViewfinder() {
        assertFalse(ViewfinderWatchdog.shouldRestart(streaming = true, expected = true, stalledMs = 60_000, restartsSoFar = 0))
        assertFalse(ViewfinderWatchdog.shouldRestart(streaming = false, expected = false, stalledMs = 60_000, restartsSoFar = 0))
    }

    @Test
    fun givesUpAfterTheRestartBudget() {
        // A camera that never opens (another app holds it) isn't restarted forever.
        assertTrue(ViewfinderWatchdog.shouldRestart(false, true, stall, ViewfinderWatchdog.MAX_RESTARTS - 1))
        assertFalse(ViewfinderWatchdog.shouldRestart(false, true, stall, ViewfinderWatchdog.MAX_RESTARTS))
    }

    @Test
    fun camera2CapturesAndRecordingsHoldTheCamera() {
        // Night/HDR/RAW captures and slow-motion/time-lapse recordings release CameraX on purpose.
        assertTrue(ViewfinderWatchdog.camera2HoldsCamera(processing = true, pipelineUsesCamera2 = true, recording = false, camera2VideoMode = false))
        assertTrue(ViewfinderWatchdog.camera2HoldsCamera(processing = false, pipelineUsesCamera2 = false, recording = true, camera2VideoMode = true))
        // A Portrait or Photo capture, or a normal video, keeps CameraX streaming.
        assertFalse(ViewfinderWatchdog.camera2HoldsCamera(processing = true, pipelineUsesCamera2 = false, recording = false, camera2VideoMode = false))
        assertFalse(ViewfinderWatchdog.camera2HoldsCamera(processing = false, pipelineUsesCamera2 = false, recording = true, camera2VideoMode = false))
    }

    @Test
    fun onlyExpectedWhileResumedAndCameraXHasTheCamera() {
        assertTrue(ViewfinderWatchdog.cameraXExpected(resumed = true, camera2HoldsCamera = false))
        assertFalse(ViewfinderWatchdog.cameraXExpected(resumed = false, camera2HoldsCamera = false))
        assertFalse(ViewfinderWatchdog.cameraXExpected(resumed = true, camera2HoldsCamera = true))
    }
}

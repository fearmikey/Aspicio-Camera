package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LowLightFpsTest {

    private val sixtieth = 16_666_667L

    @Test
    fun dropsTo30AfterThreeDarkEvaluations() {
        val fps = LowLightFps()
        // ISO 3200 at 1/60 s: AE ran out of exposure time.
        assertFalse(fps.update(sixtieth, 3200))
        assertFalse(fps.update(sixtieth, 3200))
        assertTrue(fps.update(sixtieth, 3200))
        assertTrue(fps.throttled)
    }

    @Test
    fun aDarkBlipDoesNotDrop() {
        val fps = LowLightFps()
        fps.update(sixtieth, 3200)
        fps.update(sixtieth, 3200)
        fps.update(sixtieth, 200) // bright again: the run starts over
        fps.update(sixtieth, 3200)
        fps.update(sixtieth, 3200)
        assertFalse(fps.throttled)
    }

    @Test
    fun recoversOnlyAfterALongBrightRunBelowTheExitLevel() {
        val fps = LowLightFps()
        repeat(3) { fps.update(sixtieth, 3200) }
        assertTrue(fps.throttled)
        // At 30 fps the same dim scene: 1/30 s at ISO 1000 -> still above the exit level.
        repeat(20) { assertFalse(fps.update(2 * sixtieth, 1000)) }
        assertTrue(fps.throttled)
        // Bright: 1/100 s at ISO 200.
        repeat(LowLightFps.EXIT_RUNS - 1) { assertFalse(fps.update(10_000_000L, 200)) }
        assertTrue(fps.update(10_000_000L, 200))
        assertFalse(fps.throttled)
    }

    @Test
    fun postRawBoostCountsAsGain() {
        assertEquals(LowLightFps.cost(sixtieth, 800, 200), LowLightFps.cost(sixtieth, 1600), 1e-9)
        assertEquals(LowLightFps.cost(sixtieth, 800, 50), LowLightFps.cost(sixtieth, 800), 1e-9)
    }

    @Test
    fun onlyA60SettingIsThrottled() {
        assertEquals(30, LowLightFps.effectiveFps(60, optimize = true, throttled = true))
        assertEquals(60, LowLightFps.effectiveFps(60, optimize = false, throttled = true))
        assertEquals(60, LowLightFps.effectiveFps(60, optimize = true, throttled = false))
        assertEquals(30, LowLightFps.effectiveFps(30, optimize = true, throttled = true))
        assertNull(LowLightFps.effectiveFps(null, optimize = true, throttled = true))
        assertTrue(LowLightFps.applies(60, optimize = true))
        assertFalse(LowLightFps.applies(30, optimize = true))
        assertFalse(LowLightFps.applies(null, optimize = true))
        assertFalse(LowLightFps.applies(60, optimize = false))
    }

    @Test
    fun resetForgetsTheState() {
        val fps = LowLightFps()
        repeat(3) { fps.update(sixtieth, 3200) }
        fps.reset()
        assertFalse(fps.throttled)
        // A fresh run is needed again.
        assertFalse(fps.update(sixtieth, 3200))
    }

    @Test
    fun waitsUntilTheZoomRests() {
        assertFalse(LowLightFps.zoomSettled(nowMs = 1_000, lastZoomChangeMs = 990))
        assertFalse(LowLightFps.zoomSettled(nowMs = 1_000, lastZoomChangeMs = 501))
        assertTrue(LowLightFps.zoomSettled(nowMs = 1_000, lastZoomChangeMs = 500))
    }
}

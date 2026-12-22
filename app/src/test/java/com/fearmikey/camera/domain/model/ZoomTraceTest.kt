package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoomTraceTest {

    private val ms = 1_000_000L

    private fun frame(atMs: Long, applied: Float, requested: Float = applied, lens: String = "2", exposureMs: Long = 20) =
        ZoomTrace.Frame(atMs * ms, requested, applied, lens, exposureMs * ms)

    @Test
    fun countsFrozenFramesGapsAndLatency() {
        val trace = ZoomTrace(0)
        for ((at, ratio) in listOf(0L to 1f, 33L to 1.1f, 100L to 1.2f, 133L to 1.3f)) trace.requested(at * ms, ratio)
        val shown = listOf(
            frame(10, 1f), frame(43, 1.1f), frame(76, 1.1f), // no newer request yet
            frame(110, 1.1f, requested = 1.2f), // the camera held it
            frame(165, 1.2f, lens = "3", exposureMs = 8), // 55 ms after the last: lens switch
        )
        for (f in shown) assertFalse(trace.frame(f))
        trace.end(140 * ms)
        assertTrue(trace.frame(frame(198, 1.3f, lens = "3")))
        // Still frames after the end don't count as frozen.
        trace.frame(frame(231, 1.3f, lens = "3"))
        val s = trace.stats()
        assertEquals(5, s.frames)
        assertEquals(2, s.frozen)
        assertEquals(1, s.frozenSameRequest)
        assertEquals(67, s.longestRequestGapMs)
        assertEquals(listOf(10L, 65L, 65L), s.latencyMs)
        assertEquals(listOf(55L), s.gaps.map { it.second })
        val text = trace.summary()
        println(text)
        assertTrue(text, "2 frozen (40%; 1 still had the previous request)" in text)
        assertTrue(text, "0.17 s 2->3 at 1.20x, exposure 20.0->8.0 ms" in text || "0.16 s 2->3 at 1.20x, exposure 20.0->8.0 ms" in text)
    }

    @Test
    fun givesUpOnACameraThatNeverGetsThere() {
        val trace = ZoomTrace(0)
        trace.requested(0, 2f)
        trace.end(10 * ms)
        assertFalse(trace.frame(frame(100, 1f)))
        assertTrue(trace.frame(frame(1600, 1f)))
        assertEquals("no zoom change in 2 frames, 1 requests", trace.summary())
    }
}

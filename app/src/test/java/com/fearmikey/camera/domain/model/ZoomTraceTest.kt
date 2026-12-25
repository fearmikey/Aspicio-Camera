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
        trace.end(140 * ms, 1.3f)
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
        assertTrue(text, text.startsWith("complete, 1.00x -> 1.30x"))
        assertTrue(text, "2 frozen (40%; 1 still had the previous request)" in text)
        assertTrue(text, "0.17 s 2->3 at 1.20x, exposure 20.0->8.0 ms" in text || "0.16 s 2->3 at 1.20x, exposure 20.0->8.0 ms" in text)
    }

    /** 1x -> 2x in 0.7 s on a camera that takes 600 ms per frame and is over 2 s behind. */
    @Test
    fun waitsForASlowCamera() {
        val trace = ZoomTrace(0)
        for (i in 0..7) trace.requested(i * 100 * ms, 1f + i * 0.1f)
        trace.end(710 * ms, 2f)
        val shown = listOf(1f, 1f, 1f, 1f, 1.1f, 1.3f, 1.5f, 1.8f, 1.8f)
        shown.forEachIndexed { i, ratio -> assertFalse("frame $i", trace.frame(frame(100 + i * 600L, ratio))) }
        trace.requested(4_000 * ms, 2f)
        assertTrue(trace.frame(frame(5_500, 2f)))
        val text = trace.summary()
        println(text)
        assertTrue(text, text.startsWith("complete, 1.00x -> 2.00x"))
    }

    /** The final ratio still waits behind older requests when the move ends. */
    @Test
    fun theLastSentRequestIsNotTheTarget() {
        val trace = ZoomTrace(0)
        trace.requested(0, 1f)
        trace.requested(10 * ms, 1.04f)
        trace.end(700 * ms, 2f)
        assertFalse(trace.frame(frame(720, 1f)))
        assertFalse(trace.frame(frame(800, 1.04f)))
        trace.requested(810 * ms, 2f)
        assertTrue(trace.frame(frame(900, 2f)))
        assertTrue(trace.summary().startsWith("complete, 1.00x -> 2.00x"))
    }

    @Test
    fun aCameraThatStopsShortIsCompleteAfterAFewFrames() {
        val trace = ZoomTrace(0)
        trace.requested(0, 2f)
        trace.end(10 * ms, 2f)
        assertFalse(trace.frame(frame(33, 1f, requested = 1f)))
        val done = (1..6).map { trace.frame(frame(33 + it * 33L, 1.99f, requested = 2f)) }
        assertEquals(listOf(false, false, false, false, false, true), done)
        assertTrue(trace.summary(), trace.summary().startsWith("complete, but the camera stopped short of 2.00x"))
    }

    @Test
    fun givesUpOnACameraThatNeverGetsThere() {
        val trace = ZoomTrace(0)
        trace.requested(0, 2f)
        trace.end(10 * ms, 2f)
        assertFalse(trace.frame(frame(9_900, 1f, requested = 1f)))
        assertTrue(trace.frame(frame(10_100, 1f, requested = 1f)))
        assertEquals("incomplete (2.00x not reached 10 s after the move), no zoom change in 2 frames, 1 requests", trace.summary())
    }

    @Test
    fun aTraceCutOffByTheNextMoveSaysSo() {
        val trace = ZoomTrace(0)
        trace.requested(0, 2f)
        trace.frame(frame(33, 1f))
        trace.end(40 * ms, 2f)
        trace.frame(frame(66, 1.5f))
        assertTrue(trace.summary(), trace.summary().startsWith("incomplete (cut off by the next zoom move"))
    }
}

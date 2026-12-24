package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NightPreviewPacerTest {
    /** A burst of [frames]; returns the pacer and the time the burst took without previews. */
    private fun burst(frames: Int, frameMs: Long, mergeMs: Long, previewMs: Long): Pair<NightPreviewPacer, Long> {
        val pacer = NightPreviewPacer(frameMs)
        val step = maxOf(frameMs, mergeMs)
        for (frame in 3 until frames) {
            // The first three are merged together once the reference is picked.
            val merge = if (frame == 3) 3 * mergeMs else mergeMs
            if (pacer.wants(merge, frame * step + pacer.delayMs)) pacer.rendered(previewMs, merge)
        }
        return pacer to frames * step
    }

    @Test
    fun everyFrameWhenItFitsBetweenTwoFrames() {
        val (pacer, _) = burst(frames = 12, frameMs = 250, mergeMs = 60, previewMs = 40)
        assertEquals(9, pacer.count)
        assertEquals(0L, pacer.delayMs)
    }

    @Test
    fun thinnedOutWhenThePhoneCannotKeepUp() {
        val (pacer, burstMs) = burst(frames = 12, frameMs = 100, mergeMs = 250, previewMs = 60)
        assertTrue("${pacer.count}", pacer.count in 2..5)
        assertTrue(pacer.delayMs <= burstMs * 0.1)
    }

    @Test
    fun stopsAfterOneThatIsFarTooSlow() {
        val (pacer, _) = burst(frames = 12, frameMs = 250, mergeMs = 300, previewMs = 400)
        assertEquals(1, pacer.count)
        assertEquals(400L, pacer.slowestMs)
    }

    @Test
    fun noneWhenMergingAloneIsTooSlow() {
        assertEquals(0, burst(frames = 12, frameMs = 250, mergeMs = 600, previewMs = 10).first.count)
    }
}

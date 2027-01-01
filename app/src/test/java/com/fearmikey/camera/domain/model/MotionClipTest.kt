package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionClipTest {
    private fun ms(v: Int) = v * 1000L

    /** 30 pictures a second from 0 to [untilMs], a key picture every 500 ms. */
    private fun buffer(untilMs: Int) = ClipBuffer().apply {
        for (i in 0..untilMs * 30 / 1000) add(ClipSample(i * 1_000_000L / 30, i % 15 == 0, ByteArray(10)))
    }

    @Test
    fun `clip starts at the key picture before the shutter's 1500 ms`() {
        val at = ms(4200)
        val clip = buffer(8000).cut(at - MotionClip.BEFORE_US, at + MotionClip.AFTER_US)
        assertTrue(clip.first().isKey)
        assertEquals(ms(2500), clip.first().timeUs)
        assertTrue(clip.last().timeUs in ms(5650)..ms(5700))
    }

    @Test
    fun `right after the camera opened the clip starts with what there is`() {
        val clip = buffer(3000).cut(ms(-1000), ms(2000))
        assertEquals(0L, clip.first().timeUs)
    }

    @Test
    fun `nothing plays without a key picture`() {
        val b = ClipBuffer()
        b.add(ClipSample(0, false, ByteArray(1)))
        assertTrue(b.cut(0, 100).isEmpty())
        assertTrue(ClipBuffer().cut(0, 100).isEmpty())
    }

    @Test
    fun `buffer forgets whole groups only`() {
        val b = buffer(10_000)
        val all = b.bytes
        b.keepFrom(ms(7800))
        assertEquals(ms(7500), b.cut(0, ms(10_000)).first().timeUs)
        assertTrue(b.bytes < all / 3)
        b.keepFrom(ms(1000)) // older than all of it: nothing to forget
        assertEquals(ms(7500), b.cut(0, ms(10_000)).first().timeUs)
    }

    @Test
    fun `two photos in a row both get their seconds before`() {
        val b = buffer(6000)
        b.keepFrom(ms(3000) - MotionClip.BEFORE_US)
        assertEquals(ms(1500), b.cut(ms(1500), ms(4500)).first().timeUs)
        assertEquals(ms(2000), b.cut(ms(2300), ms(5300)).first().timeUs)
    }

    @Test
    fun `clip has the photo's shape and at most 1080p`() {
        assertEquals(1080 to 1440, MotionClip.size(1440, 1920, null))
        assertEquals(1080 to 1920, MotionClip.size(1080, 1920, null))
        assertEquals(1080 to 1080, MotionClip.size(1440, 1920, 1f))
        val (w, h) = MotionClip.size(1440, 1920, 20f / 9f) // full screen
        assertEquals(20f / 9f, h.toFloat() / w, 0.01f)
        assertTrue(h <= 1920)
        // Never made larger, and in the encoder's steps.
        assertEquals(480 to 640, MotionClip.size(480, 640, null))
        assertEquals(1072 to 1440, MotionClip.size(1440, 1920, null, 16, 16))
    }

    @Test
    fun `visible part keeps the picture undistorted`() {
        for ((clip, zoom) in listOf((1080 to 1440) to 1f, (1080 to 1080) to 1f, (864 to 1920) to 1f, (1072 to 1440) to 2.5f)) {
            val (w, h) = MotionClip.visible(1440, 1920, clip.first, clip.second, zoom)
            assertTrue(w <= 1f && h <= 1f)
            assertEquals(clip.first.toFloat() / clip.second, w * 1440 / (h * 1920), 0.001f)
            assertEquals(1f / zoom, maxOf(w, h), 0.001f)
        }
    }

    @Test
    fun `clip turns with the phone`() {
        assertEquals(0, MotionClip.rotation(0, unmirrored = false))
        assertEquals(270, MotionClip.rotation(90, unmirrored = false))
        assertEquals(90, MotionClip.rotation(90, unmirrored = true))
        assertEquals(180, MotionClip.rotation(180, unmirrored = true))
    }
}

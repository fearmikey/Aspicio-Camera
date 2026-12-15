package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class LensVideoTest {

    private val ns30 = 33_333_333L
    private val ns60 = 16_666_666L

    // A lens that runs 1080p at 60 fps but 4K only at 30 fps.
    private val streams = listOf(
        LensVideoStream(3840, 2160, ns30),
        LensVideoStream(1920, 1080, ns60),
        LensVideoStream(1280, 720, ns60),
        LensVideoStream(4000, 3000, ns30), // 4:3, skipped
    )
    private val ranges = listOf(15..30, 30..30, 24..60, 60..60)

    @Test
    fun sixtyWhenTheLensRunsItAtTheChosenSize() {
        val c = LensVideo.choose(VideoFrameRate.FPS_60, LensVideo.FHD_WIDTH, streams, ranges)
        assertEquals(1920 to 1080, c.width to c.height)
        assertEquals(60..60, c.fpsRange)
        assertEquals(60, c.encoderFps)
        assertEquals(24_000_000, c.bitRate) // 16 Mbps x 1.5
        assertNull(c.note)
    }

    @Test
    fun sixtyAt4kAlsoScalesTheBitRate() {
        val fast4k = listOf(LensVideoStream(3840, 2160, 16_666_667L))
        val c = LensVideo.choose(VideoFrameRate.FPS_60, LensVideo.UHD_WIDTH, fast4k, ranges)
        assertEquals(60..60, c.fpsRange)
        assertEquals(60_000_000, c.bitRate)
    }

    @Test
    fun sixtyNotOfferedAt4kKeepsTheResolutionAndDropsTo30() {
        val c = LensVideo.choose(VideoFrameRate.FPS_60, LensVideo.UHD_WIDTH, streams, ranges)
        assertEquals(3840 to 2160, c.width to c.height)
        assertEquals(30..30, c.fpsRange)
        assertEquals(30, c.encoderFps)
        assertEquals(40_000_000, c.bitRate)
        assertNotNull(c.note)
    }

    @Test
    fun sixtyWithoutAFixed60RangeDropsTo30() {
        val c = LensVideo.choose(VideoFrameRate.FPS_60, LensVideo.FHD_WIDTH, streams, listOf(15..30, 30..30, 24..60))
        assertEquals(30..30, c.fpsRange)
        assertEquals(30, c.encoderFps)
        assertEquals(16_000_000, c.bitRate)
    }

    @Test
    fun unknownFrameDurationIsNotTrustedFor60() {
        val c = LensVideo.choose(VideoFrameRate.FPS_60, LensVideo.FHD_WIDTH, listOf(LensVideoStream(1920, 1080, 0)), ranges)
        assertEquals(30, c.encoderFps)
    }

    @Test
    fun noFixed30RangeTakesThe30RangeWithTheHighestFloor() {
        val c = LensVideo.choose(VideoFrameRate.FPS_30, LensVideo.FHD_WIDTH, streams, listOf(7..30, 15..30, 60..60))
        assertEquals(15..30, c.fpsRange)
        assertEquals(30, c.encoderFps)
        assertNotNull(c.note)
    }

    @Test
    fun noRangesAtAllFallBackTo30() {
        val c = LensVideo.choose(VideoFrameRate.AUTO, LensVideo.FHD_WIDTH, streams, emptyList())
        assertEquals(30..30, c.fpsRange)
    }

    @Test
    fun autoAnd30RecordASteady30EvenWhen60IsOffered() {
        for (rate in listOf(VideoFrameRate.AUTO, VideoFrameRate.FPS_30)) {
            val c = LensVideo.choose(rate, LensVideo.FHD_WIDTH, streams, ranges)
            assertEquals(1920 to 1080, c.width to c.height)
            assertEquals(30..30, c.fpsRange)
            assertEquals(30, c.encoderFps)
            assertEquals(16_000_000, c.bitRate)
            assertNull(c.note)
        }
    }

    @Test
    fun sizeFallsBackToTheLargest16by9BelowTheCapOr1080p() {
        val small = listOf(LensVideoStream(1280, 720, ns30), LensVideoStream(640, 480, ns30))
        val c = LensVideo.choose(VideoFrameRate.AUTO, LensVideo.UHD_WIDTH, small, ranges)
        assertEquals(1280 to 720, c.width to c.height)
        val none = LensVideo.choose(VideoFrameRate.FPS_60, LensVideo.UHD_WIDTH, emptyList(), ranges)
        assertEquals(1920 to 1080, none.width to none.height)
        assertEquals(30, none.encoderFps)
    }
}

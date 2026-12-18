package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoEncodingTest {

    @Test
    fun h264StaysH264AndHevcNeedsAnEncoder() {
        assertEquals(VideoCodec.H264, VideoEncodingPolicy.codecFor(VideoCodec.H264, hevcEncoderAvailable = true).codec)
        assertEquals(VideoCodec.HEVC, VideoEncodingPolicy.codecFor(VideoCodec.HEVC, hevcEncoderAvailable = true).codec)
        val fallback = VideoEncodingPolicy.codecFor(VideoCodec.HEVC, hevcEncoderAvailable = false)
        assertEquals(VideoCodec.H264, fallback.codec)
        assertTrue(fallback.reason.contains("no HEVC encoder"))
    }

    @Test
    fun hevcGetsALowerBitRateWithAFloor() {
        assertEquals(17_000_000, VideoEncodingPolicy.bitRate(17_000_000, VideoCodec.H264))
        assertEquals(10_200_000, VideoEncodingPolicy.bitRate(17_000_000, VideoCodec.HEVC))
        // Small streams never go below 1 Mbps (or below what H.264 itself would use).
        assertEquals(1_000_000, VideoEncodingPolicy.bitRate(1_200_000, VideoCodec.HEVC))
        assertEquals(800_000, VideoEncodingPolicy.bitRate(800_000, VideoCodec.HEVC))
    }

    @Test
    fun hdrOnlyWhenAskedAndSupported() {
        assertFalse(VideoEncodingPolicy.hdrFor(requested = false, hlgSupported = true).hlg)
        assertTrue(VideoEncodingPolicy.hdrFor(requested = true, hlgSupported = true).hlg)
        val unsupported = VideoEncodingPolicy.hdrFor(requested = true, hlgSupported = false, supportedRanges = "[SDR]")
        assertFalse(unsupported.hlg)
        assertTrue(unsupported.reason.contains("[SDR]"))
    }

    @Test
    fun microphoneFieldFollowsTheZoomInStops() {
        val eps = 1e-4f
        assertEquals(0f, VideoEncodingPolicy.microphoneFieldDimension(1f), eps)
        assertEquals(1f / 3, VideoEncodingPolicy.microphoneFieldDimension(2f), eps)
        assertEquals(2f / 3, VideoEncodingPolicy.microphoneFieldDimension(4f), eps)
        assertEquals(1f, VideoEncodingPolicy.microphoneFieldDimension(8f), eps)
        assertEquals(1f, VideoEncodingPolicy.microphoneFieldDimension(30f), eps)
        // Ultrawide widens the pickup, clamped at -1.
        assertEquals(-1f, VideoEncodingPolicy.microphoneFieldDimension(0.5f), eps)
        assertEquals(-1f, VideoEncodingPolicy.microphoneFieldDimension(0.25f), eps)
    }

    @Test
    fun microphoneFieldStaysNormalForTheFrontCameraAndBadInput() {
        assertEquals(0f, VideoEncodingPolicy.microphoneFieldDimension(4f, frontCamera = true), 0f)
        assertEquals(0f, VideoEncodingPolicy.microphoneFieldDimension(0f), 0f)
        assertEquals(0f, VideoEncodingPolicy.microphoneFieldDimension(Float.NaN), 0f)
    }
}

package com.fearmikey.camera.domain.model

import com.fearmikey.camera.domain.model.VideoStreamPolicy.FpsRange
import com.fearmikey.camera.domain.model.VideoStreamPolicy.RecorderQuality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoStreamPolicyTest {

    private val pixelLike = listOf(
        FpsRange(15, 15), FpsRange(15, 24), FpsRange(24, 24), FpsRange(7, 30), FpsRange(15, 30),
        FpsRange(30, 30), FpsRange(15, 60), FpsRange(60, 60),
    )

    @Test
    fun autoPicksASteady30() {
        assertEquals(FpsRange(30, 30), VideoStreamPolicy.aeRange(pixelLike, null))
    }

    @Test
    fun autoWithoutAFixed30TakesTheTightestVariableRangeEndingAt30() {
        val ranges = listOf(FpsRange(7, 30), FpsRange(24, 30), FpsRange(15, 30), FpsRange(15, 15), FpsRange(30, 60))
        assertEquals(FpsRange(24, 30), VideoStreamPolicy.aeRange(ranges, null))
        // Nothing ends at 30: the camera keeps its own default.
        assertNull(VideoStreamPolicy.aeRange(listOf(FpsRange(15, 15), FpsRange(15, 24)), null))
        assertNull(VideoStreamPolicy.aeRange(emptyList(), null))
    }

    @Test
    fun fixedRatesArePinnedWhenListedElseAutosChoice() {
        assertEquals(FpsRange(60, 60), VideoStreamPolicy.aeRange(pixelLike, 60))
        assertEquals(FpsRange(30, 30), VideoStreamPolicy.aeRange(pixelLike, 30))
        val no60 = listOf(FpsRange(15, 30), FpsRange(30, 30))
        assertEquals(FpsRange(30, 30), VideoStreamPolicy.aeRange(no60, 60))
    }

    @Test
    fun streamsAllowComparesTheSlowestMinimumFrameDuration() {
        assertTrue(VideoStreamPolicy.streamsAllow(60, 16_666_666L))
        assertTrue(VideoStreamPolicy.streamsAllow(60, 16_666_667L))
        assertTrue(VideoStreamPolicy.streamsAllow(60, 16_700_000L))
        assertFalse(VideoStreamPolicy.streamsAllow(60, 33_333_333L))
        assertTrue(VideoStreamPolicy.streamsAllow(30, 33_333_333L))
        // Unknown durations don't block (the old AE-range-only behavior).
        assertTrue(VideoStreamPolicy.streamsAllow(60, null))
        assertTrue(VideoStreamPolicy.streamsAllow(60, 0L))
    }

    @Test
    fun sixtyIsPinnedOnlyWhenTheBoundStreamsCanDoIt() {
        assertEquals(FpsRange(60, 60), VideoStreamPolicy.choose(pixelLike, 60, 16_666_666L).range)
        val tooSlow = VideoStreamPolicy.choose(pixelLike, 60, 33_333_333L)
        assertEquals(FpsRange(30, 30), tooSlow.range)
        assertTrue(tooSlow.reason, tooSlow.reason.contains("max ~30 fps"))
        assertEquals(FpsRange(60, 60), VideoStreamPolicy.choose(pixelLike, 60, null).range)
    }

    @Test
    fun chooseCoversAutoThirtyAndMissingRanges() {
        assertEquals(FpsRange(30, 30), VideoStreamPolicy.choose(pixelLike, null, 33_333_333L).range)
        assertEquals(FpsRange(30, 30), VideoStreamPolicy.choose(pixelLike, 30, 33_333_333L).range)
        val no60 = VideoStreamPolicy.choose(listOf(FpsRange(15, 30), FpsRange(30, 30)), 60, 16_666_666L)
        assertEquals(FpsRange(30, 30), no60.range)
        assertTrue(no60.reason, no60.reason.contains("no (60, 60)"))
        assertNull(VideoStreamPolicy.choose(listOf(FpsRange(15, 15)), null, null).range)
    }

    @Test
    fun recorderQualityFollowsTheQualitySelectorFallbacks() {
        val all = RecorderQuality.entries
        assertEquals(RecorderQuality.UHD, VideoStreamPolicy.recorderQuality(VideoResolution.RES_4K, all))
        assertEquals(RecorderQuality.FHD, VideoStreamPolicy.recorderQuality(VideoResolution.RES_1080P, all))
        val noUhd = listOf(RecorderQuality.FHD, RecorderQuality.HD)
        assertEquals(RecorderQuality.FHD, VideoStreamPolicy.recorderQuality(VideoResolution.RES_4K, noUhd))
        // 1080p falls back lower first, then higher; 4K never goes higher (there is none).
        assertEquals(RecorderQuality.HD, VideoStreamPolicy.recorderQuality(VideoResolution.RES_1080P, listOf(RecorderQuality.UHD, RecorderQuality.HD)))
        assertEquals(RecorderQuality.UHD, VideoStreamPolicy.recorderQuality(VideoResolution.RES_1080P, listOf(RecorderQuality.UHD)))
        assertNull(VideoStreamPolicy.recorderQuality(VideoResolution.RES_4K, emptyList()))
    }

    @Test
    fun snapshotsAimForTheVideosOwnSize() {
        assertEquals(3840 to 2160, VideoStreamPolicy.snapshotTarget(VideoResolution.RES_4K))
        assertEquals(1920 to 1080, VideoStreamPolicy.snapshotTarget(VideoResolution.RES_1080P))
    }
}

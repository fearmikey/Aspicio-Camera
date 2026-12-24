package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PixelBinningTest {

    @Test
    fun decodesTheWholeFrameWhenItFits() {
        assertEquals(1, PixelBinning.sampleSize(8160, 6144, Long.MAX_VALUE))
        assertEquals(1, PixelBinning.sampleSize(8160, 6144, 8160L * 6144))
        assertEquals(1, PixelBinning.sampleSize(4000, 3000, 16_000_000))
    }

    @Test
    fun reducesLargeFramesToAbout12MegapixelsInTheDecoder() {
        assertEquals(2, PixelBinning.sampleSize(8160, 6144, 30_000_000)) // 50 MP -> 12.5
        assertEquals(2, PixelBinning.sampleSize(8000, 6000, 16_000_000)) // 48 MP -> 12
        assertEquals(4, PixelBinning.sampleSize(16320, 12240, 30_000_000)) // 200 MP -> 12.5
    }

    @Test
    fun neverDecodesToLessThan8Megapixels() {
        // 24 MP would become 6 MP, 12 MP would become 3 MP: tried as they are.
        assertEquals(1, PixelBinning.sampleSize(5656, 4242, 16_000_000))
        assertEquals(1, PixelBinning.sampleSize(4000, 3000, 1_000_000))
        assertNull(PixelBinning.nextSample(4000, 3000, 1))
        assertNull(PixelBinning.nextSample(8160, 6144, 2))
        assertEquals(2, PixelBinning.nextSample(8160, 6144, 1))
    }

    @Test
    fun textureLimitAppliesToTheLongSide() {
        assertTrue(PixelBinning.fitsTexture(4080, 3072, 4096))
        assertFalse(PixelBinning.fitsTexture(8160, 6144, 4096))
        assertFalse(PixelBinning.fitsTexture(3072, 4608, 4096))
    }
}

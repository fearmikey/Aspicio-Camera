package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiShotScanTest {

    private val empty = MultiShotSession<String, String>("page")

    /** A native result with [verdict] that covers [cells] and leaves the cells after them out (EXCLUDED). */
    private fun match(verdict: ShotVerdict, cells: IntRange = 0..9, magnification: Float = 2f): ShotMatch {
        val packed = FloatArray(ShotMatch.PACKED_SIZE)
        packed[0] = verdict.nativeCode.toFloat()
        packed[1] = magnification
        for (cell in cells) packed[ShotMatch.HEADER + cell] = 1f
        packed[ShotMatch.HEADER + cells.last + 1] = 2f
        return ShotMatch.fromNative(packed)!!
    }

    @Test
    fun matchedCloseUpsAreKeptInOrder() {
        val scan = empty.offer("a", match(ShotVerdict.MATCHED)).offer("b", match(ShotVerdict.MATCHED))
        assertEquals(listOf("a", "b"), scan.closeUps.map { it.photo })
        assertEquals("page", scan.page)
    }

    @Test
    fun refusedCloseUpsChangeNothing() {
        val scan = empty.offer("a", match(ShotVerdict.MATCHED))
        for (verdict in ShotVerdict.entries - ShotVerdict.MATCHED) {
            assertSame(verdict.name, scan, scan.offer("b", match(verdict)))
            assertNotNull("${verdict.name} tells what to do", verdict.hint)
        }
    }

    @Test
    fun undoTakesBackOneShotAtATimeAndThePageLast() {
        val scan = empty.offer("a", match(ShotVerdict.MATCHED)).offer("b", match(ShotVerdict.MATCHED))
        val one = scan.undo()!!
        assertEquals(listOf("a"), one.closeUps.map { it.photo })
        val none = one.undo()!!
        assertTrue(none.closeUps.isEmpty())
        assertNull(none.undo())
    }

    @Test
    fun coverageGrowsWithTheShotsAndShrinksWithUndo() {
        assertFalse(empty.coverage().any { it })
        val scan = empty.offer("a", match(ShotVerdict.MATCHED, 0..9)).offer("b", match(ShotVerdict.MATCHED, 5..19))
        assertEquals((0..19).toList(), scan.coverage().withIndex().filter { it.value }.map { it.index })
        assertEquals((0..9).toList(), scan.undo()!!.coverage().withIndex().filter { it.value }.map { it.index })
    }

    @Test
    fun aRefusedShotCoversNothing() {
        assertFalse(match(ShotVerdict.NO_MATCH).covers(0))
    }

    @Test
    fun aFullScanTakesNoMore() {
        val scan = (1..MultiShotSession.MAX_CLOSE_UPS).fold(empty) { s, i -> s.offer("$i", match(ShotVerdict.MATCHED)) }
        assertTrue(scan.isFull)
        assertSame(scan, scan.offer("one more", match(ShotVerdict.MATCHED)))
        assertFalse(scan.undo()!!.isFull)
    }

    @Test
    fun nativeResultsOfAnotherShapeAreRefused() {
        assertNull(ShotMatch.fromNative(null))
        assertNull(ShotMatch.fromNative(FloatArray(12)))
        val unknown = FloatArray(ShotMatch.PACKED_SIZE).also { it[0] = 77f }
        assertEquals(ShotVerdict.FAILED, ShotMatch.fromNative(unknown)!!.verdict)
    }

    // --- Size of the merged picture ---

    private val gb = 1L shl 30
    private val photo = 3072L * 4096

    @Test
    fun theMergedPictureFollowsTheClosestShotWithinTheLimit() {
        assertEquals(1500 to 3000, MultiShotSize.of(1000, 2000, listOf(1.2f, 1.5f), 50_000_000L))
        val (w, h) = MultiShotSize.of(3072, 4096, listOf(3f), MultiShotSize.MAX_PIXELS)!!
        assertTrue(w.toLong() * h <= MultiShotSize.MAX_PIXELS)
        assertTrue(w.toLong() * h > MultiShotSize.MAX_PIXELS * 0.99)
        assertEquals(0.75f, w.toFloat() / h, 0.001f)
    }

    @Test
    fun neverSmallerThanThePhotoOfThePage() {
        assertEquals(3072 to 4096, MultiShotSize.of(3072, 4096, emptyList(), photo))
        assertNull(MultiShotSize.of(3072, 4096, listOf(2f), photo - 1))
        assertNull(MultiShotSize.of(3072, 4096, listOf(2f), -5))
    }

    @Test
    fun memoryLimitsTheSize() {
        fun megapixels(ramGb: Double, freeGb: Double) = MultiShotSize.maxPixels(photo, (ramGb * gb).toLong(), (freeGb * gb).toLong()) / 1_000_000
        assertEquals(50, megapixels(11.3, 4.0))
        assertEquals(50, megapixels(5.5, 2.0))
        assertTrue(megapixels(3.7, 2.0) in 25..45)
        // Plenty of memory, but other apps have it.
        assertTrue("${megapixels(11.3, 0.3)}", megapixels(11.3, 0.3) in 25..45)
        assertTrue(megapixels(11.3, 0.1) < 12)
        // Too little for more than one photo's worth: not offered.
        assertFalse(MultiShotSize.worthwhile((2.8 * gb).toLong()))
        assertTrue(MultiShotSize.worthwhile((3.6 * gb).toLong()))
        assertTrue("unknown", MultiShotSize.worthwhile(0))
        // Unknown: only what is free counts.
        assertEquals(50, MultiShotSize.maxPixels(photo, 0, 2 * gb) / 1_000_000)
    }
}

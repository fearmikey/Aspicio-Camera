package com.fearmikey.camera.domain.model

import android.content.ComponentCallbacks2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PortraitKeepTest {

    private val long = DeviceLimits.KEEP_LONG_MS
    private val short = DeviceLimits.KEEP_SHORT_MS

    /** Portrait opened at 0 and left at [leftAt]. */
    private fun left(keepMs: Long, leftAt: Long = 1_000) =
        PortraitKeep().opened(true, keepMs, 0).opened(false, keepMs, leftAt)

    @Test
    fun neverFreedWhilePortraitShows() {
        val open = PortraitKeep().opened(true, 0, 0)
        assertNull(open.freeInMs(long * 10))
        // Freeing them for a low-memory signal would only load them again.
        assertNull(open.short().freeInMs(1))
        assertTrue(open.needed)
    }

    @Test
    fun freedWhenTheWindowIsOver() {
        for (keep in listOf(short, long)) {
            val k = left(keep)
            assertEquals(keep, k.freeInMs(1_000))
            assertEquals(1L, k.freeInMs(1_000 + keep - 1))
            assertEquals(0L, k.freeInMs(1_000 + keep))
        }
        assertEquals(0L, left(0).freeInMs(1_000))
    }

    @Test
    fun switchingBetweenOtherModesDoesNotStartTheWindowAgain() {
        val k = left(long).opened(false, long, 60_000).opened(false, long, 120_000)
        assertEquals(0L, k.freeInMs(1_000 + long))
        // Coming back and leaving again does.
        val again = k.opened(true, long, 200_000).opened(false, long, 300_000)
        assertEquals(long, again.freeInMs(300_000))
    }

    @Test
    fun backgroundFreesThemSoonAlsoWithPortraitOpen() {
        for (k in listOf(left(long), PortraitKeep().opened(true, long, 0))) {
            val hidden = k.shown(false, 10_000)
            assertEquals(PortraitKeep.BACKGROUND_MS, hidden.freeInMs(10_000))
            assertEquals(0L, hidden.freeInMs(10_000 + PortraitKeep.BACKGROUND_MS))
        }
        // Android freezes a cached app after 10 s.
        assertTrue(PortraitKeep.BACKGROUND_MS < 10_000)
        // A window that ends earlier still counts.
        assertEquals(500L, left(short).shown(false, 1_000 + short - 500).freeInMs(1_000 + short - 500))
    }

    @Test
    fun aShortLookAtAnotherAppChangesNothing() {
        val back = left(long).shown(false, 10_000).shown(true, 13_000)
        assertEquals(long - 12_000, back.freeInMs(13_000))
        assertNull(PortraitKeep().opened(true, long, 0).shown(false, 10_000).shown(true, 13_000).freeInMs(20_000))
    }

    @Test
    fun aPhotoBeingFinishedKeepsThemThroughEverything() {
        val busy = PortraitKeep().opened(true, long, 0).shotStarted().shotStarted()
            .opened(false, long, 1_000).shown(false, 2_000).short()
        assertNull(busy.freeInMs(long * 10))
        assertNull(busy.shotDone().freeInMs(long * 10))
        // The last one is saved: the signal that came meanwhile counts at once.
        assertEquals(0L, busy.shotDone().shotDone().freeInMs(2_001))
    }

    @Test
    fun shortMemoryFreesKeptNetworksAtOnce() {
        assertEquals(0L, left(long).short().freeInMs(1_001))
        // Back in Portrait before that happened: needed again, and the old signal is forgotten.
        val back = left(long).short().opened(true, long, 2_000)
        assertNull(back.freeInMs(2_000))
        assertEquals(long, back.opened(false, long, 3_000).freeInMs(3_000))
    }

    @Test
    fun trimLevels() {
        assertEquals(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, PortraitKeep.TRIM_UI_HIDDEN)
        assertFalse(PortraitKeep.isShort(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
        for (level in listOf(5, 10, 15, 40, 60, 80)) assertTrue("$level", PortraitKeep.isShort(level))
    }

    @Test
    fun freeMemoryIsCountedAboveAndroidsLimit() {
        val mb = 1L shl 20
        assertFalse(PortraitKeep.isShort(4_000 * mb, 500 * mb, low = false))
        assertFalse(PortraitKeep.isShort(1_100 * mb, 500 * mb, low = false))
        assertTrue(PortraitKeep.isShort(1_099 * mb, 500 * mb, low = false))
        assertTrue(PortraitKeep.isShort(4_000 * mb, 500 * mb, low = true))
    }
}

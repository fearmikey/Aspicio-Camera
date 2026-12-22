package com.fearmikey.camera.domain.model

import com.fearmikey.camera.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WhatsNewTest {
    @Test
    fun freshInstallStoresTheVersionWithoutNotifying() {
        assertEquals(WhatsNew.Decision(notify = false, store = 22), WhatsNew.decide(null, 22, enabled = true))
        // The arm64 build of a fresh install stores the base code too.
        assertEquals(WhatsNew.Decision(notify = false, store = 22), WhatsNew.decide(null, 222, enabled = true))
    }

    @Test
    fun updateFromBeforeThisFeatureNotifiesWhenSetupWasDone() {
        // 1.4.0 and older stored no version; a finished setup tells an update from a new install.
        assertEquals(WhatsNew.Decision(notify = true, store = 23), WhatsNew.decide(null, 232, enabled = true, setupDone = true))
        assertEquals(WhatsNew.Decision(notify = false, store = 23), WhatsNew.decide(null, 232, enabled = false, setupDone = true))
        // A new install hasn't finished the setup yet: nothing to announce.
        assertEquals(WhatsNew.Decision(notify = false, store = 23), WhatsNew.decide(null, 232, enabled = true, setupDone = false))
        // Once stored, the next start is a plain same-version start.
        assertEquals(WhatsNew.Decision(notify = false, store = null), WhatsNew.decide(23, 232, enabled = true, setupDone = true))
    }

    @Test
    fun sameVersionDoesNothing() {
        assertEquals(WhatsNew.Decision(notify = false, store = null), WhatsNew.decide(22, 22, enabled = true))
    }

    @Test
    fun upgradeNotifiesOnceAndStoresTheNewVersion() {
        val first = WhatsNew.decide(21, 22, enabled = true)
        assertEquals(WhatsNew.Decision(notify = true, store = 22), first)
        // The next start reads what the first one stored: nothing more.
        assertFalse(WhatsNew.decide(first.store, 22, enabled = true).notify)
    }

    @Test
    fun upgradeWithTheSettingOffStillStoresTheVersion() {
        assertEquals(WhatsNew.Decision(notify = false, store = 23), WhatsNew.decide(22, 23, enabled = false))
    }

    @Test
    fun downgradeStoresTheOlderVersionWithoutNotifying() {
        assertEquals(WhatsNew.Decision(notify = false, store = 21), WhatsNew.decide(22, 21, enabled = true))
        // Back up to 22 afterwards counts as an update again.
        assertTrue(WhatsNew.decide(21, 22, enabled = true).notify)
    }

    @Test
    fun abiSplitCodesCompareByTheirRelease() {
        // Universal 22 -> arm64 build of 22 (222) and back: the same release.
        assertEquals(WhatsNew.Decision(notify = false, store = null), WhatsNew.decide(22, 222, enabled = true))
        assertEquals(WhatsNew.Decision(notify = false, store = null), WhatsNew.decide(22, 224, enabled = true))
        // arm64 build of 22 -> arm64 build of 23.
        assertEquals(WhatsNew.Decision(notify = true, store = 23), WhatsNew.decide(22, 232, enabled = true))
        // A raw per-ABI code stored by mistake still reads as its release.
        assertEquals(WhatsNew.Decision(notify = false, store = null), WhatsNew.decide(221, 22, enabled = true))
        assertEquals(WhatsNew.Decision(notify = true, store = 23), WhatsNew.decide(221, 23, enabled = true))
    }

    @Test
    fun baseOfMatchesThisBuildsVersionCodes() {
        val base = BuildConfig.BASE_VERSION_CODE
        // baseOf's threshold only works while the base code stays below it.
        assertTrue("baseVersionCode reached ${WhatsNew.ABI_SPLIT_THRESHOLD}: change WhatsNew.baseOf", base < WhatsNew.ABI_SPLIT_THRESHOLD)
        assertEquals(base, WhatsNew.baseOf(base.toLong()))
        for (n in 1..4) assertEquals(base, WhatsNew.baseOf(base * 10L + n))
        assertEquals(base, WhatsNew.baseOf(BuildConfig.VERSION_CODE.toLong()))
    }

    @Test
    fun notesAndSummary() {
        assertNull(WhatsNew.notes(null))
        assertNull(WhatsNew.notes("  \n"))
        val notes = WhatsNew.notes("• HDR video\r\n• Ultra HDR photos\n")
        assertEquals("• HDR video\n• Ultra HDR photos", notes)
        assertEquals("HDR video", WhatsNew.summary(notes))
        assertEquals(WhatsNew.FALLBACK_BODY, WhatsNew.summary(null))
        assertEquals("What's new in Aspicio Camera 1.4.0", WhatsNew.title("1.4.0"))
    }
}

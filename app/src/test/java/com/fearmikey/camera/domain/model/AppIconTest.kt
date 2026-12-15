package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppIconTest {
    private fun states(vararg pairs: Pair<AppIcon, ComponentState>): (AppIcon) -> ComponentState {
        val map = pairs.toMap()
        return { map[it] ?: ComponentState.DEFAULT }
    }

    @Test
    fun freshInstallShowsTheDefault() {
        assertEquals(AppIcon.ORIGINAL, AppIcon.DEFAULT)
        assertEquals(AppIcon.DEFAULT, AppIcon.current(states()))
        assertEquals(listOf(AppIcon.DEFAULT), AppIcon.entries.filter { it.enabledByDefault })
    }

    @Test
    fun explicitStatesWinOverTheManifest() {
        val s = states(AppIcon.ORIGINAL to ComponentState.DISABLED, AppIcon.AMBER to ComponentState.ENABLED)
        assertEquals(AppIcon.AMBER, AppIcon.current(s))
    }

    @Test
    fun noEnabledAliasFallsBackToTheDefault() {
        val s = states(*AppIcon.entries.map { it to ComponentState.DISABLED }.toTypedArray())
        assertEquals(AppIcon.DEFAULT, AppIcon.current(s))
    }

    @Test
    fun switchEnablesTheTargetBeforeDisablingTheOld() {
        val plan = AppIcon.switchPlan(AppIcon.SOFT, states())
        assertEquals(listOf(AppIcon.SOFT to true, AppIcon.ORIGINAL to false), plan)
    }

    @Test
    fun switchingBackToTheDefaultDisablesTheCurrentOne() {
        val s = states(AppIcon.ORIGINAL to ComponentState.DISABLED, AppIcon.NIGHT to ComponentState.ENABLED)
        assertEquals(listOf(AppIcon.ORIGINAL to true, AppIcon.NIGHT to false), AppIcon.switchPlan(AppIcon.ORIGINAL, s))
    }

    @Test
    fun pickingTheCurrentIconChangesNothing() {
        assertTrue(AppIcon.switchPlan(AppIcon.DEFAULT, states()).isEmpty())
    }

    @Test
    fun switchCleansUpSeveralEnabledAliases() {
        val s = states(AppIcon.PAPER to ComponentState.ENABLED, AppIcon.AMBER to ComponentState.ENABLED)
        val plan = AppIcon.switchPlan(AppIcon.PAPER, s)
        assertEquals(setOf(AppIcon.AMBER to false, AppIcon.ORIGINAL to false), plan.toSet())
    }

    @Test
    fun pickingTheShownIconCancelsAPendingChange() {
        assertEquals(AppIcon.SOFT, AppIcon.pendingAfterRequest(AppIcon.SOFT, AppIcon.ORIGINAL))
        assertEquals(null, AppIcon.pendingAfterRequest(AppIcon.ORIGINAL, AppIcon.ORIGINAL))
    }

    @Test
    fun aPickedIconWinsOverTheManifestDefault() {
        // Picked Amber before an update made Original the default: both aliases are on.
        val s = states(AppIcon.AMBER to ComponentState.ENABLED, AppIcon.COATED to ComponentState.DISABLED)
        assertEquals(AppIcon.AMBER, AppIcon.current(s))
        assertEquals(listOf(AppIcon.ORIGINAL to false), AppIcon.cleanupPlan(s))
    }

    @Test
    fun cleanupDoesNothingWithASingleIcon() {
        assertTrue(AppIcon.cleanupPlan(states()).isEmpty())
        val picked = states(AppIcon.ORIGINAL to ComponentState.DISABLED, AppIcon.NIGHT to ComponentState.ENABLED)
        assertTrue(AppIcon.cleanupPlan(picked).isEmpty())
    }

    @Test
    fun aliasNamesAreUnique() {
        assertEquals(AppIcon.entries.size, AppIcon.entries.map { it.alias }.toSet().size)
        assertTrue(AppIcon.entries.all { it.alias.startsWith(".Icon") })
    }
}

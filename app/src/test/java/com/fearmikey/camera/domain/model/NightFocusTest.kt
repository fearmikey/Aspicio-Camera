package com.fearmikey.camera.domain.model

import com.fearmikey.camera.domain.model.NightFocus.Reading
import com.fearmikey.camera.domain.model.NightFocus.State
import org.junit.Assert.assertEquals
import org.junit.Test

class NightFocusTest {

    private val viewfinder = Reading(0.4f, State.FOCUSED, "2", 5f)

    @Test
    fun focusFoundWhileMetering_isKept() {
        assertEquals(NightFocus.Choice(0.5f, false), NightFocus.choose(Reading(0.5f, State.FOCUSED, "2", 5f), viewfinder))
        // No autofocus state at all (fixed lens, manual focus): nothing to correct.
        assertEquals(NightFocus.Choice(0f, false), NightFocus.choose(Reading(0f, State.UNKNOWN, "2", 5f), viewfinder))
    }

    @Test
    fun searchThatFoundNothing_goesBackToTheViewfindersFocus() {
        for (state in listOf(State.SEARCHING, State.FAILED)) {
            assertEquals(NightFocus.Choice(0.4f, true), NightFocus.choose(Reading(7f, state, "2", 5f), viewfinder))
        }
    }

    @Test
    fun viewfinderFocus_ofAnotherLensOrZoomOrNone_isNotUsed() {
        val missed = Reading(7f, State.SEARCHING, "2", 5f)
        for (other in listOf(null, viewfinder.copy(lens = "4"), viewfinder.copy(zoom = 1f), viewfinder.copy(distance = null), viewfinder.copy(state = State.FAILED))) {
            assertEquals(NightFocus.Choice(7f, false), NightFocus.choose(missed, other))
        }
    }

    @Test
    fun viewfinderFocus_isUsedRightAway() {
        fun at(d: Float?, state: NightFocus.State, lens: String = "2", zoom: Float = 5f) = NightFocus.Reading(d, state, lens, zoom)
        val focused = NightFocus.State.FOCUSED
        val failed = NightFocus.State.FAILED
        assertEquals(0.4f, NightFocus.fromViewfinder(at(0.4f, focused), null, tapped = false, zoom = 5f))
        assertEquals(0.4f, NightFocus.fromViewfinder(at(0.4f, focused), null, tapped = true, zoom = 5f))
        // It has lost focus since: the last one counts, but not another lens's, another zoom's, or after a tap.
        assertEquals(0.5f, NightFocus.fromViewfinder(at(9f, failed), at(0.5f, focused), tapped = false, zoom = 5f))
        assertEquals(null, NightFocus.fromViewfinder(at(9f, failed), at(0.5f, focused, lens = "3"), tapped = false, zoom = 5f))
        assertEquals(null, NightFocus.fromViewfinder(at(9f, failed), at(0.5f, focused, zoom = 1f), tapped = false, zoom = 5f))
        assertEquals(null, NightFocus.fromViewfinder(at(9f, failed), at(0.5f, focused), tapped = true, zoom = 5f))
        assertEquals(null, NightFocus.fromViewfinder(null, at(0.5f, focused), tapped = false, zoom = 5f))
    }
}

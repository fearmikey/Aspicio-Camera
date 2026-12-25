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
}

package com.fearmikey.camera.domain.model

import kotlin.math.abs

/**
 * Where the lens stays during a Night burst. The camera is opened anew for it, and in the dark its
 * autofocus may not find anything before metering is over: it is then wherever the search left it.
 * The viewfinder had more time for the same view.
 */
object NightFocus {

    enum class State { FOCUSED, SEARCHING, FAILED, UNKNOWN }

    /** A lens position ([distance] in diopters) with autofocus' own verdict on it. */
    data class Reading(val distance: Float?, val state: State, val lens: String?, val zoom: Float)

    data class Choice(val distance: Float?, val fromViewfinder: Boolean)

    /**
     * [metered]: when metering for the burst ended. [viewfinder]: the last time the viewfinder was
     * in focus. Positions of different lenses can't be compared.
     */
    fun choose(metered: Reading, viewfinder: Reading?): Choice {
        val usable = viewfinder != null && viewfinder.state == State.FOCUSED && viewfinder.distance != null &&
            abs(viewfinder.zoom - metered.zoom) < 0.02f * metered.zoom && viewfinder.lens == metered.lens
        val missed = metered.state == State.SEARCHING || metered.state == State.FAILED
        return if (missed && usable) Choice(viewfinder!!.distance, true) else Choice(metered.distance, false)
    }
}

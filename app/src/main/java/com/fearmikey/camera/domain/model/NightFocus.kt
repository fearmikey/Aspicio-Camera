package com.fearmikey.camera.domain.model

import kotlin.math.abs

/**
 * Where the lens stays during a Night burst. The camera is opened anew for it, and focusing again would
 * be time the phone has to be held still: the viewfinder has already focused on the same view
 * ([fromViewfinder]). Only when it hasn't does the new session look for focus itself, and in the dark
 * that may not find anything before metering is over ([choose]).
 */
object NightFocus {

    enum class State { FOCUSED, SEARCHING, FAILED, UNKNOWN }

    /** A lens position ([distance] in diopters) with autofocus' own verdict on it. */
    data class Reading(val distance: Float?, val state: State, val lens: String?, val zoom: Float)

    data class Choice(val distance: Float?, val fromViewfinder: Boolean)

    /** How the lens is kept in place during the burst. */
    enum class Hold {
        /** Sent to a position in diopters. On many lenses that is only roughly the position that was read. */
        DISTANCE,

        /** Continuous autofocus is locked where it is (AF trigger, at once when it is in focus). */
        LOCK,

        /** Autofocus after a tap is locked already. */
        LOCKED,
    }

    /**
     * After metering in the burst's own session ([metered]: how that ended) the lens stays where autofocus put it: it may
     * still have been moving when its position was read, and a position isn't exact.
     * Only without focus, or with one from elsewhere ([lockedByUser]: a long press), it is sent to a distance.
     */
    fun hold(metered: Reading?, choice: Choice, tapped: Boolean, lockedByUser: Boolean): Hold = when {
        metered?.state != State.FOCUSED || choice.fromViewfinder || lockedByUser -> Hold.DISTANCE
        tapped -> Hold.LOCKED
        else -> Hold.LOCK
    }

    /**
     * Lens position to shoot with right away, null when the viewfinder has none to offer. [now]: its
     * newest frame, [last]: the last time it was in focus. After a tap ([tapped]) only the focus on the
     * tapped spot counts. [zoom]: the burst's.
     */
    fun fromViewfinder(now: Reading?, last: Reading?, tapped: Boolean, zoom: Float): Float? {
        fun Reading.fits() = state == State.FOCUSED && distance != null && abs(this.zoom - zoom) < 0.02f * zoom
        if (now == null) return null
        if (now.fits()) return now.distance
        return if (!tapped && last != null && last.fits() && last.lens == now.lens) last.distance else null
    }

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

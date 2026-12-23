package com.fearmikey.camera.domain.stabilizer

/**
 * Whether the light is good enough for the app's stabilizer. It needs the lens's optical
 * stabilization off, so a hand's shake during the exposure blurs the frame, and no correction
 * afterwards takes that out. ISO doesn't matter for that, only the exposure time and the zoom.
 *
 * PROVISIONAL limit ([MAX_PX]). In a dim room at 10x (owner's clips, 2026-12-23) the app's stabilizer
 * blurred no more than the phone's strongest and jittered as little, but the exposure there isn't
 * known. So the limit sits just above the longest exposure a 30 fps video can have at 10x: it only
 * acts beyond 10x in the dark (1/60 s at 20x). Lower it once the test data of a clip shows an exposure
 * at which the phone's is really sharper.
 */
class HandBlur {
    /** Null until the camera has reported an exposure. */
    @Volatile var tooMuch: Boolean? = null
        private set
    private var pending = 0

    /** One look at the camera's exposure at a resting zoom (1 = main lens). True when [tooMuch] changed. */
    fun update(exposureNanos: Long, zoom: Float): Boolean {
        val px = pixels(exposureNanos, zoom)
        val before = tooMuch
        val now = px > if (before == true) LEAVE_PX else MAX_PX
        if (before == now) {
            pending = 0
            return false
        }
        // Each change binds the camera again, so it has to last. The first answer counts at once.
        if (before != null && ++pending < if (now) ENTER_RUNS else LEAVE_RUNS) return false
        pending = 0
        tooMuch = now
        return true
    }

    companion object {
        private const val HAND_RAD_S = 1.3 * Math.PI / 180
        /** Pixels per radian of a finished 1080p frame at 1x. */
        private const val PX_PER_RAD = 1353 / (1 - PanStabilizer.CROP)
        /** With a hand turning 1.3 degrees per second (measured), 1/30 s at 10x blurs 11.6 px. */
        const val MAX_PX = 12.0
        private const val LEAVE_PX = 0.75 * MAX_PX
        /** Looks in a row that must agree, at one per ten frames. */
        const val ENTER_RUNS = 3
        const val LEAVE_RUNS = 6
        /** Photo may expose longer than a 30 fps video can. */
        private const val LONGEST_NS = 33_333_333L

        /** Blur of a hand-held frame, in pixels of the finished video. */
        fun pixels(exposureNanos: Long, zoom: Float): Double =
            HAND_RAD_S * minOf(exposureNanos, LONGEST_NS) / 1e9 * PX_PER_RAD * zoom
    }
}

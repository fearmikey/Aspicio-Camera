package com.fearmikey.camera.domain.stabilizer

/**
 * Whether the light is good enough for the app's stabilizer. It needs the lens's optical
 * stabilization off, so a hand's shake during the exposure blurs the frame, and no correction
 * afterwards takes that out. ISO doesn't matter for that, only the exposure time and the zoom.
 *
 * The limit: the blur may not exceed what the phone's own stabilization left as jitter in slow pans
 * at 10x (3.1 px per frame, measured in the owner's clips), with his hand's 1.3 degrees per second.
 * That is 1/110 s at 10x, 1/55 s at 5x, and never reached below about 2.7x at 30 fps. So this only
 * decides for clips that START zoomed in, where the phone's stabilization does well. A clip that
 * starts wide and zooms in later is the case where it fails, and gets the app's even in dim light.
 *
 * Derived, not tried in dim light on a phone.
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
        const val MAX_PX = 3.1
        private const val LEAVE_PX = 2.4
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

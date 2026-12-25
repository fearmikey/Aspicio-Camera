package com.fearmikey.camera.domain.model

/**
 * The viewfinder of Night mode in the dark. A regular viewfinder keeps its frame rate up and is
 * nearly black there, so nobody can see what they are aiming at. Pure Kotlin, unit-tested.
 */
object NightViewfinder {
    /** Slower than this the picture stops following the hand. */
    const val MIN_FPS = 5

    /**
     * The camera's auto-exposure frame rate range (lower to upper) that lets frames get longest:
     * the lowest lower end from [MIN_FPS] on, never above 30 fps (low-light boost needs that too),
     * and then the highest upper end so a lit scene stays smooth. Null when none fits.
     */
    fun fpsRange(ranges: List<Pair<Int, Int>>): Pair<Int, Int>? =
        ranges.filter { (lower, upper) -> lower >= MIN_FPS && upper in 24..30 }
            .minWithOrNull(compareBy({ it.first }, { -it.second }))

    /**
     * Whether an opened camera has to be asked for the low-light boost again: only in the modes
     * that use it, when CameraX has it off ([boostOff]) and the torch doesn't rule it out.
     */
    fun reappliesBoost(mode: CameraMode, torchOn: Boolean, boostOff: Boolean): Boolean =
        boostOff && !torchOn && CameraModes.brightensViewfinder(mode)
}

package com.fearmikey.camera.domain.model

/**
 * Which flash setting comes back when Torch ends by itself (the app is left, or a lens without a
 * light opens): the one in use before Torch. The flash button reaches Torch through the other
 * choices, so the setting just before it is only the last one tapped past. What counts is the one
 * the run of taps began with; taking a photo or picking in the settings sheet ends a run.
 */
class TorchReturn {
    private var before: LightMode? = null

    /** The flash button was tapped while the setting was [current]. Returns what to store for [next]. */
    fun onTap(current: LightMode, next: LightMode): LightMode {
        if (before == null && current != LightMode.TORCH) before = current
        return stored(next)
    }

    /** [picked] was chosen from the list while the setting was [current]. Returns what to store. */
    fun onPick(current: LightMode, picked: LightMode): LightMode {
        if (picked != LightMode.TORCH) before = null else if (current != LightMode.TORCH) before = current
        return stored(picked)
    }

    /** A photo was taken with [current]: from now on that is the setting in use. */
    fun onPhoto(current: LightMode) {
        if (current != LightMode.TORCH) before = null
    }

    /** Torch ended by itself, or the app was left. */
    fun onEnd() {
        before = null
    }

    private fun stored(mode: LightMode): LightMode =
        if (mode == LightMode.TORCH) before ?: LightMode.NONE else mode
}

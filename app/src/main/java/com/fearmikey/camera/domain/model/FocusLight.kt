package com.fearmikey.camera.domain.model

/** "Focus light" (Settings > Photo): when the rear light may help a tap or long-press to focus. Persisted by name. */
enum class FocusLightMode(val label: String, val description: String) {
    OFF("Off", "The light never comes on to focus"),
    WITH_FLASH("With flash", "When the flash is set to Auto flash or On"),
    ALWAYS("Always", "Whatever the flash is set to"),
}

/** The rules of the focus light; pure so they can be unit-tested. [FocusLightSequence] runs it. */
object FocusLight {
    /**
     * A tap may use the light here: Photo and Portrait on a rear camera that has one, as [setting]
     * allows for the flash choice in effect ([lightMode], null where the mode has no flash control).
     * With Torch the light is on already.
     */
    fun offered(
        setting: FocusLightMode,
        mode: CameraMode,
        isFrontCamera: Boolean,
        hasFlashUnit: Boolean,
        lightMode: LightMode?,
    ): Boolean {
        if (isFrontCamera || !hasFlashUnit || lightMode == LightMode.TORCH) return false
        if (mode != CameraMode.PHOTO && mode != CameraMode.PORTRAIT) return false
        return when (setting) {
            FocusLightMode.OFF -> false
            FocusLightMode.WITH_FLASH -> lightMode == LightMode.AUTO_FLASH || lightMode == LightMode.FLASH
            FocusLightMode.ALWAYS -> true
        }
    }

    /**
     * The viewfinder is dark: as dark as Auto Night asks for ([AutoNight.ENTER_COST]), or the camera
     * itself says that it needs the flash ([flashRequired]; some phones run out of gain before that).
     */
    fun isDark(viewfinder: NightExposure.Metered?, flashRequired: Boolean): Boolean = flashRequired ||
        (viewfinder != null && LowLightFps.cost(viewfinder.exposureNs, viewfinder.iso, viewfinder.boost ?: 100) > AutoNight.ENTER_COST)
}

/**
 * One tap with the focus light: light on, focus, light off, then wait until exposure and white balance
 * have been measured without it. Says what to do next; CameraXProvider does it. Main thread only.
 */
class FocusLightSequence {
    enum class Phase {
        IDLE,
        /** The light is on; exposure adapts to it, so that autofocus doesn't look at a white spot. */
        LIGHTING,
        FOCUSING,
        /** The light is off; exposure and white balance find their way back. */
        SETTLING,
    }

    enum class Step {
        LIGHT_ON,
        LIGHT_OFF,
        /** Start the autofocus scan. */
        SCAN,
        /** The scan took too long: it counts as failed. */
        GIVE_UP,
        /** Exposure and white balance are those of the scene without the light. */
        SETTLED,
    }

    var phase = Phase.IDLE
        private set

    val lightOn: Boolean get() = phase == Phase.LIGHTING || phase == Phase.FOCUSING

    private var phaseAtMs = 0L
    /** When the light's change first showed in a frame of this phase; null before. */
    private var shownAtMs: Long? = null
    private var settledFrames = 0

    private fun enter(next: Phase, nowMs: Long) {
        phase = next
        phaseAtMs = nowMs
        shownAtMs = null
        settledFrames = 0
    }

    fun start(nowMs: Long): List<Step> {
        enter(Phase.LIGHTING, nowMs)
        return listOf(Step.LIGHT_ON)
    }

    /**
     * A viewfinder frame. [asAsked]: it was taken with the light as this phase wants it (the first ones
     * after a change weren't). [settled]: exposure and white balance are where they should be.
     */
    fun frame(asAsked: Boolean, settled: Boolean, nowMs: Long): List<Step> {
        if (phase != Phase.LIGHTING && phase != Phase.SETTLING) return emptyList()
        if (asAsked && shownAtMs == null) shownAtMs = nowMs
        // Several in a row: right after the change the camera still reports the state from before it.
        settledFrames = if (asAsked && settled) settledFrames + 1 else 0
        return if (settledFrames >= SETTLED_FRAMES) advance(nowMs) else emptyList()
    }

    /** The clock, for cameras that never report a phase as done. */
    fun tick(nowMs: Long): List<Step> = when (phase) {
        Phase.IDLE -> emptyList()
        Phase.LIGHTING -> if (adjustedFor(ADJUST_TO_LIGHT_MS, nowMs)) advance(nowMs) else emptyList()
        Phase.FOCUSING -> if (nowMs - phaseAtMs >= SCAN_MAX_MS) lightOff(nowMs) + Step.GIVE_UP else emptyList()
        Phase.SETTLING -> if (adjustedFor(ADJUST_BACK_MS, nowMs)) advance(nowMs) else emptyList()
    }

    /**
     * Long enough: [limitMs] since the light's change showed. In the dark a viewfinder can run at a few
     * frames a second, with several on their way, so the change itself gets [CHANGE_MAX_MS].
     */
    private fun adjustedFor(limitMs: Long, nowMs: Long): Boolean =
        shownAtMs?.let { nowMs - it >= limitMs } ?: (nowMs - phaseAtMs >= CHANGE_MAX_MS)

    private fun advance(nowMs: Long): List<Step> = if (phase == Phase.LIGHTING) {
        enter(Phase.FOCUSING, nowMs)
        listOf(Step.SCAN)
    } else {
        enter(Phase.IDLE, nowMs)
        listOf(Step.SETTLED)
    }

    private fun lightOff(nowMs: Long): List<Step> {
        enter(Phase.SETTLING, nowMs)
        return listOf(Step.LIGHT_OFF)
    }

    /** The scan ended, whether it found something or not. */
    fun scanDone(nowMs: Long): List<Step> = if (phase == Phase.FOCUSING) lightOff(nowMs) else emptyList()

    /** The shutter was pressed: the light goes off. A scan that hasn't started yet does so without it. */
    fun shutter(nowMs: Long): List<Step> = when (phase) {
        Phase.LIGHTING -> lightOff(nowMs) + Step.SCAN
        Phase.FOCUSING -> lightOff(nowMs)
        else -> emptyList()
    }

    /** The tap no longer counts (a new one, or focus was released): the light goes off, nothing is focused. */
    fun release(nowMs: Long): List<Step> = if (lightOn) lightOff(nowMs) else emptyList()

    /** The camera is let go of (another mode, the app left): over at once, nothing left to wait for. */
    fun abort(): List<Step> {
        val wasOn = lightOn
        phase = Phase.IDLE
        return if (wasOn) listOf(Step.LIGHT_OFF) else emptyList()
    }

    companion object {
        /** Frames in a row before exposure counts as settled. */
        const val SETTLED_FRAMES = 5
        /** The light's change is taken as done after this long, even if no frame shows it. */
        const val CHANGE_MAX_MS = 1200L
        /** Focus even if exposure hasn't adapted to the light this long after it came on. */
        const val ADJUST_TO_LIGHT_MS = 600L
        /** A scan that takes longer failed: the light doesn't stay on for it. */
        const val SCAN_MAX_MS = 3500L
        /** Exposure counts as measured this long after the light went off, even if it never settles. */
        const val ADJUST_BACK_MS = 800L
        /** The longest a shutter press waits. */
        const val SHUTTER_WAIT_MAX_MS = CHANGE_MAX_MS + ADJUST_BACK_MS
    }
}

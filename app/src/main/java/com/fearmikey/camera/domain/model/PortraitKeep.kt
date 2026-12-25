package com.fearmikey.camera.domain.model

/**
 * When Portrait's networks (about 420 MB) are freed. Pure, unit-tested in PortraitKeepTest;
 * data/engine/processing/PortraitNetworks.kt keeps the state and does the work.
 *
 * All times are milliseconds on one steady clock.
 */
data class PortraitKeep(
    /** Portrait is the current mode. */
    val open: Boolean = false,
    /** One of the app's screens is showing. */
    val foreground: Boolean = true,
    /** Portrait photos taken and not saved yet. */
    val shots: Int = 0,
    /** How long the networks stay after leaving Portrait ([DeviceLimits.portraitKeepMs]). */
    val keepMs: Long = 0,
    val leftAtMs: Long = 0,
    val backgroundAtMs: Long = 0,
    /** Memory ran short since the networks were last needed. */
    val pressure: Boolean = false,
) {
    /** The viewfinder or a photo works with them: they may be loaded and are never freed. */
    val needed: Boolean get() = shots > 0 || (open && foreground)

    fun opened(open: Boolean, keepMs: Long, nowMs: Long) = copy(
        open = open,
        keepMs = keepMs,
        leftAtMs = if (this.open && !open) nowMs else leftAtMs,
        pressure = pressure && !open,
    )

    fun shown(foreground: Boolean, nowMs: Long) =
        if (foreground == this.foreground) this
        else copy(foreground = foreground, backgroundAtMs = if (foreground) backgroundAtMs else nowMs, pressure = pressure && !foreground)

    fun shotStarted() = copy(shots = shots + 1)

    fun shotDone() = copy(shots = (shots - 1).coerceAtLeast(0))

    /** Memory is short: they go as soon as nothing needs them. While Portrait shows, freeing them would only load them again. */
    fun short() = if (open && foreground) this else copy(pressure = true)

    /** Milliseconds until they are to be freed (0 = now), or null while they are needed. */
    fun freeInMs(nowMs: Long): Long? {
        if (needed) return null
        if (pressure) return 0
        val sinceLeft = if (open) Long.MAX_VALUE else leftAtMs + keepMs - nowMs
        val sinceHidden = if (foreground) Long.MAX_VALUE else backgroundAtMs + BACKGROUND_MS - nowMs
        return minOf(sinceLeft, sinceHidden).coerceAtLeast(0)
    }

    companion object {
        /**
         * In the background, also with Portrait open: long enough for a glance at another app,
         * short enough to run before Android freezes a cached app (after 10 s), where a timer
         * would never fire and the memory would make the app the first to be closed.
         */
        const val BACKGROUND_MS = 5_000L

        /** Free memory is looked at this often while they are kept: Android 14+ no longer tells an app on screen. */
        const val CHECK_MS = 30_000L

        /**
         * Memory that must stay free above the point where Android starts closing apps: the largest
         * other job of the app, HDR at 8 MP (554 MB, see [DeviceLimits]).
         */
        const val SPARE_BYTES = 600L shl 20

        // ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, checked in the test.
        const val TRIM_UI_HIDDEN = 20

        /** Whether an onTrimMemory level means memory is short; UI_HIDDEN only says the app was left. */
        fun isShort(trimLevel: Int): Boolean = trimLevel != TRIM_UI_HIDDEN

        /** The same from ActivityManager.MemoryInfo (availMem, threshold, lowMemory). */
        fun isShort(availableBytes: Long, thresholdBytes: Long, low: Boolean): Boolean =
            low || availableBytes - thresholdBytes < SPARE_BYTES
    }
}

package com.fearmikey.camera.domain.model

/** How much of a memory-hungry feature this phone gets ([DeviceLimits.of]). */
enum class FeatureLevel {
    /** As on any phone with enough memory. */
    FULL,

    /** A version that needs less memory. */
    LIGHT,

    /** Not even [LIGHT] fits: the setting is shown, but disabled with the reason. */
    OFF,
}

/**
 * What the phone's memory allows. The default is "everything", which is also what a phone whose
 * memory can't be read gets. Never stored in the user's settings: a setting that is off here keeps
 * its value ([UserPreferences.hdrPhotoActive]).
 */
data class DeviceLimits(
    /** Photo HDR: three frames merged at up to 8 MP, at about 4 MP (LIGHT), or no HDR. */
    val hdr: FeatureLevel = FeatureLevel.FULL,
    /**
     * Portrait's depth network: for the viewfinder and photos, for photos only and loaded for
     * each (LIGHT: the viewfinder blurs evenly around people), or not at all (photos are blurred evenly too).
     */
    val portraitDepth: FeatureLevel = FeatureLevel.FULL,
    /** Larger camera JPEGs are reduced while decoding a 12 MP photo ([PixelBinning]). */
    val maxDecodePixels: Long = Long.MAX_VALUE,
    /** How long Portrait's networks stay loaded after leaving the mode, with the app on screen ([PortraitKeep]). */
    val portraitKeepMs: Long = KEEP_SHORT_MS,
) {
    companion object {
        /**
         * The app may use a sixth of the phone's memory. A judgment call, not a limit Android
         * documents: it separates the phones this is about (3 GB: too little, 4 GB: the lighter
         * versions, 6 GB and up: everything, as before).
         */
        const val MEMORY_SHARE = 6

        // What the app holds at its peak, in MB of resident memory. Measured on a 4 GB Android 14
        // emulator and with desktop builds of the same code, not on a phone:
        // - HDR: 170 MB for 3 x 2.6 MP on the emulator, 508 MB for 3 x 8 MP on the desktop.
        // - Portrait: depth network for photos 266, for the viewfinder 153, blur 150, a 12.6 MP
        //   photo 48. The emulator's peaks (840 and 693 MB at 2.6 MP) fit this sum.
        const val APP_MB = 262
        const val HDR_MB_PER_MEGAPIXEL = 66
        const val HDR_FULL_MB = APP_MB + 554 // 8.4 MP
        const val HDR_LIGHT_MB = APP_MB + 264 // 4 MP
        const val NETWORKS_MB = 266 + 153
        const val DEPTH_FULL_MB = APP_MB + NETWORKS_MB + 150 + 48
        const val DEPTH_LIGHT_MB = APP_MB + 266 + 48 // the network is freed before the blur

        /** Going to another mode and straight back doesn't load the networks again. */
        const val KEEP_SHORT_MS = 30_000L

        /**
         * With plenty of memory: long enough for a session of switching between modes, where
         * loading them again would leave the viewfinder without its blur for seconds (5.6 s on a
         * Pixel 10 Pro XL). Not forever: someone who hasn't come back by then is done with Portrait.
         */
        const val KEEP_LONG_MS = 10 * 60_000L

        // Decoding takes 4 bytes per pixel, and the graphics chip as much again. The finished
        // 12.5 MP photo is held three times for a moment.
        private const val DECODE_BYTES_PER_PIXEL = 8
        private const val PHOTO_MB = 150

        /** Frames up to this size are always decoded whole, as ordinary 12 and 16 MP cameras deliver. */
        private const val MIN_DECODE_PIXELS = 16_500_000L

        /** Fewer cores (as for Zoom Enhance's Auto detail) can't run the depth network next to a smooth viewfinder. */
        private const val MIN_LIVE_DEPTH_CORES = 6

        /** Android's own settings give apps 96 MB on 1 GB phones and 192 MB from 2 GB up. */
        private const val SMALL_MEMORY_CLASS_MB = 128

        fun of(specs: DeviceSpecs): DeviceLimits {
            if (specs.totalRamBytes <= 0) return DeviceLimits()
            val budgetMb = specs.totalRamBytes / (1L shl 20) / MEMORY_SHARE
            // Phones Android itself treats as short of memory never get the full versions.
            val small = specs.isLowRamDevice || specs.memoryClassMb in 1 until SMALL_MEMORY_CLASS_MB
            fun level(fullMb: Int, lightMb: Int, fullAllowed: Boolean = true) = when {
                budgetMb >= fullMb && fullAllowed && !small -> FeatureLevel.FULL
                budgetMb >= lightMb -> FeatureLevel.LIGHT
                else -> FeatureLevel.OFF
            }
            val decodeMb = budgetMb - APP_MB - PHOTO_MB
            val portraitDepth = level(DEPTH_FULL_MB, DEPTH_LIGHT_MB, specs.cpuCores >= MIN_LIVE_DEPTH_CORES)
            return DeviceLimits(
                hdr = level(HDR_FULL_MB, HDR_LIGHT_MB),
                portraitDepth = portraitDepth,
                maxDecodePixels = (decodeMb * (1L shl 20) / DECODE_BYTES_PER_PIXEL).coerceAtLeast(MIN_DECODE_PIXELS),
                portraitKeepMs = when {
                    portraitDepth != FeatureLevel.FULL -> 0
                    // What sits there unused, with the app itself, takes at most half of its share.
                    // That needs just under 8 GiB as the phone reports it: more than one sold
                    // with 8 GB has, and well below one with 12 GB.
                    budgetMb >= 2 * (APP_MB + NETWORKS_MB) -> KEEP_LONG_MS
                    else -> KEEP_SHORT_MS
                },
            )
        }
    }
}

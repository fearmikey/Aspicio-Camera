package com.fearmikey.camera.domain.model

/**
 * Which lens a zoomed Night photo is taken with. A telephoto collects a fraction of the main camera's light
 * (on a Pixel 10 Pro XL f/2.8 with a small sensor against f/1.68), so in a dark room a crop of the main camera
 * shows more than the telephoto's own picture. Pixel Camera does the same.
 *
 * The camera picks the lens by the zoom ratio, and the telephoto only from its own magnification on: the photo is
 * taken a little below that, and the rest is cropped. Pure Kotlin (NightLensTest).
 */
object NightLens {
    /**
     * From this light on (NightHoldLimit.light). Two scenes at 5x on the owner's phone: at 48 the telephoto was fine,
     * at about 80 it lost the detail, and Pixel Camera used its main camera there.
     */
    const val DARK = 55.0

    /** Below the telephoto's magnification, with room for a camera that rounds it. */
    private const val BELOW = 0.97f

    /** Zoomed in further than this past the telephoto, a crop of the main camera has too few pixels left. */
    private const val MOST_PAST = 1.5f

    /** Shorter lenses gather about as much light as the main camera or crop too little to matter. */
    private const val TELEPHOTO = 2f

    /**
     * The zoom ratio to shoot with instead of [zoom] so that the main camera takes the photo, or null to leave it.
     * [lensZoom]: magnification of the lens the viewfinder uses. [light]: null when it isn't known.
     */
    fun mainCameraZoom(zoom: Float, lensZoom: Float?, light: Double?): Float? {
        if (lensZoom == null || light == null || lensZoom < TELEPHOTO || light < DARK) return null
        if (zoom > lensZoom * MOST_PAST) return null
        return minOf(zoom, lensZoom) * BELOW
    }
}

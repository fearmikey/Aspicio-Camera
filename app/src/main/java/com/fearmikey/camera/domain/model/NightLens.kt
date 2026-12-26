package com.fearmikey.camera.domain.model

/**
 * Keeps a zoomed Night photo on the lens the viewfinder shows. In the dark a phone shows 5x as a crop of its
 * main camera, which collects far more light than the telephoto, but a new capture session starts on the
 * telephoto again. The photo then used the main camera's exposure, focus and white balance on another lens
 * (seen on a Pixel 10 Pro XL: orange and out of focus).
 *
 * The camera picks the lens by the zoom ratio, a longer one only from about its own magnification on: the photo is
 * taken below that, and the rest is cropped. Pure Kotlin (NightLensTest).
 */
object NightLens {
    /**
     * How far below the longer lens's magnification. That is worked out from focal length and sensor size, and the
     * camera may change a good deal earlier. It costs no detail: these frames are enlarged from the sensor anyway.
     */
    private const val BELOW = 0.85f

    /** Lenses whose magnifications are closer than this are the same one. */
    private const val SAME = 1.15f

    /**
     * The zoom ratio to shoot with instead of [zoom] so that the viewfinder's lens takes the photo, or null when
     * [zoom] does that already. [lensZoom]: that lens's magnification, null if unknown. [telephotos]: magnifications of the phone's telephotos.
     */
    fun sameLensZoom(zoom: Float, lensZoom: Float?, telephotos: List<Float>): Float? {
        if (lensZoom == null || zoom <= lensZoom) return null
        // A little beyond the zoom too: "5x" can be a lens of 5.2.
        val longer = telephotos.filter { it > lensZoom * SAME && it <= zoom * SAME }.minOrNull() ?: return null
        return (longer * BELOW).coerceIn(lensZoom, zoom)
    }
}

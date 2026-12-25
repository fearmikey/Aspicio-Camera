package com.fearmikey.camera.domain.model

import kotlin.math.abs

/** One lens as a camera lists it, from its Camera2 characteristics (read by ZoomPresets). */
data class ListedLens(
    val id: String,
    /** Focal length (mm) and active sensor diagonal (mm). */
    val focal: Float,
    val diagonal: Float,
    /** SENSOR_INFO_PIXEL_ARRAY_SIZE: the binned size on most high-resolution sensors. */
    val pixels: Long = 0L,
    /** SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION, 0 when the camera doesn't say (Android 12+). */
    val maxPixels: Long = 0L,
)

/**
 * Whether a lens still fills a 12 MP photo at twice its own magnification, because its sensor
 * has about four times the pixels (e.g. 10x on a Pixel Pro's 48 MP 5x telephoto). That 2x is then
 * a lens stop for Zoom Enhance: there is nothing to upscale. Pure Kotlin (SensorCropTest).
 */
object SensorCrop {
    /** Sensors with at least this many pixels hold a full 12 MP in their middle quarter. */
    const val MIN_PIXELS = 40_000_000L

    // A 2x crop has half the diagonal, and loses hardly any pixels.
    private const val HALF_MIN = 0.4f
    private const val HALF_MAX = 0.62f
    private const val MIN_PIXEL_SHARE = 0.7f
    private const val FOCAL_TOLERANCE = 0.05f

    enum class Evidence {
        /** The sensor's own pixel count, binned or at maximum resolution. */
        PIXELS,
        /** The camera lists the lens a second time at half the sensor size with as many pixels. */
        CROP_VARIANT,
        /** Nothing says so: treated as a 12 MP sensor. */
        NONE,
    }

    /**
     * What says that [lens] has a sharp 2x crop. [all]: every lens the camera lists, before
     * the same optics listed twice are merged. SENSOR_INFO_PIXEL_ARRAY_SIZE alone is not enough:
     * by its documentation it describes the default (binned) mode of a high-resolution sensor.
     */
    fun evidence(lens: ListedLens, all: List<ListedLens>): Evidence {
        if (maxOf(lens.pixels, lens.maxPixels) >= MIN_PIXELS) return Evidence.PIXELS
        val variant = all.any {
            it.id != lens.id && abs(it.focal - lens.focal) <= FOCAL_TOLERANCE * lens.focal &&
                it.diagonal / lens.diagonal in HALF_MIN..HALF_MAX &&
                it.pixels > 0 && it.pixels >= MIN_PIXEL_SHARE * lens.pixels
        }
        return if (variant) Evidence.CROP_VARIANT else Evidence.NONE
    }
}

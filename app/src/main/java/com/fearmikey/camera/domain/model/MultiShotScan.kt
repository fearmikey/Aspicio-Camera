package com.fearmikey.camera.domain.model

import kotlin.math.roundToInt
import kotlin.math.sqrt

/** How Page Scan takes a page. Not stored: the app always starts with [SINGLE]. */
enum class ScanShots(val label: String) {
    /** One photo of the page. */
    SINGLE("Single"),

    /** The whole page first, then close-ups that are merged into it for more detail. */
    MULTI("Multi-shot"),
}

/** What became of a close-up. [nativeCode] matches scan::Verdict in ScanMosaic.hpp. */
enum class ShotVerdict(val nativeCode: Int, val hint: String?) {
    MATCHED(0, null),
    NO_MATCH(1, "Couldn't place that one. Get more text in view and hold steady"),
    BLURRED(2, "That one is blurred. Hold steady and try again"),
    TOO_FAR(3, "Move closer to the page"),

    /** Out of memory or storage; not from the native code. */
    FAILED(-1, "Couldn't use that photo. The others are kept"),
}

/**
 * Where a close-up lies on the first photo, as ScanMosaic.cpp found it. [packed] is its result as
 * it came (nativeMatchScanShot) and goes back to the native code when the shots are merged.
 */
class ShotMatch private constructor(val packed: FloatArray) {
    val verdict: ShotVerdict = ShotVerdict.entries.firstOrNull { it.nativeCode == packed[0].toInt() } ?: ShotVerdict.FAILED

    /** Photo pixels per pixel of the first photo. */
    val magnification: Float get() = packed[1]

    /** Share of the compared places that look the same, 0..1. */
    val agreement: Float get() = packed[2]

    /** The close-up shows this part of the first photo (cells row by row, [GRID_COLS] x [GRID_ROWS]). */
    fun covers(cell: Int): Boolean = verdict == ShotVerdict.MATCHED && packed[HEADER + cell].toInt() == CELL_COVERED

    companion object {
        /** Matches scan::GRID_COLS and GRID_ROWS. */
        const val GRID_COLS = 24
        const val GRID_ROWS = 32
        const val CELLS = GRID_COLS * GRID_ROWS

        /** Verdict, magnification, agreement and the 9 numbers of the homography. */
        const val HEADER = 12
        const val PACKED_SIZE = HEADER + 3 * CELLS
        private const val CELL_COVERED = 1

        fun fromNative(packed: FloatArray?): ShotMatch? = if (packed == null || packed.size != PACKED_SIZE) null else ShotMatch(packed)
    }
}

/**
 * The shots of a multi-shot scan: [page], the photo of the whole page that serves as the map, and
 * the close-ups taken so far, oldest first. Immutable, and free of Android types ([Page] is the
 * photo, [Photo] wherever a close-up is kept) so that it is unit tested on the JVM.
 */
data class MultiShotSession<Page, Photo>(val page: Page, val closeUps: List<CloseUp<Photo>> = emptyList()) {

    class CloseUp<Photo>(val photo: Photo, val match: ShotMatch)

    val isFull: Boolean get() = closeUps.size >= MAX_CLOSE_UPS

    /** The session with this close-up, or unchanged if it can't be used. */
    fun offer(photo: Photo, match: ShotMatch): MultiShotSession<Page, Photo> =
        if (match.verdict != ShotVerdict.MATCHED || isFull) this else copy(closeUps = closeUps + CloseUp(photo, match))

    /** Without the last shot; null when that was the photo of the page. */
    fun undo(): MultiShotSession<Page, Photo>? = if (closeUps.isEmpty()) null else copy(closeUps = closeUps.dropLast(1))

    /** Which cells ([ShotMatch.GRID_COLS] x [ShotMatch.GRID_ROWS], row by row) a close-up shows. */
    fun coverage(): BooleanArray = BooleanArray(ShotMatch.CELLS) { cell -> closeUps.any { it.match.covers(cell) } }

    companion object {
        /** Enough for a page at three times the size with generous overlap. */
        const val MAX_CLOSE_UPS = 20
    }
}

/** How large the merged picture may get. */
object MultiShotSize {
    /** About 600 dpi for a Letter or A4 page that fills the picture. */
    const val MAX_PIXELS = 50_000_000L

    /**
     * Pixels the merged picture may have. Memory is needed twice: 4 bytes per pixel and two photos
     * while merging, then twice 4 bytes per pixel while the page is flattened for saving. The app
     * may use its usual share of the phone's memory ([DeviceLimits.MEMORY_SHARE]), and no more
     * than is free right now.
     */
    fun maxPixels(pagePixels: Long, totalRamBytes: Long, freeBytes: Long): Long {
        val photo = pagePixels * 4
        val share = if (totalRamBytes <= 0) Long.MAX_VALUE else totalRamBytes / DeviceLimits.MEMORY_SHARE - DeviceLimits.APP_MB * MB - photo
        val budget = minOf(share, freeBytes, MAX_PIXELS * 100)
        val merging = (budget - 2 * photo - WORK_MB * MB) / 4
        val saving = (budget - WORK_MB * MB) / 8
        return minOf(merging, saving, MAX_PIXELS)
    }

    /** The phone has the memory for a merged picture that is clearly larger than one photo (4 GB and up do). */
    fun worthwhile(totalRamBytes: Long): Boolean = maxPixels(PHOTO_PIXELS, totalRamBytes, Long.MAX_VALUE) >= PHOTO_PIXELS * 1.3

    /**
     * Size of the merged picture for a [width] x [height] photo of the page: as much larger as the
     * closest close-up shows it, within [maxPixels]. Null when there isn't even room for the
     * photo's own size.
     */
    fun of(width: Int, height: Int, magnifications: List<Float>, maxPixels: Long): Pair<Int, Int>? {
        val pixels = width.toLong() * height
        if (maxPixels < pixels || pixels <= 0) return null
        val wanted = (magnifications.maxOrNull() ?: 1f).toDouble().coerceAtLeast(1.0)
        val scale = minOf(wanted, sqrt(maxPixels.toDouble() / pixels))
        // Rounded down so the budget holds.
        return if (scale == wanted) (width * scale).roundToInt() to (height * scale).roundToInt() else (width * scale).toInt() to (height * scale).toInt()
    }

    private const val MB = 1L shl 20

    /** A scan's photo (CameraXProvider.SCAN_MAX_PIXELS). */
    private const val PHOTO_PIXELS = 12_600_000L

    /** Strips, grids and light maps of the merge and the looks. */
    private const val WORK_MB = 60
}

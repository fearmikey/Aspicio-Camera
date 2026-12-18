package com.fearmikey.camera.data.engine.processing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.Canvas
import android.graphics.Gainmap
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import com.fearmikey.camera.domain.model.JpegIcc
import com.fearmikey.camera.domain.model.PhotoColor
import java.io.ByteArrayOutputStream

/**
 * Keeps a photo's color tagging and Ultra HDR gain map through the app's own processing
 * (see [PhotoColor]). Bitmaps made by native code, the GPU or a network start out as untagged
 * sRGB without a gain map: [carry] gives them the source's color space and gain map. Only use it
 * when the output shows the same framing as the source (binning, Zoom Enhance). Geometric steps
 * on a photo that may have a gain map go through [transformed]: Bitmap.createBitmap(source, ...,
 * matrix, ...) carries the map on Android 14+ too, but draws the base through the gain-map shader,
 * which took ~9 s more per 12 MP photo on the emulator.
 */
object ImageTags {
    private const val TAG = "ImageTags"

    val displayP3: ColorSpace by lazy { ColorSpace.get(ColorSpace.Named.DISPLAY_P3) }
    private val srgb: ColorSpace by lazy { ColorSpace.get(ColorSpace.Named.SRGB) }

    /** Decode options for camera JPEGs: ARGB_8888 in the JPEG's own color space (P3 stays P3). */
    fun decodeOptions(): BitmapFactory.Options = BitmapFactory.Options().apply {
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }

    /**
     * Tags [bitmap] with [colorSpace] when it is still untagged sRGB, which is what a decoder,
     * native code or the GPU leave on pixels they didn't convert. The pixels are not changed.
     */
    fun tag(bitmap: Bitmap, colorSpace: ColorSpace?) {
        if (colorSpace == null || colorSpace == srgb || bitmap.config != Bitmap.Config.ARGB_8888) return
        val current = bitmap.colorSpace
        if (current != null && current != srgb) return
        try {
            bitmap.setColorSpace(colorSpace)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Couldn't tag ${colorSpace.name}: ${e.message}")
        }
    }

    /**
     * A decoded camera JPEG, tagged the way its pixels are stored: a JPEG holds gamma-encoded
     * values, so a profile claiming a linear transfer (the Android 14 emulator's Ultra HDR JPEGs
     * carry one, described as "sRGB Transfer") is read as sRGB, or Display P3 for a wide gamut.
     * Otherwise processed copies would inherit the linear tag and look washed out. Returns [bitmap].
     */
    fun normalizeDecoded(bitmap: Bitmap): Bitmap {
        val cs = bitmap.colorSpace as? ColorSpace.Rgb ?: return bitmap
        val t = cs.transferParameters ?: return bitmap
        // y = (a*x + b)^g above d, c*x + f below (+ e): linear when both pieces are the identity.
        val linear = t.g == 1.0 && t.a == 1.0 && t.b == 0.0 && t.e == 0.0 && t.f == 0.0 && (t.d == 0.0 || t.c == 1.0)
        if (!linear || bitmap.config != Bitmap.Config.ARGB_8888) return bitmap
        val target = if (cs.isWideGamut) displayP3 else srgb
        try {
            bitmap.setColorSpace(target)
            Log.w(TAG, "Camera JPEG tagged with a linear profile (${cs.name}); read as ${target.name}")
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Couldn't retag ${cs.name}: ${e.message}")
        }
        return bitmap
    }

    /** Logcat summary of a decoded frame: color space and gain map (one line per capture). */
    fun describe(bitmap: Bitmap): String {
        val map = if (hasGainmap(bitmap)) bitmap.gainmap?.gainmapContents else null
        return "${bitmap.width}x${bitmap.height} ${bitmap.colorSpace?.name ?: "no color space"}, " +
            if (map != null) "gain map ${map.width}x${map.height}" else "no gain map"
    }

    /** [to] gets [from]'s color space (if [to] is untagged) and, on Android 14+, its gain map. */
    fun carry(from: Bitmap, to: Bitmap) {
        if (from === to) return
        tag(to, from.colorSpace)
        if (Build.VERSION.SDK_INT >= PhotoColor.MIN_SDK) carryGainmap(from, to)
    }

    /**
     * Bitmap.createBitmap([source], [x], [y], [width], [height], [matrix], [filter]) that keeps
     * [source]'s gain map without drawing the base through the gain-map shader: the base is
     * transformed on its own and the map gets the same transform at its own scale (as the
     * platform does). May return [source] itself, like createBitmap. [source] keeps its map.
     */
    fun transformed(source: Bitmap, x: Int, y: Int, width: Int, height: Int, matrix: Matrix?, filter: Boolean): Bitmap {
        if (!hasGainmap(source)) return Bitmap.createBitmap(source, x, y, width, height, matrix, filter)
        return transformedWithGainmap(source, x, y, width, height, matrix, filter)
    }

    @RequiresApi(34)
    private fun transformedWithGainmap(source: Bitmap, x: Int, y: Int, width: Int, height: Int, matrix: Matrix?, filter: Boolean): Bitmap {
        val gainmap = source.gainmap ?: return Bitmap.createBitmap(source, x, y, width, height, matrix, filter)
        source.gainmap = null
        val out = try {
            Bitmap.createBitmap(source, x, y, width, height, matrix, filter)
        } finally {
            if (!source.isRecycled) source.gainmap = gainmap
        }
        if (out === source) return out
        val contents = gainmap.gainmapContents
        val sx = contents.width.toFloat() / source.width
        val sy = contents.height.toFloat() / source.height
        val dst = RectF(0f, 0f, width.toFloat(), height.toFloat())
        val device = RectF(dst).also { matrix?.mapRect(it) }
        val mapW = Math.round(out.width * sx)
        val mapH = Math.round(out.height * sy)
        if (mapW <= 0 || mapH <= 0) return out
        val map = if (contents.config == Bitmap.Config.ALPHA_8) {
            Bitmap.createBitmap(mapW, mapH, Bitmap.Config.ALPHA_8)
        } else {
            Bitmap.createBitmap(mapW, mapH, Bitmap.Config.ARGB_8888)
        }
        Canvas(map).apply {
            scale(sx, sy)
            translate(-device.left, -device.top)
            matrix?.let { concat(it) }
            val src = Rect((x * sx).toInt(), (y * sy).toInt(), ((x + width) * sx).toInt(), ((y + height) * sy).toInt())
            drawBitmap(contents, src, dst, Paint().apply { isFilterBitmap = filter })
            setBitmap(null)
        }
        out.gainmap = copyOf(gainmap, map)
        return out
    }

    /** True when [bitmap] carries an Ultra HDR gain map (always false before Android 14). */
    fun hasGainmap(bitmap: Bitmap): Boolean =
        Build.VERSION.SDK_INT >= PhotoColor.MIN_SDK && bitmap.hasGainmap()

    /** Removes [bitmap]'s gain map, e.g. before its pixels are changed in a way the map can't follow. */
    fun dropGainmap(bitmap: Bitmap) {
        if (hasGainmap(bitmap)) bitmap.gainmap = null
    }

    /**
     * A gain map is applied in normalized coordinates (decoders stretch it over the base image),
     * so a photo with the same framing takes the source's map at its own resolution. The contents
     * are copied so recycling [from] can't take them along.
     */
    @RequiresApi(34)
    private fun carryGainmap(from: Bitmap, to: Bitmap) {
        val source = from.gainmap ?: return
        val contents = source.gainmapContents
        val copy = contents.copy(contents.config ?: Bitmap.Config.ALPHA_8, false) ?: return
        to.gainmap = copyOf(source, copy)
    }

    /** A gain map with [source]'s metadata and [contents] (Gainmap(Gainmap, Bitmap) is Android 15+). */
    @RequiresApi(34)
    fun copyOf(source: Gainmap, contents: Bitmap): Gainmap = Gainmap(contents).apply {
        source.ratioMin.let { setRatioMin(it[0], it[1], it[2]) }
        source.ratioMax.let { setRatioMax(it[0], it[1], it[2]) }
        source.gamma.let { setGamma(it[0], it[1], it[2]) }
        source.epsilonSdr.let { setEpsilonSdr(it[0], it[1], it[2]) }
        source.epsilonHdr.let { setEpsilonHdr(it[0], it[1], it[2]) }
        displayRatioForFullHdr = source.displayRatioForFullHdr
        minDisplayRatioForHdrTransition = source.minDisplayRatioForHdrTransition
    }

    /**
     * The Display P3 ICC profile as JPEG APP2 segments, taken once from the platform's own
     * encoder (a tiny P3 bitmap compressed to JPEG), so no profile file ships with the app.
     */
    val displayP3IccSegments: List<ByteArray> by lazy {
        val probe = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888, false, displayP3)
        val bytes = ByteArrayOutputStream().use { out ->
            probe.compress(Bitmap.CompressFormat.JPEG, 90, out)
            out.toByteArray()
        }
        probe.recycle()
        JpegIcc.iccSegments(bytes).also { if (it.isEmpty()) Log.w(TAG, "The JPEG encoder wrote no ICC profile for Display P3") }
    }

    /**
     * Camera JPEG bytes from a Display P3 session with the Display P3 profile: the pixels are P3
     * by the session's contract, so a missing profile (read as sRGB) or an sRGB one is replaced.
     */
    fun ensureDisplayP3Profile(jpeg: ByteArray): ByteArray = JpegIcc.withIccSegments(jpeg, displayP3IccSegments)
}

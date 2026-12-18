package com.fearmikey.camera.data.repository

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import com.fearmikey.camera.domain.model.JpegSplice
import com.fearmikey.camera.domain.model.UnderwaterColor
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Underwater mode's photo fallback, for cameras that can't take the underwater white balance
 * themselves (UnderwaterOptions): corrects a saved JPEG in place with [UnderwaterColor.restore]
 * and keeps its EXIF, XMP and ICC profile ([JpegSplice.replaceImage]). Photos that carry more
 * than one image (a gain map, a depth photo's items, an MPF index) are left as shot, since
 * rewriting the primary would break the rest. Runs off the main thread.
 */
class UnderwaterPhoto(private val context: Context) {

    /** Returns true when the photo at [uri] was corrected. Never throws. */
    fun restore(uri: Uri): Boolean {
        val started = SystemClock.elapsedRealtime()
        return try {
            val resolver = context.contentResolver
            val original = resolver.openInputStream(uri)?.use { it.readBytes() } ?: return false
            if (JpegSplice.hasExtraImages(original)) {
                Log.i(TAG, "Underwater: photo left as shot (it carries a gain map or other images)")
                return false
            }
            // Measure on a small copy, correct the full picture in strips (no second full-size buffer).
            val small = BitmapFactory.decodeByteArray(original, 0, original.size, BitmapFactory.Options().apply { inSampleSize = 8 })
                ?: return false
            val smallPixels = IntArray(small.width * small.height).also { small.getPixels(it, 0, small.width, 0, 0, small.width, small.height) }
            small.recycle()
            val adjustment = UnderwaterColor.measure(smallPixels)
            val bitmap = BitmapFactory.decodeByteArray(
                original, 0, original.size,
                BitmapFactory.Options().apply { inMutable = true; inPreferredConfig = Bitmap.Config.ARGB_8888 },
            ) ?: return false
            val w = bitmap.width
            val strip = IntArray(w * STRIP_ROWS)
            var y = 0
            while (y < bitmap.height) {
                val rows = minOf(STRIP_ROWS, bitmap.height - y)
                bitmap.getPixels(strip, 0, w, 0, y, w, rows)
                val part = if (rows == STRIP_ROWS) strip else strip.copyOf(w * rows)
                UnderwaterColor.restore(part, adjustment)
                bitmap.setPixels(part, 0, w, 0, y, w, rows)
                y += rows
            }
            val encoded = ByteArrayOutputStream(original.size).also { bitmap.compress(Bitmap.CompressFormat.JPEG, QUALITY, it) }.toByteArray()
            bitmap.recycle()
            val out = JpegSplice.replaceImage(original, encoded) ?: return false
            try {
                resolver.openOutputStream(uri, "wt")?.use { it.write(out) } ?: return false
            } catch (e: Exception) {
                resolver.openOutputStream(uri, "wt")?.use { it.write(original) }
                throw e
            }
            Log.i(
                TAG,
                String.format(
                    Locale.US,
                    "Underwater: photo corrected in the app (red from green %.1f, gains R %.2f G %.2f B %.2f) in %d ms",
                    adjustment.redFromGreen, adjustment.gains[0], adjustment.gains[1], adjustment.gains[2],
                    SystemClock.elapsedRealtime() - started,
                )
            )
            true
        } catch (e: Throwable) { // also OutOfMemoryError: the photo stays as shot
            Log.w(TAG, "Underwater: photo left as shot: ${e.message}")
            false
        }
    }

    private companion object {
        const val TAG = "UnderwaterPhoto"
        const val STRIP_ROWS = 256
        const val QUALITY = 95
    }
}

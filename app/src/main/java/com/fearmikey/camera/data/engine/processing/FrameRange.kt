package com.fearmikey.camera.data.engine.processing

import android.media.Image
import android.os.Build
import android.util.Log
import com.fearmikey.camera.domain.model.YuvRange
import java.util.Locale

private fun Image.dataSpaceOrNull(): Int? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) dataSpace else null

/** Whether this YUV frame's values run from 0 to 255 ([YuvRange]). */
fun Image.isFullRange(): Boolean = YuvRange.isFull(dataSpaceOrNull())

/** [isFullRange] for the frames of one burst; logs their data space once. */
class FrameRange(private val label: String) {
    private var logged = false

    fun isFull(image: Image): Boolean {
        val full = image.isFullRange()
        if (!logged) {
            logged = true
            val dataSpace = image.dataSpaceOrNull()
            Log.i(TAG, "$label: YUV data space ${dataSpace?.let { "0x%x".format(Locale.US, it) } ?: "not reported"}, ${if (full) "full" else "limited"} range")
        }
        return full
    }

    private companion object {
        const val TAG = "FrameRange"
    }
}

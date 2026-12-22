package com.fearmikey.camera.data.engine.stabilizer

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.util.Log
import com.fearmikey.camera.domain.stabilizer.FrameView
import com.fearmikey.camera.domain.stabilizer.PanStabilizer
import java.io.File
import java.io.Writer
import java.util.Locale
import java.util.zip.GZIPOutputStream

/**
 * What the stabilizer saw and did in one clip, for tuning it offline (tools/pan-harness). Written
 * only by debuggable builds, into the app's private cache (never backed up); nothing leaves the phone unless the
 * user shares it (Settings, debug builds). Holds motion, timing and lens data, the phone model and
 * Android version, and the clip's file name: no location, picture or sound.
 *
 * Lines: G nanos x y z (rad/s, device axes) | F nanos exposure skew focalPx firstRow rowSpan zoom
 * lens lensStill | P nanos camera(3) shown(3) applied known (radians; picture right, down, forward).
 */
internal class ClipTrace private constructor(private val out: Writer, val file: File) {
    private var open = true

    fun gyro(nanos: Long, x: Float, y: Float, z: Float) = line { "G $nanos $x $y $z" }

    fun frame(v: FrameView) = line {
        "F ${v.startNanos} ${v.exposureNanos} ${v.skewNanos} ${n(v.focalPx)} ${n(v.firstRow)} ${n(v.rowSpan)} ${v.zoom} ${v.lens ?: "-"} ${v.lensStill}"
    }

    fun drawn(d: PanStabilizer.Drawn) = line {
        "P ${d.nanos} ${d.camera.joinToString(" ", transform = ::n)} ${d.shown.joinToString(" ", transform = ::n)} ${n(d.applied)} ${d.known}"
    }

    fun note(text: String) = line { "# $text" }

    private fun n(v: Double) = String.format(Locale.ROOT, "%.7g", v)

    @Synchronized
    private fun line(text: () -> String) {
        if (!open) return
        try {
            out.write(text())
            out.write("\n")
        } catch (e: Exception) {
            Log.w(TAG, "Test data stopped: ${e.message}")
            close()
        }
    }

    @Synchronized
    fun close() {
        if (!open) return
        open = false
        runCatching { out.close() }
    }

    companion object {
        private const val TAG = "SmoothPan"
        private const val KEEP = 10

        fun enabled(context: Context): Boolean =
            context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

        private fun folder(context: Context) = File(context.cacheDir, "smooth_pan")

        /** Newest first. */
        fun files(context: Context): List<File> =
            folder(context).listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()

        /** A trace for the clip [name], or null in release builds and when the file can't be made. */
        fun start(context: Context, name: String): ClipTrace? {
            if (!enabled(context)) return null
            return try {
                val dir = folder(context).apply { mkdirs() }
                files(context).drop(KEEP - 1).forEach { it.delete() }
                val file = File(dir, name.substringBeforeLast('.') + ".smoothpan.gz")
                ClipTrace(GZIPOutputStream(file.outputStream()).bufferedWriter(), file).apply {
                    note("smooth pan 1, ${Build.MODEL}, Android ${Build.VERSION.SDK_INT}, clip $name")
                }
            } catch (e: Exception) {
                Log.w(TAG, "No test data for this clip: ${e.message}")
                null
            }
        }
    }
}

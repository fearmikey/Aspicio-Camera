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
 * How the phone moved and what its camera reported during one video clip, and with the app stabilizer what
 * that did, to look into stabilization offline (tools/pan-harness). Written for every clip, but only by debuggable builds, into the app's private cache (never backed up); nothing leaves the phone unless the
 * user shares it (Settings, debug builds). Holds motion, timing and lens data, the phone model and
 * Android version, and the clip's file name: no location, picture or sound.
 *
 * Lines: G nanos x y z (rad/s, device axes) | F nanos exposure skew focalPx firstRow rowSpan zoom
 * lens lensStill, then what focalPx was chosen from: focalActive focalNominal focalMain source
 * focalMm opticalMode electronicMode opticalAsked electronicAsked iso boost | P nanos camera(3) shown(3) applied known (radians; picture
 * right, down, forward) estimated hold | T nanos wallNanos latchUs copyUs planUs drawUs (GL thread, per camera frame) | M from to dx dy turn blocks followed shrunk (guided calibration) | D nanos (sent straight through) | # phase NAME nanos.
 * tools/pan-harness/verdict.py reads it.
 */
internal class ClipTrace private constructor(private val out: Writer, val file: File) {
    private var open = true

    fun gyro(nanos: Long, x: Float, y: Float, z: Float) = line { "G $nanos $x $y $z" }

    fun frame(v: FrameView) = line {
        "F ${v.startNanos} ${v.exposureNanos} ${v.skewNanos} ${n(v.focalPx)} ${n(v.firstRow)} ${n(v.rowSpan)} ${v.zoom} ${v.lens ?: "-"} ${v.lensStill}" +
            (v.report?.let { r -> " ${n(r.focalActive)} ${n(r.focalNominal)} ${n(r.focalMain)} ${r.source} ${r.focalMm ?: "-"} ${r.opticalMode ?: "-"} ${r.electronicMode ?: "-"} ${r.opticalAsked ?: "-"} ${r.electronicAsked ?: "-"} ${r.iso ?: "-"} ${r.boost ?: "-"}" } ?: "")
    }

    fun drawn(d: PanStabilizer.Drawn) = line {
        "P ${d.nanos} ${d.camera.joinToString(" ", transform = ::n)} ${d.shown.joinToString(" ", transform = ::n)} ${n(d.applied)} ${d.known} ${d.view?.estimated ?: true} ${n(d.hold)}"
    }

    /** The GL thread's work for the camera frame of [nanos], begun at [wall]: fetching it, copying it, planning, drawing. */
    fun timing(nanos: Long, wall: Long, latch: Long, copy: Long, plan: Long, draw: Long) =
        line { "T $nanos $wall ${latch / 1000} ${copy / 1000} ${plan / 1000} ${draw / 1000}" }

    /** How far the picture moved between two small frames of the guided calibration, small pixels; [blocks] with detail. */
    fun moved(from: Long, to: Long, dx: Float, dy: Float, turn: Float, blocks: Int, followed: Boolean, shrunk: Double) =
        line { "M $from $to $dx $dy $turn $blocks $followed ${n(shrunk)}" }

    fun direct(nanos: Long) = line { "D $nanos" }

    /** The phone's lenses, and how late its gyro is taken to be. */
    fun phone(lenses: List<String>, gyroLateNanos: Long) {
        lenses.forEach(::note)
        note("gyro late ${gyroLateNanos / 1e6} ms")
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
        private const val TAG = "AppStabilizer"
        private const val KEEP = 10

        fun enabled(context: Context): Boolean =
            context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

        private fun folder(context: Context) = File(context.cacheDir, "app_stabilizer")

        /** Newest first. */
        fun files(context: Context): List<File> =
            folder(context).listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()

        /** A trace for the clip [name], or null in release builds and when the file can't be made. */
        fun start(context: Context, name: String, setting: String): ClipTrace? {
            if (!enabled(context)) return null
            return try {
                val dir = folder(context).apply { mkdirs() }
                files(context).drop(KEEP - 1).forEach { it.delete() }
                val file = File(dir, name.substringBeforeLast('.') + ".stabilizer.gz")
                ClipTrace(GZIPOutputStream(file.outputStream()).bufferedWriter(), file).apply {
                    note("stabilizer 3, ${Build.MODEL}, Android ${Build.VERSION.SDK_INT}, clip $name, setting $setting")
                }
            } catch (e: Exception) {
                Log.w(TAG, "No test data for this clip: ${e.message}")
                null
            }
        }
    }
}

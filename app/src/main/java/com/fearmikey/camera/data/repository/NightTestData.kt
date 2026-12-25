package com.fearmikey.camera.data.repository

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CaptureResult
import android.media.Image
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import com.fearmikey.camera.BuildConfig
import com.fearmikey.camera.data.engine.processing.isFullRange
import com.fearmikey.camera.domain.model.NightTestZip
import com.fearmikey.camera.domain.model.UserPreferences
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Settings > Advanced > "Save Night test data" (debug builds only): everything needed to repeat a
 * Night photo on a desktop, as one zip in Download/Aspicio ([NightTestZip]). [start] returns null
 * in release builds and while the setting is off, so an ordinary capture does nothing here.
 *
 * Nothing in here may cost the photo: a frame is only copied on the camera thread, everything else
 * runs on a thread of its own, and any failure (out of memory, disk full) just ends the recording.
 * The place a photo was taken at is never written.
 */
class NightTestData private constructor(private val context: Context, private val width: Int, private val height: Int) {
    private val startedMs = SystemClock.elapsedRealtime()
    private val name = "night_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    private val temp = File(context.cacheDir, "$name.zip.tmp")
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "NightTestData").apply { priority = Thread.MIN_PRIORITY } }
    private val room = Semaphore(BUFFERS)
    private val buffers = ArrayDeque<ByteArray>()
    private val info = StringBuilder()
    private var zip: NightTestZip? = null // worker thread
    private var frames = 0
    private var waitedMs = 0L
    @Volatile private var failed = false

    /** Frames still to come after the ones already here, for sharing out the space. */
    @Volatile var expectedFrames = 16

    init {
        note("Aspicio Camera ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}), Night test data, format 1")
        note("device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}), Android ${Build.VERSION.RELEASE}, build ${Build.ID}")
        value("width", width)
        value("height", height)
        onWorker { zip = NightTestZip(temp, width, height, ::jpeg) }
    }

    /** A line for people. */
    fun note(text: String) = synchronized(info) { info.append(text).append('\n'); Unit }

    /** A line replay.py reads. */
    fun value(key: String, value: Any?) = note("replay.$key=$value")

    /** Time since the capture started. */
    fun event(text: String) = note("${SystemClock.elapsedRealtime() - startedMs} ms: $text")

    /** Copies a frame the merge is about to get. Doesn't close it. */
    fun frame(image: Image) {
        val index = frames++
        if (failed) return
        if (index == 0) {
            value("full_range", if (image.isFullRange()) 1 else 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) note("data space 0x%x".format(image.dataSpace))
        }
        guarded("frame $index") {
            val waitFrom = SystemClock.elapsedRealtime()
            if (!room.tryAcquire(MAX_WAIT_MS, TimeUnit.MILLISECONDS)) {
                note("frame.$index: left out, still writing the ones before")
                return
            }
            waitedMs += SystemClock.elapsedRealtime() - waitFrom
            var handedOver = false
            try {
                val data = synchronized(buffers) { buffers.removeFirstOrNull() } ?: ByteArray(NightTestZip.i420Size(width, height))
                val timestamp = image.timestamp
                val (y, u, v) = image.planes
                NightTestZip.pack(y.buffer, u.buffer, v.buffer, y.rowStride, u.rowStride, u.pixelStride, width, height, data)
                val remaining = (expectedFrames - index).coerceAtLeast(1)
                handedOver = onWorker {
                    try {
                        zip?.let { note("frame.$index: timestamp $timestamp, ${it.addFrame(index, data, remaining)}") }
                    } finally {
                        synchronized(buffers) { buffers.addLast(data) }
                        room.release()
                    }
                }
            } finally {
                if (!handedOver) room.release()
            }
        }
    }

    /** The camera's own account of a frame. */
    fun result(label: String, result: CaptureResult) = guarded("result") {
        note(
            "$label: " + listOf(
                "timestamp" to result[CaptureResult.SENSOR_TIMESTAMP],
                "exposure_ns" to result[CaptureResult.SENSOR_EXPOSURE_TIME],
                "iso" to result[CaptureResult.SENSOR_SENSITIVITY],
                "boost" to result[CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST],
                "frame_ns" to result[CaptureResult.SENSOR_FRAME_DURATION],
                "readout_ns" to result[CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW],
                "lens" to result[CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID],
                "focal_mm" to result[CaptureResult.LENS_FOCAL_LENGTH],
                "aperture" to result[CaptureResult.LENS_APERTURE],
                "zoom" to result[CaptureResult.CONTROL_ZOOM_RATIO],
                "crop" to result[CaptureResult.SCALER_CROP_REGION],
                "focus_dpt" to result[CaptureResult.LENS_FOCUS_DISTANCE],
                "lens_state" to result[CaptureResult.LENS_STATE],
                "af_mode" to result[CaptureResult.CONTROL_AF_MODE],
                "af_state" to result[CaptureResult.CONTROL_AF_STATE],
                "ae_mode" to result[CaptureResult.CONTROL_AE_MODE],
                "ae_state" to result[CaptureResult.CONTROL_AE_STATE],
                "ois" to result[CaptureResult.LENS_OPTICAL_STABILIZATION_MODE],
                "noise_reduction" to result[CaptureResult.NOISE_REDUCTION_MODE],
                "edge" to result[CaptureResult.EDGE_MODE],
                "tonemap" to result[CaptureResult.TONEMAP_MODE],
                "black" to result[CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL]?.joinToString("/"),
                "noise_profile" to result[CaptureResult.SENSOR_NOISE_PROFILE]?.joinToString("/") { "%.3g,%.3g".format(Locale.US, it.first, it.second) },
            ).filter { it.second != null }.joinToString(" ") { (key, value) -> "$key=$value" }
        )
    }

    /** Brightness of a test frame: mean and percentiles of its 8-bit luma. */
    fun histogram(label: String, histogram: IntArray) = guarded("histogram") {
        val total = histogram.sumOf { it.toLong() }.coerceAtLeast(1)
        var seen = 0L
        val shares = listOf(0.01, 0.1, 0.5, 0.9, 0.95, 0.99, 0.999)
        val levels = IntArray(shares.size) { -1 }
        histogram.forEachIndexed { level, count ->
            seen += count
            shares.forEachIndexed { i, share -> if (levels[i] < 0 && seen >= share * total) levels[i] = level }
        }
        val mean = histogram.withIndex().sumOf { (level, count) -> level.toDouble() * count } / total
        note("$label: mean %.2f, ".format(Locale.US, mean) + shares.indices.joinToString { "p%s %d".format(Locale.US, (shares[it] * 100).toString(), levels[it]) })
    }

    /** The finished photo; it carries no EXIF here. */
    fun photo(bitmap: Bitmap) = guarded("photo") {
        val bytes = ByteArrayOutputStream(1 shl 21).also { bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it) }.toByteArray()
        onWorker { zip?.add("photo.jpg", bytes) }
    }

    /** Before the merge needs its memory: waits (briefly) until the frames are written. */
    fun drain() = guarded("drain") {
        if (room.tryAcquire(BUFFERS, DRAIN_MS, TimeUnit.MILLISECONDS)) room.release(BUFFERS)
        synchronized(buffers) { buffers.clear() }
    }

    /** Ends the recording and saves it. Safe to call more than once. */
    fun finish() {
        if (worker.isShutdown) return
        guarded("finish") {
            event("done; the camera waited $waitedMs ms for this recording")
            onWorker(::publish)
        }
        worker.shutdown()
    }

    private fun publish() {
        val open = zip ?: return
        zip = null
        open.use { it.add("info.txt", synchronized(info) { info.toString() }.toByteArray()) }
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.zip")
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IllegalStateException("no place in $FOLDER")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IllegalStateException("can't write to $FOLDER")
            out.use { to -> temp.inputStream().use { it.copyTo(to, 1 shl 16) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        Log.i(TAG, "Saved $FOLDER/$name.zip, ${temp.length()} bytes")
        temp.delete()
        toast("Night test data saved: $FOLDER/$name.zip")
    }

    private fun jpeg(nv21: ByteArray, quality: Int): ByteArray = ByteArrayOutputStream(1 shl 21).also {
        YuvImage(nv21, ImageFormat.NV21, width, height, null).compressToJpeg(Rect(0, 0, width, height), quality, it)
    }.toByteArray()

    private fun onWorker(block: () -> Unit): Boolean {
        if (worker.isShutdown) return false
        worker.execute { if (!failed) guarded("writing", block) }
        return true
    }

    // Throwable: also out of memory. The photo goes on without the recording.
    private inline fun guarded(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            Log.w(TAG, "Night test data given up ($what)", e)
            if (!failed) {
                failed = true
                toast("Night test data could not be saved")
            }
            synchronized(buffers) { buffers.clear() }
            runCatching {
                worker.execute {
                    runCatching { zip?.close() }
                    zip = null
                    temp.delete()
                }
            }
        }
    }

    private fun toast(text: String) {
        Handler(Looper.getMainLooper()).post { runCatching { Toast.makeText(context.applicationContext, text, Toast.LENGTH_LONG).show() } }
    }

    companion object {
        private const val TAG = "NightTestData"
        private const val FOLDER = "Download/Aspicio"
        /** Frames held in memory at once (19 MB each at 12 MP). */
        private const val BUFFERS = 2
        private const val MAX_WAIT_MS = 1_500L
        private const val DRAIN_MS = 5_000L
        /** The zip exists twice for a moment. */
        private const val SPACE_NEEDED = 200_000_000L

        fun start(context: Context, prefs: UserPreferences, width: Int, height: Int): NightTestData? {
            if (!BuildConfig.DEBUG || !prefs.nightTestData) return null
            return try {
                // Left behind if the app was closed while writing.
                context.cacheDir.listFiles { f -> f.name.startsWith("night_") && f.name.endsWith(".zip.tmp") }?.forEach { it.delete() }
                if (StatFs(context.cacheDir.path).availableBytes < SPACE_NEEDED) {
                    Log.w(TAG, "Not enough storage for Night test data")
                    null
                } else {
                    NightTestData(context, width, height)
                }
            } catch (e: Throwable) {
                Log.w(TAG, "No Night test data", e)
                null
            }
        }
    }
}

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
import com.fearmikey.camera.BackgroundSaveService
import com.fearmikey.camera.BuildConfig
import com.fearmikey.camera.data.engine.processing.isFullRange
import com.fearmikey.camera.domain.model.NightTestSeries
import com.fearmikey.camera.domain.model.NightTestZip
import com.fearmikey.camera.domain.model.UserPreferences
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Settings > Advanced > "Save Night test data" (debug builds only): everything needed to repeat a
 * Night photo on a desktop, as one zip in Download/Aspicio ([NightTestZip]). [start] returns null
 * in release builds and while the setting is off, so an ordinary capture does nothing here.
 *
 * Nothing in here may cost the photo or slow it down much: until it is saved, frames are only copied
 * to a file as they are. Compressing them starts after that ([finish]), on a thread of its own: next to
 * the merge it made a capture of 5 s take 13 s on the owner's phone. Any failure (out of memory, disk
 * full) just ends the recording.
 * Packing goes on for a while after the photo is saved. [BackgroundSaveService] keeps the process running
 * until then: Android stops an app a few seconds after another one covers it.
 * The place a photo was taken at is never written.
 */
class NightTestData private constructor(private val context: Context, private val width: Int, private val height: Int) {
    private val startedMs = SystemClock.elapsedRealtime()
    private val name = "night_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    private val temp = File(context.cacheDir, "$name.zip.tmp")
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "NightTestData").apply { priority = Thread.MIN_PRIORITY } }
    private val raw = File(context.cacheDir, "$name.raw.tmp")
    private var rawOut: java.io.FileOutputStream? = null
    private var buffer: ByteArray? = null
    private val timestamps = ArrayList<Long>()
    private val seriesRaw = File(context.cacheDir, "$name.series.raw.tmp")
    private var seriesOut: java.io.FileOutputStream? = null
    private var seriesCrops: List<Pair<String, NightTestSeries.Crop>> = emptyList()
    private val seriesEntries = ArrayList<String>()
    private val info = StringBuilder()
    private var zip: NightTestZip? = null // worker thread
    private var copyMs = 0L
    @Volatile private var failed = false

    init {
        synchronized(open) { open += name }
        BackgroundSaveService.acquire(context)
        note("Aspicio Camera ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}), Night test data, format 2")
        note("device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}), Android ${Build.VERSION.RELEASE}, build ${Build.ID}")
        value("width", width)
        value("height", height)
    }

    /** A line for people. */
    fun note(text: String) = synchronized(info) { info.append(text).append('\n'); Unit }

    /** A line replay.py reads. */
    fun value(key: String, value: Any?) = note("replay.$key=$value")

    /** Time since the capture started. */
    fun event(text: String) = note("${SystemClock.elapsedRealtime() - startedMs} ms: $text")

    /** Copies a frame the merge is about to get. Doesn't close it. */
    fun frame(image: Image) {
        if (failed) return
        guarded("frame ${timestamps.size}") {
            val from = SystemClock.elapsedRealtime()
            if (timestamps.isEmpty()) {
                value("full_range", if (image.isFullRange()) 1 else 0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) note("data space 0x%x".format(Locale.US, image.dataSpace))
            }
            val data = buffer ?: ByteArray(NightTestZip.i420Size(width, height)).also { buffer = it }
            val (y, u, v) = image.planes
            NightTestZip.pack(y.buffer, u.buffer, v.buffer, y.rowStride, u.rowStride, u.pixelStride, width, height, data)
            (rawOut ?: raw.outputStream().also { rawOut = it }).write(data)
            timestamps += image.timestamp
            copyMs += SystemClock.elapsedRealtime() - from
        }
    }

    /**
     * The picture of a [NightTestSeries] step: only two crops of it, the middle and the place with the most
     * detail in the photo's last frame. Doesn't close [image].
     */
    fun seriesPicture(index: Int, step: NightTestSeries.Step, image: Image, result: CaptureResult, arrived: Boolean, tookMs: Long) {
        if (failed) return
        guarded("series $index") {
            val out = seriesOut ?: seriesRaw.outputStream().also {
                seriesOut = it
                val last = buffer
                seriesCrops = listOfNotNull(
                    "center" to NightTestSeries.centerCrop(width, height),
                    last?.let { luma -> "detail" to NightTestSeries.detailCrop(luma, width, height) },
                )
                seriesCrops.forEach { (name, c) -> value("series_crop.$name", "${c.x},${c.y},${c.width},${c.height}") }
            }
            val (y, u, v) = image.planes
            for ((name, crop) in seriesCrops) {
                out.write(NightTestZip.packCrop(y.buffer, u.buffer, v.buffer, y.rowStride, u.rowStride, u.pixelStride, crop))
                seriesEntries += "series_%02d_%s.i420d".format(Locale.US, index, name)
            }
            value(
                "series.%02d".format(Locale.US, index),
                "kind=${step.kind.name.lowercase()} label=${step.label} wanted_dpt=${step.focus} focus_dpt=${result[CaptureResult.LENS_FOCUS_DISTANCE]} arrived=$arrived " +
                    "lens_state=${result[CaptureResult.LENS_STATE]} af_state=${result[CaptureResult.CONTROL_AF_STATE]} noise_reduction=${result[CaptureResult.NOISE_REDUCTION_MODE]} " +
                    "edge=${result[CaptureResult.EDGE_MODE]} exposure_ns=${result[CaptureResult.SENSOR_EXPOSURE_TIME]} iso=${result[CaptureResult.SENSOR_SENSITIVITY]} took_ms=$tookMs",
            )
            result("series $index", result)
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
                "focus_range" to result[CaptureResult.LENS_FOCUS_RANGE]?.let { "${it.first}/${it.second}" },
                "af_mode" to result[CaptureResult.CONTROL_AF_MODE],
                "af_state" to result[CaptureResult.CONTROL_AF_STATE],
                "ae_mode" to result[CaptureResult.CONTROL_AE_MODE],
                "ae_state" to result[CaptureResult.CONTROL_AE_STATE],
                "awb_mode" to result[CaptureResult.CONTROL_AWB_MODE],
                "awb_state" to result[CaptureResult.CONTROL_AWB_STATE],
                "color_mode" to result[CaptureResult.COLOR_CORRECTION_MODE],
                "color_gains" to result[CaptureResult.COLOR_CORRECTION_GAINS]?.let { "%.3f/%.3f/%.3f/%.3f".format(Locale.US, it.red, it.greenEven, it.greenOdd, it.blue) },
                "color_matrix" to result[CaptureResult.COLOR_CORRECTION_TRANSFORM]?.let { m ->
                    (0..8).joinToString("/") { "%.3f".format(Locale.US, m.getElement(it % 3, it / 3).toFloat()) }
                },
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

    private var photo: ByteArray? = null

    /** The finished photo; it carries no EXIF here. */
    fun photo(bitmap: Bitmap) = guarded("photo") {
        val bytes = ByteArrayOutputStream(1 shl 21).also { bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it) }.toByteArray()
        photo = bytes
    }

    /** Ends the recording and saves it. Safe to call more than once. */
    fun finish() {
        if (worker.isShutdown) return
        guarded("finish") {
            event("done; copying the frames for this recording took $copyMs ms")
            rawOut?.close()
            seriesOut?.close()
            onWorker(::compress)
            onWorker(::publish)
        }
        // Last, also after a failure.
        worker.execute {
            listOf(temp, raw, seriesRaw).forEach { it.delete() }
            synchronized(open) { open -= name }
            BackgroundSaveService.release(context)
        }
        worker.shutdown()
    }

    private fun compress() {
        val out = NightTestZip(temp, width, height, ::jpeg).also { zip = it }
        val data = buffer ?: return
        raw.inputStream().use { from ->
            timestamps.forEachIndexed { index, timestamp ->
                var at = 0
                while (at < data.size) at += from.read(data, at, data.size - at).also { check(it > 0) { "frame $index is cut off" } }
                note("frame.$index: timestamp $timestamp, ${out.addFrame(index, data, timestamps.size - index)}")
            }
        }
        raw.delete()
        if (seriesEntries.isNotEmpty()) {
            seriesRaw.inputStream().use { from ->
                seriesEntries.forEachIndexed { i, entry ->
                    val crop = seriesCrops[i % seriesCrops.size].second
                    val picture = ByteArray(NightTestZip.i420Size(crop.width, crop.height))
                    var at = 0
                    while (at < picture.size) at += from.read(picture, at, picture.size - at).also { check(it > 0) { "$entry is cut off" } }
                    out.add(entry, checkNotNull(NightTestZip.encode(picture, crop.width, crop.height, Int.MAX_VALUE)))
                }
            }
        }
        seriesRaw.delete()
        photo?.let { out.add("photo.jpg", it) }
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
            runCatching {
                worker.execute {
                    runCatching { zip?.close() }
                    zip = null
                    temp.delete()
                    runCatching { rawOut?.close() }
                    raw.delete()
                    runCatching { seriesOut?.close() }
                    seriesRaw.delete()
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

        /** Recordings that are still being written: the next shot must not take their files for leftovers. */
        private val open = HashSet<String>()

        /** 16 frames as they are, and the zip exists twice for a moment. */
        private const val SPACE_NEEDED = 500_000_000L

        fun start(context: Context, prefs: UserPreferences, width: Int, height: Int): NightTestData? {
            if (!BuildConfig.DEBUG || !prefs.nightTestData) return null
            return try {
                // Left behind if the app was closed while writing.
                val writing = synchronized(open) { open.toSet() }
                context.cacheDir.listFiles { f -> NightTestZip.isLeftover(f.name, writing) }?.forEach { it.delete() }
                if (StatFs(context.cacheDir.path).availableBytes < SPACE_NEEDED) {
                    Log.w(TAG, "Not enough storage for Night test data")
                    Handler(Looper.getMainLooper()).post {
                        runCatching { Toast.makeText(context.applicationContext, "Not enough storage for Night test data", Toast.LENGTH_LONG).show() }
                    }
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

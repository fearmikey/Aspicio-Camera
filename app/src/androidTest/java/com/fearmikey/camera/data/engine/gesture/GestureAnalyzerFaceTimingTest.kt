package com.fearmikey.camera.data.engine.gesture

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageInfo
import androidx.camera.core.ImageProxy
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fearmikey.camera.data.engine.processing.FaceLocator
import com.fearmikey.camera.domain.model.CameraFaceBoxes
import com.fearmikey.camera.domain.model.CameraFaceHistory
import com.fearmikey.camera.domain.model.NormRect
import com.fearmikey.camera.domain.model.ViewfinderMapping
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Times GestureAnalyzer per analyzed frame with its face search done by FaceLocator vs taken from
 * the camera's face detection (a fake source here: the emulator's camera lists face detection but
 * never reports a face). Frames are a 1280 x 960 back-camera buffer (rotation 90) made from a
 * photo with a person holding a hand up, if one was pushed to the app's external files dir as
 * palm_face.jpg (tools/palm-harness photos are not in the repo), else a synthetic frame without a
 * face. The fake camera face is where FaceLocator finds the face, turned into the camera's
 * coordinates. Logs "PalmFaceTiming: ..." lines and GestureAnalyzer's own timing lines.
 */
@RunWith(AndroidJUnit4::class)
class GestureAnalyzerFaceTimingTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun asset(path: String): ByteBuffer {
        val bytes = context.assets.open(path).use { it.readBytes() }
        return ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes).also { it.rewind() }
    }

    /** An ImageProxy over [buffer] (sensor orientation) with [rotation] and [timestampNs]. */
    private fun frame(buffer: Bitmap, rotation: Int, timestampNs: Long): ImageProxy {
        val info = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ImageInfo::class.java)) { _, m, _ ->
            when (m.name) {
                "getRotationDegrees" -> rotation
                "getTimestamp" -> timestampNs
                "getSensorToBufferTransformMatrix" -> Matrix()
                else -> null
            }
        } as ImageInfo
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ImageProxy::class.java)) { _, m, _ ->
            when (m.name) {
                "toBitmap" -> buffer.copy(Bitmap.Config.ARGB_8888, false) // the analyzer recycles it
                "getImageInfo" -> info
                "getWidth" -> buffer.width
                "getHeight" -> buffer.height
                "getFormat" -> android.graphics.PixelFormat.RGBA_8888
                "getCropRect" -> Rect(0, 0, buffer.width, buffer.height)
                "close" -> Unit
                else -> null
            }
        } as ImageProxy
    }

    private fun uprightPicture(): Pair<Bitmap, Boolean> {
        val photo = File(context.getExternalFilesDir(null), "palm_face.jpg")
        if (photo.exists()) {
            val b = BitmapFactory.decodeFile(photo.path)
            return Bitmap.createScaledBitmap(b, 960, 1280, true) to true
        }
        val b = Bitmap.createBitmap(960, 1280, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(b)
        c.drawColor(android.graphics.Color.rgb(110, 130, 120))
        val p = android.graphics.Paint()
        for (i in 0 until 40) {
            p.color = android.graphics.Color.rgb((i * 53) % 255, (i * 97) % 255, (i * 31) % 255)
            c.drawRect((i * 71 % 900).toFloat(), (i * 113 % 1200).toFloat(), (i * 71 % 900 + 120).toFloat(), (i * 113 % 1200 + 90).toFloat(), p)
        }
        return b to false
    }

    private class Run(val msPerAnalyzed: Double, val analyzed: Int)

    private fun run(label: String, buffer: Bitmap, source: ((Long) -> CameraFaceHistory.Sample?)?, track: Boolean, frames: Int = 66): Run {
        val analyzer = GestureAnalyzer(
            loadPalmModel = { asset(GestureAnalyzer.PALM_MODEL_ASSET) },
            loadHandModel = { asset(GestureAnalyzer.HAND_MODEL_ASSET) },
            cameraFaces = source,
            trackHands = track,
        ) { }
        // Warm up (models load with the first analyzed frame, once per process).
        repeat(4) { i -> analyzer.processFrame(frame(buffer, 90, i * 33_000_000L)) }
        var results = 0
        val timed = GestureAnalyzer(
            loadPalmModel = { asset(GestureAnalyzer.PALM_MODEL_ASSET) },
            loadHandModel = { asset(GestureAnalyzer.HAND_MODEL_ASSET) },
            cameraFaces = source,
            trackHands = track,
        ) { results++ }
        val start = SystemClock.elapsedRealtimeNanos()
        repeat(frames) { i -> timed.processFrame(frame(buffer, 90, 1_000_000_000L + i * 33_333_333L)) }
        val ms = (SystemClock.elapsedRealtimeNanos() - start) / 1e6
        timed.close()
        analyzer.close()
        val r = Run(ms / results.coerceAtLeast(1), results)
        Log.i(TAG, "PalmFaceTiming: %s: %.1f ms per analyzed frame (%d analyzed of %d)".format(label, r.msPerAnalyzed, results, frames))
        return r
    }

    @Test
    fun faceSearchCostWithAndWithoutCameraFaces() {
        val (upright, realPhoto) = uprightPicture()
        // Back camera, sensor 90: the buffer is the upright picture turned 90 degrees counterclockwise.
        val buffer = Bitmap.createBitmap(upright, 0, 0, upright.width, upright.height, Matrix().apply { postRotate(-90f) }, true)
        // Where FaceLocator finds the face, as the camera would report it (crop = the 4:3 buffer).
        val located = FaceLocator.findFaces(upright, 480).firstOrNull()
        val cameraFace = located?.let { f ->
            // FaceLocator's head box -> the face rectangle a camera reports (CameraFaceBoxes' convention).
            val eye = (f.width() * upright.width) / 2.4f
            val fw = CameraFaceBoxes.FACE_WIDTH_PER_EYE * eye / upright.width
            val midY = f.top + 1.3f * eye / upright.height
            val fh = fw * upright.width / upright.height * 1.2f
            val top = midY - CameraFaceBoxes.EYE_LINE * fh
            val uprightRect = NormRect(f.centerX() - fw / 2, top, f.centerX() + fw / 2, top + fh)
            ViewfinderMapping.rotate(uprightRect, 270) // upright -> sensor orientation (rotation 90 undone)
        } ?: NormRect(0.3f, 0.3f, 0.5f, 0.55f)
        // A camera reporting this face with every frame (a result for the frame's own timestamp).
        val camera: (Long) -> CameraFaceHistory.Sample? = { ts -> CameraFaceHistory.Sample(ts, listOf(cameraFace), 4000, 3000) }

        val what = if (realPhoto) "photo, face ${located != null}" else "synthetic, no face"
        // Before this change: FaceLocator + palm detector on every analyzed frame (every 2nd frame).
        val locator = run("FaceLocator + palm detector ($what)", buffer, null, track = false)
        val cameraRun = run("camera faces + palm detector", buffer, camera, track = false)
        val tracking = run("camera faces + hand tracking", buffer, camera, track = true)
        val locatorTracking = run("FaceLocator + hand tracking", buffer, null, track = true)
        Log.i(
            TAG,
            "PalmFaceTiming: camera faces save %.1f ms per analyzed frame (%.0f%%); tracking: %.1f ms per frame (%.0f%% of before)".format(
                locator.msPerAnalyzed - cameraRun.msPerAnalyzed, 100 * (1 - cameraRun.msPerAnalyzed / locator.msPerAnalyzed),
                tracking.msPerAnalyzed, 100 * tracking.msPerAnalyzed / locator.msPerAnalyzed,
            ),
        )
        assertTrue(cameraRun.analyzed > 0 && locator.analyzed > 0 && tracking.analyzed > 0 && locatorTracking.analyzed > 0)
    }

    /** The face boxes reported over 12 frames of [upright] when the camera claims a face with head box [head]. */
    private fun facesReported(upright: Bitmap, head: NormRect): Int {
        val buffer = Bitmap.createBitmap(upright, 0, 0, upright.width, upright.height, Matrix().apply { postRotate(-90f) }, true)
        val eye = head.width * upright.width / 2.4f
        val fw = CameraFaceBoxes.FACE_WIDTH_PER_EYE * eye / upright.width
        val fh = fw * upright.width / upright.height * 1.2f
        val top = head.top + 1.3f * eye / upright.height - CameraFaceBoxes.EYE_LINE * fh
        val claimed = ViewfinderMapping.rotate(NormRect(head.centerX - fw / 2, top, head.centerX + fw / 2, top + fh), 270)
        var reported = 0
        val analyzer = GestureAnalyzer(cameraFaces = { ts -> CameraFaceHistory.Sample(ts, listOf(claimed), 4000, 3000) }) {
            if (it.faceBoundingBox != null) reported++
        }
        repeat(12) { i ->
            analyzer.processFrame(frame(buffer, 90, 1_000_000_000L + i * 33_333_333L))
            Thread.sleep(33)
        }
        analyzer.close()
        return reported
    }

    /**
     * A face the camera claims counts only where there is one. Real faces: pictures pushed as
     * face_<name>_<center x>_<center y>_<head width>.jpg (percent of an upright 3:4 picture).
     */
    @Test
    fun cameraFace_countsOnlyWhereThereIsOne() {
        val synthetic = Bitmap.createBitmap(960, 1280, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.rgb(70, 60, 55)) }
        android.graphics.Canvas(synthetic).drawRect(300f, 300f, 600f, 900f, android.graphics.Paint().apply { color = android.graphics.Color.BLACK })
        assertEquals(0, facesReported(synthetic, NormRect(0.3f, 0.25f, 0.65f, 0.6f)))

        val pictures = context.getExternalFilesDir(null)?.listFiles { f -> f.name.startsWith("face_") }.orEmpty()
        var found = 0
        var wrong = 0
        for (file in pictures) {
            val (x, y, w) = file.nameWithoutExtension.split("_").takeLast(3).map { it.toFloat() / 100 }
            val picture = BitmapFactory.decodeFile(file.path)
            val h = w * 960 / 1280 * 1.33f
            if (facesReported(picture, NormRect(x - w / 2, y - h * 0.41f, x + w / 2, y + h * 0.59f)) > 0) found++
            // The same picture with the camera pointing somewhere else in it.
            val away = if (x < 0.5f) 1f - w / 2 else w / 2
            if (facesReported(picture, NormRect(away - w / 2, y - h * 0.41f, away + w / 2, y + h * 0.59f)) > 0) wrong++
        }
        Log.i(TAG, "PalmFaceTiming: camera faces confirmed $found of ${pictures.size}, wrongly $wrong")
        assertEquals(0, wrong)
        assertTrue("$found of ${pictures.size}", found >= pictures.size * 0.8)
    }

    /**
     * Hand tracking's crop (HandTracker.requestFor, from the landmarks) must give the landmark
     * network the same hand as the palm detector's crop: same landmarks (within a few % of the
     * palm length) and the same open verdict, on the same frame. Needs palm_face.jpg.
     */
    @Test
    fun trackingCropReproducesTheLandmarks() {
        val (upright, realPhoto) = uprightPicture()
        if (!realPhoto) return
        assertTrue(com.fearmikey.camera.data.engine.processing.NativeVisionBridge.nativeLoadPalmModel(asset(GestureAnalyzer.PALM_MODEL_ASSET)))
        com.fearmikey.camera.data.engine.processing.NativeVisionBridge.nativeLoadHandLandmarkModel(asset(GestureAnalyzer.HAND_MODEL_ASSET))
        val palms = com.fearmikey.camera.domain.model.PalmCandidates.parse(
            com.fearmikey.camera.data.engine.processing.NativeVisionBridge.nativeDetectPalms(upright, floatArrayOf(0f, 0f, 1f, 1f), 0.5f)
        )
        val c = palms.maxByOrNull { it.score } ?: return
        val detectorReq = floatArrayOf(c.palm.left, c.palm.top, c.palm.right, c.palm.bottom, c.wristX, c.wristY, c.middleBaseX, c.middleBaseY)
        val a = com.fearmikey.camera.domain.model.HandLandmarks.parse(
            com.fearmikey.camera.data.engine.processing.NativeVisionBridge.nativeHandLandmarks(upright, detectorReq)
        ).firstOrNull() ?: return
        val trackReq = com.fearmikey.camera.domain.model.HandTracker.requestFor(a, 0f, 0f, upright.width, upright.height)
        val b = com.fearmikey.camera.domain.model.HandLandmarks.parse(
            com.fearmikey.camera.data.engine.processing.NativeVisionBridge.nativeHandLandmarks(upright, trackReq)
        ).first()!!
        val palm = com.fearmikey.camera.domain.model.HandTracker.palmLength(a)
        val meanDist = (0 until 21).map { i -> kotlin.math.hypot(a.x(i) - b.x(i), a.y(i) - b.y(i)) }.average() / palm
        val va = com.fearmikey.camera.domain.model.HandPose.judge(a)
        val vb = com.fearmikey.camera.domain.model.HandPose.judge(b)
        Log.i(TAG, "PalmFaceTiming: tracking crop vs detector crop: mean landmark shift %.3f palm lengths, presence %.2f/%.2f, open %b/%b"
            .format(meanDist, a.presence, b.presence, va.open, vb.open))
        assertTrue("landmarks agree: $meanDist", meanDist < 0.1)
        assertEquals(va.open, vb.open)
    }

    companion object {
        private const val TAG = "PalmFaceTiming"
    }
}

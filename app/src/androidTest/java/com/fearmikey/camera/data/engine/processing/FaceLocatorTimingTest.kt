package com.fearmikey.camera.data.engine.processing

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Times the framework face detector the palm timer and Portrait run on the analysis thread
 * (FaceLocator, android.media.FaceDetector) at the sizes they use, on a busy synthetic frame
 * without faces (the common case while the palm timer waits). Logs "FaceLocator timing: ..."
 * (tag FaceLocatorTiming); the viewfinder's box latency includes this time.
 */
@RunWith(AndroidJUnit4::class)
class FaceLocatorTimingTest {

    private fun scene(w: Int, h: Int): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(Color.rgb(120, 140, 110))
        val p = Paint()
        var seed = 7
        repeat(60) {
            seed = seed * 1103515245 + 12345
            p.color = Color.rgb(seed ushr 8 and 255, seed ushr 16 and 255, seed ushr 4 and 255)
            val x = (seed ushr 3 and 0x3ff) % w
            val y = (seed ushr 13 and 0x3ff) % h
            c.drawRect(x.toFloat(), y.toFloat(), x + w / 6f, y + h / 8f, p)
        }
        return b
    }

    private fun time(src: Bitmap, maxSide: Int, runs: Int = 8): Double {
        FaceLocator.findFaces(src, maxSide) // warm-up
        val start = SystemClock.elapsedRealtimeNanos()
        repeat(runs) { FaceLocator.findFaces(src, maxSide) }
        return (SystemClock.elapsedRealtimeNanos() - start) / 1e6 / runs
    }

    @Test
    fun faceLocatorCost() {
        val frame = scene(960, 1280)
        val near = time(frame, 480)
        val far = time(frame, 960, runs = 4)
        Log.i("FaceLocatorTiming", "FaceLocator timing: 480 px %.1f ms, 960 px %.1f ms per call".format(near, far))
        assertTrue(near > 0 && far > 0)
    }
}

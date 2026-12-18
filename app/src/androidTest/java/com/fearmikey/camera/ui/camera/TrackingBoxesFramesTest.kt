package com.fearmikey.camera.ui.camera

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fearmikey.camera.domain.model.TrackedBox
import com.fearmikey.camera.ui.theme.ViewfinderTheme
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Renders the tracking boxes for a synthetic subject moving on a circle (the emulator's camera
 * has no faces or hands): the old palm-timer HUD pipeline (CameraViewModel's 0.5 EMA per
 * result, drawn as is, left) next to the new one (TrackedBox advanced every 16.7 ms display
 * frame, right), on a simulated clock so the frames are the same on any device. Detections
 * come every 67 ms and 40 ms late (GestureAnalyzer's cadence), with a little jitter; the thin
 * dark outline is where the subject really is. Frames go to the app's external files dir
 * (tracking-frames/), with the mean distance between drawn and true box centers for both.
 * No Compose test rule (its espresso fails on Android 17): a plain ComponentActivity, frames
 * advanced by hand and captured with View.draw.
 */
@RunWith(AndroidJUnit4::class)
class TrackingBoxesFramesTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val outDir: File by lazy {
        File(instrumentation.targetContext.getExternalFilesDir(null), "tracking-frames").apply { mkdirs() }
    }

    /** True subject box at time t (ms): a circle, one turn in 1.6 s (~0.55 view widths/s). */
    private fun subject(tMs: Long): FloatArray {
        val a = 2 * Math.PI * tMs / 1600.0
        val cx = 0.5f + 0.22f * cos(a).toFloat()
        val cy = 0.5f + 0.16f * sin(a).toFloat()
        return floatArrayOf(cx - 0.14f, cy - 0.1f, cx + 0.14f, cy + 0.1f)
    }

    private fun jitter(i: Int) = ((i * 7919) % 13 - 6) * 0.0006f

    private fun render(scenario: ActivityScenario<ComponentActivity>, content: @Composable () -> Unit): ComposeView {
        lateinit var view: ComposeView
        scenario.onActivity { a ->
            a.setContent { ViewfinderTheme { content() } }
            view = a.window.decorView.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0) as ComposeView
        }
        instrumentation.waitForIdleSync()
        return view
    }

    private fun capture(view: ComposeView, name: String) {
        instrumentation.waitForIdleSync()
        lateinit var bmp: Bitmap
        instrumentation.runOnMainSync {
            bmp = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(bmp))
        }
        File(outDir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun movingSubjectOldVsNew() {
        val oldBox = mutableStateOf<FloatArray?>(null)
        val truth = mutableStateOf(subject(0))
        val tracker = BoxTrackerState(factory = { TrackedBox(holdNs = 450_000_000L) })
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            val view = render(scenario) {
                Row {
                    Box(Modifier.size(200.dp, 280.dp).background(Color(0xFF4E6B57))) {
                        TruthOutline(truth.value)
                        OldHandBox(oldBox.value)
                    }
                    Spacer(Modifier.width(4.dp))
                    Box(Modifier.size(200.dp, 280.dp).background(Color(0xFF4E6B57))) {
                        TruthOutline(truth.value)
                        TrackedBoxesCanvas(tracker, roleOf = { BracketRole.HAND }, modifier = Modifier.fillMaxSize())
                    }
                }
            }
            val frameNs = 16_666_667L
            var nextObs = 0L
            var obsIndex = 0
            var ema: FloatArray? = null
            val errOld = ArrayList<Float>()
            val errNew = ArrayList<Float>()
            for (frame in 0 until 150) {
                val tNs = frame * frameNs
                val tMs = tNs / 1_000_000L
                instrumentation.runOnMainSync {
                    // Results due by now (frame taken at nextObs, arriving 40 ms later).
                    while (nextObs + 40 <= tMs) {
                        val s = subject(nextObs).map { it + jitter(obsIndex) }.toFloatArray()
                        ema = ema?.let { e -> FloatArray(4) { e[it] + 0.5f * (s[it] - e[it]) } } ?: s
                        oldBox.value = ema
                        tracker.set.update(listOf(s), nextObs * 1_000_000L)
                        nextObs += 67
                        obsIndex++
                    }
                    tracker.set.frame(tNs)
                    tracker.frameNanos.longValue = tNs
                    truth.value = subject(tMs)
                }
                if (tMs > 600) {
                    val tc = (subject(tMs)[0] + subject(tMs)[2]) / 2
                    ema?.let { errOld.add(abs((it[0] + it[2]) / 2 - tc)) }
                    tracker.set.tracks.firstOrNull()?.box?.values?.let { errNew.add(abs((it[0] + it[2]) / 2 - tc)) }
                }
                if (frame >= 60 && frame % 3 == 0) capture(view, "moving_%03d".format(frame))
            }
            val oldMean = errOld.average()
            val newMean = errNew.average()
            File(outDir, "moving_lag.txt").writeText(
                "mean |center error| (view widths) over %d frames: old %.4f new %.4f\n".format(errNew.size, oldMean, newMean)
            )
            assertTrue("new $newMean < old $oldMean / 2", newMean < oldMean * 0.5)
        }
    }

    @Test
    fun bracketStates() {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            val faces = BoxTrackerState(factory = { TrackedBox(fadeInNs = 0L) })
            val hand = BoxTrackerState(factory = { TrackedBox(fadeInNs = 0L) })
            val locked = BoxTrackerState(factory = { TrackedBox(fadeInNs = 0L) })
            val codes = BoxTrackerState(channels = 8, factory = { TrackedBox(channels = 8, fadeInNs = 0L) })
            val view = render(scenario) {
                Row {
                    for (bg in listOf(Color(0xFF3A4A44), Color(0xFFDCE3E6))) {
                        Box(Modifier.size(200.dp, 300.dp).background(bg)) {
                            TrackedBoxesCanvas(
                                faces,
                                roleOf = { if (it.rank == 0) BracketRole.SUBJECT else if (it.rank == 1) BracketRole.FACE else BracketRole.FACE_SECONDARY },
                                modifier = Modifier.fillMaxSize(),
                            )
                            TrackedBoxesCanvas(hand, roleOf = { BracketRole.HAND }, modifier = Modifier.fillMaxSize())
                            TrackedBoxesCanvas(locked, roleOf = { BracketRole.HAND_LOCKED }, modifier = Modifier.fillMaxSize(), pulse = { 0.6f })
                            TrackedBoxesCanvas(codes, roleOf = { BracketRole.CODE }, modifier = Modifier.fillMaxSize())
                        }
                        Spacer(Modifier.width(4.dp))
                    }
                }
            }
            instrumentation.runOnMainSync {
                faces.set.update(
                    listOf(
                        floatArrayOf(0.08f, 0.06f, 0.46f, 0.32f), // Portrait main subject (accent)
                        floatArrayOf(0.56f, 0.06f, 0.90f, 0.30f), // palm-timer / camera face (white)
                        floatArrayOf(0.62f, 0.36f, 0.86f, 0.50f), // another person (dim)
                    ),
                    0L,
                )
                hand.set.update(listOf(floatArrayOf(0.08f, 0.38f, 0.44f, 0.62f)), 0L)
                locked.set.update(listOf(floatArrayOf(0.08f, 0.68f, 0.44f, 0.94f)), 0L)
                codes.set.update(listOf(floatArrayOf(0.56f, 0.64f, 0.90f, 0.61f, 0.92f, 0.90f, 0.58f, 0.92f)), 0L, listOf("code"))
                val t = 200_000_000L // fully faded in, still within the hold
                for (s in listOf(faces, hand, locked, codes)) {
                    s.set.frame(t)
                    s.frameNanos.longValue = t
                }
            }
            capture(view, "states")
        }
    }
}

@Composable
private fun TruthOutline(b: FloatArray) {
    Canvas(Modifier.fillMaxSize()) {
        drawRect(
            Color.Black.copy(alpha = 0.35f),
            Offset(b[0] * size.width, b[1] * size.height),
            Size((b[2] - b[0]) * size.width, (b[3] - b[1]) * size.height),
            style = Stroke(1.dp.toPx()),
        )
    }
}

/** The old HUD hand box (HudOverlay.HandDetectionBox before this change, not pending), for comparison frames. */
@Composable
private fun OldHandBox(box: FloatArray?) {
    if (box == null) return
    Canvas(Modifier.fillMaxSize()) {
        val color = Color.White.copy(alpha = 0.8f)
        val strokeWidth = 2.dp.toPx()
        val left = box[0] * size.width
        val top = box[1] * size.height
        val right = box[2] * size.width
        val bottom = box[3] * size.height
        drawRect(color.copy(alpha = 0.4f), Offset(left, top), Size(right - left, bottom - top), style = Stroke(1.dp.toPx()))
        val c = 20.dp.toPx()
        drawLine(color, Offset(left, top), Offset(left + c, top), strokeWidth * 2)
        drawLine(color, Offset(left, top), Offset(left, top + c), strokeWidth * 2)
        drawLine(color, Offset(right, top), Offset(right - c, top), strokeWidth * 2)
        drawLine(color, Offset(right, top), Offset(right, top + c), strokeWidth * 2)
        drawLine(color, Offset(left, bottom), Offset(left + c, bottom), strokeWidth * 2)
        drawLine(color, Offset(left, bottom), Offset(left, bottom - c), strokeWidth * 2)
        drawLine(color, Offset(right, bottom), Offset(right - c, bottom), strokeWidth * 2)
        drawLine(color, Offset(right, bottom), Offset(right, bottom - c), strokeWidth * 2)
    }
}

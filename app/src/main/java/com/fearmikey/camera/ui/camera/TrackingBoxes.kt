package com.fearmikey.camera.ui.camera

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import com.fearmikey.camera.domain.model.TrackedBox
import com.fearmikey.camera.domain.model.TrackedBoxSet
import kotlinx.coroutines.channels.Channel
import kotlin.math.hypot
import kotlin.math.min

/**
 * Drives a [TrackedBoxSet] at the display's frame rate: callers [submit] analyzer results as
 * they come (view-normalized boxes, stamped with their frame's System.nanoTime), and a frame
 * loop advances the tracks every vsync while anything is visible, then sleeps until the next
 * result. Drawing reads [frameNanos], so a frame redraws the canvas without recomposing.
 */
class BoxTrackerState(channels: Int = 4, factory: (() -> TrackedBox)? = null) {
    val set = if (factory != null) TrackedBoxSet(channels, factory) else TrackedBoxSet(channels)
    val frameNanos: MutableLongState = mutableLongStateOf(0L)
    internal val wake = Channel<Unit>(Channel.CONFLATED)

    /** One analyzer result (possibly empty); main thread. */
    fun submit(boxes: List<FloatArray>, timeNs: Long, keys: List<Any?>? = null) {
        set.update(boxes, timeNs, keys)
        wake.trySend(Unit)
    }

    fun clear() {
        set.clear()
        wake.trySend(Unit)
    }
}

@Composable
fun rememberBoxTrackerState(channels: Int = 4, factory: (() -> TrackedBox)? = null): BoxTrackerState {
    val state = remember { BoxTrackerState(channels, factory) }
    LaunchedEffect(state) {
        while (true) {
            state.wake.receive()
            // Advance inside the frame callback, so this frame's draw sees the new positions.
            while (withFrameNanos { t -> state.set.frame(t).also { state.frameNanos.longValue = t } }) Unit
        }
    }
    return state
}

/** How a tracked subject is drawn. All share one look: rounded corner brackets with a soft shadow. */
enum class BracketRole {
    /** A face the palm timer or the camera sees: neutral white. */
    FACE,
    /** Further people in Portrait: dimmer, thinner white. */
    FACE_SECONDARY,
    /** Portrait's main subject (kept sharp): accent. */
    SUBJECT,
    /** An open hand the palm timer follows: accent. */
    HAND,
    /** The palm timer locked on (timer about to start): accent, filled, pulsing. */
    HAND_LOCKED,
    /** A QR code or barcode outline: accent with a faint fill. */
    CODE,
}

/**
 * Draws [state]'s tracks on a full-size canvas. [roleOf] picks the look per track; boxes with
 * four channels are left, top, right, bottom, eight channels are a quadrilateral's corners, all
 * normalized to the canvas. [pulse] (0..1, read while drawing) animates [BracketRole.HAND_LOCKED].
 */
@Composable
fun TrackedBoxesCanvas(
    state: BoxTrackerState,
    roleOf: (TrackedBoxSet.Track) -> BracketRole,
    modifier: Modifier = Modifier,
    pulse: () -> Float = { 0f },
) {
    val accent = CameraAccent
    val painter = remember { BracketPainter() }
    Canvas(modifier) {
        state.frameNanos.longValue // redraw every tracker frame
        for (track in state.set.tracks) {
            val box = track.box
            if (box.alpha <= 0.001f) continue
            painter.draw(this, box.values, box.scale, box.alpha, roleOf(track), accent, pulse())
        }
    }
}

/**
 * The bracket look, shared by every tracking box: thin rounded corner brackets (not a full
 * rectangle, so the subject stays visible), a soft blurred shadow for contrast on bright
 * scenes, and a faint fill for codes and a locked-on hand.
 */
internal class BracketPainter {
    private val stroke = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE
        strokeCap = android.graphics.Paint.Cap.ROUND
        strokeJoin = android.graphics.Paint.Join.ROUND
    }
    private val fill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.FILL
    }
    private val path = android.graphics.Path()
    private val outline = android.graphics.Path()
    private val xs = FloatArray(4)
    private val ys = FloatArray(4)

    fun draw(scope: DrawScope, v: FloatArray, scale: Float, alpha: Float, role: BracketRole, accent: Color, pulse: Float) =
        with(scope) {
            val w = size.width
            val h = size.height
            // Corners clockwise from top-left, in pixels.
            if (v.size >= 8) {
                for (i in 0 until 4) { xs[i] = v[2 * i] * w; ys[i] = v[2 * i + 1] * h }
            } else {
                xs[0] = v[0] * w; ys[0] = v[1] * h
                xs[1] = v[2] * w; ys[1] = v[1] * h
                xs[2] = v[2] * w; ys[2] = v[3] * h
                xs[3] = v[0] * w; ys[3] = v[3] * h
            }
            if (scale != 1f) {
                val cx = (xs[0] + xs[1] + xs[2] + xs[3]) / 4
                val cy = (ys[0] + ys[1] + ys[2] + ys[3]) / 4
                for (i in 0 until 4) { xs[i] = cx + (xs[i] - cx) * scale; ys[i] = cy + (ys[i] - cy) * scale }
            }
            val (color, widthDp) = when (role) {
                BracketRole.FACE -> Color.White.copy(alpha = 0.92f) to 1.75f
                BracketRole.FACE_SECONDARY -> Color.White.copy(alpha = 0.6f) to 1.25f
                BracketRole.SUBJECT, BracketRole.HAND, BracketRole.CODE -> accent to 2f
                BracketRole.HAND_LOCKED -> accent to 2.5f
            }
            val minSide = min(min(dist(0, 1), dist(1, 2)), min(dist(2, 3), dist(3, 0)))
            val arm = (minSide * 0.24f).coerceIn(10.dp.toPx(), 30.dp.toPx()).coerceAtMost(minSide / 2)
            val radius = min(arm * 0.5f, 7.dp.toPx())

            path.reset()
            outline.reset()
            for (i in 0 until 4) {
                val p = (i + 3) % 4
                val n = (i + 1) % 4
                val (ax, ay) = toward(i, p, arm)
                val (rx, ry) = toward(i, p, radius)
                val (sx, sy) = toward(i, n, radius)
                val (bx, by) = toward(i, n, arm)
                path.moveTo(ax, ay)
                path.lineTo(rx, ry)
                path.quadTo(xs[i], ys[i], sx, sy)
                path.lineTo(bx, by)
                if (i == 0) outline.moveTo(rx, ry) else outline.lineTo(rx, ry)
                outline.quadTo(xs[i], ys[i], sx, sy)
            }
            outline.close()

            drawIntoCanvas { canvas ->
                val c = canvas.nativeCanvas
                val fillAlpha = when (role) {
                    BracketRole.HAND_LOCKED -> 0.10f + 0.12f * pulse
                    BracketRole.CODE -> 0.12f
                    else -> 0f
                }
                if (fillAlpha > 0f) {
                    fill.color = color.copy(alpha = fillAlpha * alpha).toArgb()
                    c.drawPath(outline, fill)
                }
                stroke.strokeWidth = (widthDp + if (role == BracketRole.HAND_LOCKED) 0.75f * pulse else 0f).dp.toPx()
                stroke.color = color.copy(alpha = color.alpha * alpha).toArgb()
                stroke.setShadowLayer(3.dp.toPx(), 0f, 0.75.dp.toPx(), Color.Black.copy(alpha = 0.45f * alpha).toArgb())
                c.drawPath(path, stroke)
            }
        }

    private fun dist(a: Int, b: Int) = hypot(xs[b] - xs[a], ys[b] - ys[a])

    /** The point [d] px from corner [from] toward corner [to]. */
    private fun toward(from: Int, to: Int, d: Float): Offset {
        val len = dist(from, to).coerceAtLeast(1e-3f)
        val k = d / len
        return Offset(xs[from] + (xs[to] - xs[from]) * k, ys[from] + (ys[to] - ys[from]) * k)
    }
}

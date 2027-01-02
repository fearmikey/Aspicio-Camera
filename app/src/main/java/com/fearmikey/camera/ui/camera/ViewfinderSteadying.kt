package com.fearmikey.camera.ui.camera

import android.view.TextureView
import androidx.camera.view.PreviewView
import com.fearmikey.camera.domain.stabilizer.ViewfinderSteadier
import java.util.concurrent.Executor

/**
 * Moves the viewfinder with each of its frames as [ViewfinderSteadier] says (CaptureEngine.steadyViewfinder).
 *
 * The shift has to reach the screen together with the frame it is for: one frame late it adds shake. Android
 * calls the listener while it draws the view, before the new frame is taken from the queue, so a shift set
 * there is shown with the new frame, but the time it reports is still that of the frame before. Should an
 * Android version do it the other way around, the check after each drawing finds out; one frame drawn twice
 * looks the same, so it takes [SURE] in a row.
 */
class ViewfinderSteadying(
    private val view: PreviewView,
    /** How much the viewfinder is enlarged right now (1 = not): what lies outside is the room to move in. */
    private val crop: () -> Float,
    private val steady: (nanos: Long, next: Boolean, roomRight: Double, roomDown: Double, out: ViewfinderSteadier.Shift) -> Boolean,
) {
    private val shift = ViewfinderSteadier.Shift()
    /** The time reported is that of the frame about to be shown. */
    private var reportsNew = false
    private var otherwise = 0

    fun start() = view.setFrameUpdateListener(Executor { it.run() }) { nanos -> onFrame(nanos) }

    private fun onFrame(nanos: Long) {
        val room = (1 - 1 / crop().toDouble()) / 2
        // The 16:9 stream fills the view (FILL_CENTER): its long side on screen.
        val longSide = maxOf(view.height.toDouble(), view.width * 16.0 / 9)
        if (room <= 0 || view.width == 0 || !steady(nanos, !reportsNew, room * view.width / longSide, room * view.height / longSide, shift)) {
            view.translationX = 0f
            view.translationY = 0f
            return
        }
        view.translationX = (shift.right * longSide).toFloat()
        view.translationY = (shift.down * longSide).toFloat()
        view.post {
            val drawn = (0 until view.childCount).firstNotNullOfOrNull { view.getChildAt(it) as? TextureView }?.surfaceTexture?.timestamp
            if (drawn != null) check(drawn == nanos)
        }
    }

    private fun check(new: Boolean) {
        otherwise = if (new == reportsNew) 0 else otherwise + 1
        if (otherwise < SURE) return
        reportsNew = new
        otherwise = 0
    }

    private companion object {
        const val SURE = 10
    }
}

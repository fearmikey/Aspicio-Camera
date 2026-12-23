package com.fearmikey.camera.domain.model

/**
 * When the viewfinder counts as stuck, and what the app does about it (CameraPreview in
 * MainActivity, CameraViewModel.restartViewfinder).
 *
 * Coming back from the gallery (or any other app) CameraX reopens the camera on its own, and
 * the viewfinder streams again within a second on a phone. When it doesn't, the camera is bound
 * but no frame ever reaches the viewfinder, and before this the only way out was to leave the
 * camera and open it again. The app now does that itself: once CameraX should be streaming
 * (the activity is resumed and no Camera2 capture or recording holds the camera) but nothing
 * has streamed for [STALL_MS], the camera is unbound and bound again, at most [MAX_RESTARTS]
 * times until it streams.
 *
 * This is the safety net. The likely trigger is fixed at the source: the viewfinder uses a
 * TextureView now, whose surface survives the trip to the gallery, where a SurfaceView's was
 * destroyed and every return began with a capture session on a closed surface.
 */
object ViewfinderWatchdog {
    /** A slow camera open (front/back switch, a cold start) stays well under this. */
    const val STALL_MS = 4_000L

    /** Restarts in a row without a frame in between; a camera that never opens is left alone. */
    const val MAX_RESTARTS = 2

    /**
     * Whether CameraX should be streaming now: the screen is resumed and no Camera2 capture
     * (Night, HDR, RAW, long exposure) or Camera2 recording (slow motion, time lapse) has taken
     * the camera away from CameraX.
     */
    fun cameraXExpected(resumed: Boolean, camera2HoldsCamera: Boolean): Boolean = resumed && !camera2HoldsCamera

    /**
     * Whether Camera2 has the camera: a capture on a Camera2 pipeline is running, or a Camera2
     * video mode (slow motion, time lapse) is recording.
     */
    fun camera2HoldsCamera(processing: Boolean, pipelineUsesCamera2: Boolean, recording: Boolean, camera2VideoMode: Boolean): Boolean =
        (processing && pipelineUsesCamera2) || (recording && camera2VideoMode)

    /** Restart now? [stalledMs]: how long CameraX has been expected without streaming. */
    fun shouldRestart(streaming: Boolean, expected: Boolean, stalledMs: Long, restartsSoFar: Int): Boolean =
        expected && !streaming && stalledMs >= STALL_MS && restartsSoFar < MAX_RESTARTS
}

/**
 * Notices a viewfinder that counts as streaming although the camera has stopped delivering frames:
 * a session that failed to open while the Preview stayed bound ([SessionGate]) leaves PreviewView at
 * STREAMING with a frozen picture, and [ViewfinderWatchdog] sees nothing wrong.
 *
 * Counts [tick]s instead of reading a clock, so a busy main thread can't look like a dead camera.
 */
class FreezeWatch {
    private var last = -1L
    private var still = 0
    private var alive = REARM_TICKS

    /**
     * Every [TICK_MS]. [frames]: how many the camera has delivered so far. [watching]: it should be
     * delivering now and nothing is being recorded or captured. True: restart the camera, once;
     * the next time only after it has delivered frames for [REARM_TICKS] ticks again.
     */
    fun tick(frames: Long, watching: Boolean): Boolean {
        val moved = frames != last
        last = frames
        if (moved && alive < REARM_TICKS) alive++
        if (moved || !watching || frames == 0L) {
            still = 0
            return false
        }
        if (++still < STILL_TICKS || alive < REARM_TICKS) return false
        still = 0
        alive = 0
        return true
    }

    companion object {
        const val TICK_MS = 500L
        const val STILL_TICKS = (ViewfinderWatchdog.STALL_MS / TICK_MS).toInt()
        /** 30 s. */
        const val REARM_TICKS = 60
    }
}

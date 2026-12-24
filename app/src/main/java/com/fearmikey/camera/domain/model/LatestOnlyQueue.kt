package com.fearmikey.camera.domain.model

/**
 * Hands values to a slower worker without piling them up: at most [IN_FLIGHT] are out, and of
 * those offered meanwhile only the newest is kept. For CameraX's setZoomRatio, whose future ends
 * when the camera thread gets to the next ratio (or a frame shows this one). So the last one
 * out is always unfinished, and a second unfinished one means the camera thread is still behind.
 *
 * [send] gets the value and a callback to run when it is done; it is called without the lock held,
 * on the offering thread or the one that reports done. Thread-safe.
 */
class LatestOnlyQueue<T : Any>(private val send: (T, done: () -> Unit) -> Unit) {
    private val lock = Any()
    private var inFlight = 0
    private var waiting: T? = null
    private var lastSentMs = 0L

    fun offer(value: T, nowMs: Long) {
        synchronized(lock) {
            if (inFlight >= IN_FLIGHT && nowMs - lastSentMs < STUCK_MS) {
                waiting = value
                return
            }
            // A worker that never answers (a camera closed at the wrong moment) must not block forever.
            if (inFlight < IN_FLIGHT) inFlight++
            waiting = null
            lastSentMs = nowMs
        }
        dispatch(value)
    }

    private fun dispatch(value: T) {
        var answered = false
        send(value) {
            val next = synchronized(lock) {
                if (answered) return@send
                answered = true
                val next = waiting
                waiting = null
                if (next == null) inFlight = (inFlight - 1).coerceAtLeast(0)
                next
            }
            if (next != null) dispatch(next)
        }
    }

    companion object {
        const val IN_FLIGHT = 2
        const val STUCK_MS = 1000L
    }
}

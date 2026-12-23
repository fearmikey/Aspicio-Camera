package com.fearmikey.camera.domain.model

/**
 * Whether the capture session of the latest bind is open and delivers frames.
 *
 * Binding again before that is dangerous with CameraX 1.5.3: it closes the surfaces of the use cases
 * it replaces at once, and a session still being opened with them fails. CameraX then keeps the
 * failed session, and every later attach or detach throws on it, so the camera is dead until all use
 * cases are unbound (Camera2CameraImpl.tryDetachUseCases: updateCaptureSessionConfig before
 * resetCaptureSession). A fixed wait can't rule that out: CameraX itself may wait 1.5 s for earlier
 * requests before it opens a session. So a bind that comes earlier unbinds everything
 * first, and the app stabilizer's own binds wait.
 *
 * [bind] and [unsettle] on the main thread, the rest on the camera's.
 */
class SessionGate {
    private var bind = 0
    private var session: Any? = null
    private var frames = 0

    /** Open, with [FRAMES] frames delivered. */
    @get:Synchronized
    var ready = false
        private set

    /** A new bind: nothing is known about its session. Returns its number for [configured]. */
    @Synchronized
    fun bind(): Int {
        session = null
        unsettle()
        return ++bind
    }

    /** Camera2 configured [session] for the use cases of bind number [of]. */
    @Synchronized
    fun configured(of: Int, session: Any) {
        if (of != bind || session === this.session) return
        this.session = session
        unsettle()
    }

    /** [session] delivered a frame. True once per session, when it becomes [ready]. */
    @Synchronized
    fun frame(session: Any): Boolean {
        if (ready || session !== this.session || ++frames < FRAMES) return false
        ready = true
        return true
    }

    /** [session] was closed: CameraX opens another one by itself (after a recording, or on returning to the app). */
    @Synchronized
    fun closed(session: Any) {
        if (session !== this.session) return
        this.session = null
        unsettle()
    }

    /** CameraX may be about to open another session by itself (a recording ended): count anew. */
    @Synchronized
    fun unsettle() {
        frames = 0
        ready = false
    }

    companion object {
        const val FRAMES = 5
    }
}

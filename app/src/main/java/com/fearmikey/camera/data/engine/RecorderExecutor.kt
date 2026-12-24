package com.fearmikey.camera.data.engine

import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor

/**
 * Runs CameraX's Recorder (Recorder.Builder.setExecutor) on threads that have a Looper.
 *
 * CameraX 1.5 creates its audio and video encoders on this executor and gives MediaCodec no
 * handler, so MediaCodec calls back on the creating thread's Looper, or on the MAIN thread when
 * that thread has none, as with CameraX's own ones. Every audio buffer then waits its turn behind
 * the UI. With a viewfinder that keeps the main thread busy the encoder fell further and further
 * behind, and what was still waiting when the recording stopped was dropped: the end of the
 * video had no sound.
 *
 * CameraX asks for at least two threads, so audio and video are encoded side by side. Each task
 * wakes all of them and the first free one takes it, in order, so a busy thread never holds up a
 * task another one could run.
 */
internal class RecorderExecutor(private val threads: List<(Runnable) -> Unit>) : Executor {
    private val tasks = ConcurrentLinkedQueue<Runnable>()
    private val runNext = Runnable { tasks.poll()?.run() }

    override fun execute(task: Runnable) {
        tasks += task
        threads.forEach { post -> post(runNext) }
    }

    companion object {
        private const val THREADS = 2

        /**
         * One pair of threads for all recordings, kept as long as the process like CameraX's own:
         * CameraX has no "done with the executor" signal, and a codec still calls back while it is
         * being released. They sleep while nothing records.
         *
         * Audio priority, like the thread CameraX reads the microphone on: they only pass buffers
         * along, and every 64 ms of sound (on the emulator) needs several turns on them.
         */
        val shared: RecorderExecutor by lazy {
            RecorderExecutor(
                List(THREADS) { i ->
                    val handler = Handler(HandlerThread("Recorder-$i", Process.THREAD_PRIORITY_AUDIO).apply { start() }.looper)
                    val post: (Runnable) -> Unit = { handler.post(it) }
                    post
                }
            )
        }
    }
}

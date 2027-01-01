package com.fearmikey.camera.data.engine.motion

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import androidx.core.content.ContextCompat
import com.fearmikey.camera.domain.model.ClipSample
import kotlin.math.abs

/**
 * The microphone for motion photos' clips, as AAC. It runs from [start] to [stop] on a thread of its
 * own, and only when [wanted] and allowed. Without it, or when it fails, clips are silent.
 * [source]: the audio source, asked at each start.
 */
internal class MotionSound(private val context: Context, private val wanted: () -> Boolean, private val source: () -> Int) {

    @Volatile private var current: Thread? = null

    /** Whether what came from [run] still counts. */
    fun isRun(run: Any): Boolean = current === run

    fun stop() {
        val t = current ?: return
        current = null
        t.join(STOP_WAIT_MS)
    }

    /** [realtime]: the camera's clock is elapsedRealtimeNanos, else nanoTime. */
    fun start(realtime: Boolean, onFormat: (Any, MediaFormat) -> Unit, onSample: (Any, ClipSample) -> Unit) {
        stop()
        if (!wanted()) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        lateinit var thread: Thread
        thread = Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            try {
                record(thread, realtime, { onFormat(thread, it) }, { onSample(thread, it) })
            } catch (e: Exception) {
                Log.w(MotionRecorder.TAG, "Clips without sound", e)
            }
        }, "MotionSound")
        current = thread
        thread.start()
    }

    @SuppressLint("MissingPermission") // checked in start
    private fun record(run: Thread, realtime: Boolean, onFormat: (MediaFormat) -> Unit, onSample: (ClipSample) -> Unit) {
        val smallest = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(smallest > 0) { "no 48 kHz recording" }
        val mic = AudioRecord(
            source(), RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(smallest * 4, RATE),
        )
        var encoder: MediaCodec? = null
        try {
            check(mic.state == AudioRecord.STATE_INITIALIZED) { "microphone not available" }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder.configure(
                MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK * 2)
                },
                null, null, MediaCodec.CONFIGURE_FLAG_ENCODE,
            )
            encoder.start()
            mic.startRecording()
            check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "microphone in use" }
            Log.i(MotionRecorder.TAG, "Microphone on")
            val pcm = ByteArray(CHUNK * 2)
            val stamp = AudioTimestamp()
            val base = if (realtime) AudioTimestamp.TIMEBASE_BOOTTIME else AudioTimestamp.TIMEBASE_MONOTONIC
            val info = MediaCodec.BufferInfo()
            var frames = 0L
            /** When frame 0 was heard. */
            var zeroNs: Long? = null
            while (current === run) {
                val n = mic.read(pcm, 0, pcm.size)
                check(n >= 0) { "microphone error $n" }
                if (n == 0) continue
                if (mic.getTimestamp(stamp, base) == AudioRecord.SUCCESS) {
                    val zero = stamp.nanoTime - stamp.framePosition * 1_000_000_000L / RATE
                    // Counting frames is smoother than the stamps; only sound that was lost moves it.
                    if (zeroNs == null || abs(zero - zeroNs) > MAX_DRIFT_NS) zeroNs = zero
                }
                val zero = zeroNs
                if (zero != null) {
                    val index = encoder.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        encoder.getInputBuffer(index)!!.apply { clear() }.put(pcm, 0, n)
                        encoder.queueInputBuffer(index, 0, n, (zero + frames * 1_000_000_000L / RATE) / 1000, 0)
                    }
                }
                frames += n / 2
                while (true) {
                    val out = encoder.dequeueOutputBuffer(info, 0)
                    if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        onFormat(encoder.outputFormat)
                        continue
                    }
                    if (out < 0) break
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val b = encoder.getOutputBuffer(out)!!.apply { position(info.offset) }
                        onSample(ClipSample(info.presentationTimeUs, true, ByteArray(info.size).also { b.get(it) }))
                    }
                    encoder.releaseOutputBuffer(out, false)
                }
            }
        } finally {
            runCatching { mic.stop() }
            mic.release()
            runCatching { encoder?.stop() }
            encoder?.release()
            Log.i(MotionRecorder.TAG, "Microphone off")
        }
    }

    private companion object {
        const val RATE = 48_000
        const val BIT_RATE = 96_000
        /** Samples per AAC packet. */
        const val CHUNK = 1024
        const val MAX_DRIFT_NS = 40_000_000L
        const val STOP_WAIT_MS = 500L
    }
}

package com.fearmikey.camera.data.engine.motion

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import com.fearmikey.camera.domain.model.ClipBuffer
import com.fearmikey.camera.domain.model.ClipSample
import com.fearmikey.camera.domain.model.MotionClip
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** What a motion photo gets: encoded picture and sound, both on the camera's clock. */
internal class Clip(
    private val videoFormat: MediaFormat,
    private val video: List<ClipSample>,
    private val audioFormat: MediaFormat?,
    private val audio: List<ClipSample>,
    private val rotation: Int,
    photoUs: Long,
) {
    private val startUs = video.first().timeUs
    val lengthUs = video.last().timeUs - startUs

    /** When in the clip the photo was taken. */
    val photoAtUs = (photoUs - startUs).coerceIn(0, lengthUs)

    fun writeTo(file: File) {
        val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            muxer.setOrientationHint(rotation)
            val picture = muxer.addTrack(videoFormat)
            val sound = if (audioFormat != null && audio.isNotEmpty()) muxer.addTrack(audioFormat) else -1
            muxer.start()
            val info = MediaCodec.BufferInfo()
            val all = video.map { picture to it } + (if (sound >= 0) audio.map { sound to it } else emptyList())
            for ((track, sample) in all.sortedBy { it.second.timeUs }) {
                info.set(0, sample.data.size, sample.timeUs - startUs, if (sample.isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                muxer.writeSampleData(track, ByteBuffer.wrap(sample.data), info)
            }
            muxer.stop()
        } finally {
            muxer.release()
        }
    }

    override fun toString() = "${lengthUs / 1000} ms, ${video.size} pictures, ${audio.size} pieces of sound, " +
        "${(video.sumOf { it.data.size } + audio.sumOf { it.data.size }) / 1024} KB, photo at ${photoAtUs / 1000} ms, turned $rotation"
}

/**
 * Keeps the last seconds of the viewfinder encoded in memory and cuts each photo's clip out of them.
 * Encoder and microphone run only between [resume] and [pause]. All work is on one thread of its
 * own; the methods may be called from any. A failure ends the clips, never the viewfinder.
 */
internal class MotionRecorder(
    private val sound: MotionSound,
    /** The encoder's surface to draw frames into, or null; returns once the old one isn't drawn to any more. */
    private val draw: (ClipTarget?) -> Unit,
) {
    /** Where the frames go. [unmirror]: turn them back from how a front camera's viewfinder shows them. */
    class ClipTarget(val surface: Surface, val width: Int, val height: Int, val unmirror: Boolean)

    private data class Setup(val stream: Size, val aspect: Float?, val unmirror: Boolean)

    private val thread = HandlerThread("MotionClip", android.os.Process.THREAD_PRIORITY_VIDEO).apply { start() }
    private val handler = Handler(thread.looper)

    // This thread only.
    private var wanted: Setup? = null
    private var running: Setup? = null
    private var active = false
    private var codec: MediaCodec? = null
    private var input: Surface? = null
    private var videoFormat: MediaFormat? = null
    private val video = ClipBuffer()
    private var audioFormat: MediaFormat? = null
    private val audio = ClipBuffer()
    private var lastKeyUs = 0L
    private var keyAskedUs = 0L
    /** The camera stamps its frames with elapsedRealtimeNanos, else with nanoTime. */
    private var realtime: Boolean? = null
    private val shots = mutableListOf<Shot>()

    /** Encoder surface is set up: a photo taken now gets a clip. */
    @Volatile var ready = false
        private set

    /** One photo's clip. [onClip] gets it on this recorder's thread, or null when there is none; exactly once after [taken]. */
    inner class Shot(private val rotation: Int, private val onClip: (Clip?) -> Unit) {
        private var atUs: Long? = null
        private var done = false
        private val endUs get() = atUs!! + MotionClip.AFTER_US
        private val timeout = Runnable { finish("time is up") }

        /** The exposure began, now. */
        fun taken() {
            val boot = SystemClock.elapsedRealtimeNanos()
            val mono = System.nanoTime()
            post {
                if (atUs != null || done) return@post
                atUs = (if (realtime != false) boot else mono) / 1000
                if (codec == null) return@post finish("not recording")
                shots += this
                handler.postDelayed(timeout, MotionClip.AFTER_US / 1000 + LATE_MS)
            }
        }

        /** The photo's own time stamp, once it is known. */
        fun photoAt(nanos: Long) = post {
            val at = atUs ?: return@post
            if (!done && abs(nanos / 1000 - at) < MotionClip.BEFORE_US) atUs = nanos / 1000
        }

        /** No clip after all. */
        fun cancel() = post { if (!done) end(null) }

        fun neededFrom() = atUs!! - MotionClip.BEFORE_US

        fun finishAt(timeUs: Long) {
            // The sound of the last pictures takes its encoder a moment longer.
            if (timeUs >= endUs + (if (audioFormat != null) SOUND_LATE_US else 0)) finish(null)
        }

        fun finish(early: String?) {
            if (done) return
            val at = atUs ?: return end(null)
            val pictures = video.cut(at - MotionClip.BEFORE_US, endUs)
            val format = videoFormat
            val length = if (pictures.isEmpty()) 0 else pictures.last().timeUs - pictures.first().timeUs
            if (early != null) Log.i(TAG, "Clip ends early ($early): ${length / 1000} ms")
            if (format == null || length < MotionClip.SHORTEST_US) return end(null)
            val heard = audio.cut(pictures.first().timeUs, pictures.last().timeUs).filter { it.timeUs >= pictures.first().timeUs }
            end(Clip(format, pictures, audioFormat, heard, rotation, at))
        }

        private fun end(clip: Clip?) {
            done = true
            handler.removeCallbacks(timeout)
            shots -= this
            onClip(clip)
        }
    }

    /** The viewfinder's [stream] (upright), the shape the photo keeps of it, and whether to turn back its mirroring. */
    fun setUp(stream: Size, aspect: Float?, unmirror: Boolean) = post {
        wanted = Setup(stream, aspect, unmirror)
        update()
    }

    fun resume() = post {
        active = true
        update()
    }

    fun pause() = post {
        active = false
        update()
    }

    /** Sound was turned on or off, or the microphone allowed. */
    fun soundChanged() = post { updateSound() }

    fun release() {
        post {
            active = false
            update()
            thread.quitSafely()
        }
    }

    private fun post(block: () -> Unit) {
        // After the release a shot still has to end: its photo waits for that.
        if (!handler.post(block)) block()
    }

    private fun update() {
        val next = wanted.takeIf { active }
        if (next == running) return
        stop(if (next == null) "left" else "viewfinder changed")
        if (next != null) start(next)
    }

    private fun start(setup: Setup) {
        running = setup
        val began = SystemClock.elapsedRealtime()
        try {
            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec = encoder
            val can = encoder.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities
            val (w, h) = MotionClip.size(setup.stream.width, setup.stream.height, setup.aspect, can.widthAlignment, can.heightAlignment)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, MotionClip.bitRate(w, h))
                setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
                setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, MotionClip.KEY_EVERY_US / 1e6f)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            encoder.setCallback(Output(), handler)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = encoder.createInputSurface().also { input = it }
            encoder.start()
            draw(ClipTarget(surface, w, h, setup.unmirror))
            ready = true
            Log.i(TAG, "Recording the viewfinder ${setup.stream} as ${w}x$h with ${encoder.name}, ${SystemClock.elapsedRealtime() - began} ms")
        } catch (e: Exception) {
            Log.w(TAG, "No clips: the encoder didn't start", e)
            stop("no encoder")
            running = setup // not tried again until something changes
        }
    }

    private fun stop(why: String) {
        ready = false
        shots.toList().forEach { it.finish(why) }
        val was = codec
        if (was != null) {
            draw(null)
            sound.stop()
            runCatching { was.stop() }
            was.release()
            input?.release()
            Log.i(TAG, "Recorder off ($why)")
        }
        codec = null
        input = null
        running = null
        videoFormat = null
        audioFormat = null
        realtime = null
        lastKeyUs = 0
        keyAskedUs = 0
        video.clear()
        audio.clear()
    }

    private fun updateSound() {
        val clock = realtime ?: return // started with the first picture
        sound.stop()
        audioFormat = null
        audio.clear()
        if (codec == null) return
        sound.start(
            clock,
            onFormat = { run, format -> post { if (sound.isRun(run)) audioFormat = format } },
            onSample = { run, sample -> post { if (sound.isRun(run)) audio.add(sample) } },
        )
    }

    private inner class Output : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            if (codec === this@MotionRecorder.codec) videoFormat = format
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            if (codec !== this@MotionRecorder.codec) return
            Log.w(TAG, "No clips: the encoder failed", e)
            val setup = running
            stop("encoder failed")
            running = setup
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (codec !== this@MotionRecorder.codec) return
            val isKey = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
            val data = if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                codec.getOutputBuffer(index)?.let { b ->
                    b.position(info.offset)
                    ByteArray(info.size).also { b.get(it) }
                }
            } else null
            codec.releaseOutputBuffer(index, false)
            if (data != null) onPicture(codec, ClipSample(info.presentationTimeUs, isKey, data))
        }
    }

    private fun onPicture(codec: MediaCodec, sample: ClipSample) {
        val now = sample.timeUs
        if (realtime == null) {
            realtime = abs(SystemClock.elapsedRealtimeNanos() / 1000 - now) <= abs(System.nanoTime() / 1000 - now)
            updateSound()
        }
        video.add(sample)
        if (sample.isKey) lastKeyUs = now
        // Encoders count pictures, not time: a slow viewfinder would get its key pictures seconds apart.
        if (now - maxOf(lastKeyUs, keyAskedUs) >= MotionClip.KEY_EVERY_US) {
            keyAskedUs = now
            codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        }
        shots.toList().forEach { it.finishAt(now) }
        // A shutter pressed just now reaches this thread a little later.
        val from = minOf(now - MotionClip.BEFORE_US - MARGIN_US, shots.minOfOrNull { it.neededFrom() } ?: Long.MAX_VALUE)
        video.keepFrom(from)
        // The pictures may start a little earlier, at a key picture: so does the sound.
        audio.keepFrom(minOf(from, video.startUs ?: from))
    }

    companion object {
        const val TAG = "MotionPhoto"
        private const val FPS = 30
        private const val MARGIN_US = 700_000L
        private const val SOUND_LATE_US = 200_000L
        /** A viewfinder that stands still sends no picture that would end the clip. */
        private const val LATE_MS = 1_500L

        /** Runs [block] through [post] and waits for it, briefly: the other side may be gone already. */
        fun handOver(post: (Runnable) -> Boolean, block: () -> Unit) {
            val done = CountDownLatch(1)
            val posted = post(
                Runnable {
                    try {
                        block()
                    } finally {
                        done.countDown()
                    }
                },
            )
            if (posted) done.await(1, TimeUnit.SECONDS)
        }
    }
}

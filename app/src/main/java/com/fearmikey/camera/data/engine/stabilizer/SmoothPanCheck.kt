package com.fearmikey.camera.data.engine.stabilizer

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.fearmikey.camera.domain.stabilizer.SmoothPanBudget
import com.fearmikey.camera.domain.stabilizer.SmoothPanBudget.Speed
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Measures once, in the background, whether this phone's GPU can do Smooth pan's work, and
 * remembers the answer until Android is updated (its graphics driver may change with it) or Smooth
 * pan is chosen anew. Nothing waits for it: until it is done, videos record with Standard.
 */
object SmoothPanCheck {
    private const val TAG = "SmoothPan"
    private const val PREFS = "smooth_pan_check"
    private const val KEY = "result"
    private const val KEY_BEHIND = "fell_behind"

    /** Raise when the check or the work it stands for changes. */
    private const val VERSION = 2

    private const val WIDTH = 1920
    private const val HEIGHT = 1080
    private const val FRAMES = 15
    /** A slow phone's viewfinder shouldn't stutter for long: enough is known after this (without the warm-up). */
    private const val ENOUGH_MS = 400.0

    /** `adb shell setprop log.tag.SmoothPanForce VERBOSE`: always run it (DEBUG: but let it give up). Debuggable builds only. */
    private const val FORCE_TAG = "SmoothPanForce"

    private val _speed = MutableStateFlow<Speed>(Speed.Unknown)
    val speed: StateFlow<Speed> = _speed

    /** The last attempt to record with Smooth pan found too little free memory. */
    private val _memoryShort = MutableStateFlow(false)
    val memoryShort: StateFlow<Boolean> = _memoryShort

    private var handler: Handler? = null
    @Volatile private var recording = false
    @Volatile private var running = false

    fun forced(context: Context): Boolean = ClipTrace.enabled(context) && Log.isLoggable(FORCE_TAG, Log.DEBUG)

    /** Forced, and not to give up either. */
    fun forcedThroughout(context: Context): Boolean = ClipTrace.enabled(context) && Log.isLoggable(FORCE_TAG, Log.VERBOSE)

    /** Background thread, at app start: the remembered answer, so the first Video bind already knows it. */
    fun preload(context: Context) {
        val stored = remembered(context.applicationContext) ?: return
        if (_speed.compareAndSet(Speed.Unknown, stored)) Log.i(TAG, "Speed check (remembered): ${SmoothPanBudget.refusal(stored) ?: "fast enough"}")
    }

    /** Main thread. Reads the remembered answer, or measures after [delayMs] when there is none. Returns at once. */
    fun request(context: Context, delayMs: Long) {
        if (_speed.value != Speed.Unknown || running) return
        running = true
        val app = context.applicationContext
        val h = handler ?: Handler(HandlerThread("SmoothPanCheck").apply { start() }.looper)
            .also { handler = it }
        h.post {
            val stored = remembered(app)
            if (stored != null) finish(stored, "remembered") else h.postDelayed({ measure(app, h) }, delayMs)
        }
    }

    /** Main thread. Smooth pan was chosen (again): an earlier refusal is looked at afresh. */
    fun recheck(context: Context) {
        val before = _speed.value
        if (before is Speed.Enough || running) return
        if (before != Speed.Unknown) {
            _speed.value = Speed.Unknown
            store(context.applicationContext, null)
        }
        _memoryShort.value = false
        request(context, 0)
    }

    /** A recording has the GPU to itself: a check under way stops, and runs after it. */
    fun recording(on: Boolean) {
        recording = on
    }

    fun fellBehind(context: Context) {
        if (_speed.value !is Speed.Enough) return
        val p = prefs(context)
        p.edit().putInt(KEY_BEHIND, p.getInt(KEY_BEHIND, 0) + 1).apply()
        _speed.value = Speed.FellBehind
    }

    /** GL failed outside the check (not remembered: it may work the next time the app starts). */
    fun failed() {
        _speed.value = Speed.Unusable
    }

    fun memoryShort(short: Boolean) {
        _memoryShort.value = short
    }

    private fun measure(context: Context, h: Handler) {
        if (recording) {
            h.postDelayed({ measure(context, h) }, 5_000)
            return
        }
        val gl = StabilizerGl()
        val result = try {
            gl.start()
            var total = 0.0
            val samples = gl.time(WIDTH, HEIGHT, FRAMES) { ms, count ->
                if (count > SmoothPanBudget.WARM_UP) total += ms
                !recording && (count < SmoothPanBudget.WARM_UP + 3 || total < ENOUGH_MS)
            }
            Log.i(TAG, "Speed check: " + samples.joinToString(" ") { "%.1f".format(java.util.Locale.ROOT, it) } + " ms per 1080p frame")
            val ms = SmoothPanBudget.frameMs(samples)
            when {
                recording || ms == null -> null
                SmoothPanBudget.fastEnough(ms) -> Speed.Enough(ms)
                else -> Speed.TooSlow(ms)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Speed check failed: ${e.message}")
            Speed.Unusable
        } finally {
            runCatching { gl.release() }
        }
        if (result == null) {
            h.postDelayed({ measure(context, h) }, 5_000)
            return
        }
        store(context, result)
        finish(result, "measured")
    }

    private fun finish(result: Speed, how: String) {
        Log.i(TAG, "Speed check ($how): " + (SmoothPanBudget.refusal(result) ?: "fast enough, ${(result as? Speed.Enough)?.frameMs?.let { "%.1f".format(java.util.Locale.ROOT, it) }} ms"))
        running = false
        _speed.value = result
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Tied to this very phone and Android build: a backup restored elsewhere doesn't count. */
    private fun id() = "$VERSION ${Build.FINGERPRINT} "

    private fun store(context: Context, result: Speed?) {
        val text = when (result) {
            is Speed.Enough -> result.frameMs.toString()
            is Speed.TooSlow -> result.frameMs.toString()
            Speed.Unusable -> "unusable"
            else -> null
        }
        prefs(context).edit().remove(KEY_BEHIND).apply { if (text == null) remove(KEY) else putString(KEY, id() + text) }.apply()
    }

    private fun remembered(context: Context): Speed? {
        val text = prefs(context).getString(KEY, null)?.takeIf { it.startsWith(id()) }?.removePrefix(id()) ?: return null
        if (text == "unusable") return Speed.Unusable
        val ms = text.toDoubleOrNull() ?: return null
        return when {
            !SmoothPanBudget.fastEnough(ms) -> Speed.TooSlow(ms)
            prefs(context).getInt(KEY_BEHIND, 0) >= SmoothPanBudget.MAX_FELL_BEHIND -> Speed.FellBehind
            else -> Speed.Enough(ms)
        }
    }
}

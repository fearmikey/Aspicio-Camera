package com.fearmikey.camera.data.engine.stabilizer

import android.content.Context
import android.os.Build
import android.util.Log
import com.fearmikey.camera.domain.stabilizer.GyroClock
import com.fearmikey.camera.domain.stabilizer.GyroDelay
import com.fearmikey.camera.domain.stabilizer.GyroDelayBook
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * What is known about this phone's gyro delay ([GyroDelayBook]), kept per Android build (an update may
 * change the sensor's driver). Numbers only: no picture is ever stored.
 */
object GyroDelays {
    private const val TAG = "AppStabilizer"
    private const val PREFS = "gyro_delay"

    /**
     * Debuggable builds only: `adb shell setprop log.tag.AspicioGyroDelay VERBOSE` ignores the value measured
     * beforehand for this model and keeps a separate record, so a phone can show that it finds the value by itself.
     */
    private const val FROM_ZERO_TAG = "AspicioGyroDelay"

    private fun fromZero(context: Context) = ClipTrace.enabled(context) && Log.isLoggable(FROM_ZERO_TAG, Log.VERBOSE)

    private var book: GyroDelayBook? = null
    private var key = ""
    private val recent = ArrayDeque<String>()

    /** Counts up when [lateNanos] may have changed. */
    private val _changes = MutableStateFlow(0)
    val changes: StateFlow<Int> = _changes

    /** Reads the stored record; call it off the main thread first (app start). */
    @Synchronized
    fun load(context: Context) {
        book(context)
    }

    private fun book(context: Context): GyroDelayBook {
        val zero = fromZero(context)
        val wanted = (if (zero) "zero " else "") + Build.FINGERPRINT
        book?.takeIf { key == wanted }?.let { return it }
        return GyroDelayBook(if (zero) null else GyroClock.lateMs(Build.MODEL)).also {
            it.load(prefs(context).getString(wanted, null))
            book = it
            key = wanted
            Log.i(TAG, "Gyro delay${if (zero) " (from zero)" else ""}: ${it.describe()}")
        }
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** To take off SensorEvent.timestamp; null while it isn't known well enough. */
    @Synchronized
    fun lateNanos(context: Context): Long? = book(context).lateMs?.let { (it * 1e6).toLong() }

    @Synchronized
    fun wants(context: Context): Boolean = book(context).wants(System.currentTimeMillis())

    @Synchronized
    fun add(context: Context, outcome: GyroDelay.Outcome, lens: String?, cost: String) {
        val b = book(context)
        val before = b.lateMs
        b.add(outcome, lens, System.currentTimeMillis())
        val text = when (outcome) {
            is GyroDelay.Outcome.Found -> "%.2f ms +-%.2f, gain %.3f, explains %.3f".format(java.util.Locale.ROOT, outcome.lateMs, outcome.plusMinus, outcome.gain, outcome.explained)
            is GyroDelay.Outcome.Refused -> "refused, ${outcome.reason}${if (outcome.speaksAgainstUs) " (against us)" else ""}: ${outcome.detail}"
        }
        remember("clip, lens ${lens ?: "-"}: $text ($cost)")
        Log.i(TAG, "Gyro delay: ${b.describe()}")
        store(context, b)
        if (before != b.lateMs) _changes.value++
    }

    /** The guided calibration found [ms]. */
    @Synchronized
    fun guided(context: Context, ms: Double) {
        val b = book(context)
        b.guided(ms, System.currentTimeMillis())
        Log.i(TAG, "Gyro delay: ${b.describe()}")
        store(context, b)
        _changes.value++
    }

    /** What the guided calibration found on this phone, null when it wasn't done. */
    @Synchronized
    fun guidedMs(context: Context): Double? = book(context).guidedMs

    private fun store(context: Context, b: GyroDelayBook) {
        // Only the newest build's records are worth keeping.
        prefs(context).edit().apply { prefs(context).all.keys.filter { !it.endsWith(Build.FINGERPRINT) }.forEach(::remove) }.putString(key, b.save()).apply()
    }

    /** Something worth knowing about an attempt, for the log and the next clip's test data. */
    @Synchronized
    fun remember(text: String) {
        Log.i(TAG, "Gyro delay, $text")
        recent.addLast("gyro delay, $text")
        while (recent.size > 12) recent.removeFirst()
    }

    /** For the test data: what is known, and the last attempts. */
    @Synchronized
    fun report(context: Context): List<String> = listOf(book(context).describe()) + recent
}

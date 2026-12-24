package com.fearmikey.camera.data.repository

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.fearmikey.camera.data.engine.processing.ZoomEnhancer
import com.fearmikey.camera.domain.model.DeviceLimits
import com.fearmikey.camera.domain.model.DeviceSpecs

/**
 * What this phone's memory allows ([DeviceLimits.of]). The facts are read once per Android build
 * and kept (an update can change them); the decision is made anew each time, so an app update with
 * other limits applies at once. Not on the main thread.
 */
object DeviceLimitsSource {
    private const val TAG = "DeviceLimits"
    private const val KEY_BUILD = "build"
    private const val KEY_SPECS = "specs"

    fun read(context: Context): DeviceLimits {
        val started = SystemClock.elapsedRealtime()
        val store = context.getSharedPreferences("device_specs", Context.MODE_PRIVATE)
        val kept = if (store.getString(KEY_BUILD, null) == Build.FINGERPRINT) DeviceSpecs.decode(store.getString(KEY_SPECS, null)) else null
        val specs = kept ?: ZoomEnhancer.deviceSpecs(context).also {
            store.edit().putString(KEY_BUILD, Build.FINGERPRINT).putString(KEY_SPECS, it.encode()).apply()
        }
        return DeviceLimits.of(specs).also {
            Log.i(TAG, "$specs -> $it (${if (kept != null) "kept" else "read"}, ${SystemClock.elapsedRealtime() - started} ms)")
        }
    }
}

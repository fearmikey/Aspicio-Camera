package com.fearmikey.camera.data.engine.stabilizer

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler

/** Gyroscope samples at up to 200 Hz, the most Android gives without an extra permission. */
internal class GyroSource(context: Context, private val onSample: (Long, Float, Float, Float) -> Unit) : SensorEventListener {
    private val manager = context.getSystemService(SensorManager::class.java)
    private val sensor: Sensor? = manager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private var on = false

    /** Samples arrive on [handler]'s thread. */
    fun start(handler: Handler): Boolean {
        if (!on && sensor != null) on = manager.registerListener(this, sensor, PERIOD_US, 0, handler)
        return on
    }

    fun stop() {
        if (on) manager?.unregisterListener(this)
        on = false
    }

    override fun onSensorChanged(event: SensorEvent) = onSample(event.timestamp, event.values[0], event.values[1], event.values[2])

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        private const val PERIOD_US = 5_000

        fun available(context: Context): Boolean =
            context.getSystemService(SensorManager::class.java)?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null
    }
}

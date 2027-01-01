package com.fearmikey.camera.data.engine

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.camera.video.AudioSpec
import androidx.camera.video.Recorder
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.fearmikey.camera.domain.model.CamcorderMic
import com.fearmikey.camera.domain.model.ConnectedMics
import com.fearmikey.camera.domain.model.MicPolicy
import com.fearmikey.camera.domain.model.MicUse
import com.fearmikey.camera.domain.model.UserPreferences

/**
 * USB, wired and Bluetooth microphones for videos (the choice is [MicPolicy]'s).
 *
 * CameraX's Recorder doesn't let the app pick a device, so the audio source decides: CAMCORDER stays
 * on the phone's microphones, MIC follows what is connected (USB and wired first, Bluetooth only while
 * its link is open). MediaRecorder does the same, so both recording paths behave alike. Phones whose
 * CAMCORDER has only one microphone ([CamcorderMic]) use MIC for their own microphones, too.
 *
 * Follows the connected devices between onStart and onStop.
 */
class ExternalMics(context: Context) : DefaultLifecycleObserver {
    private val audio = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    var connected: ConnectedMics = read()
        private set

    /** Called on the main thread when [connected] has changed. */
    var onChange: (() -> Unit)? = null

    /** A recording with an external mic runs ([begin]). */
    private var recording = false
    private var linkOpen = false

    private val singleCamcorderMic = CamcorderMic.isSingle(Build.MANUFACTURER, Build.DEVICE)

    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = update()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = update()
    }

    /**
     * Only for the log: what Android really records from. Asked once per clip instead of with an
     * AudioRecordingCallback, which Android 12 keeps calling after it was unregistered.
     */
    private val logRoute = Runnable {
        Log.i(TAG, "Recording sound from " + audio.activeRecordingConfigurations.joinToString { config ->
            config.audioDevice?.let { "${it.productName} (type ${it.type})" } ?: "an unknown device"
        }.ifEmpty { "nothing" })
    }

    override fun onStart(owner: LifecycleOwner) {
        // Reports the devices that are there already, too.
        audio.registerAudioDeviceCallback(devices, handler)
    }

    override fun onStop(owner: LifecycleOwner) {
        audio.unregisterAudioDeviceCallback(devices)
    }

    private fun read(): ConnectedMics {
        val types = audio.getDevices(AudioManager.GET_DEVICES_INPUTS).map { it.type }
        return ConnectedMics(wired = types.any { it in WIRED }, bluetooth = types.any { it in BLUETOOTH })
    }

    private fun update() {
        val now = read()
        if (now == connected) return
        connected = now
        Log.i(TAG, "Connected: $now")
        onChange?.invoke()
    }

    /** What a recording with [prefs] would use now. */
    fun use(prefs: UserPreferences): MicUse = MicPolicy.use(prefs.microphone, connected)

    /** A recording with [prefs] takes its sound from MIC, not CAMCORDER. */
    fun usesMicSource(prefs: UserPreferences): Boolean =
        MicPolicy.usesMicSource(use(prefs), connected, singleCamcorderMic)

    /** MediaRecorder's audio source for [prefs]. */
    fun sourceFor(prefs: UserPreferences): Int =
        if (usesMicSource(prefs)) MediaRecorder.AudioSource.MIC else MediaRecorder.AudioSource.CAMCORDER

    /**
     * A recording with sound starts. Opens the Bluetooth link for [MicUse.BLUETOOTH]; that takes about a
     * second, during which Android records from another microphone. Any thread; needs an [end].
     */
    @Synchronized
    fun begin(use: MicUse) {
        end() // one that failed to start
        if (use == MicUse.PHONE) return
        recording = true
        handler.postDelayed(logRoute, ROUTE_LOG_MS)
        if (use != MicUse.BLUETOOTH) return
        try {
            val device = audio.availableCommunicationDevices.firstOrNull { it.type in BLUETOOTH }
            linkOpen = device != null && audio.setCommunicationDevice(device)
            Log.i(TAG, "Bluetooth link to ${device?.productName}: ${if (linkOpen) "requested" else "refused"}")
        } catch (e: Exception) {
            Log.w(TAG, "Bluetooth link failed, recording with another microphone", e)
        }
    }

    /** Any thread. Does nothing when nothing runs. */
    @Synchronized
    fun end() {
        if (!recording) return
        recording = false
        handler.removeCallbacks(logRoute)
        if (linkOpen) audio.clearCommunicationDevice()
        linkOpen = false
    }

    companion object {
        private const val TAG = "ExternalMics"
        /** Long enough for a Bluetooth link to open. */
        private const val ROUTE_LOG_MS = 3000L
        private val WIRED = setOf(
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_ACCESSORY, AudioDeviceInfo.TYPE_WIRED_HEADSET,
        )
        private val BLUETOOTH = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET)
    }
}

/**
 * Records with MIC instead of CAMCORDER ([ExternalMics.usesMicSource]). CameraX 1.7.0 restricts this to its
 * own libraries, like the hook in MicLevelProcessor.kt.
 */
@SuppressLint("RestrictedApi")
internal fun Recorder.Builder.useMicSource(): Recorder.Builder = setAudioSource(AudioSpec.SOURCE_MIC)

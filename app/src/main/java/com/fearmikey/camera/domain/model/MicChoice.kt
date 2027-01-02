package com.fearmikey.camera.domain.model

/** "Microphone" (Settings > Video): what videos record their sound with. Persisted by name in microphone. */
enum class MicChoice { AUTO, PHONE, BLUETOOTH }

/** The kinds of external microphones that are connected right now. */
data class ConnectedMics(val wired: Boolean = false, val bluetooth: Boolean = false)

/** What a recording's sound comes from. */
enum class MicUse { PHONE, WIRED, BLUETOOTH }

/** Which microphone a recording uses, free of Android types (MicPolicyTest). */
object MicPolicy {
    /**
     * Bluetooth only when it was chosen: earbuds are often connected for music, and would make the
     * sound of a video worse than the phone's. A chosen one that isn't connected counts as [MicChoice.AUTO].
     */
    fun use(choice: MicChoice, connected: ConnectedMics): MicUse = when {
        choice == MicChoice.PHONE -> MicUse.PHONE
        choice == MicChoice.BLUETOOTH && connected.bluetooth -> MicUse.BLUETOOTH
        connected.wired -> MicUse.WIRED
        else -> MicUse.PHONE
    }

    /**
     * Whether [use] is recorded with Android's microphone source instead of the camcorder one. That source
     * follows what is connected, so external mics need it. The phone's own only do where the camcorder source
     * has a [singleCamcorderMic] ([CamcorderMic]), and not with a mic plugged in, which would be recorded instead.
     */
    fun usesMicSource(use: MicUse, connected: ConnectedMics, singleCamcorderMic: Boolean): Boolean =
        use != MicUse.PHONE || (singleCamcorderMic && !connected.wired)
}

package com.fearmikey.camera.domain.model

/**
 * Phones whose camcorder audio source records with only one of their microphones, while the plain
 * microphone source uses them all. Only phones where that is known: elsewhere the camcorder source is
 * the one meant for videos (issue #126, MicPolicyTest).
 */
object CamcorderMic {
    /**
     * Fairphone (Gen. 6) and 6+: the camcorder source is routed to the "back" microphone alone, the one
     * at the top, and the microphone source to both (audio_policy_configuration.xml and
     * resourcemanager_volcano_mtp.xml in LineageOS/android_device_fairphone_FP6, which CalyxOS shares).
     */
    private val SINGLE = setOf("fairphone/fp6")

    fun isSingle(manufacturer: String, device: String): Boolean = "$manufacturer/$device".lowercase() in SINGLE
}

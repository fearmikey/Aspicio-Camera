package com.fearmikey.camera.domain.model

/**
 * The "What's new" notification after an update (feature_map.whats_new). Pure Kotlin so
 * WhatsNewTest runs on the JVM; WhatsNewNotifier does the Android side.
 *
 * Versions are compared by their base code (app/build.gradle.kts `baseVersionCode`): the per-ABI
 * builds use `base * 10 + n` (n = 1..4), the universal build plain `base`, so switching between
 * them is not an update.
 */
object WhatsNew {
    /** Codes above this are per-ABI codes (`base * 10 + n`). Holds while baseVersionCode < 100. */
    const val ABI_SPLIT_THRESHOLD = 100

    /** Where the Gradle task `whatsNewAsset` puts this version's fastlane changelog in the APK. */
    const val NOTES_ASSET = "whatsnew/changelog.txt"

    /** The release a versionCode belongs to, whether it is a per-ABI or a universal build's code. */
    fun baseOf(versionCode: Long): Int =
        (if (versionCode > ABI_SPLIT_THRESHOLD) versionCode / 10 else versionCode).toInt()

    /** What to do at app start: post the notification or not, and the base code to store (null = leave it). */
    data class Decision(val notify: Boolean, val store: Int?)

    /**
     * @param lastSeen the stored base code of the last version that ran here; null on a fresh
     *   install (or an update from a version before this feature, which stored nothing).
     * @param currentVersionCode this build's versionCode (per-ABI or universal).
     * @param enabled Settings > Advanced > "What's new notifications".
     * @param setupDone the setup (onboarding) was already finished on this device when the app
     *   opened (read before the delay). With nothing stored, that means an update from a version
     *   before this feature (1.4.0 and older); a new install opens with the setup unfinished.
     */
    fun decide(lastSeen: Int?, currentVersionCode: Long, enabled: Boolean, setupDone: Boolean = false): Decision {
        val current = baseOf(currentVersionCode)
        val stored = lastSeen?.let { baseOf(it.toLong()) }
        return when {
            // Update from a version that stored nothing yet: announce it like any other update.
            stored == null && setupDone -> Decision(notify = enabled, store = current)
            // Fresh install: the setup introduces the app, nothing to announce.
            stored == null -> Decision(notify = false, store = current)
            stored == current -> Decision(notify = false, store = null)
            // Downgrade (or a test build): remember it, but there is nothing new to show.
            stored > current -> Decision(notify = false, store = current)
            else -> Decision(notify = enabled, store = current)
        }
    }

    /** The notification's title. */
    fun title(versionName: String): String = "What's new in Aspicio Camera $versionName"

    /** Shown when this version has no changelog file (see [NOTES_ASSET]). */
    const val FALLBACK_BODY = "Tap to see what changed"

    /** The release notes as shipped ([NOTES_ASSET]'s text), or null when missing or blank. */
    fun notes(raw: String?): String? = raw?.trim()?.replace("\r\n", "\n")?.takeIf { it.isNotEmpty() }

    /** The collapsed notification's one line: the first note without its bullet. */
    fun summary(notes: String?): String =
        notes?.lineSequence()?.map { it.trim().trimStart('•', '-', '*').trim() }?.firstOrNull { it.isNotEmpty() }
            ?: FALLBACK_BODY
}

package com.fearmikey.camera.ui.util

import android.annotation.SuppressLint
import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.LocaleList
import android.view.ViewTreeObserver
import androidx.core.content.edit
import java.util.Locale

/**
 * The languages the app is translated to: one list for the setup, the settings and the tests
 * (TranslationCompletenessTest compares it with res/values-* and res/xml/locales_config.xml).
 * Each is shown under its own name, so it can be found in a screen one can't read.
 */
enum class Language(val tag: String, val nativeName: String) {
    CZECH("cs", "Čeština"),
    GERMAN("de", "Deutsch"),
    ENGLISH("en", "English"),
    SPANISH("es", "Español"),
    FRENCH("fr", "Français"),
    ITALIAN("it", "Italiano"),
    DUTCH("nl", "Nederlands"),
    POLISH("pl", "Polski"),
    PORTUGUESE("pt", "Português"),
    TURKISH("tr", "Türkçe"),
    RUSSIAN("ru", "Русский"),
    HEBREW("he", "עברית"),
    URDU("ur", "اردو"),
    ARABIC("ar", "العربية"),
    PERSIAN("fa", "فارسی"),
    CHINESE_SIMPLIFIED("zh-CN", "简体中文");

    companion object {
        /**
         * The language of a BCP 47 tag or a list of them (the first counts), null for none or one the
         * app doesn't have. The region doesn't matter: Android's own settings can store "de-AT".
         */
        fun of(tags: String): Language? {
            val wanted = tags.substringBefore(',').substringBefore('-').lowercase(Locale.ROOT)
            // Java's old code for Hebrew, which Android still uses in places.
            val code = if (wanted == "iw") "he" else wanted
            return entries.firstOrNull { it.tag.substringBefore('-') == code }
        }
    }
}

/**
 * The app's own language, independent of the system language.
 *
 * Android 13+ has this built in ([LocaleManager]); the system stores the choice, restarts the
 * activity and localizes every context. Android 12 has no such setting, so there the choice
 * is kept in SharedPreferences and applied by hand:
 *  - every Activity wraps its base context ([wrap], from `attachBaseContext`), and
 *  - [applyToApplication] localizes the application resources, which notifications and services
 *    read (from `Application.onCreate` / `onConfigurationChanged`, because a system configuration
 *    change resets them).
 *  - [refresh] restarts an activity that was under the one where the language changed.
 */
object AppLanguage {

    private const val PREFS_NAME = "app_language"
    private const val KEY_TAG = "tag"

    /** True once the application resources were switched away from the system language. */
    @Volatile
    private var applicationOverridden = false

    /** The app's own language, or null when it follows the system. */
    fun current(context: Context): Language? = Language.of(currentTag(context))

    private fun currentTag(context: Context): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return storedTag(context)
        return try {
            context.getSystemService(LocaleManager::class.java)?.applicationLocales?.toLanguageTags().orEmpty()
        } catch (_: Throwable) {
            // Compose Preview has no LocaleManager.
            ""
        }
    }

    /** Sets the app's language; null returns to the system's. */
    fun set(context: Context, language: Language?) {
        val languageTag = language?.tag.orEmpty()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                context.getSystemService(LocaleManager::class.java)?.applicationLocales =
                    LocaleList.forLanguageTags(languageTag)
            } catch (_: Throwable) {
                // Ignore in preview / unsupported.
            }
            return
        }
        if (languageTag == storedTag(context)) return
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putString(KEY_TAG, languageTag) }
        applyToApplication(context)
        context.findActivity()?.let(::recreateOnceFocused)
    }

    /**
     * Android 12: restarts [activity] when it still shows another language than the chosen one,
     * like the camera under the settings where the language changed.
     */
    fun refresh(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
        val wanted = storedLocale(activity) ?: Resources.getSystem().configuration.locales.get(0)
        if (activity.resources.configuration.locales.get(0) != wanted) activity.recreate()
    }

    /**
     * Android 12: returns [base] localized to the chosen language, for
     * `Activity.attachBaseContext`. Returns [base] itself on Android 13+ or when following the
     * system language.
     */
    @SuppressLint("AppBundleLocaleChanges") // The app ships as APKs, never as language splits.
    fun wrap(base: Context): Context {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return base
        val locale = storedLocale(base) ?: return base
        val override = Configuration().apply { setLocales(LocaleList(locale)) }
        return base.createConfigurationContext(override)
    }

    /**
     * Android 12: switches the application resources and the default [Locale] (used for date
     * and number formatting) to the chosen language, or back to the system languages. No-op on
     * Android 13+ and when the app has always followed the system language.
     */
    @SuppressLint("AppBundleLocaleChanges") // See wrap().
    @Suppress("DEPRECATION") // Resources.updateConfiguration: the only way to relocalize app-level resources in place.
    fun applyToApplication(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
        val chosen = storedLocale(context)
        if (chosen == null && !applicationOverridden) return
        try {
            val locales = chosen?.let { LocaleList(it) } ?: Resources.getSystem().configuration.locales
            val resources = context.applicationContext.resources
            if (resources.configuration.locales != locales) {
                val config = Configuration(resources.configuration).apply { setLocales(locales) }
                resources.updateConfiguration(config, resources.displayMetrics)
            }
            // Like the framework does: the resources' best-matching locale leads the defaults.
            LocaleList.setDefault(resources.configuration.locales)
            applicationOverridden = chosen != null
        } catch (_: Throwable) {
            // Keep the system language rather than fail app start.
        }
    }

    /**
     * Android 12: lays [activity] out in the direction of the app's language. Its window otherwise
     * takes the system language's, and keeps it when the activity restarts.
     */
    fun applyLayoutDirection(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
        activity.window.decorView.layoutDirection = activity.resources.configuration.layoutDirection
    }

    /**
     * Restarts [activity] when its own window has the focus. Restarted while the language dialog
     * still closes, Android leaves the focus on the dialog: Back and screen readers then don't work.
     */
    private fun recreateOnceFocused(activity: Activity) {
        val view = activity.window.decorView
        if (view.hasWindowFocus()) {
            activity.recreate()
            return
        }
        view.viewTreeObserver.addOnWindowFocusChangeListener(object : ViewTreeObserver.OnWindowFocusChangeListener {
            override fun onWindowFocusChanged(hasFocus: Boolean) {
                if (!hasFocus) return
                view.viewTreeObserver.removeOnWindowFocusChangeListener(this)
                view.post { activity.recreate() }
            }
        })
    }

    private fun storedTag(context: Context): String = try {
        // applicationContext is still null while the Application itself is being attached.
        (context.applicationContext ?: context)
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_TAG, "")
            .orEmpty()
    } catch (_: Throwable) {
        ""
    }

    private fun storedLocale(context: Context): Locale? =
        storedTag(context).takeIf { it.isNotEmpty() }?.let(Locale::forLanguageTag)

    private tailrec fun Context.findActivity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }
}

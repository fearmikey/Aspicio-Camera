package com.fearmikey.camera

import android.app.Activity
import android.app.Application
import android.content.res.Configuration
import android.os.Bundle
import android.util.Log
import androidx.camera.camera2.Camera2Config
import androidx.camera.core.CameraXConfig
import com.fearmikey.camera.data.engine.processing.PortraitNetworks
import com.fearmikey.camera.data.repository.LauncherIconSwitcher
import com.fearmikey.camera.ui.util.AppLanguage

class CameraApp : Application(), CameraXConfig.Provider {
    /** Settings > App icon; the change waits until the app is left (see LauncherIconSwitcher). */
    val iconSwitcher by lazy { LauncherIconSwitcher(this) }

    /** CameraX's debug lines are off: since 1.6 it writes several for many requests, also while recording. */
    override fun getCameraXConfig(): CameraXConfig =
        CameraXConfig.Builder.fromConfig(Camera2Config.defaultConfig()).setMinimumLoggingLevel(Log.INFO).build()

    override fun onCreate() {
        super.onCreate()
        AppLanguage.applyToApplication(this)
        PortraitNetworks.attach(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var started = 0

            override fun onActivityStarted(activity: Activity) {
                AppLanguage.refresh(activity)
                if (started++ == 0) PortraitNetworks.setForeground(true)
            }

            override fun onActivityStopped(activity: Activity) {
                started = (started - 1).coerceAtLeast(0)
                if (started == 0) PortraitNetworks.setForeground(false)
                // Not on a rotation: the activity starts again right away.
                if (started == 0 && !activity.isChangingConfigurations) iconSwitcher.applyPending()
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) =
                AppLanguage.applyLayoutDirection(activity)

            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        AppLanguage.applyToApplication(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        PortraitNetworks.onTrimMemory(level)
    }
}

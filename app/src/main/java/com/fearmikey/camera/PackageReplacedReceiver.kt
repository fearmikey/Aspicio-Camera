package com.fearmikey.camera

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Right after an update (ACTION_MY_PACKAGE_REPLACED, delivered with no activity running) removes
 * a second launcher icon: when an update changes the default icon, someone who had picked another
 * one would otherwise see both until they next open and leave the app (AppIcon.cleanupPlan).
 */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        (context.applicationContext as? CameraApp)?.iconSwitcher?.applyPending()
    }
}

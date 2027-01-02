package com.fearmikey.camera

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.fearmikey.camera.data.repository.UserPreferencesRepository
import com.fearmikey.camera.domain.model.WhatsNew
import kotlinx.coroutines.flow.first

/**
 * The "What's new" notification, posted once on the first start after an update (owner-requested
 * 2026-12-19: no popup, people open a camera to shoot). Quiet channel, never a dialog or a
 * permission prompt: without POST_NOTIFICATIONS (Android 13+) it is skipped. The permission is
 * asked for in the setup's permissions page and by Settings > Advanced > "What's new
 * notifications". Tapping opens [WhatsNewActivity]. Rules in [WhatsNew].
 */
object WhatsNewNotifier {
    private const val TAG = "WhatsNew"
    const val CHANNEL_ID = "whats_new"
    private const val NOTIFICATION_ID = 2001

    /** Whether a notification would show: Android's per-app switch plus, on 13+, the permission. */
    fun canPost(context: Context): Boolean {
        val permitted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        return permitted && NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    /** This version's release notes from the APK (WhatsNew.NOTES_ASSET), or null when it has none. */
    fun readNotes(context: Context): String? = WhatsNew.notes(
        runCatching { context.assets.open(WhatsNew.NOTES_ASSET).use { it.readBytes().toString(Charsets.UTF_8) } }.getOrNull()
    )

    /**
     * Run once per start, off the main thread and after the camera is up (MainActivity): compares
     * the stored last-seen version with this one, posts the notification on an update, and stores
     * the current version.
     */
    suspend fun checkOnLaunch(context: Context, repository: UserPreferencesRepository, setupDoneAtLaunch: Boolean) {
        val prefs = repository.userPreferencesFlow.first()
        val decision = WhatsNew.decide(
            lastSeen = repository.lastSeenVersionCode(),
            currentVersionCode = BuildConfig.VERSION_CODE.toLong(),
            enabled = prefs.whatsNewNotifications,
            setupDone = setupDoneAtLaunch,
        )
        val posted = decision.notify && canPost(context) && post(context)
        decision.store?.let { repository.updateLastSeenVersionCode(it) }
        Log.i(TAG, "check: notify=${decision.notify} posted=$posted store=${decision.store}")
    }

    @SuppressLint("MissingPermission") // checked by canPost() right before
    private fun post(context: Context): Boolean = runCatching {
        val app = context.applicationContext
        val fallback = app.getString(R.string.whats_new_fallback)
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, app.getString(R.string.whats_new), NotificationManager.IMPORTANCE_LOW).apply {
                    description = app.getString(R.string.whats_new_channel_description)
                }
            )
        }
        val notes = readNotes(context)
        // Joins the app's task when the camera is open (Back returns to it); never clears it.
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, WhatsNewActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(app.getString(R.string.whats_new_title, BuildConfig.VERSION_NAME))
            .setContentText(WhatsNew.summary(notes) ?: fallback)
            .setStyle(NotificationCompat.BigTextStyle().bigText(notes ?: fallback))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        true
    }.getOrElse {
        Log.w(TAG, "post failed", it)
        false
    }
}

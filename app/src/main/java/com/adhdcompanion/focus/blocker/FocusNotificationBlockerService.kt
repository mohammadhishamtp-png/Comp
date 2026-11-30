package com.adhdcompanion.focus.blocker

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat

/**
 * Genuine NotificationListenerService for Regain-style "Block Notifications" in Ultra Focus.
 * Cancels distracting notifications while a focus lock or live focus timer is running,
 * always sparing system UI, emergency/dialer calls, own app alarms, and whitelisted study tools.
 */
class FocusNotificationBlockerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        isConnectedLive = true
    }

    override fun onListenerDisconnected() {
        isConnectedLive = false
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        if (pkg == packageName || pkg in ESSENTIAL_NOTIFICATION_PACKAGES) return

        val lockManager = FocusLockManager.getInstance(this)
        if (!lockManager.shouldBlockNotificationsNow()) return

        val cfg = lockManager.config.value
        if (pkg in cfg.allowedStudyTools) return

        // Preserve ongoing calls, clock alarms, or system media/navigation when not explicitly blocked
        if (sbn.isOngoing && pkg !in cfg.selectedPackages) return

        runCatching {
            cancelNotification(sbn.key)
            lockManager.recordBlockedNotification()
        }
    }

    companion object {
        @Volatile
        var isConnectedLive: Boolean = false
            private set

        private val ESSENTIAL_NOTIFICATION_PACKAGES = setOf(
            "android",
            "com.android.systemui",
            "com.android.phone",
            "com.android.server.telecom",
            "com.google.android.dialer",
            "com.android.dialer",
            "com.samsung.android.dialer",
            "com.android.deskclock",
            "com.google.android.deskclock"
        )

        fun isNotificationAccessEnabled(context: Context): Boolean {
            if (isConnectedLive) return true
            val enabledByCompat = runCatching {
                context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)
            }.getOrDefault(false)
            if (enabledByCompat) return true

            val expected = ComponentName(context, FocusNotificationBlockerService::class.java)
            val setting = runCatching {
                Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
            }.getOrNull() ?: return false
            val flat = expected.flattenToString()
            val shortFlat = expected.flattenToShortString()
            return setting.split(':').any {
                it.equals(flat, ignoreCase = true) || it.equals(shortFlat, ignoreCase = true)
            }
        }

        fun openNotificationListenerSettings(context: Context) {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
                .onFailure { FocusBlockerAccessibilityService.openAppInfoSettings(context) }
        }
    }
}

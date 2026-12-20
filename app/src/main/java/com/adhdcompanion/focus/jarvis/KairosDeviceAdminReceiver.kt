package com.adhdcompanion.focus.jarvis

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Optional DeviceAdminReceiver enabling `DevicePolicyManager.lockNow()` as a
 * fallback lock action when `JarvisAccessibilityService` is disabled.
 *
 * Note: Android OS lockscreens cannot be permanently overridden or replaced by
 * third-party APKs; this only triggers the system lockscreen on demand.
 */
class KairosDeviceAdminReceiver : DeviceAdminReceiver() {
    override fun onEnabled(context: Context, intent: Intent) {
        Log.i(TAG, "Kairos device admin enabled for fallback screen lock.")
    }

    override fun onDisabled(context: Context, intent: Intent) {
        Log.i(TAG, "Kairos device admin disabled.")
    }

    companion object {
        private const val TAG = "KairosDeviceAdmin"
    }
}

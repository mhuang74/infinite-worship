package org.infiniteworship.android.device

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.util.Log

/**
 * Kiosk Mode entry points using Android screen pinning (Task Locking).
 * The user confirms the system pinning prompt; exit is guarded by the app's
 * Kiosk PIN or build-time admin recovery code.
 */
object KioskMode {
    private const val TAG = "IW"

    fun startKiosk(activity: Activity): Boolean {
        if (isInLockTask(activity)) return true
        return try {
            activity.startLockTask()
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "Lock task start denied", e)
            false
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Lock task start failed", e)
            false
        }
    }

    fun stopKiosk(activity: Activity) {
        if (!isInLockTask(activity)) return
        try {
            activity.stopLockTask()
        } catch (e: SecurityException) {
            Log.w(TAG, "Lock task stop denied", e)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Lock task stop failed", e)
        }
    }

    fun isInLockTask(activity: Activity): Boolean {
        val am = activity.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        return am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
    }
}

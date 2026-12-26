package com.elasticninja.trainer.timer

import android.content.Context

/** For the timer screen (no UI here): whether to ask for POST_NOTIFICATIONS before starting a timer. */
object NotificationPermission {
    /** The runtime permission to pass to the activity's permission launcher. */
    const val PERMISSION = TimerService.NOTIFICATION_PERMISSION

    /** True on Android 13+ while the permission is not granted; the timer still runs without it, unseen. */
    fun shouldRequest(context: Context): Boolean = TimerService.needsNotificationPermission(context)
}

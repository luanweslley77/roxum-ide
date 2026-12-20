package com.roxum

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.util.Log

/** Shared foreground-service boilerplate for background clone and import jobs. */
internal object ForegroundServiceSupport {
    fun promoteToForeground(
        service: Service,
        notificationId: Int,
        notification: Notification,
        logTag: String,
    ): Boolean = try {
        // The 3-arg overload exists from API 29; minSdk is 26, and the missing
        // method would throw NoSuchMethodError (an Error, not RuntimeException).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            service.startForeground(
                notificationId,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            service.startForeground(notificationId, notification)
        }
        true
    } catch (e: RuntimeException) {
        Log.e(logTag, "Could not start foreground service", e)
        false
    }

    fun openMainActivityIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    fun serviceActionIntent(
        context: Context,
        serviceClass: Class<out Service>,
        requestCode: Int,
        action: String,
    ): PendingIntent = PendingIntent.getService(
        context,
        requestCode,
        Intent(context, serviceClass).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    fun acquireWakeLock(
        context: Context,
        tag: String,
        timeoutMs: Long,
    ): PowerManager.WakeLock {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag).apply {
            setReferenceCounted(false)
            acquire(timeoutMs)
        }
    }

    fun releaseWakeLock(wakeLock: PowerManager.WakeLock?) {
        wakeLock?.takeIf { it.isHeld }?.release()
    }

    fun cancelNotification(context: Context, notificationId: Int, logTag: String) {
        try {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.cancel(notificationId)
        } catch (e: RuntimeException) {
            Log.w(logTag, "Could not cancel notification", e)
        }
    }
}

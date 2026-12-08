package com.roxum

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import kotlin.math.roundToInt

/** Starts git only after foreground promotion and keeps it alive without an Activity. */
class GitCloneService : Service() {
    companion object {
        private const val TAG = "GitCloneService"
        private const val CHANNEL_ID = "roxum_git_clone"
        private const val NOTIFICATION_ID = 1748
        private const val EXTRA_ID = "cloneId"
        private const val DEFAULT_REPOSITORY = "repository"
        private const val WAKE_LOCK_TIMEOUT_MS = 7 * 60 * 60 * 1000L
        // Roxum's per-clone limit, including time with the UI visible.
        // Android's shared background budget is handled separately by onTimeout.
        private const val CLONE_TIMEOUT_MS = 6 * 60 * 60 * 1000L
        private const val UNAVAILABLE = "git clone stopped: the background service is unavailable"
        private const val INTERRUPTED = "git clone stopped: background execution ended"
        private val main = Handler(Looper.getMainLooper())

        // Channel entry points and service lifecycle callbacks run on the main thread.
        private var active: GitClone? = null
        internal var progressSink: ((String, Double) -> Unit)? = null

        internal fun start(context: Context, clone: GitClone) {
            if (active != null) {
                clone.reply(CloneResult.Failed("Another clone is already running"))
                return
            }
            if (clone.repository == null) {
                clone.reply(CloneResult.Failed("git clone failed: invalid repository URL"))
                return
            }
            active = clone
            try {
                context.startForegroundService(
                    Intent(context, GitCloneService::class.java).putExtra(EXTRA_ID, clone.id),
                )
                val id = clone.id
                main.postDelayed({
                    val pending = active
                    if (pending?.id == id && !pending.started) {
                        finish(pending, CloneResult.Failed(UNAVAILABLE))
                    }
                }, 10_000L)
            } catch (_: RuntimeException) {
                finish(clone, CloneResult.Failed(UNAVAILABLE))
            }
        }

        internal fun cancel(id: String): Boolean {
            val clone = active?.takeIf { it.id == id } ?: return false
            if (!clone.cancel(CloneResult.Cancelled)) return false
            if (!clone.started) finish(clone, CloneResult.Cancelled)
            return true
        }

        private fun finish(clone: GitClone, result: CloneResult) {
            if (active !== clone) return
            active = null
            clone.reply(result)
        }
    }

    private var session: GitClone? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val timeLimit = Runnable {
        session?.cancel(CloneResult.Failed("git clone stopped: the clone did not finish in time"))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val clone = active?.takeIf { it.id == intent?.getStringExtra(EXTRA_ID) }
        try {
            createNotificationChannel()
            // Even an intent for an already cancelled start needs foreground promotion.
            if (session == null && !promoteToForeground(buildNotification(clone?.repository))) {
                if (clone != null) finish(clone, CloneResult.Failed(UNAVAILABLE))
                stopSelfResult(startId)
                return START_NOT_STICKY
            }
            if (clone == null) {
                if (session == null && active == null) stopSelfResult(startId)
                return START_NOT_STICKY
            }
            if (clone.started) return START_NOT_STICKY
            acquireWakeLock()
            session = clone
            main.postDelayed(timeLimit, CLONE_TIMEOUT_MS)
            Thread({
                val result = clone.run(applicationContext) { value ->
                    main.post {
                        if (session === clone && !clone.cancelled) {
                            onProgress(value)
                            progressSink?.invoke(clone.id, value)
                        }
                    }
                }
                main.post {
                    if (session === clone) {
                        main.removeCallbacks(timeLimit)
                        if (result is CloneResult.Ready && !result.existing) {
                            progressSink?.invoke(clone.id, 1.0)
                        }
                        session = null
                        stopSelf()
                    }
                    finish(clone, result)
                }
            }, "roxum-git-clone").start()
            clone.started = true
        } catch (_: RuntimeException) {
            main.removeCallbacks(timeLimit)
            session = null
            if (clone != null) finish(clone, CloneResult.Failed(UNAVAILABLE))
            stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        session?.cancel(CloneResult.Failed(INTERRUPTED))
        stopSelf()
    }

    override fun onDestroy() {
        main.removeCallbacks(timeLimit)
        session?.cancel(CloneResult.Failed(INTERRUPTED))
        session = null
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        super.onDestroy()
    }
    private fun onProgress(value: Double) {
        // Renew while the clone is alive: the fixed timeout is only a backstop
        // for a clone that was abandoned.
        wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, buildNotification(session?.repository, value))
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not update clone notification", e)
        }
    }

    private fun promoteToForeground(notification: Notification): Boolean = try {
        // The 3-arg overload exists from API 29; minSdk is 26, and the missing
        // method would be a NoSuchMethodError (an Error, not a RuntimeException,
        // so it would crash instead of being reported as a failed promotion).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        true
    } catch (e: RuntimeException) {
        Log.e(TAG, "Could not start foreground service", e)
        false
    }

    private fun buildNotification(repository: String?, progress: Double? = null): Notification {
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_git_clone_notification)
            .setContentTitle(getString(R.string.git_clone_notification_title))
            .setContentText(repository ?: DEFAULT_REPOSITORY)
            .setContentIntent(openAppIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_PROGRESS)
        if (progress != null) {
            builder.setProgress(100, (progress * 100).roundToInt().coerceIn(0, 100), false)
        }
        return builder.build()
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.git_clone_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.git_clone_channel_description)
                setShowBadge(false)
            },
        )
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return

        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "Roxum::GitClone",
        ).apply {
            setReferenceCounted(false)
            // Generous cap so a hung git cannot keep the CPU awake forever.
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }
}

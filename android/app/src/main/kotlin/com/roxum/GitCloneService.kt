package com.roxum

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import kotlin.math.roundToInt

/** Starts git only after foreground promotion and keeps it alive without an Activity. */
class GitCloneService : Service() {
    companion object {
        private const val TAG = "GitCloneService"
        internal const val CHANNEL_ID = "roxum_git_clone"
        private const val NOTIFICATION_ID = 1748
        private const val EXTRA_ID = "cloneId"
        private const val ACTION_CANCEL = "com.roxum.action.CANCEL_CLONE"
        private const val ACTION_REFRESH = "com.roxum.action.REFRESH_CLONE_NOTIFICATION"
        private const val DEFAULT_REPOSITORY = "repository"
        private const val START_TIMEOUT_MS = 10_000L
        private const val WAKE_LOCK_TIMEOUT_MS = 7 * 60 * 60 * 1000L
        // Roxum's per-clone limit, including time with the UI visible.
        // Android's shared background budget is handled separately by onTimeout.
        private const val CLONE_TIMEOUT_MS = 6 * 60 * 60 * 1000L
        private const val NOTIFICATION_UPDATE_INTERVAL_MS = 500L
        private const val UNAVAILABLE = "git clone stopped: the background service is unavailable"
        private const val INTERRUPTED = "git clone stopped: background execution ended"
        private val main = Handler(Looper.getMainLooper())

        // Channel entry points and service lifecycle callbacks run on the main thread.
        private var active: GitClone? = null
        private var activePercent: Int? = null
        private var startTimeout: Runnable? = null
        internal var progressSink: ((String, Double) -> Unit)? = null

        /** Info for a Flutter engine that reattaches after the app task was removed. */
        internal fun activeInfo(): Map<String, Any?>? {
            val clone = active ?: return null
            return mapOf(
                "id" to clone.id,
                "name" to (clone.repository ?: DEFAULT_REPOSITORY),
                "percent" to activePercent,
            )
        }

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
            val timeout = Runnable {
                if (active === clone && !clone.started) {
                    finish(clone, CloneResult.Failed(UNAVAILABLE))
                }
            }
            startTimeout = timeout
            try {
                context.startForegroundService(
                    Intent(context, GitCloneService::class.java).putExtra(EXTRA_ID, clone.id),
                )
                main.postDelayed(timeout, START_TIMEOUT_MS)
            } catch (_: RuntimeException) {
                finish(clone, CloneResult.Failed(UNAVAILABLE))
            }
        }

        internal fun cancel(id: String): Boolean {
            val clone = active?.takeIf { it.id == id } ?: return false
            return cancelClone(clone)
        }

        private fun cancelClone(clone: GitClone): Boolean {
            if (!clone.cancel(CloneResult.Cancelled)) return false
            if (!clone.started) finish(clone, CloneResult.Cancelled)
            return true
        }

        private fun clearStartTimeout() {
            startTimeout?.let(main::removeCallbacks)
            startTimeout = null
        }

        internal fun refreshNotification(context: Context) {
            if (active == null) return
            try {
                context.startService(
                    Intent(context, GitCloneService::class.java).setAction(ACTION_REFRESH),
                )
            } catch (_: RuntimeException) {
                // The service may be gone; the next progress update covers it.
            }
        }

        private fun finish(clone: GitClone, result: CloneResult) {
            if (active !== clone) return
            clearStartTimeout()
            activePercent = null
            deliverProgress(clone.id, -1.0)
            active = null
            try {
                clone.reply(result)
            } catch (e: Throwable) {
                // The Flutter engine that started the clone can be gone after
                // the task is removed; the service still has to stop cleanly.
                Log.w(TAG, "Could not deliver clone result", e)
            }
        }

        private fun deliverProgress(id: String, value: Double) {
            try {
                progressSink?.invoke(id, value)
            } catch (e: Throwable) {
                Log.w(TAG, "Could not deliver clone progress", e)
            }
        }
    }

    private var session: GitClone? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotifiedPercent = -1
    private var lastNotificationAt = 0L
    private val timeLimit = Runnable {
        session?.cancel(CloneResult.Failed("git clone stopped: the clone did not finish in time"))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            val current = session ?: active
            if (current == null || !cancelClone(current)) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_REFRESH) {
            val current = session
            if (current != null) {
                notifyProgress(current, lastNotifiedPercent.takeIf { it >= 0 })
            } else if (active == null) {
                stopSelfResult(startId)
            }
            return START_NOT_STICKY
        }
        val clone = active?.takeIf { it.id == intent?.getStringExtra(EXTRA_ID) }
        try {
            createNotificationChannel()
            // Even an intent for an already cancelled start needs foreground promotion.
            if (session == null &&
                !ForegroundServiceSupport.promoteToForeground(
                    this,
                    NOTIFICATION_ID,
                    buildNotification(clone?.repository),
                    TAG,
                )
            ) {
                if (clone != null) finish(clone, CloneResult.Failed(UNAVAILABLE))
                stopSelfResult(startId)
                return START_NOT_STICKY
            }
            if (clone == null) {
                if (session == null && active == null) stopSelfResult(startId)
                return START_NOT_STICKY
            }
            if (clone.started) return START_NOT_STICKY
            clearStartTimeout()
            if (wakeLock?.isHeld != true) {
                wakeLock = ForegroundServiceSupport.acquireWakeLock(
                    this,
                    "Roxum::GitClone",
                    WAKE_LOCK_TIMEOUT_MS,
                )
            }
            session = clone
            lastNotifiedPercent = -1
            lastNotificationAt = 0L
            activePercent = null
            main.postDelayed(timeLimit, CLONE_TIMEOUT_MS)
            Thread({
                val result = clone.run(applicationContext) { value ->
                    main.post {
                        if (session === clone && !clone.cancelled) {
                            onProgress(value)
                            deliverProgress(clone.id, value)
                        }
                    }
                }
                main.post {
                    if (session === clone) {
                        main.removeCallbacks(timeLimit)
                        if (result is CloneResult.Ready && !result.existing) {
                            deliverProgress(clone.id, 1.0)
                        }
                        session = null
                        releaseWakeLock()
                        stopSelf()
                    }
                    finish(clone, result)
                }
            }, "roxum-git-clone").start()
            clone.started = true
        } catch (_: RuntimeException) {
            main.removeCallbacks(timeLimit)
            session = null
            releaseWakeLock()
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
        releaseWakeLock()
        super.onDestroy()
    }

    private fun onProgress(value: Double) {
        // Renew while the clone is alive: the fixed timeout is only a backstop
        // for a clone that was abandoned.
        wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
        val current = session ?: return
        val percent = (value * 100).roundToInt().coerceIn(0, 100)
        activePercent = percent
        if (percent == lastNotifiedPercent) return
        val now = SystemClock.uptimeMillis()
        // Git reports progress many times per second; Android drops updates
        // above its notification rate limit, so keep at most two per second.
        if (lastNotifiedPercent >= 0 &&
            now - lastNotificationAt < NOTIFICATION_UPDATE_INTERVAL_MS
        ) {
            return
        }
        lastNotifiedPercent = percent
        lastNotificationAt = now
        notifyProgress(current, percent)
    }

    private fun notifyProgress(clone: GitClone, percent: Int?) {
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, buildNotification(clone.repository, percent))
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not update clone notification", e)
        }
    }

    private fun buildNotification(repository: String?, percent: Int? = null): Notification {
        val name = repository ?: DEFAULT_REPOSITORY
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_background_progress_notification)
            .setContentTitle(getString(R.string.git_clone_notification_title))
            .setContentText(
                if (percent != null) {
                    getString(R.string.git_clone_notification_progress, name, percent)
                } else {
                    name
                },
            )
            .setContentIntent(ForegroundServiceSupport.openMainActivityIntent(this))
            .addAction(
                R.drawable.ic_background_cancel,
                getString(R.string.git_clone_notification_cancel),
                ForegroundServiceSupport.serviceActionIntent(
                    this,
                    GitCloneService::class.java,
                    requestCode = 1,
                    action = ACTION_CANCEL,
                ),
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_PROGRESS)
        if (percent != null) {
            builder.setProgress(100, percent, false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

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

    private fun releaseWakeLock() {
        ForegroundServiceSupport.releaseWakeLock(wakeLock)
        wakeLock = null
    }
}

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

/**
 * Keeps the process out of the cached state while a clone runs; Android
 * otherwise freezes the Dart isolate waiting on git and cuts its network
 * access when the screen turns off.
 *
 * This class owns only the service lifecycle, the notification and the wake
 * lock. Clone state lives in [CloneSession]; signalling lives in
 * [CloneTerminator]. Everything runs on the main thread.
 */
class GitCloneService : Service() {

    companion object {
        private const val TAG = "GitCloneService"
        private const val CHANNEL_ID = "roxum_git_clone"
        private const val NOTIFICATION_ID = 1748
        private const val EXTRA_REPOSITORY = "repositoryName"
        private const val DEFAULT_REPOSITORY = "repository"
        private const val WAKE_LOCK_TIMEOUT_MS = 7 * 60 * 60 * 1000L

        /**
         * How long a start may wait for onStartCommand. The service cannot
         * notice an abandoned start on its own: it was never created.
         */
        private const val START_TIMEOUT_MS = 10_000L

        /** Only mutable state: the live session and the flag that outlives it. */
        private var current: CloneSession? = null
        private var lastAborted = false

        // The escalation must outlive the service, so it cannot live on the
        // instance. Immutable: only the messages it holds change.
        private val escalation = Handler(Looper.getMainLooper())

        private val terminator: CloneTerminator = CloneTerminator(
            proc = AndroidProcFs,
            signals = AndroidSignals,
            // Read late: the app's group is needed only for a group signal.
            appGroup = { AndroidProcFs.stat(android.os.Process.myPid())?.pgrp },
        ) { handle, leadsGroup, delay -> scheduleEscalation(handle, leadsGroup, delay) }

        /**
         * Re-signals the target, never a captured pid list, so helpers forked
         * after the SIGTERM are covered. A later teardown never cancels it.
         */
        private fun scheduleEscalation(handle: GitHandle, leadsGroup: Boolean, delay: Long) {
            escalation.postDelayed({ terminator.escalate(handle, leadsGroup) }, delay)
        }

        fun start(context: Context, repository: String, onResult: (Boolean) -> Unit) {
            // Clones are serialized by the modal UI; a second start would drop
            // the running clone's pid and leave its callback unanswered.
            if (current != null) {
                onResult(false)
                return
            }
            val session = CloneSession(repository)
            session.onPromotion(onResult)
            current = session
            // A new clone must not inherit the previous one's interruption.
            lastAborted = false
            // A start that never reaches onStartCommand would otherwise hold
            // `current` forever and lock out every later clone.
            escalation.postDelayed({
                if (current === session && !session.promoted) teardown(markAborted = true)
            }, START_TIMEOUT_MS)
            try {
                context.startForegroundService(
                    Intent(context, GitCloneService::class.java)
                        .putExtra(EXTRA_REPOSITORY, repository),
                )
            } catch (e: RuntimeException) {
                // The caller reports the failure; answering here too would
                // submit the platform result twice.
                current = null
                throw e
            }
        }

        /**
         * Takes ownership of the git process group. The identity is read once,
         * here, and echoed to the caller in both outcomes so the external
         * termination path can prove the pid was not recycled before signalling.
         */
        internal fun attach(pid: Int): Attach {
            val session = current ?: return Attach.NotOwned(Refusal.ServiceGone, -1L)
            return when (val verified = terminator.verify(pid)) {
                is Verified.Refused -> Attach.NotOwned(verified.refusal, verified.startTime)
                // git is spawned by a job-control shell, so it must lead its
                // own group. Anything else means the wrapper did not take
                // effect, and one signal could not end the clone.
                is Verified.Safe -> if (verified.leadsGroup) {
                    session.attach(verified.handle)
                } else {
                    Attach.NotOwned(Refusal.NotGroupLeader, verified.handle.startTime)
                }
            }
        }

        /** Ends a process the service refused to own; refuses a recycled pid. */
        fun terminate(pid: Int, startTime: Long): Boolean {
            // Without the identity read at attach there is no way to tell this
            // process from a recycled pid, so nothing is signalled.
            if (startTime <= 0) return false
            return when (val verified = terminator.verify(pid, startTime)) {
                is Verified.Refused -> false
                is Verified.Safe -> terminator.terminate(verified.handle, verified.leadsGroup)
            }
        }

        fun stop() = teardown(markAborted = false)

        fun abort() = teardown(markAborted = true)

        private fun teardown(markAborted: Boolean) {
            val session = current ?: return
            current = null
            if (markAborted) session.noteAborted()
            session.settle(false)
            // Leave the foreground first: onTimeout grants only seconds to drop
            // the dataSync type, and the /proc reads below are not instant.
            session.stopService?.invoke()
            session.requestStop()?.let { terminator.terminate(it) }
            // Keep an interruption reported by an earlier session: consuming it
            // here would silently drop the reason before Dart asks for it.
            lastAborted = lastAborted || session.consumeAborted()
        }

        fun updateProgress(progress: Double) {
            current?.progressSink?.invoke(progress)
        }

        /** Answers a single interruption, even after the service is gone. */
        fun consumeAborted(): Boolean {
            val fromSession = current?.consumeAborted() ?: false
            val fromLast = lastAborted
            lastAborted = false
            return fromSession || fromLast
        }
    }

    private var session: CloneSession? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val owned = current
        session = owned
        createNotificationChannel()

        // startForegroundService requires this call even when the clone is
        // already over: an abandoned start reaches here with no session, and
        // stopping without promoting would leave the requirement unmet.
        val promoted = promoteToForeground(buildNotification(owned?.repository))
        if (owned == null || !promoted) {
            owned?.settle(false)
            if (owned === current) current = null
            stopSelf()
            return START_NOT_STICKY
        }

        // A teardown always clears `current` before moving the session to
        // Stopping, so reaching here means the session is still Starting.
        owned.stopService = { stopSelf() }
        owned.progressSink = { onProgress(it) }
        acquireWakeLock()
        owned.settle(true)
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        abort()
    }

    override fun onDestroy() {
        // Only the instance that still owns the shared session tears it down: a
        // newer start may already hold it, and stop() already answered.
        val owned = session
        if (owned != null && owned === current) {
            current = null
            owned.noteAborted()
            owned.settle(false)
            owned.requestStop()?.let { terminator.terminate(it) }
            // Do not consume here: onDestroy runs before Dart reads the reason,
            // so clearing it would turn an interruption into a bare exit code.
            lastAborted = lastAborted || owned.abortedByService
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .cancel(NOTIFICATION_ID)
        }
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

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
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

/**
 * Keeps the process out of the cached state while a clone runs; Android
 * otherwise freezes the Dart isolate waiting on git and cuts its network
 * access when the screen turns off.
 *
 * Everything here runs on the main thread: the method-channel handlers, the
 * activity callbacks and the service callbacks all share the main looper.
 */
class GitCloneService : Service() {

    companion object {
        private const val TAG = "GitCloneService"
        private const val CHANNEL_ID = "roxum_git_clone"
        private const val NOTIFICATION_ID = 1748
        private const val EXTRA_REPOSITORY = "repositoryName"
        private const val DEFAULT_REPOSITORY = "repository"

        // The dataSync cap only exists from Android 15 on. Its callback is
        // gated behind a flag, so keep a local timer as a backstop.
        private const val BUDGET_GUARD_MS = 6 * 60 * 60 * 1000L - 60 * 1000L

        // Last-resort cap on the wake lock; the clone releases it much sooner.
        private const val WAKE_LOCK_TIMEOUT_MS = 7 * 60 * 60 * 1000L

        private var runningInstance: GitCloneService? = null

        // Set when the clone is cancelled before onStartCommand runs.
        private var stopRequested = false

        // git runs as a child of the Flutter process, so the service signals it
        // directly: waiting for Dart to react would fail whenever the isolate
        // is frozen, which is exactly the state this service prevents.
        private var gitPid = 0

        // Start time of the registered git, used to detect a recycled pid.
        private var gitStartTime = -1L

        // Identity observed when the caller first reported the pid. Kept apart
        // from gitStartTime so an unowned process can still be ended safely.
        private var observedPid = 0
        private var observedStartTime = -1L

        // Survives until the caller asks, so a git that died from our signal is
        // reported as an interruption rather than a generic failure.
        private var gitAborted = false

        // Called once the service reaches the foreground or gives up.
        private var onPromoted: ((Boolean) -> Unit)? = null

        // Escalation to SIGKILL; kept so teardown can cancel it.
        private var sigkillHandler: Handler? = null

        // Visibility drives the budget timer, since the platform only counts
        // background time.
        private var appVisible = true

        // True between start() and onStartCommand, so a second request in that
        // window cannot overwrite the pending callback.
        private var starting = false

        fun start(context: Context, repository: String, onResult: (Boolean) -> Unit) {
            // Clones are serialized by the modal UI; a second start would drop
            // the running clone's pid and leave its callback unanswered.
            if (runningInstance != null || starting) {
                onResult(false)
                return
            }
            starting = true
            stopRequested = false
            gitPid = 0
            gitStartTime = -1L
            observedPid = 0
            observedStartTime = -1L
            gitAborted = false
            onPromoted = onResult
            val intent = Intent(context, GitCloneService::class.java)
                .putExtra(EXTRA_REPOSITORY, repository)
            try {
                context.startForegroundService(intent)
            } catch (e: RuntimeException) {
                // Drop the callback, otherwise a later teardown would answer a
                // request whose result is already complete.
                onPromoted = null
                starting = false
                throw e
            }
        }

        fun stop() {
            stopRequested = true
            starting = false
            // The clone normally ended on its own, but end the tree anyway: the
            // start-time check turns this into a no-op when git is already gone,
            // and it is the last chance to kill a survivor, since stopClone()
            // clears the instance and onDestroy then skips termination.
            terminateGit()
            runningInstance?.stopClone()
        }

        fun abort() {
            stopRequested = true
            starting = false
            // Resolve a start that is still in flight while the caller is alive,
            // instead of answering it from onDestroy after the engine is gone.
            reportPromotion(false)
            terminateGit()
            runningInstance?.stopClone()
        }

        fun updateProgress(progress: Double) {
            runningInstance?.onProgress(progress)
        }

        const val PID_REJECTED = 0
        const val PID_REGISTERED = 1
        const val PID_GONE = 2
        const val PID_UNVERIFIED = 3

        /**
         * Returns [PID_REGISTERED] once the service owns the process,
         * [PID_GONE] when it disappeared before taking the pid, [PID_REJECTED]
         * after a cancellation and [PID_UNVERIFIED] when the process identity
         * could not be read. A rejected pid is terminated here, since the
         * service owns the tree walk and a late registration must still not
         * orphan the clone.
         */
        fun setGitPid(pid: Int): Int {
            if (pid <= 0) return PID_REJECTED
            // Prefer the identity observed when the process started: reading it
            // again here could capture a pid already recycled. Re-read when the
            // cached value is unknown, so one transient failure is not final.
            val started = if (pid == observedPid && observedStartTime >= 0) {
                observedStartTime
            } else {
                startTime(pid).also {
                    observedPid = pid
                    observedStartTime = it
                }
            }
            if (stopRequested) {
                // Report what really happened: without an identity nothing was
                // signalled, so the caller must not assume the tree is gone.
                val outcome = terminateGit(pid, started)
                observedPid = 0
                observedStartTime = -1L
                return if (outcome == TERMINATE_IDENTITY_UNKNOWN) {
                    PID_UNVERIFIED
                } else {
                    PID_REJECTED
                }
            }
            if (runningInstance == null) {
                // Keep the observation so the caller can still end the tree.
                return PID_GONE
            }
            if (started < 0) {
                // Without a start time the tree cannot be signalled safely, so
                // the service declines; the caller ends the process itself.
                return PID_UNVERIFIED
            }
            gitPid = pid
            gitStartTime = started
            return PID_REGISTERED
        }

        fun onAppVisible() {
            appVisible = true
            runningInstance?.budgetGuard?.removeCallbacksAndMessages(null)
        }

        fun onAppHidden() {
            appVisible = false
            runningInstance?.armBudgetGuard()
        }

        /** Reports whether the service had to end git, so the caller can explain it. */
        fun consumeAborted(): Boolean {
            val aborted = gitAborted
            gitAborted = false
            return aborted
        }

        /** Result of a tree termination, reported back to the caller. */
        const val TERMINATE_KILLED = 0
        const val TERMINATE_NOT_FOUND = 1
        const val TERMINATE_IDENTITY_UNKNOWN = 2
        const val TERMINATE_INCOMPLETE = 3

        /**
         * Ends a tree the service never took ownership of. The identity used is
         * the one observed when the caller first reported the pid, never one
         * read now: a pid recycled since then would match itself otherwise.
         * Returns [TERMINATE_IDENTITY_UNKNOWN] without signalling when that
         * identity is unavailable, so an unrelated process is never hit.
         */
        fun terminateExternalPid(pid: Int): Int {
            if (pid <= 0) return TERMINATE_NOT_FOUND
            if (pid != observedPid || observedStartTime < 0) {
                Log.w(TAG, "Refusing to terminate unverified pid $pid")
                return TERMINATE_IDENTITY_UNKNOWN
            }
            return terminateGit(pid, observedStartTime)
        }

        private fun terminateGit(): Int {
            // Fall back to the observed pid: the service can be torn down in the
            // window between observing the process and registering ownership.
            val pid = if (gitPid > 0) gitPid else observedPid
            val started = if (gitPid > 0) gitStartTime else observedStartTime
            gitPid = 0
            gitStartTime = -1L
            observedPid = 0
            observedStartTime = -1L
            if (pid <= 0) return TERMINATE_NOT_FOUND
            val result = terminateGit(pid, started)
            // Incomplete still means this service signalled the tree, so the
            // clone must be reported as interrupted rather than failed.
            if (result == TERMINATE_KILLED || result == TERMINATE_INCOMPLETE) {
                gitAborted = true
            }
            return result
        }

        /** A pid captured during the tree walk, with the identity to verify. */
        private data class ProcessTarget(
            val pid: Int,
            val startTime: Long,
            val isGit: Boolean,
        )

        private fun terminateGit(pid: Int, expectedStartTime: Long): Int {
            if (pid <= 0) return TERMINATE_NOT_FOUND
            if (expectedStartTime < 0) return TERMINATE_IDENTITY_UNKNOWN
            // The pid was captured earlier, so make sure it still belongs to
            // this git before reading anything else from it: the OS may have
            // reused it for an unrelated process.
            if (startTime(pid) != expectedStartTime) return TERMINATE_NOT_FOUND
            if (!looksLikeGit(pid)) return TERMINATE_NOT_FOUND
            // git spawns helpers (git-remote-https) that outlive SIGTERM on the
            // parent, so walk the process tree from the leaves up, recording
            // each child's start time as the reference for the kill below.
            val tree = mutableListOf<ProcessTarget>()
            val walked = collectChildren(pid, tree)
            tree.add(ProcessTarget(pid, expectedStartTime, true))
            var signalled = 0
            var failed = 0
            for (target in tree) {
                // Skip a child whose pid now belongs to a different process.
                val current = startTime(target.pid)
                if (current < 0) continue
                if (current != target.startTime) continue
                if (target.isGit && !looksLikeGit(target.pid)) continue
                try {
                    Os.kill(target.pid, OsConstants.SIGTERM)
                    signalled += 1
                } catch (e: ErrnoException) {
                    failed += 1
                    Log.w(TAG, "Could not terminate git pid ${target.pid}", e)
                }
            }
            // A partial walk or a failed signal means the tree may still hold
            // helpers, so report it instead of claiming the whole tree is gone.
            val outcome = when {
                signalled == 0 -> TERMINATE_NOT_FOUND
                !walked || failed > 0 -> TERMINATE_INCOMPLETE
                else -> TERMINATE_KILLED
            }
            // SIGTERM may be ignored. Schedule a SIGKILL for the same verified
            // targets: on the timeout path the isolate is frozen and cannot
            // escalate, so the service is the only actor left.
            if (signalled > 0) scheduleSigkill(tree)
            return outcome
        }

        /**
         * Escalates to SIGKILL after a grace period. Posted on the main looper
         * and never cancelled: on the timeout and task-removal paths the
         * isolate is frozen, so this is the only actor left to kill a tree that
         * ignored SIGTERM.
         */
        private fun scheduleSigkill(tree: List<ProcessTarget>) {
            val handler = sigkillHandler
                ?: Handler(Looper.getMainLooper()).also { sigkillHandler = it }
            handler.removeCallbacksAndMessages(null)
            handler.postDelayed({
                for (target in tree) {
                    // Re-verify identity before the harder signal too.
                    val current = startTime(target.pid)
                    if (current < 0 || current != target.startTime) continue
                    try {
                        Os.kill(target.pid, OsConstants.SIGKILL)
                    } catch (e: ErrnoException) {
                        // Expected when the process already exited.
                    }
                }
            }, 2_000)
        }

        /**
         * True when argv[0] is a git binary. Matching the basename avoids
         * treating paths that merely contain "git" (a project directory, for
         * example) as the process that was started.
         */
        private fun looksLikeGit(pid: Int): Boolean {
            val cmdline = try {
                File("/proc/$pid/cmdline").readBytes().toString(Charsets.UTF_8)
            } catch (e: IOException) {
                return false
            }
            val argv0 = cmdline.substringBefore('\u0000')
            return argv0.substringAfterLast('/') == "git"
        }

        /**
         * Start time of a process in clock ticks since boot, or -1 when it no
         * longer exists. Comparing it with the value captured at registration
         * detects a pid that the OS recycled for another process.
         */
        private fun startTime(pid: Int): Long {
            val stat = try {
                File("/proc/$pid/stat").readText()
            } catch (e: IOException) {
                return -1
            }
            // The command name is parenthesised and may contain spaces, so the
            // fields after the closing parenthesis are the ones to count.
            val fields = stat.substringAfterLast(')').trim().split(' ')
            // starttime is field 22 overall; after the state it is index 19.
            return fields.getOrNull(19)?.toLongOrNull() ?: -1
        }

        /** Returns false when part of the tree could not be read. */
        private fun collectChildren(pid: Int, out: MutableList<ProcessTarget>): Boolean {
            return collectChildren(pid, out, HashSet())
        }

        private fun collectChildren(
            pid: Int,
            out: MutableList<ProcessTarget>,
            seen: MutableSet<Int>,
        ): Boolean {
            if (!seen.add(pid)) return true
            // Children are per-thread, not per-process, so walk every TID.
            val tids = File("/proc/$pid/task").list() ?: return false
            var complete = true
            for (tid in tids) {
                val children = try {
                    File("/proc/$pid/task/$tid/children").readText().trim()
                } catch (e: IOException) {
                    // A thread that vanished is expected; anything else means
                    // the walk cannot be trusted to have covered the tree.
                    if (File("/proc/$pid/task/$tid").exists()) complete = false
                    continue
                }
                if (children.isEmpty()) continue
                for (child in children.split(' ')) {
                    val childPid = child.toIntOrNull() ?: continue
                    // Capture the identity first: a pid read here may be
                    // recycled while the descendants are walked.
                    val started = startTime(childPid)
                    if (started < 0) continue
                    if (!collectChildren(childPid, out, seen)) complete = false
                    out.add(ProcessTarget(childPid, started, false))
                }
            }
            return complete
        }

        private fun reportPromotion(succeeded: Boolean) {
            val callback = onPromoted
            onPromoted = null
            callback?.invoke(succeeded)
        }
    }

    private var repositoryName = DEFAULT_REPOSITORY
    private var wakeLock: PowerManager.WakeLock? = null
    private var budgetGuard: Handler? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        repositoryName = intent?.getStringExtra(EXTRA_REPOSITORY)
            ?.takeIf { it.isNotBlank() }
            ?: DEFAULT_REPOSITORY
        runningInstance = this
        starting = false
        createNotificationChannel()

        // startForegroundService requires this call even when the clone is
        // already over.
        if (!promoteToForeground()) {
            stopRequested = true
            reportPromotion(false)
            stopSelf()
            return START_NOT_STICKY
        }

        // A cancellation that arrived before this point still means the caller
        // must not believe the clone is protected.
        val usable = !stopRequested && intent != null
        reportPromotion(usable)

        if (!usable) {
            abortClone()
        } else {
            acquireWakeLock()
            if (!appVisible) armBudgetGuard()
        }

        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        abortClone()
    }

    override fun onDestroy() {
        // A newer start may already own the shared state: stop() replies to the
        // caller immediately, while this destruction is dispatched later.
        val owns = runningInstance === this
        if (owns) {
            // Any path that ends the service must also end git: it runs in a
            // separate process and would keep going without protection. The
            // normal stop path already cleared the pid, so this only fires for
            // the cases this service did not initiate.
            stopRequested = true
            starting = false
            terminateGit()
            runningInstance = null
            // Answer only a request this instance owns; a stale instance must
            // not resolve the callback installed by a newer start.
            reportPromotion(false)
        }
        budgetGuard?.removeCallbacksAndMessages(null)
        budgetGuard = null
        // The SIGKILL escalation posted by terminateGit must survive this
        // teardown: it is the only hard kill left when the isolate is frozen.
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        if (owns) {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .cancel(NOTIFICATION_ID)
        }
        super.onDestroy()
    }

    /** Timer only runs while the app is in the background, as the platform counts it. */
    private fun armBudgetGuard() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return

        val handler = budgetGuard ?: Handler(Looper.getMainLooper()).also { budgetGuard = it }
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed({ abortClone() }, BUDGET_GUARD_MS)
    }

    private fun abortClone() {
        // Mark the clone as cancelled before anything else so a pid that
        // arrives while shutting down is rejected instead of stored.
        stopRequested = true
        // Stop first: onTimeout gives only a few seconds to leave the
        // foreground, while the tree walk below has a variable duration.
        stopClone()
        terminateGit()
    }

    private fun onProgress(value: Double) {
        // Renew while the clone is alive: the fixed timeout is only a backstop
        // for a clone that was abandoned.
        wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, buildNotification(value))
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not update clone notification", e)
        }
    }

    private fun promoteToForeground(): Boolean = try {
        startOnForeground(buildNotification())
        true
    } catch (e: RuntimeException) {
        Log.e(TAG, "Could not start foreground service", e)
        false
    }

    private fun startOnForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(progress: Double? = null): Notification {
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_git_clone_notification)
            .setContentTitle(getString(R.string.git_clone_notification_title))
            .setContentText(repositoryName)
            .setContentIntent(openAppIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_PROGRESS)

        progress ?: return builder.build()

        return builder
            .setProgress(100, (progress * 100).roundToInt().coerceIn(0, 100), false)
            .build()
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
            // Generous cap so a hung git cannot keep the CPU awake forever on
            // releases where the budget timer does not apply.
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    /** Drops late progress before the notification is removed, then stops. */
    private fun stopClone() {
        if (runningInstance === this) {
            runningInstance = null
        }
        budgetGuard?.removeCallbacksAndMessages(null)
        budgetGuard = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
}

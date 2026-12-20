package com.roxum

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.text.format.Formatter
import android.util.Log

/**
 * Imports a SAF folder into shared Projects while the app is backgrounded or
 * the screen is off. This service belongs to the open app: closing the
 * activity or removing its task cancels the import and removes the unpublished
 * staging tree.
 *
 * All lifecycle state is confined to the main thread; the copy worker only
 * touches [FolderImportRequest] cancellation state and posts updates back here.
 */
class FolderImportService : Service() {

    internal sealed interface StartResult {
        data object Started : StartResult
        data class Rejected(val code: String, val message: String) : StartResult
    }

    companion object {
        private const val TAG = "FolderImportService"
        private const val CHANNEL_ID = "roxum_folder_import_progress"
        private const val LEGACY_CHANNEL_ID = "roxum_folder_import"
        private const val NOTIFICATION_ID = 1749
        private const val EXTRA_URI = "treeUri"
        private const val ACTION_CANCEL = "com.roxum.action.CANCEL_FOLDER_IMPORT"
        internal const val ERROR_BUSY = "IMPORT_BUSY"
        internal const val ERROR_FAILED = "IMPORT_FAILED"
        private const val WAKE_LOCK_TIMEOUT_MS = 7 * 60 * 60 * 1000L
        private const val START_TIMEOUT_MS = 10_000L
        private const val MAX_IMPORT_MS = 6 * 60 * 60 * 1000L
        private const val ABORT_TIMEOUT_MS = 10_000L

        private val main = Handler(Looper.getMainLooper())
        private var active: ActiveImport? = null

        private class ActiveImport(
            val request: FolderImportRequest,
            val onProgress: (String, Long, Long) -> Unit,
            val onResult: (FolderImportResult) -> Unit,
        ) {
            var copied = 0L
            var items = 0L
            var started = false
            var promoted = false
            var cancelling = false
            var startTimeout: Runnable? = null
            var watchdog: Runnable? = null
            var abortTimeout: Runnable? = null
            var stopService: (() -> Unit)? = null

            fun clearTimers() {
                startTimeout?.let(main::removeCallbacks)
                watchdog?.let(main::removeCallbacks)
                abortTimeout?.let(main::removeCallbacks)
                startTimeout = null
                watchdog = null
                abortTimeout = null
            }
        }

        internal fun progressEvent(name: String, copied: Long, items: Long): Map<String, Any?> =
            mapOf(
                "state" to "running",
                "name" to name,
                "copied" to copied,
                "items" to items,
            )

        /** Current import state for a Flutter listener that attaches mid-run. */
        internal fun activeSnapshot(): Map<String, Any?>? {
            val current = active ?: return null
            return progressEvent(current.request.displayName, current.copied, current.items)
        }

        internal fun start(
            context: Context,
            treeUri: Uri,
            onProgress: (String, Long, Long) -> Unit,
            onResult: (FolderImportResult) -> Unit,
        ): StartResult {
            if (active != null) {
                return StartResult.Rejected(ERROR_BUSY, "Another folder import is already running")
            }
            val current = ActiveImport(FolderImportRequest(treeUri), onProgress, onResult)
            active = current
            val timeout = Runnable {
                if (active === current && !current.promoted) {
                    finish(current, FolderImportResult.Failed("The background service could not start"))
                }
            }
            current.startTimeout = timeout
            main.postDelayed(timeout, START_TIMEOUT_MS)
            return try {
                context.startForegroundService(
                    Intent(context, FolderImportService::class.java)
                        .putExtra(EXTRA_URI, treeUri.toString()),
                )
                StartResult.Started
            } catch (e: RuntimeException) {
                Log.w(TAG, "Could not start folder import service", e)
                current.clearTimers()
                active = null
                StartResult.Rejected(ERROR_FAILED, "Could not start the background folder import")
            }
        }

        /**
         * Cancels the live import when the app closes. While the worker removes
         * its staging tree the service stays in the foreground so the process
         * is not frozen mid-cleanup; a timeout backstop stops it if a provider
         * refuses to unblock.
         */
        internal fun abort() {
            val current = active ?: return
            current.request.cancel()
            if (!current.started) {
                finish(current, FolderImportResult.Cancelled)
                return
            }
            if (current.cancelling) return
            current.cancelling = true
            val force = Runnable {
                if (active === current) finish(current, FolderImportResult.Cancelled)
            }
            current.abortTimeout = force
            main.postDelayed(force, ABORT_TIMEOUT_MS)
        }

        private fun finish(
            current: ActiveImport,
            result: FolderImportResult,
            invokeStop: Boolean = true,
        ) {
            if (active !== current) return
            active = null
            current.clearTimers()
            val stop = current.stopService
            current.stopService = null
            if (invokeStop) stop?.invoke()
            try {
                current.onResult(result)
            } catch (e: Throwable) {
                Log.w(TAG, "Could not deliver folder import result", e)
            }
        }
    }

    private var session: ActiveImport? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            abort()
            if (active == null) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        createNotificationChannel()
        val current = active
        if (current == null) {
            // startForegroundService requires promotion even for an abandoned
            // start, then the service can stop immediately.
            ForegroundServiceSupport.promoteToForeground(
                this,
                NOTIFICATION_ID,
                buildNotification("", 0L, 0L),
                TAG,
            )
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        session = current
        if (!ForegroundServiceSupport.promoteToForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(current.request.displayName, 0L, 0L),
                TAG,
            )
        ) {
            finish(current, FolderImportResult.Failed("The background service could not reach the foreground"))
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        current.promoted = true
        current.startTimeout?.let(main::removeCallbacks)
        current.startTimeout = null
        if (current.started) return START_NOT_STICKY
        current.started = true
        if (wakeLock?.isHeld != true) {
            wakeLock = ForegroundServiceSupport.acquireWakeLock(
                this,
                "Roxum::FolderImport",
                WAKE_LOCK_TIMEOUT_MS,
            )
        }
        current.stopService = {
            releaseResources()
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }

        val watchdog = Runnable {
            if (active === current) {
                current.request.cancel()
                finish(current, FolderImportResult.Failed("Folder import did not finish in time"))
            }
        }
        current.watchdog = watchdog
        main.postDelayed(watchdog, MAX_IMPORT_MS)

        val worker = Thread({
            val result = try {
                FolderImporter.run(applicationContext, current.request) { copied, items ->
                    main.post {
                        if (active === current && !current.request.cancelled) {
                            onProgress(current, copied, items)
                        }
                    }
                }
            } catch (e: Exception) {
                if (current.request.cancelled) {
                    FolderImportResult.Cancelled
                } else {
                    FolderImportResult.Failed(e.message ?: "Could not import folder")
                }
            }
            main.post {
                if (active === current) finish(current, result)
            }
        }, "roxum-folder-import")
        current.request.worker = worker
        worker.start()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        abort()
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Cancel explicitly instead of letting the platform stop the service
        // at once: the worker needs foreground time to remove its staging tree.
        abort()
        if (active == null) stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        val owned = session
        session = null
        if (owned != null && owned === active) {
            owned.request.cancel()
            finish(owned, FolderImportResult.Cancelled, invokeStop = false)
        }
        releaseResources()
        super.onDestroy()
    }

    private fun releaseResources() {
        ForegroundServiceSupport.releaseWakeLock(wakeLock)
        wakeLock = null
        ForegroundServiceSupport.cancelNotification(this, NOTIFICATION_ID, TAG)
    }

    private fun onProgress(current: ActiveImport, copied: Long, items: Long) {
        wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
        current.copied = copied
        current.items = items
        val name = current.request.displayName
        try {
            current.onProgress(name, copied, items)
        } catch (e: Throwable) {
            Log.w(TAG, "Folder import progress callback failed", e)
        }
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, buildNotification(name, copied, items))
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not update folder import notification", e)
        }
    }

    private fun buildNotification(name: String, copied: Long, items: Long): Notification {
        val displayName = name.ifBlank { getString(R.string.folder_import_notification_preparing) }
        val content = if (copied > 0L || items > 0L) {
            getString(
                R.string.folder_import_notification_copying_progress,
                displayName,
                Formatter.formatShortFileSize(this, copied),
                items,
            )
        } else {
            displayName
        }
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_background_progress_notification)
            .setContentTitle(getString(R.string.folder_import_notification_title))
            .setContentText(content)
            .setContentIntent(ForegroundServiceSupport.openMainActivityIntent(this))
            .addAction(
                R.drawable.ic_background_cancel,
                getString(R.string.folder_import_notification_cancel),
                ForegroundServiceSupport.serviceActionIntent(
                    this,
                    FolderImportService::class.java,
                    requestCode = 2,
                    action = ACTION_CANCEL,
                ),
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_PROGRESS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // FGS notices are deferred by up to 10 s by default; a short
            // folder import would finish before the user ever sees it.
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        builder.setProgress(0, 0, true)
        return builder.build()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // Earlier builds used IMPORTANCE_LOW, which Android grouped under silent
        // notifications; remove that channel once so it does not linger in settings.
        if (manager.getNotificationChannel(LEGACY_CHANNEL_ID) != null) {
            manager.deleteNotificationChannel(LEGACY_CHANNEL_ID)
        }
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.folder_import_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = getString(R.string.folder_import_channel_description)
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            },
        )
    }
}

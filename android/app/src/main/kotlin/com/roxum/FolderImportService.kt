package com.roxum

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.text.format.Formatter
import android.util.Log
import kotlin.math.roundToInt

/**
 * Imports a SAF folder into shared Projects while the app is backgrounded or
 * the screen is off. Unlike the clone service, this service belongs to the
 * open app: closing the activity or removing its task cancels the import and
 * removes the unpublished staging tree.
 *
 * State is confined to the main thread; the copy worker only touches its
 * [ImportRequest] cancellation state and posts progress/results back here.
 */
class FolderImportService : Service() {

    companion object {
        private const val TAG = "FolderImportService"
        private const val CHANNEL_ID = "roxum_folder_import_progress"
        private const val LEGACY_CHANNEL_ID = "roxum_folder_import"
        private const val NOTIFICATION_ID = 1749
        private const val EXTRA_URI = "treeUri"
        private const val ACTION_CANCEL = "com.roxum.action.CANCEL_FOLDER_IMPORT"
        private const val WAKE_LOCK_TIMEOUT_MS = 7 * 60 * 60 * 1000L
        private const val START_TIMEOUT_MS = 10_000L
        private const val MAX_IMPORT_MS = 6 * 60 * 60 * 1000L
        private const val ABORT_TIMEOUT_MS = 10_000L

        private val main = Handler(Looper.getMainLooper())
        private var active: ImportRequest? = null
        private var activeProgress: Triple<Long, Long, Long>? = null

        /** Current import state for a Flutter listener that attaches mid-run. */
        internal fun activeSnapshot(): Map<String, Any?>? {
            val request = active ?: return null
            val (copied, total, items) = activeProgress ?: Triple(0L, 0L, 0L)
            return mapOf(
                "state" to "running",
                "name" to request.displayName,
                "copied" to copied,
                "total" to total,
                "items" to items,
            )
        }

        /**
         * Starts one import and answers the outcome through [onResult].
         * Returns null on success, or a user-visible reason when another
         * import is already active or the platform refuses to start the
         * foreground service.
         */
        internal fun start(
            context: Context,
            treeUri: Uri,
            onProgress: (String, Long, Long, Long) -> Unit,
            onResult: (ImportResult) -> Unit,
        ): String? {
            if (active != null) return "Another folder import is already running"
            val request = ImportRequest(
                treeUri = treeUri,
                onProgress = onProgress,
                onResult = onResult,
            )
            active = request
            activeProgress = null
            val timeout = Runnable {
                if (active === request && !request.promoted) {
                    finish(request, ImportResult.Failed("The background service could not start"))
                }
            }
            request.startTimeout = timeout
            main.postDelayed(timeout, START_TIMEOUT_MS)
            try {
                context.startForegroundService(
                    Intent(context, FolderImportService::class.java)
                        .putExtra(EXTRA_URI, treeUri.toString()),
                )
            } catch (e: RuntimeException) {
                Log.w(TAG, "Could not start folder import service", e)
                active = null
                activeProgress = null
                main.removeCallbacks(timeout)
                request.startTimeout = null
                return "Could not start the background folder import"
            }
            return null
        }

        /**
         * Cancels the live import when the app is closed. While the worker
         * removes its staging tree the service stays in the foreground, so
         * the process is not frozen mid-cleanup; a backstop stops it if the
         * provider refuses to let the worker return.
         */
        internal fun abort() {
            val request = active ?: return
            request.cancel()
            if (!request.started) {
                finish(request, ImportResult.Cancelled)
                return
            }
            if (request.cancelling) return
            request.cancelling = true
            val force = Runnable {
                if (active === request) finish(request, ImportResult.Cancelled)
            }
            request.abortTimeout = force
            main.postDelayed(force, ABORT_TIMEOUT_MS)
        }

        private fun finish(request: ImportRequest, result: ImportResult) {
            if (active !== request) return
            active = null
            activeProgress = null
            request.startTimeout?.let(main::removeCallbacks)
            request.watchdog?.let(main::removeCallbacks)
            request.abortTimeout?.let(main::removeCallbacks)
            request.startTimeout = null
            request.watchdog = null
            request.abortTimeout = null
            request.stopService?.invoke()
            request.stopService = null
            try {
                request.onResult(result)
            } catch (e: Throwable) {
                Log.w(TAG, "Could not deliver folder import result", e)
            }
        }
    }

    private var session: ImportRequest? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            abort()
            if (active == null) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        createNotificationChannel()
        val request = active
        if (request == null) {
            // startForegroundService requires promotion even for an
            // abandoned start, then the service can stop immediately.
            promoteToForeground(buildNotification("", null))
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        session = request
        if (!promoteToForeground(buildNotification(request.displayName, null))) {
            finish(request, ImportResult.Failed("The background service could not reach the foreground"))
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        request.promoted = true
        if (request.started) return START_NOT_STICKY
        request.started = true
        acquireWakeLock()
        request.stopService = {
            wakeLock?.takeIf { it.isHeld }?.release()
            wakeLock = null
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
            try {
                (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                    .cancel(NOTIFICATION_ID)
            } catch (e: RuntimeException) {
                Log.w(TAG, "Could not cancel folder import notification", e)
            }
            stopSelf()
        }

        val watchdog = Runnable {
            if (active === request) {
                request.cancel()
                finish(request, ImportResult.Failed("Folder import did not finish in time"))
            }
        }
        request.watchdog = watchdog
        main.postDelayed(watchdog, MAX_IMPORT_MS)

        request.reportProgress = { copied, total, items ->
            main.post {
                if (active === request && !request.cancelled) {
                    onProgress(request, copied, total, items)
                }
            }
        }
        val worker = Thread({
            val result = try {
                FolderImporter.run(applicationContext, request)
            } catch (e: Exception) {
                if (request.cancelled) {
                    ImportResult.Cancelled
                } else {
                    ImportResult.Failed(e.message ?: "Could not import folder")
                }
            }
            main.post {
                if (active === request) finish(request, result)
            }
        }, "roxum-folder-import")
        request.worker = worker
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
        if (owned != null && owned === active) {
            active = null
            activeProgress = null
            owned.cancel()
            owned.startTimeout?.let(main::removeCallbacks)
            owned.watchdog?.let(main::removeCallbacks)
            owned.abortTimeout?.let(main::removeCallbacks)
            owned.startTimeout = null
            owned.watchdog = null
            owned.abortTimeout = null
            try {
                owned.onResult(ImportResult.Cancelled)
            } catch (e: Throwable) {
                Log.w(TAG, "Could not deliver folder import cancellation", e)
            }
        }
        session = null
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .cancel(NOTIFICATION_ID)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not cancel folder import notification", e)
        }
        super.onDestroy()
    }

    private fun onProgress(
        request: ImportRequest,
        copied: Long,
        total: Long,
        items: Long,
    ) {
        wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
        activeProgress = Triple(copied, total, items)
        try {
            request.onProgress(request.displayName, copied, total, items)
        } catch (e: Throwable) {
            Log.w(TAG, "Folder import progress callback failed", e)
        }
        val progress = if (total > 0) {
            (copied.coerceIn(0L, total).toDouble() / total)
        } else {
            null
        }
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(
                NOTIFICATION_ID,
                buildNotification(
                    name = request.displayName,
                    progress = progress,
                    items = items,
                    copied = copied,
                    copying = total < 0L,
                ),
            )
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not update folder import notification", e)
        }
    }

    private fun promoteToForeground(notification: Notification): Boolean = try {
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
        Log.e(TAG, "Could not start folder import foreground service", e)
        false
    }

    private fun cancelImportIntent(): PendingIntent = PendingIntent.getService(
        this,
        2,
        Intent(this, FolderImportService::class.java).setAction(ACTION_CANCEL),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun buildNotification(
        name: String,
        progress: Double?,
        items: Long = 0L,
        copied: Long = 0L,
        copying: Boolean = false,
    ): Notification {
        val percent = progress?.let { (it * 100).roundToInt().coerceIn(0, 100) }
        val displayName = name.ifBlank { getString(R.string.folder_import_notification_preparing) }
        val content = when {
            percent != null ->
                getString(R.string.folder_import_notification_progress, displayName, percent)
            copying ->
                getString(
                    R.string.folder_import_notification_copying_progress,
                    displayName,
                    Formatter.formatShortFileSize(this, copied),
                    items,
                )
            items > 0L ->
                getString(R.string.folder_import_notification_preparing_progress, displayName, items)
            else -> displayName
        }
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_background_progress_notification)
            .setContentTitle(getString(R.string.folder_import_notification_title))
            .setContentText(content)
            .setContentIntent(openAppIntent())
            .addAction(
                R.drawable.ic_background_cancel,
                getString(R.string.folder_import_notification_cancel),
                cancelImportIntent(),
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
        if (percent != null) {
            builder.setProgress(100, percent, false)
        } else {
            builder.setProgress(0, 0, true)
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
        // The first version of this channel was IMPORTANCE_LOW, which Android
        // grouped under silent notifications; keep progress visible in the
        // normal shade instead. A new id is required because an existing
        // channel keeps its importance until the user changes it.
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

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "Roxum::FolderImport",
        ).apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }
}

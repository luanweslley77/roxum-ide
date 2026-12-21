package com.roxum

import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Log
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import androidx.annotation.NonNull
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.documentfile.provider.DocumentFile
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import java.io.File
import java.io.InputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.Collections
import com.google.android.play.core.splitcompat.SplitCompat

class MainActivity : FlutterActivity() {
    private val TAG = "MainActivity"
    private val CORE_CHANNEL = "com.roxum"
    private val SAF_CHANNEL = "roxum/saf"
    private val PFD_CHANNEL = "roxum/pfd"
    private val PFD_EVENTS_CHANNEL = "roxum/pfd_events"
    private val SYSTEM_UI_CHANNEL = "roxum/system_ui"
    private val GIT_CLONE_CHANNEL = "roxum/git_clone"
    private val PATH_ACCESS_CHANNEL = "roxum/path_access"
    private val FOLDER_IMPORT_EVENTS_CHANNEL = "roxum/folder_import/events"
    private val FOLDER_IMPORT_NOTIFICATION_PERMISSION_REQUEST = 9003
    private val PICK_DOCUMENT_REQUEST = 9001
    private val CLONE_NOTIFICATION_PERMISSION_REQUEST = 9002

    private var immersiveNavigationEnabled = false
    private var imeVisible = false
    private var systemNavigationBarVisible =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R
    private var consumingBarTouch = false
    private val applyNavigation = Runnable { applyImmersiveNavigation() }

    private var pendingSafResult: MethodChannel.Result? = null
    private var cloneNotificationPermissionResult: MethodChannel.Result? = null
    private var cloneProgressSink: ((String, Double) -> Unit)? = null
    private var pfdEventSink: EventChannel.EventSink? = null
    private val pendingOpenFiles = Collections.synchronizedList(mutableListOf<String>())
    private lateinit var splitInstallService: SplitInstallService
    private var folderImportEventSink: EventChannel.EventSink? = null
    private var closing = false

    private data class ProgressDialogHandle(
        val dialog: AlertDialog,
        val titleView: TextView,
        val progressBar: ProgressBar,
        val percentView: TextView,
    )

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        SplitCompat.installActivity(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        splitInstallService = SplitInstallService(applicationContext)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            window.decorView.setOnSystemUiVisibilityChangeListener { visibility ->
                val hidden =
                    visibility and View.SYSTEM_UI_FLAG_HIDE_NAVIGATION != 0
                systemNavigationBarVisible = !hidden
            }
        }
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onPostResume() {
        super.onPostResume()
        applyImmersiveNavigation()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveNavigation()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyImmersiveNavigation()
    }

    private fun restoreNavigationBar() {
        immersiveNavigationEnabled = false

        window.decorView.removeCallbacks(applyNavigation)

        window.decorView.post {
            val controller = WindowCompat.getInsetsController(
                window,
                window.decorView
            )

            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_DEFAULT

            controller.show(
                WindowInsetsCompat.Type.navigationBars()
            )

            window.decorView.post {
                val insets = ViewCompat.getRootWindowInsets(
                    window.decorView
                )
            }
        }
    }

    private fun navigationBarInsets(insets: WindowInsetsCompat): Insets {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.navigationBars(),
            )
        }
        val stable = insets.stableInsets
        if (stable.left + stable.right + stable.bottom > 0) {
            return Insets.of(stable.left, 0, stable.right, stable.bottom)
        }
        val bars = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
        if (bars.left + bars.right + bars.bottom > 0) return bars
        return legacyNavigationBarInsets()
    }

    private fun legacyNavigationBarInsets(): Insets {
        val rotation = windowManager.defaultDisplay.rotation
        if (resources.configuration.orientation ==
            Configuration.ORIENTATION_LANDSCAPE
        ) {
            val width = systemDimension("navigation_bar_width")
            if (width > 0) {
                return if (rotation == Surface.ROTATION_270) {
                    Insets.of(width, 0, 0, 0)
                } else {
                    Insets.of(0, 0, width, 0)
                }
            }
        }
        val height = systemDimension("navigation_bar_height")
        return Insets.of(0, 0, 0, height)
    }

    private fun systemDimension(name: String): Int {
        val id = resources.getIdentifier(name, "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    /** Keeps touches in the visible navigation bar band out of the app. */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (!immersiveNavigationEnabled || imeVisible) {
            consumingBarTouch = false
            return super.dispatchTouchEvent(event)
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val insets = ViewCompat.getRootWindowInsets(window.decorView)
            val barInsets = insets?.let(::navigationBarInsets)
            val width = window.decorView.width
            val height = window.decorView.height
            val inBar = barInsets != null && (
                (barInsets.bottom > 0 && event.y >= height - barInsets.bottom) ||
                    (barInsets.right > 0 && event.x >= width - barInsets.right) ||
                    (barInsets.left > 0 && event.x <= barInsets.left)
                )
            val barVisible = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets?.isVisible(WindowInsetsCompat.Type.navigationBars())
                    ?: false
            } else {
                systemNavigationBarVisible
            }
            consumingBarTouch = barVisible && inBar
        }
        if (consumingBarTouch) {
            if (event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL
            ) {
                consumingBarTouch = false
            }
            return true
        }
        return super.dispatchTouchEvent(event)
    }

    private fun applyImmersiveNavigation() {
        if (!immersiveNavigationEnabled) return

        val controller = WindowCompat.getInsetsController(window, window.decorView)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        controller.show(WindowInsetsCompat.Type.statusBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (imeVisible) {
            controller.show(WindowInsetsCompat.Type.navigationBars())
        } else {
            controller.hide(WindowInsetsCompat.Type.navigationBars())
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            val hidden =
                window.decorView.systemUiVisibility and
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION != 0
            systemNavigationBarVisible = !hidden
        }
    }

    // Keep this list in sync with GeneratedPluginRegistrant: it is generated
    // from pubspec.lock at build time and gitignored, so nothing verifies
    // this hand-maintained copy automatically. Update both when adding or
    // removing a plugin dependency.
    private fun registerPluginsExceptUnsupportedLlama(flutterEngine: FlutterEngine) {
        val plugins = flutterEngine.plugins
        fun add(name: String, plugin: () -> io.flutter.embedding.engine.plugins.FlutterPlugin) {
            try {
                plugins.add(plugin())
            } catch (e: Throwable) {
                // Throwable, not Exception: a plugin whose native library is
                // missing for this ABI throws LinkageError (e.g.
                // UnsatisfiedLinkError) from its static initializer, which
                // must not abort registration of the remaining plugins.
                Log.e(TAG, "Error registering plugin $name", e)
            }
        }

        add("android_file_picker") { com.mr.flutter.plugin.filepicker.FilePickerPlugin() }
        add("android_intent_plus") { dev.fluttercommunity.plus.androidintent.AndroidIntentPlugin() }
        add("flutter_archive") { com.kineapps.flutterarchive.FlutterArchivePlugin() }
        add("flutter_file_downloader") { com.odehbros.flutter_file_downloader.FlutterFileDownloaderPlugin() }
        add("flutter_secure_storage") { com.it_nomads.fluttersecurestorage.FlutterSecureStoragePlugin() }
        add("flutter_web_auth_2") { com.linusu.flutter_web_auth_2.FlutterWebAuth2Plugin() }
        add("jni") { com.github.dart_lang.jni.JniPlugin() }
        add("jni_flutter") { com.github.dart_lang.jni_flutter.JniFlutterPlugin() }
        if (hasLlamaNativeLibrary()) {
            add("llama_flutter_android") { com.write4me.llama_flutter_android.LlamaFlutterAndroidPlugin() }
        } else {
            Log.w(TAG, "Skipping llama_flutter_android: libllama_jni.so not available")
        }
        add("open_file_android") { com.crazecoder.openfile.OpenFilePlugin() }
        add("shared_preferences_android") { io.flutter.plugins.sharedpreferences.SharedPreferencesPlugin() }
        add("url_launcher_android") { io.flutter.plugins.urllauncher.UrlLauncherPlugin() }
        add("video_player_android") { io.flutter.plugins.videoplayer.VideoPlayerPlugin() }
        add("zikzak_inappwebview_android") {
            wtf.zikzak.zikzak_inappwebview_android.InAppWebViewFlutterPlugin()
        }
    }

    private fun hasLlamaNativeLibrary(): Boolean {
        // System.loadLibrary only searches the primary native library dir,
        // never a sibling ABI dir, so that is the only place that counts.
        val nativeDir = applicationInfo.nativeLibraryDir ?: return false
        return File(nativeDir, "libllama_jni.so").exists()
    }

    override fun configureFlutterEngine(@NonNull flutterEngine: FlutterEngine) {
        // FlutterActivity.configureFlutterEngine() auto-registers every plugin.
        // The llama plugin only ships an ARM64 native library; instantiating it
        // on x86_64 throws UnsatisfiedLinkError from its static initializer and
        // the generated registrant aborts before SharedPreferencesPlugin runs.
        // Register the same set explicitly, skipping only llama when its
        // native library is absent for the running ABI.
        registerPluginsExceptUnsupportedLlama(flutterEngine)
        PathAccess.registerHiddenSegment(GitClone.STAGING_NAME)
        PathAccess.registerHiddenPrefix(FolderImportNames.STAGING_PREFIX)

        MethodChannel(
            flutterEngine.dartExecutor.binaryMessenger,
            CORE_CHANNEL
        ).setMethodCallHandler { call, result ->
            when (call.method) {
                "getLibraryPath" -> result.success(ToolLibraryPath.resolve(applicationInfo))
                "consumePendingOpenFiles" -> {
                    val files = pendingOpenFiles.toList()
                    pendingOpenFiles.clear()
                    result.success(files)
                }
                "getExtMediaPath" -> {
                    val mediaDir = context.getExternalMediaDirs().firstOrNull()
                    result.success(mediaDir?.absolutePath ?: "")
                }
                else ->
                    result.notImplemented()
            }
        }

        EventChannel(
            flutterEngine.dartExecutor.binaryMessenger,
            "$GIT_CLONE_CHANNEL/progress",
        ).setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                val sink: (String, Double) -> Unit = { id, progress ->
                    events?.success(mapOf("id" to id, "progress" to progress))
                }
                cloneProgressSink = sink
                GitCloneService.progressSink = sink
            }

            override fun onCancel(arguments: Any?) = detachCloneProgress()
        })

        EventChannel(
            flutterEngine.dartExecutor.binaryMessenger,
            "$PATH_ACCESS_CHANNEL/visibility",
        ).setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
                val sink: (List<String>) -> Unit = { events.success(it) }
                pathAccessVisibilitySink = sink
                PathAccess.onChanged = sink
                sink(PathAccess.snapshot(applicationContext))
            }

            override fun onCancel(arguments: Any?) = detachPathAccessVisibility()
        })

        EventChannel(
            flutterEngine.dartExecutor.binaryMessenger,
            FOLDER_IMPORT_EVENTS_CHANNEL,
        ).setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                folderImportEventSink = events
                FolderImportService.activeSnapshot()?.let { events?.success(it) }
            }

            override fun onCancel(arguments: Any?) {
                folderImportEventSink = null
            }
        })

        MethodChannel(
            flutterEngine.dartExecutor.binaryMessenger,
            PATH_ACCESS_CHANNEL,
        ).setMethodCallHandler { call, result ->
            when (call.method) {
                "blockedPaths" -> {
                    PathAccess.forgetMissing(applicationContext)
                    result.success(PathAccess.snapshot(applicationContext))
                }
                "visiblePaths", "acquirePaths" -> {
                    val paths = call.argument<List<String>>("paths").orEmpty()
                    try {
                        if (call.method == "visiblePaths") {
                            result.success(PathAccess.visible(applicationContext, paths))
                        } else {
                            val lease = PathAccess.acquire(applicationContext, paths)
                            if (lease != null) pathAccessLeases.add(lease)
                            result.success(lease)
                        }
                    } catch (_: Exception) {
                        result.error("PATH_ACCESS", "Could not validate project paths", null)
                    }
                }
                "releasePaths" -> {
                    val lease = call.argument<Int>("lease")
                    if (lease != null && pathAccessLeases.remove(lease)) PathAccess.release(lease)
                    result.success(null)
                }
                else -> result.notImplemented()
            }
        }

        MethodChannel(
            flutterEngine.dartExecutor.binaryMessenger,
            GIT_CLONE_CHANNEL,
        ).setMethodCallHandler { call, result ->
            when (call.method) {
                "notificationsEnabled" -> result.success(cloneNotificationsEnabled())
                "activeClone" -> result.success(GitCloneService.activeInfo())
                "promptNotificationPermissionIfNew" ->
                    promptNotificationPermissionIfNew(result)
                "openNotificationSettings" -> {
                    openNotificationSettings()
                    result.success(null)
                }
                "clone" -> {
                    val id = call.argument<String>("id")
                    val location = call.argument<String>("location")
                    val url = call.argument<String>("url")
                    if (id.isNullOrEmpty() || location.isNullOrEmpty() || url.isNullOrEmpty()) {
                        result.error("CLONE_FAILED", "Missing clone arguments", null)
                    } else {
                        val clone = GitClone(id, location, url) { outcome ->
                            when (outcome) {
                                is CloneResult.Ready -> result.success(
                                    mapOf("path" to outcome.path, "existing" to outcome.existing),
                                )
                                is CloneResult.Failed -> result.error("CLONE_FAILED", outcome.message, null)
                                CloneResult.Cancelled -> result.success(null)
                            }
                        }
                        GitCloneService.start(applicationContext, clone)
                    }
                }
                "cancel" -> result.success(call.argument<String>("id")?.let(GitCloneService::cancel) ?: false)
                "discardAbandoned" -> {
                    val location = call.argument<String>("location")
                    if (!location.isNullOrEmpty()) {
                        val app = applicationContext
                        Thread({ GitClone.discardAbandoned(app, location) }, "roxum-clone-cleanup").start()
                    }
                    result.success(null)
                }
                else -> result.notImplemented()
            }
        }

        MethodChannel(
            flutterEngine.dartExecutor.binaryMessenger,
            SYSTEM_UI_CHANNEL
        ).setMethodCallHandler { call, result ->
            when (call.method) {
                "enableImmersiveNavigation" -> {
                    immersiveNavigationEnabled = true

                    window.decorView.post {
                        applyImmersiveNavigation()
                    }

                    result.success(null)
                }
                "disableImmersiveNavigation" -> {
                    restoreNavigationBar()
                    result.success(null)
                }

                "getNavigationBarInsets" -> {
                    val insets = ViewCompat.getRootWindowInsets(window.decorView)
                        ?.let(::navigationBarInsets)
                    val density = resources.displayMetrics.density.toDouble()
                    result.success(
                        mapOf(
                            "left" to (insets?.left ?: 0).toDouble() / density,
                            "right" to (insets?.right ?: 0).toDouble() / density,
                            "bottom" to (insets?.bottom ?: 0).toDouble() / density,
                        ),
                    )
                }
                "setImeVisible" -> {
                    val visible = call.argument<Boolean>("visible") ?: false
                    if (visible != imeVisible) {
                        imeVisible = visible
                        window.decorView.removeCallbacks(applyNavigation)
                        window.decorView.post(applyNavigation)
                    }
                    result.success(null)
                }
                else -> result.notImplemented()
            }
        }

        MethodChannel(
            flutterEngine.dartExecutor.binaryMessenger,
            SAF_CHANNEL
        ).setMethodCallHandler { call, result ->
            when (call.method) {

                "pickSafDir", "pickSafFile" -> {
                    if (pendingSafResult != null) {
                        result.error("BUSY", "Picker already active", null)
                        return@setMethodCallHandler
                    }
                    pendingSafResult = result
                    launchSafPicker(
                        directory = call.method == "pickSafDir",
                        writable = call.argument<Boolean>("writable") == true,
                        initialDirectory = call.argument<String>("initialDirectory"),
                    )
                }

                "importSafFile" -> {
                    val uri = call.argument<String>("uri")?.let(Uri::parse)
                    if (uri == null) {
                        result.error("NO_URI", "Missing SAF uri", null)
                        return@setMethodCallHandler
                    }
                    val progress = showProgressDialog("Importing file...")
                    Thread {
                        try {
                            val path = importUriToAppFile(uri, progress, "Importing file...", replace = true)
                                ?: throw IllegalStateException("Could not import the selected file")
                            runOnUiThread { result.success(path) }
                        } catch (e: Exception) {
                            runOnUiThread { result.error("IMPORT_FAILED", e.message, null) }
                        } finally {
                            runOnUiThread { dismissProgressDialog(progress) }
                        }
                    }.start()
                }

                "exportSafFile" -> {
                    val uri = call.argument<String>("uri")?.let(Uri::parse)
                    val name = call.argument<String>("name")
                    val bytes = call.argument<ByteArray>("bytes")
                    if (uri == null || name.isNullOrEmpty() || bytes == null ||
                        File(name).name != name || name == "." || name == ".."
                    ) {
                        result.error("BAD_ARGS", "A destination folder, filename and contents are required", null)
                        return@setMethodCallHandler
                    }
                    Thread {
                        try {
                            val path = exportSafFile(uri, name, bytes)
                            runOnUiThread { result.success(path) }
                        } catch (e: Exception) {
                            runOnUiThread { result.error("EXPORT_FAILED", e.message, null) }
                        }
                    }.start()
                }

                "importSafDir" -> {
                    val uriStr = call.argument<String>("uri")
                    if (uriStr == null) {
                        result.error("NO_URI", "Missing SAF uri", null)
                        return@setMethodCallHandler
                    }
                    requestNotificationPermissionForFolderImport()
                    val start = FolderImportService.start(
                        context = this,
                        treeUri = Uri.parse(uriStr),
                        onProgress = { name, copied, items ->
                            sendFolderImportEvent(FolderImportService.progressEvent(name, copied, items))
                        },
                        onResult = { outcome ->
                            sendFolderImportEvent(mapOf("state" to "done"))
                            // The Dart isolate dies with the activity; a result
                            // cancelled by closing the app has nowhere to go.
                            if (!closing && !isDestroyed) {
                                try {
                                    when (outcome) {
                                        is FolderImportResult.Imported -> result.success(outcome.path)
                                        is FolderImportResult.Failed ->
                                            result.error(FolderImportService.ERROR_FAILED, outcome.message, null)
                                        FolderImportResult.Cancelled ->
                                            result.error("IMPORT_CANCELLED", "Folder import cancelled", null)
                                    }
                                } catch (e: RuntimeException) {
                                    Log.w(TAG, "Could not answer folder import", e)
                                }
                            }
                        },
                    )
                    when (start) {
                        is FolderImportService.StartResult.Rejected ->
                            result.error(start.code, start.message, null)
                        FolderImportService.StartResult.Started ->
                            sendFolderImportEvent(FolderImportService.progressEvent("", 0L, 0L))
                    }
                }

                "cancelFolderImport" -> {
                    FolderImportService.abort()
                    result.success(null)
                }

                "syncImportedItem" -> {
                    val uriStr = call.argument<String>("sourceUri")
                    val localPath = call.argument<String>("localPath")
                    val isDirectory = call.argument<Boolean>("isDirectory") ?: false
                    if (uriStr == null || localPath == null) {
                        result.error("BAD_ARGS", "sourceUri and localPath are required", null)
                        return@setMethodCallHandler
                    }
                    try {
                        val sourceUri = Uri.parse(uriStr)
                        val lease = acquireSafPathLease(sourceUri, localPath)
                        try {
                            if (isDirectory) {
                                val tree = DocumentFile.fromTreeUri(this, sourceUri)
                                    ?: throw IllegalArgumentException("Invalid SAF tree URI")
                                syncDirectoryToTree(File(localPath), tree)
                            } else {
                                syncFileToUri(File(localPath), sourceUri)
                            }
                        } finally {
                            PathAccess.release(lease)
                        }
                        result.success(true)
                    } catch (e: Exception) {
                        result.error("SYNC_FAILED", e.message, null)
                    }
                }

                else -> result.notImplemented()
            }
        }

        EventChannel(
            flutterEngine.dartExecutor.binaryMessenger,
            PFD_EVENTS_CHANNEL,
        ).setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                pfdEventSink = events
            }

            override fun onCancel(arguments: Any?) {
                pfdEventSink = null
            }
        })

        MethodChannel(
            flutterEngine.dartExecutor.binaryMessenger,
            PFD_CHANNEL,
        ).setMethodCallHandler { call, result ->
            when (call.method) {
                "isModuleInstalled" -> {
                    val moduleName = call.argument<String>("moduleName")
                    if (moduleName.isNullOrBlank()) {
                        result.error("BAD_ARGS", "moduleName is required", null)
                        return@setMethodCallHandler
                    }
                    result.success(splitInstallService.isModuleInstalled(moduleName))
                }

                "installModule" -> {
                    val moduleName = call.argument<String>("moduleName")
                    if (moduleName.isNullOrBlank()) {
                        result.error("BAD_ARGS", "moduleName is required", null)
                        return@setMethodCallHandler
                    }

                    splitInstallService.installModule(moduleName) { state ->
                        runOnUiThread {
                            pfdEventSink?.success(state)
                        }
                    }

                    result.success(true)
                }

                "uninstallModule" -> {
                    val moduleName = call.argument<String>("moduleName")
                    if (moduleName.isNullOrBlank()) {
                        result.error("BAD_ARGS", "moduleName is required", null)
                        return@setMethodCallHandler
                    }
                    splitInstallService.uninstallModule(moduleName)
                    result.success(true)
                }

                "copyModuleAssetToPath" -> {
                    val moduleName = call.argument<String>("moduleName")
                    val assetName = call.argument<String>("assetName")
                    val targetPath = call.argument<String>("targetPath")
                    if (moduleName.isNullOrBlank() || assetName.isNullOrBlank() || targetPath.isNullOrBlank()) {
                        result.error("BAD_ARGS", "moduleName, assetName and targetPath are required", null)
                        return@setMethodCallHandler
                    }
                    try {
                        val copied = copyModuleAssetToPath(moduleName, assetName, targetPath)
                        if (!copied) {
                            result.error("ASSET_NOT_FOUND", "Could not find $assetName in module $moduleName assets", null)
                            return@setMethodCallHandler
                        }
                        result.success(true)
                    } catch (e: Exception) {
                        result.error("COPY_FAILED", e.message, null)
                    }
                }

                else -> result.notImplemented()
            }
        }
    }

    override fun onDestroy() {
        closing = true
        window.decorView.removeCallbacks(applyNavigation)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            window.decorView.setOnSystemUiVisibilityChangeListener(null)
        }
        splitInstallService.unregisterListener()
        pfdEventSink = null
        folderImportEventSink = null
        // Folder imports belong to the open app: closing the activity cancels
        // the copy and removes its staging tree instead of leaving a background
        // import with no caller to return the path to.
        FolderImportService.abort()
        detachCloneProgress()
        detachPathAccessVisibility()
        pathAccessLeases.forEach(PathAccess::release)
        pathAccessLeases.clear()
        cloneNotificationPermissionResult?.success(cloneNotificationsEnabled())
        cloneNotificationPermissionResult = null
        super.onDestroy()
    }

    private fun detachCloneProgress() {
        if (GitCloneService.progressSink === cloneProgressSink) GitCloneService.progressSink = null
        cloneProgressSink = null
    }

    private var pathAccessVisibilitySink: ((List<String>) -> Unit)? = null
    private val pathAccessLeases = mutableSetOf<Int>()

    private fun detachPathAccessVisibility() {
        if (PathAccess.onChanged === pathAccessVisibilitySink) PathAccess.onChanged = null
        pathAccessVisibilitySink = null
    }

    private fun cloneNotificationsEnabled(): Boolean {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!manager.areNotificationsEnabled()) return false
        // The app-level switch can be on while the clone channel itself is
        // blocked in system settings.
        val channel = manager.getNotificationChannel(GitCloneService.CHANNEL_ID)
        return channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun sendFolderImportEvent(event: Map<String, Any?>) {
        try {
            folderImportEventSink?.success(event)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not deliver folder import event", e)
        }
    }

    private fun requestNotificationPermissionForFolderImport() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val prefs = getSharedPreferences("folder_import_permissions", Context.MODE_PRIVATE)
        if (prefs.getBoolean("notification_prompted", false)) return
        requestPermissions(
            arrayOf(Manifest.permission.POST_NOTIFICATIONS),
            FOLDER_IMPORT_NOTIFICATION_PERMISSION_REQUEST,
        )
    }

    private fun promptNotificationPermissionIfNew(result: MethodChannel.Result) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        ) {
            result.success(cloneNotificationsEnabled())
            return
        }
        val prefs = getSharedPreferences("git_clone_permissions", Context.MODE_PRIVATE)
        if (prefs.getBoolean("notification_prompted", false)) {
            result.success(cloneNotificationsEnabled())
            return
        }
        cloneNotificationPermissionResult?.success(cloneNotificationsEnabled())
        cloneNotificationPermissionResult = result
        requestPermissions(
            arrayOf(Manifest.permission.POST_NOTIFICATIONS),
            CLONE_NOTIFICATION_PERMISSION_REQUEST,
        )
    }

    private fun openNotificationSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
            )
        } catch (_: ActivityNotFoundException) {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null),
                ),
            )
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == CLONE_NOTIFICATION_PERMISSION_REQUEST) {
            getSharedPreferences("git_clone_permissions", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("notification_prompted", true)
                .apply()
            val result = cloneNotificationPermissionResult
            cloneNotificationPermissionResult = null
            val enabled = cloneNotificationsEnabled()
            result?.success(enabled)
            if (enabled) GitCloneService.refreshNotification(applicationContext)
        } else if (requestCode == FOLDER_IMPORT_NOTIFICATION_PERMISSION_REQUEST) {
            getSharedPreferences("folder_import_permissions", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("notification_prompted", true)
                .apply()
        }
    }

    private fun launchSafPicker(directory: Boolean, writable: Boolean, initialDirectory: String?) {
        val intent = Intent(if (directory) Intent.ACTION_OPEN_DOCUMENT_TREE else Intent.ACTION_OPEN_DOCUMENT).apply {
            if (!directory) {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
            if (writable) addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            val base = Environment.getExternalStorageDirectory().toPath()
            val initial = initialDirectory?.let { File(it).toPath().normalize() }
            if (initial != null && initial.startsWith(base)) {
                val uri = DocumentsContract.buildDocumentUri(
                    "com.android.externalstorage.documents", "primary:${base.relativize(initial)}",
                )
                putExtra(DocumentsContract.EXTRA_INITIAL_URI, uri)
            }
        }
        startActivityForResult(intent, PICK_DOCUMENT_REQUEST)
    }

    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?
    ) {
        super.onActivityResult(requestCode, resultCode, data)

        if (requestCode != PICK_DOCUMENT_REQUEST) return

        val result = pendingSafResult
        pendingSafResult = null

        if (result == null || resultCode != Activity.RESULT_OK || data == null) {
            result?.success(null)
            return
        }

        val uri = data.data ?: run {
            result.success(null)
            return
        }

        grantReadPermissionIfNeeded(data, uri)

        result.success(uri.toString())
    }

    private fun acquireSafPathLease(uri: Uri, vararg paths: String): Int =
        PathAccess.acquire(applicationContext, paths.toList() + listOfNotNull(SafPaths.resolveLocalPath(uri)))
            ?: throw IllegalStateException("This path is currently unavailable.")

    private fun exportSafFile(treeUri: Uri, name: String, bytes: ByteArray): String {
        val target = SafPaths.resolveLocalPath(treeUri)?.let { File(it, name).path }
        val lease = PathAccess.acquire(applicationContext, listOfNotNull(target))
            ?: throw IllegalStateException("This path is currently unavailable.")
        try {
            val tree = DocumentFile.fromTreeUri(this, treeUri)
                ?: throw IllegalArgumentException("Invalid SAF tree URI")
            val extension = name.substringAfterLast('.', "").lowercase()
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
            val file = tree.createFile(mime, name) ?: throw IllegalStateException("Could not create the export")
            val output = contentResolver.openOutputStream(file.uri)
                ?: throw IllegalStateException("Could not open the export")
            output.use { it.write(bytes) }
            return file.uri.toString()
        } finally {
            PathAccess.release(lease)
        }
    }

    private fun syncFileToUri(localFile: File, sourceUri: Uri) {
        contentResolver.openOutputStream(sourceUri, "wt")?.use { output ->
            localFile.inputStream().use { input ->
                input.copyTo(output)
            }
        } ?: throw IllegalStateException("Unable to open SAF output stream")
    }

    private fun syncDirectoryToTree(localDir: File, targetRoot: DocumentFile) {
        targetRoot.listFiles().forEach { child ->
            child.delete()
        }

        localDir.listFiles()?.forEach { child ->
            if (child.name == ".roxum_source.json" || child.name?.endsWith(".roxum_source.json") == true) {
                return@forEach
            }

            if (child.isDirectory) {
                val childTarget = ensureChildDirectory(targetRoot, child.name ?: "unknown")
                syncDirectoryToTree(child, childTarget)
            } else {
                syncFileToDocument(child, targetRoot)
            }
        }
    }

    private fun ensureChildDirectory(parent: DocumentFile, name: String): DocumentFile {
        val existing = parent.findFile(name)
        if (existing != null) {
            if (existing.isDirectory) {
                return existing
            }
            existing.delete()
        }

        return parent.createDirectory(name)
            ?: throw IllegalStateException("Unable to create SAF directory: $name")
    }

    private fun syncFileToDocument(localFile: File, targetRoot: DocumentFile) {
        val name = localFile.name
        val existing = targetRoot.findFile(name)
        if (existing != null) {
            existing.delete()
        }

        val targetFile = targetRoot.createFile("application/octet-stream", name)
            ?: throw IllegalStateException("Unable to create SAF file: $name")

        contentResolver.openOutputStream(targetFile.uri, "wt")?.use { output ->
            localFile.inputStream().use { input ->
                input.copyTo(output)
            }
        } ?: throw IllegalStateException("Unable to open SAF output stream for $name")
    }

    private fun copyModuleAssetToPath(moduleName: String, assetName: String, targetPath: String): Boolean {
        splitInstallService.refreshSplitCompat()
        SplitCompat.installActivity(this)

        val candidates = listOf(
            "assets/$assetName",
            assetName,
            "$moduleName/$assetName",
        )

        val inputStream = candidates.firstNotNullOfOrNull { candidate ->
            runCatching { assets.open(candidate) }.getOrNull()
        } ?: throw Exception("Asset '$assetName' not found in any candidate path: ${candidates.joinToString()}")

        val outputFile = File(targetPath)
        outputFile.parentFile?.mkdirs()

        inputStream.use { input ->
            FileOutputStream(outputFile).use { output ->
                input.copyTo(output)
            }
        }

        return true
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return

        val action = intent.action ?: return
        val uris = mutableListOf<Uri>()

        when (action) {
            Intent.ACTION_VIEW -> {
                intent.data?.let { uris.add(it) }
            }

            Intent.ACTION_SEND -> {
                val streamUri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                if (streamUri != null) {
                    uris.add(streamUri)
                } else {
                    intent.data?.let { uris.add(it) }
                }
            }

            Intent.ACTION_SEND_MULTIPLE -> {
                val list = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                if (list != null) {
                    uris.addAll(list)
                }
            }
        }

        if (uris.isEmpty()) return

        uris.forEach { uri ->
            grantReadPermissionIfNeeded(intent, uri)
        }

        val progress = showProgressDialog("Importing shared file...")
        Thread {
            try {
                uris.forEachIndexed { index, uri ->
                    val title = if (uris.size == 1) {
                        "Importing shared file..."
                    } else {
                        "Importing shared file ${index + 1} of ${uris.size}..."
                    }
                    val importedPath = runCatching { importUriToAppFile(uri, progress, title) }.getOrNull()
                    if (importedPath != null) {
                        pendingOpenFiles.add(importedPath)
                    }
                }
            } finally {
                runOnUiThread {
                    dismissProgressDialog(progress)
                }
            }
        }.start()
    }

    private fun grantReadPermissionIfNeeded(intent: Intent, uri: Uri) {
        val flags = intent.flags
        val hasReadPermission =
            (flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) == Intent.FLAG_GRANT_READ_URI_PERMISSION
        if (!hasReadPermission) return

        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
        }
    }

    private fun importUriToAppFile(
        uri: Uri, progress: ProgressDialogHandle, title: String, replace: Boolean = false,
    ): String? {
        val targetRoot = File("/storage/emulated/0/Android/media/$packageName/Files")
        if (!targetRoot.exists()) targetRoot.mkdirs()

        val preferredName = queryDisplayName(uri)
            ?: uri.lastPathSegment
            ?: "shared_file"
        val sanitizedName = preferredName.replace('/', '_').takeUnless { it.isBlank() || it == "." || it == ".." }
            ?: "shared_file"
        val targetFile = if (replace) File(targetRoot, sanitizedName) else buildUniqueFile(targetRoot, sanitizedName)
        val metadata = File("${targetFile.absolutePath}.roxum_source.json")
        val lease = acquireSafPathLease(uri, targetFile.absolutePath, metadata.absolutePath)
        val totalBytes = queryUriSize(uri)

        return try {
            copyUriToFile(uri, targetFile, progress, title, totalBytes) ?: return null
            writeSourceMetadata(
                metadata,
                uri.toString(),
                sanitizedName,
                "file",
                targetFile.absolutePath,
            )
            targetFile.absolutePath
        } catch (_: Exception) {
            null
        } finally {
            PathAccess.release(lease)
        }
    }

    private fun queryUriSize(uri: Uri): Long? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (index != -1 && cursor.moveToFirst() && !cursor.isNull(index)) {
                    cursor.getLong(index)
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun showProgressDialog(title: String): ProgressDialogHandle {
        val isDarkTheme = isDarkAppTheme()
        val backgroundStart = if (isDarkTheme) 0xff2b2b2b.toInt() else 0xfffafafa.toInt()
        val backgroundEnd = if (isDarkTheme) 0xff1a1a1a.toInt() else 0xfff0f0f0.toInt()
        val textColor = if (isDarkTheme) Color.WHITE else Color.parseColor("#1f1f1f")
        val secondaryTextColor = if (isDarkTheme) Color.parseColor("#d9d9d9") else Color.parseColor("#5a5a5a")
        val progressColor = Color.parseColor("#0e639c")

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 40, 48, 28)
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(backgroundStart, backgroundEnd),
            ).apply {
                cornerRadius = resources.displayMetrics.density * 20
            }
        }

        val titleView = TextView(this).apply {
            text = title
            textSize = 18f
            setTextColor(textColor)
        }

        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 1000
            progressTintList = ColorStateList.valueOf(progressColor)
            indeterminateTintList = ColorStateList.valueOf(progressColor)
        }

        val percentView = TextView(this).apply {
            text = "Working..."
            textSize = 13f
            setTextColor(secondaryTextColor)
        }

        container.addView(titleView)
        container.addView(
            progressBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = 24
                bottomMargin = 16
            },
        )
        container.addView(percentView)

        val dialog = AlertDialog.Builder(this)
            .setCancelable(false)
            .setView(container)
            .create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()

        return ProgressDialogHandle(dialog, titleView, progressBar, percentView)
    }

    private fun isDarkAppTheme(): Boolean {
        return try {
            val prefs = getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
            prefs.getString("flutter.savedAppTheme", null) != "light"
        } catch (_: Exception) {
            true
        }
    }

    private fun dismissProgressDialog(progress: ProgressDialogHandle) {
        if (progress.dialog.isShowing) {
            progress.dialog.dismiss()
        }
    }

    private fun updateProgressDialog(
        progress: ProgressDialogHandle,
        title: String,
        copiedBytes: Long,
        totalBytes: Long?,
    ) {
        runOnUiThread {
            progress.titleView.text = title
            if (totalBytes == null || totalBytes <= 0L) {
                progress.progressBar.isIndeterminate = true
                progress.percentView.text = "Working..."
                return@runOnUiThread
            }

            val clampedCopied = copiedBytes.coerceAtMost(totalBytes)
            val percent = ((clampedCopied * 1000L) / totalBytes).toInt()
            progress.progressBar.isIndeterminate = false
            progress.progressBar.progress = percent
            progress.percentView.text = "${clampedCopied * 100 / totalBytes}%"
        }
    }

    private fun copyUriToFile(
        uri: Uri,
        targetFile: File,
        progress: ProgressDialogHandle,
        title: String,
        totalBytes: Long?,
    ): String? {
        contentResolver.openInputStream(uri)?.use { input ->
            targetFile.outputStream().use { output ->
                copyStreamWithProgress(input, output, progress, title, totalBytes)
            }
        } ?: return null

        return targetFile.absolutePath
    }

    private fun copyStreamWithProgress(
        input: InputStream,
        output: OutputStream,
        progress: ProgressDialogHandle,
        title: String,
        totalBytes: Long?,
    ) {
        val buffer = ByteArray(256 * 1024)
        var copiedBytes = 0L
        updateProgressDialog(progress, title, copiedBytes, totalBytes)

        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
            copiedBytes += read.toLong()
            updateProgressDialog(progress, title, copiedBytes, totalBytes)
        }

        output.flush()
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index != -1 && cursor.moveToFirst()) {
                    cursor.getString(index)
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun buildUniqueFile(directory: File, baseName: String): File {
        val dotIndex = baseName.lastIndexOf('.')
        val name = if (dotIndex > 0) baseName.substring(0, dotIndex) else baseName
        val ext = if (dotIndex > 0) baseName.substring(dotIndex) else ""

        var candidate = File(directory, "$name$ext")
        var i = 1
        while (candidate.exists()) {
            candidate = File(directory, "$name-$i$ext")
            i++
        }
        return candidate
    }
}

package com.roxum

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.provider.Settings
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.annotation.Keep
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Directory holding the bundled tool libraries (`libloader.so`, `libgit.so`, ...).
 *
 * Normally that is the primary ABI's native library directory. When it has no
 * `libloader.so` - an x86_64 build carrying the ARM64 tools, extracted by
 * legacy packaging next to the x86_64 libs - fall back to the sibling
 * directory of a supported ABI that does contain it. Executing those tools
 * then relies on the platform's native-bridge translation (present on the
 * x86_64 emulator); without a bridge the exec fails exactly as it would
 * with the files simply missing, so this never makes a device worse.
 */
internal object ToolLibraryPath {
    fun resolve(app: ApplicationInfo): String {
        val nativeDir = app.nativeLibraryDir ?: return ""
        if (File(nativeDir, "libloader.so").exists()) return nativeDir
        val parent = File(nativeDir).parent ?: return nativeDir
        return Build.SUPPORTED_ABIS.firstOrNull { abi ->
            File(parent, "$abi/libloader.so").exists()
        }?.let { File(parent, it).path } ?: nativeDir
    }
}

internal sealed interface CloneResult {
    data class Ready(val path: String, val existing: Boolean) : CloneResult
    data class Failed(val message: String) : CloneResult
    data object Cancelled : CloneResult
}

internal class GitClone(
    val id: String,
    private val location: String,
    private val url: String,
    val reply: (CloneResult) -> Unit,
) {
    companion object {
        const val STAGING_NAME = ".roxum-clone-tmp"
        private const val TAG = "GitCloneService"
        private val attemptName = Regex("attempt-(-1|\\d+)-[0-9a-f]{32}")
        private val legacyAttemptName = Regex("attempt-\\d{1,20}")
        private val credentials = Regex("^([a-zA-Z][\\w+.-]*://)?[^/]*@")
        private val urlCredentials = Regex("([a-zA-Z][\\w+.-]*://)[^/\\s]*@")
        private val invisible = Regex("[\\p{Cc}\\p{Cf}]")
        private val phase = Regex("^(Compressing objects|Receiving objects|Resolving deltas):\\s+(\\d{1,3})%")

        // Toybox starts a new session before executing this shell. Job control stays off,
        // so both the monitor and git's helpers inherit that group. A signal to group 0
        // targets the sender's own group: its number cannot have been recycled.
        private val supervisor = """
            set +m
            exec 3<&0
            ( IFS= read -r ignored; kill -KILL 0 ) <&3 >/dev/null 2>&1 &
            "${'$'}@" </dev/null 3<&- >/dev/null &
            wait "${'$'}!"
            printf '%s\n' "${'$'}?"
            kill -KILL 0
        """.trimIndent()

        private fun safeDetail(raw: String): String {
            val cleaned =
                raw.replace(urlCredentials, "$1").replace(invisible, "").trim().take(240)
            return if (cleaned.isNotEmpty() && cleaned.last().isHighSurrogate()) {
                cleaned.dropLast(1)
            } else {
                cleaned
            }
        }

        private fun bootCount(context: Context): Int = try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        } catch (_: SecurityException) {
            -1
        }

        @Synchronized
        fun discardAbandoned(context: Context, location: String) {
            try {
                val boot = bootCount(context)
                if (boot < 0) return
                val parent = File(location).toPath()
                val root = parent.resolve(STAGING_NAME)
                val observations = context.getSharedPreferences("clone-staging", Context.MODE_PRIVATE)
                if (Files.isDirectory(root, NOFOLLOW_LINKS)) {
                    Files.newDirectoryStream(root).use { entries ->
                        for (entry in entries) {
                            if (!Files.isDirectory(entry, NOFOLLOW_LINKS)) continue
                            val name = entry.fileName.toString()
                            val stampedBoot = attemptName.matchEntire(name)
                                ?.groupValues?.get(1)?.toIntOrNull()
                            if (stampedBoot == null && !legacyAttemptName.matches(name)) continue
                            val key = entry.toAbsolutePath().normalize().toString()
                            // Without a stamp, observe the directory now and wait for a reboot.
                            val ownerBoot = stampedBoot?.takeIf { it >= 0 }
                                ?: observations.getInt(key, boot).also {
                                    if (!observations.contains(key)) observations.edit().putInt(key, boot).apply()
                                }
                            if (ownerBoot < boot) {
                                discard(entry)
                                if (Files.notExists(entry, NOFOLLOW_LINKS)) observations.edit().remove(key).apply()
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                Log.w(TAG, "Could not scan abandoned clone staging")
            }
        }

        private fun discard(path: Path) {
            try {
                // A checkout can contain symlinks. Walk only the temporary tree itself.
                Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        Files.deleteIfExists(file)
                        return FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(dir: Path, error: IOException?): FileVisitResult {
                        if (error != null) throw error
                        Files.deleteIfExists(dir)
                        return FileVisitResult.CONTINUE
                    }
                })
            } catch (_: NoSuchFileException) {
                // Another cleanup already removed it.
            } catch (_: Exception) {
                Log.w(TAG, "Could not remove clone staging")
            }
        }
    }

    private val name = url.replaceFirst(credentials, "$1")
        .substringBefore('#').substringBefore('?').trimEnd('/', ':')
        .substringAfterLast('/').substringAfterLast(':').removeSuffix(".git")
    val repository = name.takeIf {
        it.isNotEmpty() && it != "." && it != ".." && !it.equals(STAGING_NAME, ignoreCase = true) &&
            '\\' !in it && '\u0000' !in it
    }?.replace(invisible, "")?.let {
        it.substring(0, it.offsetByCodePoints(0, minOf(it.codePointCount(0, it.length), 60)))
            .ifEmpty { "repository" }
    }

    var started = false // Main thread only.
    private sealed interface Decision {
        data object Running : Decision
        data class Moving(val requestedCancellation: CloneResult? = null) : Decision
        data object Finishing : Decision
        data class Cancelled(val result: CloneResult) : Decision
    }

    private val decision = AtomicReference<Decision>(Decision.Running)
    private val control = AtomicReference<OutputStream?>()
    val cancelled: Boolean get() = decision.get() is Decision.Cancelled

    fun cancel(result: CloneResult): Boolean {
        while (true) {
            val current = decision.get()
            when (current) {
                Decision.Running -> if (decision.compareAndSet(current, Decision.Cancelled(result))) {
                    closeControl()
                    return true
                }
                is Decision.Moving -> {
                    if (current.requestedCancellation != null) return false
                    // An atomic move can already have succeeded. Remember the
                    // request in case the move fails and we can still cancel.
                    if (decision.compareAndSet(current, Decision.Moving(result))) return false
                }
                else -> return false
            }
        }
    }

    private fun closeControl() {
        runCatching { control.getAndSet(null)?.close() }
    }

    @Keep
    private fun canContinuePublication(): Boolean = !cancelled

    @Keep
    private fun claimPublication(): Boolean = decision.compareAndSet(Decision.Running, Decision.Finishing)

    @Keep
    private fun logPublicationFailure(step: String, error: Int) {
        Log.w(TAG, "Compatibility publication stopped at $step (errno $error)")
    }

    fun run(context: Context, onProgress: (Double) -> Unit): CloneResult {
        var staging: Path? = null
        val result = try {
            val parent = File(location).canonicalFile.toPath()
            checkNotNull(repository)
            val target = parent.resolve(name)
            // A prior interrupted target stays blocked as long as it exists.
            CloneVisibility.forgetMissing(context)
            if (CloneVisibility.isBlocked(context, target)) {
                incompleteDestination()
            } else if (Files.exists(target, NOFOLLOW_LINKS)) {
                existing(target)
            } else if (cancelled) {
                CloneResult.Cancelled
            } else if (!Files.isWritable(parent) || !Files.isExecutable(parent)) {
                CloneResult.Failed("git clone failed: the projects folder does not allow creating a repository")
            } else {
                val stagingRoot = parent.resolve(STAGING_NAME)
                try {
                    Files.createDirectory(stagingRoot)
                } catch (_: FileAlreadyExistsException) {
                    check(Files.isDirectory(stagingRoot, NOFOLLOW_LINKS))
                }
                val suffix = UUID.randomUUID().toString().replace("-", "")
                val attempt = Files.createDirectory(stagingRoot.resolve("attempt-${bootCount(context)}-$suffix"))
                staging = attempt
                val publicationError = checkPublication(attempt, parent)
                val compatibility = incompatible(publicationError) && CloneVisibility.supportsFallback(parent)
                when {
                    publicationError != 0 && !compatibility -> publicationFailure(publicationError)
                    cancelled -> CloneResult.Cancelled
                    else -> {
                        val checkout = attempt.resolve("checkout")
                        val outcome = runGit(context.applicationInfo, parent.toFile(), checkout, onProgress)
                        val exit = outcome.exitCode
                        when {
                            exit == null -> CloneResult.Failed("git clone stopped before git reported a result")
                            exit != 0 -> {
                                val detail = outcome.detail
                                if (detail.isNullOrBlank()) {
                                    CloneResult.Failed("git clone failed with exit code $exit")
                                } else {
                                    Log.w(TAG, "git clone failed ($exit): $detail")
                                    CloneResult.Failed("git clone failed: $detail")
                                }
                            }
                            cancelled -> CloneResult.Cancelled
                            compatibility -> fill(context, checkout, target)
                            else -> publish(context, checkout, target)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // Neither git output nor exception text is safe to relay: it can contain the URL.
            Log.w("GitCloneService", "Clone failed (${e.javaClass.simpleName})")
            CloneResult.Failed("git clone failed: could not run git or prepare the destination")
        } catch (_: LinkageError) {
            CloneResult.Failed("git clone failed: atomic publication is unavailable")
        } finally {
            staging?.let(::discard)
        }
        return when (val outcome = decision.getAndSet(Decision.Finishing)) {
            is Decision.Cancelled -> outcome.result
            else -> result
        }
    }

    private fun existing(target: Path): CloneResult =
        if (Files.isDirectory(target, NOFOLLOW_LINKS)) CloneResult.Ready(target.toString(), existing = true)
        else CloneResult.Failed("git clone failed: the destination already exists")

    private fun checkPublication(attempt: Path, parent: Path): Int {
        if (Os.stat(attempt.toString()).st_dev != Os.stat(parent.toString()).st_dev) {
            return OsConstants.EXDEV
        }
        // Check no-replace support inside scratch space. The final move still
        // checks the actual destination and can fail across mounts of one device.
        val source = Files.createDirectory(attempt.resolve("probe"))
        val destination = Files.createDirectory(attempt.resolve("probe-target")).resolve("moved")
        return ClonePublication.move(source, destination)
    }

    private fun publish(context: Context, staging: Path, target: Path): CloneResult {
        if (!decision.compareAndSet(Decision.Running, Decision.Moving())) return CloneResult.Cancelled
        val error = ClonePublication.move(staging, target)
        val fallback = incompatible(error) && CloneVisibility.supportsFallback(target.parent)
        decision.updateAndGet { current ->
            if (!fallback) Decision.Finishing
            else (current as Decision.Moving).requestedCancellation?.let { Decision.Cancelled(it) } ?: Decision.Running
        }
        return when (error) {
            0 -> CloneResult.Ready(target.toString(), existing = false)
            OsConstants.EEXIST, OsConstants.ENOTEMPTY -> existing(target)
            else -> if (fallback) fill(context, staging, target) else publicationFailure(error)
        }
    }

    private fun fill(context: Context, checkout: Path, target: Path): CloneResult {
        if (cancelled) return CloneResult.Cancelled
        if (!CloneVisibility.reserve(context, target)) {
            return CloneResult.Failed("git clone failed: could not reserve the destination for publication")
        }
        try {
            val result = ClonePublication.fill(checkout, target, this)
            if (result == ClonePublication.FillResult.Retained || !CloneVisibility.releaseReservation(context, target)) {
                // Report the surviving reservation even after cancellation.
                decision.set(Decision.Finishing)
                return incompleteDestination()
            }
            return when (result) {
                ClonePublication.FillResult.Ready -> CloneResult.Ready(target.toString(), existing = false)
                ClonePublication.FillResult.Exists -> existing(target)
                else -> CloneResult.Failed("git clone failed: could not fill the destination safely")
            }
        } finally {
            CloneVisibility.finishReservation()
        }
    }

    private fun incompleteDestination() =
        CloneResult.Failed("git clone failed: an incomplete publication blocks this destination")

    private fun incompatible(error: Int): Boolean =
        error == OsConstants.EINVAL || error == OsConstants.ENOSYS ||
            error == OsConstants.EOPNOTSUPP || error == OsConstants.EXDEV

    private fun publicationFailure(error: Int): CloneResult.Failed = when (error) {
        OsConstants.EINVAL, OsConstants.ENOSYS, OsConstants.EOPNOTSUPP, OsConstants.EXDEV ->
            CloneResult.Failed("git clone failed: this storage does not support publishing without overwriting")
        else -> {
            Log.w("GitCloneService", "Atomic clone publication failed (errno $error)")
            CloneResult.Failed("git clone failed: could not publish the cloned directory safely")
        }
    }

    private data class GitRunResult(val exitCode: Int?, val detail: String?)

    private fun runGit(app: ApplicationInfo, parent: File, staging: Path, progress: (Double) -> Unit): GitRunResult {
        val base = app.dataDir
        val bin = "$base/bin"
        val shared = ToolLibraryPath.resolve(app)
        val git = ProcessBuilder(
            "/system/bin/toybox", "setsid", "/system/bin/sh", "-c", supervisor,
            "roxum-git", "$bin/git", "clone", "--progress", "--", url, staging.toString(),
        ).directory(parent).apply {
            environment().apply {
                put("PATH", "$bin:/bin:/usr/bin")
                put("HOME", "$base/Home")
                put("GIT_EXEC_PATH", "$bin/git-core")
                put("GIT_SSL_CAINFO", "$base/certs/cacert.pem")
                put(
                    "LD_LIBRARY_PATH",
                    listOf(shared, "$base/lib").filter { it.isNotEmpty() }.joinToString(":"),
                )
                put("ROXUM_SHARED_PATH", shared)
                put("GIT_TERMINAL_PROMPT", "0")
                put("LC_ALL", "C")
            }
        }.start()
        control.set(git.outputStream)
        // Cancellation can happen during start(), before there was a pipe to close.
        if (cancelled) closeControl()
        try {
            var detail: String? = null
            var remoteDetail: String? = null
            fun inspect(raw: String) {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) return
                when {
                    (trimmed.startsWith("fatal:") || trimmed.startsWith("error:")) &&
                        detail == null -> detail = safeDetail(trimmed)
                    trimmed.startsWith("remote:") && remoteDetail == null ->
                        remoteDetail = safeDetail(trimmed)
                }
            }
            git.errorStream.bufferedReader().use { reader ->
                val line = StringBuilder()
                var lastPercent = 0
                while (true) {
                    val char = reader.read()
                    if (char == -1 || char == '\r'.code || char == '\n'.code) {
                        val text = line.toString()
                        inspect(text)
                        val match = phase.find(line)
                        if (match != null) {
                            val fraction = match.groupValues[2].toInt().coerceAtMost(100) / 100.0
                            val value = when (match.groupValues[1]) {
                                "Compressing objects" -> fraction * 0.10
                                "Resolving deltas" -> 0.90 + fraction * 0.10
                                else -> 0.10 + fraction * 0.80
                            }
                            val percent = (value * 100).roundToInt().coerceAtMost(99)
                            if (percent > lastPercent) {
                                lastPercent = percent
                                progress(percent / 100.0)
                            }
                        }
                        line.setLength(0)
                        if (char == -1) break
                    } else if (line.length < 8192) {
                        line.append(char.toChar())
                    }
                }
            }
            val status = git.inputStream.bufferedReader().use { it.readLine()?.toIntOrNull() }
            return GitRunResult(
                status.takeIf { git.waitFor() == 137 }, // Supervisor's deliberate SIGKILL.
                detail ?: remoteDetail,
            )
        } finally {
            closeControl()
            git.waitFor()
            git.inputStream.close()
        }
    }
}

private object ClonePublication {
    // Ordinals match enum publication_result in clone_publication.c.
    enum class FillResult { Ready, NotCreated, Exists, Discarded, Retained }

    init {
        System.loadLibrary("roxum_clone")
    }

    private external fun renameNoReplace(source: ByteArray, destination: ByteArray): Int
    private external fun fillNoReplace(parent: ByteArray, attempt: ByteArray, name: ByteArray, clone: GitClone): Int

    private fun Path.cString(): ByteArray = toString().encodeToByteArray() + 0.toByte()

    fun move(source: Path, destination: Path): Int = renameNoReplace(
        source.cString(), destination.cString(),
    )

    fun fill(checkout: Path, target: Path, clone: GitClone): FillResult = FillResult.entries[fillNoReplace(
        target.parent.cString(), checkout.parent.fileName.cString(), target.fileName.cString(), clone,
    )]
}

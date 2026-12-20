package com.roxum

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

internal sealed interface ImportResult {
    data class Imported(val path: String) : ImportResult
    data class Failed(val message: String) : ImportResult
    data object Cancelled : ImportResult
}

/**
 * One folder import. Its state is read and changed only on the main thread,
 * except for cancellation flags and open streams, which the worker thread
 * coordinates through [state].
 */
internal class ImportRequest(
    val treeUri: Uri,
    val onProgress: (String, Long, Long) -> Unit,
    val onResult: (ImportResult) -> Unit,
) {
    private val state = Any()
    private val openStreams = mutableSetOf<Closeable>()

    /** Replaced by the worker once the provider reports the selected folder's name. */
    @Volatile
    var displayName = ""

    @Volatile
    var cancelled = false
        private set

    @Volatile
    var worker: Thread? = null

    var started = false
    var promoted = false
    var cancelling = false
    var startTimeout: Runnable? = null
    var watchdog: Runnable? = null
    var abortTimeout: Runnable? = null
    var stopService: (() -> Unit)? = null
    var reportProgress: ((Long, Long) -> Unit)? = null

    /** Marks the import cancelled and unblocks a read or write already in flight. */
    fun cancel() {
        val snapshot = synchronized(state) {
            cancelled = true
            val streams = openStreams.toList()
            openStreams.clear()
            streams
        }
        for (stream in snapshot) {
            try {
                stream.close()
            } catch (_: Exception) {
            }
        }
        worker?.interrupt()
    }

    /** Registers an open stream so cancel can close it; refuses one opened too late. */
    fun track(stream: Closeable) {
        val refused = synchronized(state) {
            if (cancelled) {
                true
            } else {
                openStreams += stream
                false
            }
        }
        if (refused) {
            try {
                stream.close()
            } catch (_: Exception) {
            }
            throw ImportCancelled()
        }
    }

    fun untrack(stream: Closeable) {
        synchronized(state) { openStreams.remove(stream) }
    }

    /** Publishes the completed import unless a cancellation won the race. */
    fun publishIfNotCancelled(action: () -> Unit) {
        synchronized(state) {
            if (cancelled) throw ImportCancelled()
            action()
        }
    }

    fun emitProgress(copied: Long, total: Long) {
        if (cancelled) return
        try {
            reportProgress?.invoke(copied, total)
        } catch (_: Throwable) {
        }
    }
}

internal class ImportCancelled : Exception()

internal object FolderImporter {
    private const val TAG = "FolderImporter"
    private const val SOURCE_METADATA = ".roxum_source.json"
    private const val BUFFER_SIZE = 256 * 1024
    private const val PROGRESS_INTERVAL_MS = 500L

    /**
     * Copies the SAF tree into a sibling staging directory and publishes it
     * with a rename only after every file and its metadata are complete. A
     * failed or cancelled import removes its staging tree instead of leaving a
     * half-copied project under Projects.
     */
    fun run(context: Context, request: ImportRequest): ImportResult {
        val resolver = context.contentResolver
        val src = DocumentFile.fromTreeUri(context, request.treeUri)
            ?: return ImportResult.Failed("Invalid SAF tree URI")
        if (!src.isDirectory) {
            return ImportResult.Failed("The selected item is not a folder")
        }
        val folderName = FolderImportNames.targetName(src.name)
            ?: return ImportResult.Failed("The selected folder has an invalid name")
        request.displayName = folderName
        val projectsRoot = File("/storage/emulated/0/Android/media/${context.packageName}/Projects")
        if (!projectsRoot.exists() && !projectsRoot.mkdirs()) {
            return ImportResult.Failed("Could not create the projects folder")
        }
        val target = File(projectsRoot, folderName)
        if (target.exists()) {
            return ImportResult.Failed("A folder named $folderName already exists")
        }
        // Hold off clone publication while this tree occupies the destination
        // name; the reverse is also true because [PathAccess.reserve]
        // refuses paths under an active lease.
        val lease = PathAccess.acquire(
            context,
            listOfNotNull(target.absolutePath, SafPaths.resolveLocalPath(request.treeUri)),
        ) ?: return ImportResult.Failed("This path is currently unavailable")
        // Surface the folder's real name and an indeterminate bar while the
        // size scan runs, before any byte-based progress exists.
        request.emitProgress(0L, 0L)

        // Imports are serialized in this process; any staging tree here was
        // left by an import whose process died mid-flight.
        cleanupStaleStaging(projectsRoot)
        val staging = File(projectsRoot, FolderImportNames.STAGING_PREFIX + UUID.randomUUID())
        return try {
            if (!staging.mkdirs()) {
                throw IOException("Could not create a temporary folder")
            }
            val totalBytes = calculateBytes(src, request)
            if (request.cancelled) throw ImportCancelled()
            val progress = ImportProgress(request, totalBytes)
            progress.begin()
            copyTree(resolver, src, staging, request, ImportCopy(progress))
            if (request.cancelled) throw ImportCancelled()
            writeSourceMetadata(
                File(staging, SOURCE_METADATA),
                request.treeUri.toString(),
                folderName,
                "directory",
                target.absolutePath,
            )
            request.publishIfNotCancelled {
                if (target.exists()) {
                    throw IOException("A folder named $folderName already exists")
                }
                if (!staging.renameTo(target)) {
                    throw IOException("Could not move the imported folder into place")
                }
            }
            progress.finish()
            ImportResult.Imported(target.absolutePath)
        } catch (_: ImportCancelled) {
            ImportResult.Cancelled
        } catch (e: Exception) {
            if (request.cancelled) ImportResult.Cancelled else ImportResult.Failed(
                e.message ?: "Could not import folder",
            )
        } finally {
            deleteTree(staging)
            PathAccess.release(lease)
        }
    }

    private fun calculateBytes(src: DocumentFile, request: ImportRequest): Long {
        if (request.cancelled) throw ImportCancelled()
        if (src.isDirectory) {
            var total = 0L
            for (child in src.listFiles()) {
                if (request.cancelled) throw ImportCancelled()
                val length = calculateBytes(child, request)
                total = if (Long.MAX_VALUE - total < length) Long.MAX_VALUE else total + length
            }
            return total
        }
        return src.length().coerceAtLeast(0L)
    }

    private fun copyTree(
        resolver: ContentResolver,
        src: DocumentFile,
        dest: File,
        request: ImportRequest,
        copied: ImportCopy,
    ) {
        if (request.cancelled) throw ImportCancelled()
        if (src.isDirectory) {
            if (!dest.exists() && !dest.mkdirs()) {
                throw IOException("Could not create folder ${dest.name}")
            }
            for (child in src.listFiles()) {
                if (request.cancelled) throw ImportCancelled()
                val name = FolderImportNames.entryName(child.name)
                    ?: throw IOException("The source folder contains an invalid file name")
                copyTree(resolver, child, File(dest, name), request, copied)
            }
            return
        }
        val parent = dest.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw IOException("Could not create folder ${parent.name}")
        }
        val input = resolver.openInputStream(src.uri)
            ?: throw IOException("Could not open ${dest.name} for reading")
        request.track(input)
        try {
            val output = FileOutputStream(dest)
            request.track(output)
            try {
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    if (request.cancelled) throw ImportCancelled()
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (request.cancelled) throw ImportCancelled()
                    output.write(buffer, 0, read)
                    copied.add(read)
                }
                if (request.cancelled) throw ImportCancelled()
                output.flush()
            } finally {
                request.untrack(output)
                try {
                    output.close()
                } catch (_: IOException) {
                }
            }
        } finally {
            request.untrack(input)
            try {
                input.close()
            } catch (_: IOException) {
            }
        }
    }

    private class ImportCopy(private val progress: ImportProgress) {
        private var bytes = 0L

        fun add(count: Int) {
            bytes += count
            progress.advance(bytes)
        }
    }

    private class ImportProgress(
        private val request: ImportRequest,
        private val totalBytes: Long,
    ) {
        private var lastPercent = -1
        private var lastAt = 0L

        fun begin() = emit(0L, force = true)

        fun advance(copied: Long) = emit(copied, force = false)

        fun finish() = emit(totalBytes, force = true)

        private fun emit(copied: Long, force: Boolean) {
            if (request.cancelled) return
            val percent = if (totalBytes > 0) {
                ((copied.coerceAtMost(totalBytes) * 100) / totalBytes).toInt()
            } else {
                -1
            }
            val now = System.nanoTime() / 1_000_000L
            if (!force && lastAt != 0L &&
                (percent == lastPercent || now - lastAt < PROGRESS_INTERVAL_MS)
            ) {
                return
            }
            lastPercent = percent
            lastAt = now
            request.emitProgress(copied, totalBytes)
        }
    }

    private fun cleanupStaleStaging(projectsRoot: File) {
        val entries = projectsRoot.listFiles() ?: return
        for (entry in entries) {
            if (entry.isDirectory && entry.name.startsWith(FolderImportNames.STAGING_PREFIX)) {
                deleteTree(entry)
            }
        }
    }

    private fun deleteTree(root: File) {
        try {
            val path = root.toPath()
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
            Files.walkFileTree(
                path,
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(
                        file: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        Files.deleteIfExists(file)
                        return FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                        if (exc != null) throw exc
                        Files.deleteIfExists(dir)
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                        try {
                            Files.deleteIfExists(file)
                        } catch (_: IOException) {
                        }
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not remove folder import staging", e)
        }
    }
}

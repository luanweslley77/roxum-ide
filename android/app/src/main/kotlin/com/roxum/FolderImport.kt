package com.roxum

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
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

internal sealed interface FolderImportResult {
    data class Imported(val path: String) : FolderImportResult
    data class Failed(val message: String) : FolderImportResult
    data object Cancelled : FolderImportResult
}

/**
 * One folder import. Its state is read and changed only on the main thread,
 * except for cancellation flags and open streams, which the worker thread
 * coordinates through [state].
 */
internal class FolderImportRequest(
    val treeUri: Uri,
    val onProgress: (String, Long, Long) -> Unit,
    val onResult: (FolderImportResult) -> Unit,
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
            throw FolderImportCancelled()
        }
    }

    fun untrack(stream: Closeable) {
        synchronized(state) { openStreams.remove(stream) }
    }

    /** Publishes the completed import unless a cancellation won the race. */
    fun publishIfNotCancelled(action: () -> Unit) {
        synchronized(state) {
            if (cancelled) throw FolderImportCancelled()
            action()
        }
    }

    fun emitProgress(copied: Long, items: Long) {
        if (cancelled) return
        try {
            reportProgress?.invoke(copied, items)
        } catch (_: Throwable) {
        }
    }
}

internal class FolderImportCancelled : Exception()

internal object FolderImporter {
    private const val TAG = "FolderImporter"
    private const val SOURCE_METADATA = ".roxum_source.json"
    private const val BUFFER_SIZE = 256 * 1024
    private const val PROGRESS_INTERVAL_MS = 500L

    private val CHILD_COLUMNS = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
    )

    private class SafEntry(
        val id: String,
        val name: String?,
        val isDirectory: Boolean,
    )

    /**
     * Copies the SAF tree into a sibling staging directory and publishes it
     * with a rename only after every file and its metadata are complete. A
     * failed or cancelled import removes its staging tree instead of leaving a
     * half-copied project under Projects.
     *
     * The copy is a single streaming pass: there is no upfront recursive size
     * scan, which can take hours on remote providers. Progress therefore
     * reports copied bytes and processed items instead of a percentage.
     */
    fun run(context: Context, request: FolderImportRequest): FolderImportResult {
        val resolver = context.contentResolver
        val projectsRoot = File("/storage/emulated/0/Android/media/${context.packageName}/Projects")
        try {
            val rootEntry = queryRootEntry(resolver, request.treeUri)
            if (!rootEntry.isDirectory) {
                return FolderImportResult.Failed("The selected item is not a folder")
            }
            val folderName = FolderImportNames.targetName(rootEntry.name)
                ?: return FolderImportResult.Failed("The selected folder has an invalid name")
            request.displayName = folderName
            if (!projectsRoot.exists() && !projectsRoot.mkdirs()) {
                return FolderImportResult.Failed("Could not create the projects folder")
            }
            val target = File(projectsRoot, folderName)
            if (target.exists()) {
                return FolderImportResult.Failed("A folder named $folderName already exists")
            }
            // Hold a path lease while this tree occupies the destination name;
            // PathAccess refuses overlapping reservations and leases.
            val lease = PathAccess.acquire(
                context,
                listOfNotNull(target.absolutePath, SafPaths.resolveLocalPath(request.treeUri)),
            ) ?: return FolderImportResult.Failed("This path is currently unavailable")

            // Imports are serialized in this process; any staging tree here was
            // left by an import whose process died mid-flight.
            cleanupStaleStaging(projectsRoot)
            val staging = File(projectsRoot, FolderImportNames.STAGING_PREFIX + UUID.randomUUID())
            return try {
                if (!staging.mkdirs()) {
                    throw IOException("Could not create a temporary folder")
                }
                val progress = ImportProgress(request)
                progress.begin()
                copyDirectory(resolver, request.treeUri, rootEntry, staging, request, progress)
                if (request.cancelled) throw FolderImportCancelled()
                progress.finish()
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
                FolderImportResult.Imported(target.absolutePath)
            } catch (_: FolderImportCancelled) {
                FolderImportResult.Cancelled
            } catch (e: Exception) {
                if (request.cancelled) FolderImportResult.Cancelled else FolderImportResult.Failed(
                    e.message ?: "Could not import folder",
                )
            } finally {
                deleteTree(staging)
                PathAccess.release(lease)
            }
        } catch (_: FolderImportCancelled) {
            return FolderImportResult.Cancelled
        } catch (e: Exception) {
            return if (request.cancelled) {
                FolderImportResult.Cancelled
            } else {
                FolderImportResult.Failed(e.message ?: "Could not import folder")
            }
        }
    }

    private fun queryRootEntry(resolver: ContentResolver, treeUri: Uri): SafEntry {
        val rootId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (_: Exception) {
            throw IOException("Invalid SAF tree URI")
        }
        val documentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId)
        val cursor = resolver.query(
            documentUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            ),
            null,
            null,
            null,
        ) ?: throw IOException("Could not read the selected folder")
        cursor.use {
            if (!it.moveToFirst()) {
                throw IOException("Could not read the selected folder")
            }
            val idIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val id = if (idIndex >= 0 && !it.isNull(idIndex)) it.getString(idIndex) ?: rootId else rootId
            val name = if (nameIndex >= 0 && !it.isNull(nameIndex)) it.getString(nameIndex) else null
            val mime = if (mimeIndex >= 0 && !it.isNull(mimeIndex)) it.getString(mimeIndex) else null
            return SafEntry(
                id = id,
                name = name,
                isDirectory = mime == DocumentsContract.Document.MIME_TYPE_DIR,
            )
        }
    }

    private fun copyDirectory(
        resolver: ContentResolver,
        treeUri: Uri,
        entry: SafEntry,
        destDir: File,
        request: FolderImportRequest,
        progress: ImportProgress,
    ) {
        if (request.cancelled) throw FolderImportCancelled()
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw IOException("Could not create folder ${destDir.name}")
        }
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, entry.id)
        val cursor = resolver.query(childrenUri, CHILD_COLUMNS, null, null, null)
            ?: throw IOException("Could not read folder ${entry.name.orEmpty()}")
        cursor.use {
            val idIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            if (idIndex < 0) {
                throw IOException("Storage provider returned no document ids")
            }
            while (it.moveToNext()) {
                if (request.cancelled) throw FolderImportCancelled()
                val rawId = if (!it.isNull(idIndex)) it.getString(idIndex) else null
                val id = rawId
                    ?: throw IOException("Storage provider returned an invalid file")
                val rawName = if (nameIndex >= 0 && !it.isNull(nameIndex)) {
                    it.getString(nameIndex)
                } else {
                    null
                }
                val name = FolderImportNames.entryName(rawName)
                    ?: throw IOException("The source folder contains an invalid file name")
                val mime = if (mimeIndex >= 0 && !it.isNull(mimeIndex)) {
                    it.getString(mimeIndex)
                } else {
                    null
                }
                val isDirectory = mime == DocumentsContract.Document.MIME_TYPE_DIR
                val childDest = File(destDir, name)
                if (isDirectory) {
                    copyDirectory(
                        resolver,
                        treeUri,
                        SafEntry(id, name, isDirectory = true),
                        childDest,
                        request,
                        progress,
                    )
                    progress.itemDone()
                } else {
                    copyFile(resolver, treeUri, id, name, childDest, request, progress)
                    progress.itemDone()
                }
            }
        }
    }

    private fun copyFile(
        resolver: ContentResolver,
        treeUri: Uri,
        id: String,
        name: String,
        dest: File,
        request: FolderImportRequest,
        progress: ImportProgress,
    ) {
        if (request.cancelled) throw FolderImportCancelled()
        dest.parentFile?.let { parent ->
            if (!parent.exists() && !parent.mkdirs()) {
                throw IOException("Could not create folder ${parent.name}")
            }
        }
        val documentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
        val input = resolver.openInputStream(documentUri)
            ?: throw IOException("Could not open $name for reading")
        request.track(input)
        try {
            val output = FileOutputStream(dest)
            request.track(output)
            try {
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    if (request.cancelled) throw FolderImportCancelled()
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (request.cancelled) throw FolderImportCancelled()
                    output.write(buffer, 0, read)
                    progress.addBytes(read)
                }
                if (request.cancelled) throw FolderImportCancelled()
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

    private class ImportProgress(private val request: FolderImportRequest) {
        private var bytes = 0L
        private var items = 0L
        private var lastAt = 0L

        fun begin() {
            lastAt = System.nanoTime() / 1_000_000L
            request.emitProgress(0L, 0L)
        }

        fun addBytes(count: Int) {
            bytes += count
            maybeEmit()
        }

        fun itemDone() {
            items += 1
            maybeEmit()
        }

        fun finish() {
            request.emitProgress(bytes, items)
        }

        private fun maybeEmit() {
            val now = System.nanoTime() / 1_000_000L
            if (now - lastAt < PROGRESS_INTERVAL_MS) return
            lastAt = now
            request.emitProgress(bytes, items)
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

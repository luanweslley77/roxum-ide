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
    val onProgress: (String, Long, Long, Long) -> Unit,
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
    var reportProgress: ((Long, Long, Long) -> Unit)? = null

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

    fun emitProgress(copied: Long, total: Long, items: Long = 0L) {
        if (cancelled) return
        try {
            reportProgress?.invoke(copied, total, items)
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
    private const val SCAN_BUDGET_MS = 5_000L

    private class ScanBudgetExceeded : Exception()

    private val CHILD_COLUMNS = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE,
    )

    private class SafEntry(
        val id: String,
        val name: String?,
        val isDirectory: Boolean,
    )

    private class SafNode(
        val id: String,
        val name: String,
        val isDirectory: Boolean,
        val children: List<SafNode> = emptyList(),
    )

    private class ScanState(private val request: ImportRequest) {
        private val deadline = System.nanoTime() + SCAN_BUDGET_MS * 1_000_000L
        var items = 0L
            private set
        var files = 0L
            private set
        var bytes = 0L
            private set
        private var lastAt = 0L

        fun checkBudget() {
            if (System.nanoTime() > deadline) throw ScanBudgetExceeded()
        }

        fun itemSeen() {
            checkBudget()
            items += 1
            val now = System.nanoTime() / 1_000_000L
            if (lastAt == 0L || now - lastAt >= PROGRESS_INTERVAL_MS) {
                lastAt = now
                emit()
            }
        }

        fun fileSeen(size: Long) {
            files += 1
            if (Long.MAX_VALUE - bytes < size) {
                bytes = Long.MAX_VALUE
            } else {
                bytes += size
            }
        }

        fun emit() {
            request.emitProgress(0L, 0L, items)
        }
    }

    /**
     * Copies the SAF tree into a sibling staging directory and publishes it
     * with a rename only after every file and its metadata are complete. A
     * failed or cancelled import removes its staging tree instead of leaving a
     * half-copied project under Projects.
     *
     * Directory listings are one provider query per directory via
     * [DocumentsContract] and carry name/type/size together. DocumentFile's
     * per-entry property queries are disastrous on remote providers.
     */
    fun run(context: Context, request: ImportRequest): ImportResult {
        val resolver = context.contentResolver
        val projectsRoot = File("/storage/emulated/0/Android/media/${context.packageName}/Projects")
        try {
            val rootEntry = queryRootEntry(resolver, request.treeUri)
            if (!rootEntry.isDirectory) {
                return ImportResult.Failed("The selected item is not a folder")
            }
            val folderName = FolderImportNames.targetName(rootEntry.name)
                ?: return ImportResult.Failed("The selected folder has an invalid name")
            request.displayName = folderName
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

            // Imports are serialized in this process; any staging tree here was
            // left by an import whose process died mid-flight.
            cleanupStaleStaging(projectsRoot)
            val staging = File(projectsRoot, FolderImportNames.STAGING_PREFIX + UUID.randomUUID())
            return try {
                if (!staging.mkdirs()) {
                    throw IOException("Could not create a temporary folder")
                }
                request.emitProgress(0L, 0L, 0L)
                val scan = ScanState(request)
                // A bounded metadata pass gives an exact percentage for local
                // providers. Remote providers (SFTP, cloud) can take far too
                // long to enumerate; fall back to copying immediately with
                // live byte/item counters instead of stalling before any copy.
                val tree = try {
                    scanDirectory(resolver, request.treeUri, rootEntry, request, scan)
                } catch (_: ScanBudgetExceeded) {
                    null
                }
                if (request.cancelled) throw ImportCancelled()
                val progress: ImportProgress?
                if (tree != null) {
                    progress = ImportProgress(request, scan.bytes, scan.files)
                    progress.begin()
                    copyTree(resolver, request.treeUri, tree, staging, request, ImportCopy(progress))
                } else {
                    progress = null
                    copyStreaming(resolver, request.treeUri, rootEntry, staging, request)
                }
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
                progress?.finish()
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
        } catch (_: ImportCancelled) {
            return ImportResult.Cancelled
        } catch (e: Exception) {
            return if (request.cancelled) {
                ImportResult.Cancelled
            } else {
                ImportResult.Failed(e.message ?: "Could not import folder")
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

    private fun scanDirectory(
        resolver: ContentResolver,
        treeUri: Uri,
        entry: SafEntry,
        request: ImportRequest,
        scan: ScanState,
    ): SafNode {
        if (request.cancelled) throw ImportCancelled()
        scan.checkBudget()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, entry.id)
        val cursor = resolver.query(childrenUri, CHILD_COLUMNS, null, null, null)
            ?: throw IOException("Could not read folder ${entry.name.orEmpty()}")
        val children = ArrayList<SafNode>()
        cursor.use {
            val idIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            if (idIndex < 0) {
                throw IOException("Storage provider returned no document ids")
            }
            while (it.moveToNext()) {
                if (request.cancelled) throw ImportCancelled()
                scan.checkBudget()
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
                scan.itemSeen()
                if (isDirectory) {
                    val child = scanDirectory(
                        resolver,
                        treeUri,
                        SafEntry(id, name, isDirectory = true),
                        request,
                        scan,
                    )
                    children += child
                } else {
                    val size = if (sizeIndex >= 0 && !it.isNull(sizeIndex)) {
                        it.getLong(sizeIndex).coerceAtLeast(0L)
                    } else {
                        0L
                    }
                    scan.fileSeen(size)
                    children += SafNode(id, name, isDirectory = false)
                }
            }
        }
        return SafNode(entry.id, entry.name.orEmpty(), isDirectory = true, children = children)
    }

    private fun copyTree(
        resolver: ContentResolver,
        treeUri: Uri,
        node: SafNode,
        dest: File,
        request: ImportRequest,
        copied: ImportCopy,
    ) {
        if (request.cancelled) throw ImportCancelled()
        if (node.isDirectory) {
            if (!dest.exists() && !dest.mkdirs()) {
                throw IOException("Could not create folder ${dest.name}")
            }
            for (child in node.children) {
                if (request.cancelled) throw ImportCancelled()
                copyTree(resolver, treeUri, child, File(dest, child.name), request, copied)
            }
            return
        }
        val parent = dest.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw IOException("Could not create folder ${parent.name}")
        }
        val documentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, node.id)
        val input = resolver.openInputStream(documentUri)
            ?: throw IOException("Could not open ${node.name} for reading")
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
        copied.fileDone()
    }

    private class StreamingProgress(private val request: ImportRequest) {
        private var bytes = 0L
        private var items = 0L
        private var lastAt = 0L

        fun begin() {
            lastAt = System.nanoTime() / 1_000_000L
            request.emitProgress(0L, UNKNOWN_TOTAL, 0L)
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
            request.emitProgress(bytes, UNKNOWN_TOTAL, items)
        }

        private fun maybeEmit() {
            val now = System.nanoTime() / 1_000_000L
            if (now - lastAt < PROGRESS_INTERVAL_MS) return
            lastAt = now
            request.emitProgress(bytes, UNKNOWN_TOTAL, items)
        }
    }

    private const val UNKNOWN_TOTAL = -1L

    /** Walks the provider and copies in one pass when a size scan is too slow. */
    private fun copyStreaming(
        resolver: ContentResolver,
        treeUri: Uri,
        root: SafEntry,
        staging: File,
        request: ImportRequest,
    ) {
        val progress = StreamingProgress(request)
        progress.begin()
        copyStreamingDirectory(resolver, treeUri, root, staging, request, progress)
        progress.finish()
    }

    private fun copyStreamingDirectory(
        resolver: ContentResolver,
        treeUri: Uri,
        entry: SafEntry,
        destDir: File,
        request: ImportRequest,
        progress: StreamingProgress,
    ) {
        if (request.cancelled) throw ImportCancelled()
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
                if (request.cancelled) throw ImportCancelled()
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
                    copyStreamingDirectory(
                        resolver,
                        treeUri,
                        SafEntry(id, name, isDirectory = true),
                        childDest,
                        request,
                        progress,
                    )
                    progress.itemDone()
                } else {
                    copyStreamingFile(resolver, treeUri, id, name, childDest, request, progress)
                    progress.itemDone()
                }
            }
        }
    }

    private fun copyStreamingFile(
        resolver: ContentResolver,
        treeUri: Uri,
        id: String,
        name: String,
        dest: File,
        request: ImportRequest,
        progress: StreamingProgress,
    ) {
        if (request.cancelled) throw ImportCancelled()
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
                    if (request.cancelled) throw ImportCancelled()
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (request.cancelled) throw ImportCancelled()
                    output.write(buffer, 0, read)
                    progress.addBytes(read)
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
        fun add(count: Int) = progress.advanceBytes(count)

        fun fileDone() = progress.completeFile()
    }

    private class ImportProgress(
        private val request: ImportRequest,
        private val totalBytes: Long,
        private val totalFiles: Long,
    ) {
        private val useBytes = totalBytes > 0L
        private val total = if (useBytes) totalBytes else totalFiles
        private var copied = 0L
        private var lastPercent = -1
        private var lastAt = 0L

        fun begin() = emit(0L, force = true)

        fun advanceBytes(count: Int) {
            if (!useBytes) return
            copied += count
            emit(copied, force = false)
        }

        fun completeFile() {
            if (useBytes || totalFiles <= 0L) return
            copied += 1
            emit(copied, force = false)
        }

        fun finish() = emit(total, force = true)

        private fun emit(value: Long, force: Boolean) {
            if (request.cancelled) return
            val percent = if (total > 0L) {
                ((value.coerceAtMost(total) * 100) / total).toInt()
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
            request.emitProgress(value, total, 0L)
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

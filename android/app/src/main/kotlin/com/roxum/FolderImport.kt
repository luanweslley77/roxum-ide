package com.roxum

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

internal sealed interface FolderImportResult {
    data class Imported(val path: String) : FolderImportResult
    data class Failed(val message: String) : FolderImportResult
    data object Cancelled : FolderImportResult
}

/**
 * Cancellation and stream-tracking state for one folder import. Service
 * lifecycle state (timers, notification, callbacks) lives in [FolderImportService].
 */
internal class FolderImportRequest(val treeUri: Uri) {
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

    /** Marks the import cancelled and unblocks a read or write already in flight. */
    fun cancel() {
        val snapshot = synchronized(state) {
            cancelled = true
            openStreams.toList().also { openStreams.clear() }
        }
        snapshot.forEach(::closeQuietly)
        worker?.interrupt()
    }

    /** Runs [block] with [stream] registered so [cancel] can close it immediately. */
    inline fun <T : Closeable, R> useTracked(stream: T, block: (T) -> R): R {
        track(stream)
        try {
            return block(stream)
        } finally {
            untrack(stream)
            closeQuietly(stream)
        }
    }

    /** Publishes the completed import unless a cancellation won the race. */
    fun publishIfNotCancelled(action: () -> Unit) {
        synchronized(state) {
            if (cancelled) throw FolderImportCancelled()
            action()
        }
    }

    private fun track(stream: Closeable) {
        val refused = synchronized(state) {
            if (cancelled) {
                true
            } else {
                openStreams += stream
                false
            }
        }
        if (refused) {
            closeQuietly(stream)
            throw FolderImportCancelled()
        }
    }

    private fun untrack(stream: Closeable) {
        synchronized(state) { openStreams.remove(stream) }
    }

    private fun closeQuietly(stream: Closeable) {
        try {
            stream.close()
        } catch (_: Exception) {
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

    private class RootEntry(
        val id: String,
        val name: String?,
        val isDirectory: Boolean,
    )

    /**
     * Copies the SAF tree into a sibling staging directory and publishes it
     * with one rename only after every file and its metadata are complete. A
     * failed or cancelled import removes its staging tree instead of leaving a
     * half-copied project under Projects.
     *
     * The copy is a single streaming pass without an upfront recursive size
     * scan (which can stall on remote providers), so progress reports copied
     * bytes and processed items instead of a percentage.
     */
    fun run(
        context: Context,
        request: FolderImportRequest,
        onProgress: (Long, Long) -> Unit,
    ): FolderImportResult {
        val resolver = context.contentResolver
        val projectsRoot = File("/storage/emulated/0/Android/media/${context.packageName}/Projects")
        var lease: Int? = null
        var staging: File? = null
        return try {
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
            if (Files.exists(target.toPath(), NOFOLLOW_LINKS)) {
                return FolderImportResult.Failed("A folder named $folderName already exists")
            }
            // Hold a path lease while this tree occupies the destination name;
            // PathAccess refuses overlapping reservations and leases.
            lease = PathAccess.acquire(
                context,
                listOfNotNull(target.absolutePath, SafPaths.resolveLocalPath(request.treeUri)),
            ) ?: return FolderImportResult.Failed("This path is currently unavailable")

            // Imports are serialized in this process; any staging tree here was
            // left by an import whose process died mid-flight.
            cleanupStaleStaging(projectsRoot)
            val tempDir = File(projectsRoot, FolderImportNames.STAGING_PREFIX + UUID.randomUUID())
            staging = tempDir
            if (!tempDir.mkdirs()) {
                throw IOException("Could not create a temporary folder")
            }
            val progress = ImportProgress(onProgress)
            progress.begin()
            copyDirectory(resolver, request.treeUri, rootEntry.id, rootEntry.name, tempDir, request, progress)
            if (request.cancelled) throw FolderImportCancelled()
            progress.finish()
            writeSourceMetadata(
                File(tempDir, SOURCE_METADATA),
                request.treeUri.toString(),
                folderName,
                "directory",
                target.absolutePath,
            )
            request.publishIfNotCancelled {
                if (Files.exists(target.toPath(), NOFOLLOW_LINKS)) {
                    throw IOException("A folder named $folderName already exists")
                }
                if (!tempDir.renameTo(target)) {
                    throw IOException("Could not move the imported folder into place")
                }
            }
            FolderImportResult.Imported(target.absolutePath)
        } catch (_: FolderImportCancelled) {
            FolderImportResult.Cancelled
        } catch (e: Exception) {
            if (request.cancelled) {
                FolderImportResult.Cancelled
            } else {
                FolderImportResult.Failed(e.message ?: "Could not import folder")
            }
        } finally {
            staging?.let { FileTreeCleaner.delete(it.toPath(), TAG) }
            lease?.let(PathAccess::release)
        }
    }

    private fun queryRootEntry(resolver: ContentResolver, treeUri: Uri): RootEntry {
        val rootId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (_: Exception) {
            throw IOException("Invalid SAF tree URI")
        }
        val documentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId)
        val cursor = resolver.query(documentUri, CHILD_COLUMNS, null, null, null)
            ?: throw IOException("Could not read the selected folder")
        cursor.use {
            if (!it.moveToFirst()) {
                throw IOException("Could not read the selected folder")
            }
            val idIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            return RootEntry(
                id = it.optionalString(idIndex) ?: rootId,
                name = it.optionalString(nameIndex),
                isDirectory = it.optionalString(mimeIndex) == DocumentsContract.Document.MIME_TYPE_DIR,
            )
        }
    }

    private fun copyDirectory(
        resolver: ContentResolver,
        treeUri: Uri,
        documentId: String,
        displayName: String?,
        destDir: File,
        request: FolderImportRequest,
        progress: ImportProgress,
    ) {
        if (request.cancelled) throw FolderImportCancelled()
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw IOException("Could not create folder ${destDir.name}")
        }
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)
        val cursor = resolver.query(childrenUri, CHILD_COLUMNS, null, null, null)
            ?: throw IOException("Could not read folder ${displayName.orEmpty()}")
        cursor.use {
            val idIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            if (idIndex < 0) {
                throw IOException("Storage provider returned no document ids")
            }
            while (it.moveToNext()) {
                if (request.cancelled) throw FolderImportCancelled()
                val id = it.optionalString(idIndex)
                    ?: throw IOException("Storage provider returned an invalid file")
                val name = FolderImportNames.entryName(it.optionalString(nameIndex))
                    ?: throw IOException("The source folder contains an invalid file name")
                val isDirectory =
                    it.optionalString(mimeIndex) == DocumentsContract.Document.MIME_TYPE_DIR
                val childDest = File(destDir, name)
                if (isDirectory) {
                    copyDirectory(resolver, treeUri, id, name, childDest, request, progress)
                } else {
                    copyFile(resolver, treeUri, id, name, childDest, request, progress)
                }
                progress.itemDone()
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
        request.useTracked(input) { src ->
            request.useTracked(FileOutputStream(dest)) { dst ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    if (request.cancelled) throw FolderImportCancelled()
                    val read = src.read(buffer)
                    if (read < 0) break
                    if (request.cancelled) throw FolderImportCancelled()
                    dst.write(buffer, 0, read)
                    progress.addBytes(read)
                }
            }
        }
    }

    private fun Cursor.optionalString(index: Int): String? =
        if (index >= 0 && !isNull(index)) getString(index) else null

    private class ImportProgress(private val onProgress: (Long, Long) -> Unit) {
        private var bytes = 0L
        private var items = 0L
        private var lastAt = 0L

        fun begin() {
            lastAt = nowMs()
            onProgress(0L, 0L)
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
            onProgress(bytes, items)
        }

        private fun maybeEmit() {
            val now = nowMs()
            if (now - lastAt < PROGRESS_INTERVAL_MS) return
            lastAt = now
            onProgress(bytes, items)
        }

        private fun nowMs(): Long = System.nanoTime() / 1_000_000L
    }

    private fun cleanupStaleStaging(projectsRoot: File) {
        val entries = projectsRoot.listFiles() ?: return
        for (entry in entries) {
            val path = entry.toPath()
            if (entry.name.startsWith(FolderImportNames.STAGING_PREFIX) &&
                Files.isDirectory(path, NOFOLLOW_LINKS)
            ) {
                FileTreeCleaner.delete(path, TAG)
            }
        }
    }
}

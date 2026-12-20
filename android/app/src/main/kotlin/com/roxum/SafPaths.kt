package com.roxum

import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import java.io.File
import java.nio.file.Path

/** Local storage and SAF URI helpers shared by workspace operations. */
internal object SafPaths {
    val sharedStorageRoot: Path by lazy {
        Environment.getExternalStorageDirectory().canonicalFile.toPath()
    }

    fun isOnSharedStorage(parent: Path): Boolean = parent.startsWith(sharedStorageRoot)

    /** Map only providers whose URI identifies a local filesystem path. */
    fun resolveLocalPath(uri: Uri): String? {
        if (uri.scheme == "file") return uri.path?.takeIf { File(it).isAbsolute }
        if (uri.scheme != "content") return null
        val authority = uri.authority?.substringAfter('@')
        if (authority != "com.android.externalstorage.documents" &&
            authority != "com.android.providers.downloads.documents"
        ) return null
        val id = when {
            "document" in uri.pathSegments -> DocumentsContract.getDocumentId(uri)
            DocumentsContract.isTreeUri(uri) -> DocumentsContract.getTreeDocumentId(uri)
            else -> return null
        }
        return when (authority) {
            "com.android.externalstorage.documents" -> id.takeIf { it.startsWith("primary:") }
                ?.substringAfter(':')?.let { File(Environment.getExternalStorageDirectory(), it).path }
            "com.android.providers.downloads.documents" -> id.takeIf { it.startsWith("raw:/") }
                ?.removePrefix("raw:")
            else -> null
        }
    }
}

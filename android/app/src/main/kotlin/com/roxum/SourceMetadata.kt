package com.roxum

import org.json.JSONObject
import java.io.File

/** Writes the reverse-sync metadata used by the file manager. */
internal fun writeSourceMetadata(
    metadataFile: File,
    sourceUri: String,
    name: String,
    type: String,
    localRootPath: String,
) {
    try {
        metadataFile.parentFile?.mkdirs()
        val payload = JSONObject()
            .put("sourceUri", sourceUri)
            .put("name", name)
            .put("type", type)
            .put("localRootPath", localRootPath)
            .put("syncedAt", System.currentTimeMillis())
        metadataFile.writeText(payload.toString())
    } catch (_: Exception) {
    }
}

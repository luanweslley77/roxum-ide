package com.roxum

/** Name rules for the folder import tree, free of Android imports for tests. */
internal object FolderImportNames {
    /** Prefix of the sibling staging directory an unfinished import writes to. */
    const val STAGING_PREFIX = ".roxum-import-tmp-"

    const val DEFAULT_TARGET = "ImportedProject"

    /**
     * Final directory name under Projects. A null result means the provider
     * supplied a name that cannot be used safely, including the staging
     * prefix, which would let one import clean another's directory.
     */
    fun targetName(displayName: String?): String? {
        if (displayName == null) return DEFAULT_TARGET
        val name = safeComponent(displayName) ?: return null
        return if (name.startsWith(STAGING_PREFIX)) null else name
    }

    /** A provider-supplied child name must remain one path component. */
    fun entryName(name: String?): String? = safeComponent(name)

    private fun safeComponent(raw: String?): String? {
        if (raw.isNullOrEmpty() || raw == "." || raw == "..") return null
        if (raw.contains('/') || raw.contains('\\') || raw.contains('\u0000')) {
            return null
        }
        return raw
    }
}

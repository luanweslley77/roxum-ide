package com.roxum

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FolderImportNamesTest {

    @Test
    fun `uses the provider name for the project folder`() {
        assertEquals("My Project", FolderImportNames.targetName("My Project"))
    }

    @Test
    fun `falls back to a default when the provider omits the name`() {
        assertEquals(FolderImportNames.DEFAULT_TARGET, FolderImportNames.targetName(null))
    }

    @Test
    fun `rejects names that would escape the projects folder`() {
        for (name in listOf("", ".", "..", "a/b", "a\\b", "a\u0000b")) {
            assertNull("expected rejection for \"$name\"", FolderImportNames.targetName(name))
        }
    }

    @Test
    fun `rejects the staging prefix as a destination`() {
        val reserved = FolderImportNames.STAGING_PREFIX + "stale"
        assertNull(FolderImportNames.targetName(reserved))
        // Inside a copied folder the same text is just a file name.
        assertEquals(reserved, FolderImportNames.entryName(reserved))
    }

    @Test
    fun `entry names keep one path component`() {
        assertEquals("src", FolderImportNames.entryName("src"))
        assertNull(FolderImportNames.entryName(null))
        assertNull(FolderImportNames.entryName(""))
        assertNull(FolderImportNames.entryName("."))
        assertNull(FolderImportNames.entryName(".."))
        assertNull(FolderImportNames.entryName("a/b"))
        assertNull(FolderImportNames.entryName("a\\b"))
        assertNull(FolderImportNames.entryName("a\u0000b"))
    }
}

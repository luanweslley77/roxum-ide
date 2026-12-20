package com.roxum

import org.junit.Assert.assertEquals
import org.junit.Test

class FolderImportProgressTest {

    @Test
    fun `keeps the megabyte digit visible at gigabyte scale`() {
        assertEquals("1.956 GB", formatProgressBytes(2_100_239_008L))
    }

    @Test
    fun `uses binary units below a gigabyte`() {
        assertEquals("0 B", formatProgressBytes(0L))
        assertEquals("512 B", formatProgressBytes(512L))
        assertEquals("1.5 KB", formatProgressBytes(1_536L))
        assertEquals("1.5 MB", formatProgressBytes(1_572_864L))
    }
}

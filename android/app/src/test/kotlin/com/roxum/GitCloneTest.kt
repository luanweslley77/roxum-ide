package com.roxum

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class GitCloneTest {
    @Test
    fun `extracts repository name from common clone urls`() {
        assertEquals("roxum-ide", GitClone.displayRepositoryName("https://github.com/heckmon/roxum-ide.git"))
        assertEquals("roxum-ide", GitClone.displayRepositoryName("https://github.com/heckmon/roxum-ide.GIT/"))
        assertEquals("roxum-ide", GitClone.displayRepositoryName("git@github.com:heckmon/roxum-ide.git"))
        assertEquals("roxum-ide", GitClone.displayRepositoryName("https://user:secret@github.com/heckmon/roxum-ide?tab=readme#top"))
    }

    @Test
    fun `rejects unsafe repository names`() {
        assertNull(GitClone.displayRepositoryName("https://github.com/heckmon/.git"))
        assertNull(GitClone.displayRepositoryName("https://github.com/heckmon/.."))
        assertNull(GitClone.displayRepositoryName("https://github.com/heckmon/.roxum-clone-tmp"))
        assertNull(GitClone.displayRepositoryName("https://github.com/heckmon/a\\b"))
    }

    @Test
    fun `sanitizes credentials and control characters from git errors`() {
        assertEquals(
            "fatal: unable to access 'https://github.com/org/repo.git/'",
            GitClone.safeDetail("  fatal: unable to access 'https://token123@github.com/org/repo.git/'\u0007  "),
        )
        val long = "x".repeat(300)
        assertEquals(240, GitClone.safeDetail(long).length)
    }

    @Test
    fun `maps git progress phases to bounded percentages`() {
        assertEquals(5, GitClone.parseProgressPercent("Compressing objects:  50% (5/10)"))
        assertEquals(50, GitClone.parseProgressPercent("Receiving objects:  50% (5/10)"))
        assertEquals(99, GitClone.parseProgressPercent("Resolving deltas: 100% (10/10)"))
        assertNull(GitClone.parseProgressPercent("Cloning into 'repo'..."))
    }

    @Test
    fun `recognizes current and legacy clone attempt directories`() {
        val hex = "0123456789abcdef0123456789abcdef"
        assertEquals(42, GitClone.parseAttemptDir("attempt-42-$hex")?.stampedBoot)
        assertNull(GitClone.parseAttemptDir("attempt--1-$hex")?.stampedBoot)
        assertNotNull(GitClone.parseAttemptDir("attempt--1-$hex"))
        assertNotNull(GitClone.parseAttemptDir("attempt-12345"))
        assertNull(GitClone.parseAttemptDir("attempt-12345")?.stampedBoot)
        assertNull(GitClone.parseAttemptDir("checkout"))
        assertNull(GitClone.parseAttemptDir("attempt-abc"))
    }
}

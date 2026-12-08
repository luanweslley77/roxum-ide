package com.roxum

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CloneTerminator without Android: /proc and signals are faked, so the
 * decisions can be asserted directly.
 */
class CloneTerminatorTest {

    private class FakeProc(
        val stats: MutableMap<Int, ProcStat>,
        var memberCount: Int,
        var isGitValue: Boolean = true,
    ) : ProcFs {
        var memberScans = 0
        override fun stat(pid: Int): ProcStat? = stats[pid]
        override fun members(pgid: Int): Int {
            memberScans += 1
            return memberCount
        }
        override fun isGit(pid: Int): Boolean = isGitValue
    }

    private class RecordingSignals : Signals {
        val sent = mutableListOf<Pair<Int, Int>>()
        val singles = mutableListOf<Pair<Int, Int>>()
        override fun group(pgid: Int, signal: Int): Boolean {
            sent += pgid to signal
            return true
        }
        override fun single(pid: Int, signal: Int): Boolean {
            singles += pid to signal
            return true
        }
    }

    private class Harness(
        handle: GitHandle = GitHandle(pid = 4000, startTime = 111L),
        memberCount: Int = 3,
        appGroup: Int? = 9000,
    ) {
        val handle = handle
        val proc = FakeProc(mutableMapOf(handle.pid to ProcStat(handle.pid, handle.pid, handle.startTime)), memberCount)
        val signals = RecordingSignals()
        val escalations = mutableListOf<Pair<GitHandle, Boolean>>()
        val terminator = CloneTerminator(proc, signals, { appGroup }) { h, leads, _ -> escalations += h to leads }
    }

    private fun verifiedSafe(result: Verified): Verified.Safe {
        assertTrue("expected Safe, got $result", result is Verified.Safe)
        return result as Verified.Safe
    }

    private fun verifiedRefusal(result: Verified): Verified.Refused {
        assertTrue("expected Refused, got $result", result is Verified.Refused)
        return result as Verified.Refused
    }

    // --- verify: the single identity rule ---------------------------------

    @Test
    fun `accepts a live git that leads its own group`() {
        val h = Harness()
        val safe = verifiedSafe(h.terminator.verify(h.handle.pid))
        assertEquals(h.handle, safe.handle)
        assertTrue(safe.leadsGroup)
    }

    @Test
    fun `refuses an unrelated process in place of git`() {
        val h = Harness()
        h.proc.isGitValue = false
        val refused = verifiedRefusal(h.terminator.verify(h.handle.pid))
        assertEquals(Refusal.NotGit, refused.refusal)
        assertEquals(h.handle.startTime, refused.startTime)
    }

    @Test
    fun `refuses the app's own process group`() {
        // A group signal would reach the app itself.
        val handle = GitHandle(pid = 4000, startTime = 111L)
        val h = Harness(handle, appGroup = handle.pid)
        assertEquals(Refusal.GroupIsApp, verifiedRefusal(h.terminator.verify(handle.pid)).refusal)
    }

    @Test
    fun `fails closed when the app group cannot be read`() {
        val h = Harness(appGroup = null)
        assertEquals(Refusal.Unverifiable, verifiedRefusal(h.terminator.verify(h.handle.pid)).refusal)
    }

    @Test
    fun `accepts a non leader and reports that only its pid is reachable`() {
        val h = Harness()
        // The wrapper failed to create the group; the pid is still a real git.
        h.proc.stats[h.handle.pid] = ProcStat(h.handle.pid, 9001, h.handle.startTime)
        val safe = verifiedSafe(h.terminator.verify(h.handle.pid))
        assertFalse(safe.leadsGroup)
    }

    @Test
    fun `refuses a pid whose start time no longer matches`() {
        val h = Harness()
        val refused = verifiedRefusal(h.terminator.verify(h.handle.pid, expectedStartTime = 999L))
        assertEquals(Refusal.InvalidPid, refused.refusal)
    }

    @Test
    fun `refuses an unreadable pid`() {
        val h = Harness()
        h.proc.stats.clear()
        assertEquals(Refusal.InvalidPid, verifiedRefusal(h.terminator.verify(h.handle.pid)).refusal)
    }

    // --- terminate / escalate ---------------------------------------------

    @Test
    fun `signals the group and schedules one escalation`() {
        val h = Harness()
        assertTrue(h.terminator.terminate(h.handle))
        assertEquals(listOf(h.handle.pid to CloneTerminator.SIGTERM), h.signals.sent)
        assertEquals(listOf(h.handle to true), h.escalations)
    }

    @Test
    fun `refuses when the group has no members`() {
        // The leader already exited and no helper inherited the group.
        val h = Harness(memberCount = 0)
        h.proc.stats.clear()
        assertEquals(false, h.terminator.terminate(h.handle))
        assertTrue(h.signals.sent.isEmpty())
        assertTrue(h.escalations.isEmpty())
    }

    @Test
    fun `does not scan the process table while the leader lives`() {
        // The leader is itself a member, so the scan would prove nothing new;
        // it is the expensive part of a teardown.
        val h = Harness()
        assertTrue(h.terminator.terminate(h.handle))
        assertEquals(0, h.proc.memberScans)
    }

    @Test
    fun `refuses a recycled leader without signalling`() {
        val h = Harness()
        // Same pid, different process: the identity read at attach no longer holds.
        h.proc.stats[h.handle.pid] = ProcStat(h.handle.pid, h.handle.pid, h.handle.startTime + 1)
        assertEquals(false, h.terminator.terminate(h.handle))
        assertTrue(h.signals.sent.isEmpty())
    }

    @Test
    fun `refuses when the leader is not its own group`() {
        val h = Harness()
        h.proc.stats[h.handle.pid] = ProcStat(h.handle.pid, 999, h.handle.startTime)
        assertEquals(false, h.terminator.terminate(h.handle))
        assertTrue(h.signals.sent.isEmpty())
    }

    @Test
    fun `refuses pid 0 and 1 even with live members`() {
        for (pid in listOf(0, 1, -5)) {
            val h = Harness(GitHandle(pid, 111L), memberCount = 5)
            assertEquals(false, h.terminator.terminate(h.handle))
            assertTrue(h.signals.sent.isEmpty())
        }
    }

    @Test
    fun `escalation survives the leader exiting`() {
        val h = Harness()
        // Leader collected by init; helpers keep the group alive.
        h.proc.stats.clear()
        assertTrue(h.terminator.escalate(h.handle))
        assertEquals(listOf(h.handle.pid to CloneTerminator.SIGKILL), h.signals.sent)
    }

    @Test
    fun `escalation is a no-op on an empty group`() {
        val h = Harness(memberCount = 0)
        h.proc.stats.clear()
        assertEquals(false, h.terminator.escalate(h.handle))
        assertTrue(h.signals.sent.isEmpty())
    }

    @Test
    fun `escalation refuses a recycled leader`() {
        val h = Harness()
        // The group emptied and the kernel reused the id within the 2 s window.
        h.proc.stats[h.handle.pid] = ProcStat(h.handle.pid, h.handle.pid, h.handle.startTime + 1)
        assertEquals(false, h.terminator.escalate(h.handle))
        assertTrue(h.signals.sent.isEmpty())
    }

    @Test
    fun `second termination does not cancel the first escalation`() {
        val h = Harness()
        assertTrue(h.terminator.terminate(h.handle))
        assertTrue(h.terminator.terminate(h.handle))
        // Both requests are queued: nothing rewrites or clears the earlier one.
        assertEquals(listOf(h.handle to true, h.handle to true), h.escalations)
    }

    @Test
    fun `terminates a single pid when the process never led a group`() {
        // Attach refused it as NotGroupLeader, so kill(-pid) would hit an
        // unrelated group; the verified pid itself must still be signalled.
        val h = Harness()
        h.proc.stats[h.handle.pid] = ProcStat(h.handle.pid, h.handle.pid + 1, h.handle.startTime)

        val signalled = h.terminator.terminate(h.handle, leadsGroup = false)

        assertTrue(signalled)
        assertEquals(listOf(h.handle.pid to CloneTerminator.SIGTERM), h.signals.singles)
        assertTrue(h.signals.sent.isEmpty())
        // A git that ignores SIGTERM must still be escalated, on its own pid.
        assertEquals(listOf(h.handle to false), h.escalations)
    }

    @Test
    fun `single pid escalation re-signals only that pid`() {
        val h = Harness()
        h.proc.stats[h.handle.pid] = ProcStat(h.handle.pid, h.handle.pid + 1, h.handle.startTime)

        assertTrue(h.terminator.escalate(h.handle, leadsGroup = false))

        assertEquals(listOf(h.handle.pid to CloneTerminator.SIGKILL), h.signals.singles)
        assertTrue(h.signals.sent.isEmpty())
    }

    @Test
    fun `single pid path refuses a recycled process`() {
        val h = Harness()
        h.proc.stats[h.handle.pid] = ProcStat(h.handle.pid, h.handle.pid + 1, startTime = 999L)

        assertFalse(h.terminator.terminate(h.handle, leadsGroup = false))
        assertTrue(h.signals.singles.isEmpty())
        assertTrue(h.escalations.isEmpty())
    }

    // --- /proc parsing -----------------------------------------------------

    @Test
    fun `parses comm containing spaces and parentheses`() {
        val line = "1234 (we ird) (name) S 1 1234 1234 0 -1 4194304 1 0 0 0 " +
            "0 0 0 0 20 0 1 0 98765 0 0"
        val stat = CloneTerminator.parseStat(line)
        assertEquals(1234, stat?.pid)
        assertEquals(1234, stat?.pgrp)
        assertEquals(98765L, stat?.startTime)
    }

    @Test
    fun `rejects a malformed stat line`() {
        assertNull(CloneTerminator.parseStat("garbage"))
        assertNull(CloneTerminator.parseStat("1 (no-close S 1 1"))
    }

    @Test
    fun `stat without a space before the paren does not throw`() {
        // A malformed /proc read must not escape terminate() and crash the app.
        val parsed = CloneTerminator.parseStat("(git)")
        assertNull(parsed)
    }
}

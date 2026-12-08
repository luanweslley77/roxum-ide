package com.roxum

/** One process as reported by /proc, with the fields the clone guard needs. */
internal data class ProcStat(val pid: Int, val pgrp: Int, val startTime: Long)

/** Reads process identity. Implemented over /proc on device, faked in tests. */
internal interface ProcFs {
    fun stat(pid: Int): ProcStat?

    /** Number of live processes whose process group is [pgid]. */
    fun members(pgid: Int): Int

    /** True when the pid still runs the git binary, guarding a recycled pid. */
    fun isGit(pid: Int): Boolean
}

/** Sends signals to a process group or to a single process. */
internal interface Signals {
    fun group(pgid: Int, signal: Int): Boolean

    /** Signals one process, used when the pid never led a group. */
    fun single(pid: Int, signal: Int): Boolean
}

/** Outcome of [CloneTerminator.verify]. */
internal sealed interface Verified {
    /** [leadsGroup] decides between a group signal and a single-pid signal. */
    data class Safe(val handle: GitHandle, val leadsGroup: Boolean) : Verified

    /** [startTime] is echoed so a caller can retry the check after a refusal. */
    data class Refused(val refusal: Refusal, val startTime: Long) : Verified
}

/**
 * Decides whether a pid may be adopted or signalled. Deliberately free of
 * Android imports so the decisions can run in a plain JVM test.
 *
 * [verify] is the only identity rule: adopting a pid and ending one both go
 * through it, so a refusal can never become a signal through a weaker second
 * check.
 *
 * Kernel semantics this relies on (measured on device): a process group id
 * stays allocated while any member lives, so a member count proves "this group
 * is still the clone's group" even after the leader exits. An id with no
 * members is never signalled, because the kernel may have reused it.
 */
internal class CloneTerminator(
    private val proc: ProcFs,
    private val signals: Signals,
    private val appGroup: () -> Int?,
    private val scheduleKill: (GitHandle, Boolean, Long) -> Unit,
) {

    /**
     * Reads the pid and proves it is still git, and that signalling its group
     * cannot reach the app. [expectedStartTime] pins the process to the one
     * seen earlier; null accepts a fresh read.
     */
    fun verify(pid: Int, expectedStartTime: Long? = null): Verified {
        if (pid <= 1) return Verified.Refused(Refusal.InvalidPid, -1L)
        val stat = proc.stat(pid) ?: return Verified.Refused(Refusal.InvalidPid, -1L)
        if (expectedStartTime != null && stat.startTime != expectedStartTime) {
            return Verified.Refused(Refusal.InvalidPid, stat.startTime)
        }
        // A recycled pid would otherwise hand over an unrelated process.
        if (!proc.isGit(pid)) return Verified.Refused(Refusal.NotGit, stat.startTime)
        val leadsGroup = stat.pgrp == pid
        if (leadsGroup) {
            // kill(-pid) on the app's own group would kill the app. An
            // unreadable own group fails closed for the same reason.
            val app = appGroup() ?: return Verified.Refused(Refusal.Unverifiable, stat.startTime)
            if (pid == app) return Verified.Refused(Refusal.GroupIsApp, stat.startTime)
        }
        return Verified.Safe(GitHandle(pid, stat.startTime), leadsGroup)
    }

    /**
     * SIGTERM, then one identity-checked SIGKILL after [SIGKILL_DELAY_MS].
     * Returns false, without signalling, when the target is no longer provably
     * the same process.
     */
    fun terminate(handle: GitHandle, leadsGroup: Boolean = true): Boolean {
        if (!signal(handle, leadsGroup, SIGTERM)) return false
        scheduleKill(handle, leadsGroup, SIGKILL_DELAY_MS)
        return true
    }

    /** Repeats the signal with SIGKILL, under the same identity rules. */
    fun escalate(handle: GitHandle, leadsGroup: Boolean = true): Boolean =
        signal(handle, leadsGroup, SIGKILL)

    /**
     * A group is addressed by its id, so it stays reachable while any member
     * lives, even after the leader exits. A pid that never led a group is
     * signalled alone: kill(-pid) would hit an unrelated group.
     */
    private fun signal(handle: GitHandle, leadsGroup: Boolean, signal: Int): Boolean {
        if (handle.pid <= 1) return false
        if (!leadsGroup) {
            val stat = proc.stat(handle.pid) ?: return false
            if (stat.startTime != handle.startTime) return false
            return signals.single(handle.pid, signal)
        }
        val stat = proc.stat(handle.pid)
        if (stat != null) {
            // A live leader proves the group id is still in use, so the member
            // scan below would only re-derive what the leader already says.
            if (stat.pgrp != handle.pid || stat.startTime != handle.startTime) return false
            return signals.group(handle.pid, signal)
        }
        // The leader is gone: the group lives only while a member remains, and
        // an id with no members may have been reused by the kernel.
        if (proc.members(handle.pid) == 0) return false
        return signals.group(handle.pid, signal)
    }

    companion object {
        /**
         * Linux signal numbers. Spelled out so this file needs no android
         * import; they are part of the kernel ABI, not of the framework.
         */
        const val SIGTERM = 15
        const val SIGKILL = 9
        const val SIGKILL_DELAY_MS = 2_000L

        /**
         * Parses one /proc/<pid>/stat line. The command name is parenthesised
         * and may itself contain spaces and parentheses, so fields are counted
         * from the last ')'. After it: state ppid pgrp session ... starttime.
         */
        fun parseStat(line: String): ProcStat? {
            val close = line.lastIndexOf(')')
            if (close <= 0) return null
            // The pid precedes " (comm)", so require a space before it.
            val space = line.indexOf(' ')
            if (space <= 0 || space > close) return null
            val pid = line.substring(0, space).toIntOrNull() ?: return null
            val fields = line.substring(close + 1).trim().split(' ')
            // fields[0]=state, [1]=ppid, [2]=pgrp, [19]=starttime
            val pgrp = fields.getOrNull(2)?.toIntOrNull() ?: return null
            val startTime = fields.getOrNull(19)?.toLongOrNull() ?: return null
            return ProcStat(pid, pgrp, startTime)
        }
    }
}

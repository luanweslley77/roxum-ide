package com.roxum

import android.system.ErrnoException
import android.system.Os
import android.util.Log
import java.io.File
import java.io.IOException

/** [ProcFs] backed by /proc. */
internal object AndroidProcFs : ProcFs {

    /** Total reads of cmdline when checking for the fork/exec window. */
    private const val IS_GIT_ATTEMPTS = 4
    private const val IS_GIT_RETRY_MS = 15L

    override fun stat(pid: Int): ProcStat? {
        val line = try {
            File("/proc/$pid/stat").readText()
        } catch (e: IOException) {
            // Expected for a process that just exited; not worth a log line.
            return null
        }
        return CloneTerminator.parseStat(line)
    }

    /**
     * True when argv[0] is the git binary. The pid is adopted once, at attach,
     * and a recycled pid could otherwise hand the service an unrelated group.
     *
     * The job-control wrapper prints the pid right after `fork`, before the
     * child reaches `exec`, so a single read can legitimately still see the
     * shell. Retrying briefly distinguishes that window from a real mismatch
     * without ever accepting a process that never becomes git.
     */
    override fun isGit(pid: Int): Boolean {
        repeat(IS_GIT_ATTEMPTS) { attempt ->
            val cmdline = try {
                File("/proc/$pid/cmdline").readBytes().toString(Charsets.UTF_8)
            } catch (e: IOException) {
                return false
            }
            if (cmdline.substringBefore('\u0000').substringAfterLast('/') == "git") return true
            if (attempt < IS_GIT_ATTEMPTS - 1) Thread.sleep(IS_GIT_RETRY_MS)
        }
        return false
    }

    /**
     * Counts members with a flat scan: one stat read per process, no recursion
     * and no parent links. /proc/<pid>/task/<tid>/children does not exist on
     * modern Android kernels, so a tree walk is not an option here.
     */
    override fun members(pgid: Int): Int {
        val entries = File("/proc").list() ?: return 0
        var count = 0
        for (entry in entries) {
            val pid = entry.toIntOrNull() ?: continue
            val stat = stat(pid) ?: continue
            if (stat.pgrp == pgid) count += 1
        }
        return count
    }
}

/** [Signals] backed by kill(2): a negative pid targets a group. */
internal object AndroidSignals : Signals {
    private const val TAG = "AndroidSignals"

    override fun group(pgid: Int, signal: Int): Boolean {
        // kill(-1) and kill(0) reach the calling app's own group.
        if (pgid <= 1) return false
        return try {
            Os.kill(-pgid, signal)
            true
        } catch (e: ErrnoException) {
            Log.w(TAG, "Could not signal process group $pgid", e)
            false
        }
    }

    override fun single(pid: Int, signal: Int): Boolean {
        if (pid <= 1) return false
        return try {
            Os.kill(pid, signal)
            true
        } catch (e: ErrnoException) {
            Log.w(TAG, "Could not signal process $pid", e)
            false
        }
    }
}

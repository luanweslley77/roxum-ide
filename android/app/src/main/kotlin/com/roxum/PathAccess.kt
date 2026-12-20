package com.roxum

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Locale

/**
 * Coordinates path reservations, leases and visibility for background file
 * operations in Roxum. Feature-specific staging names are registered by the
 * app entry point instead of being hard-coded here.
 */
internal object PathAccess {
    private const val JOURNAL_PREFS = "path-access"
    private const val LEGACY_JOURNAL_PREFS = "clone-publication"

    private val main = Handler(Looper.getMainLooper())
    private val leases = mutableMapOf<Int, List<String>>()
    private val hiddenSegments = mutableSetOf<String>()
    private val hiddenPrefixes = mutableSetOf<String>()
    private var nextLease = 0
    private var pending: Set<String>? = null
    private var liveReservation: String? = null
    var onChanged: ((List<String>) -> Unit)? = null // Main thread only.

    @Synchronized
    fun registerHiddenSegment(segment: String) {
        hiddenSegments += segment.lowercase(Locale.ROOT)
    }

    @Synchronized
    fun registerHiddenPrefix(prefix: String) {
        hiddenPrefixes += prefix.lowercase(Locale.ROOT)
    }

    private fun journal(context: Context) =
        context.getSharedPreferences(JOURNAL_PREFS, Context.MODE_PRIVATE)

    private fun entries(context: Context): Set<String> {
        pending?.let { return it }
        val prefs = journal(context)
        var keys = prefs.all.keys.toSet()
        if (keys.isEmpty()) {
            // Carry forward reservations written under the old journal name.
            val legacy = context.getSharedPreferences(LEGACY_JOURNAL_PREFS, Context.MODE_PRIVATE)
            val legacyKeys = legacy.all.keys.toSet()
            if (legacyKeys.isNotEmpty()) {
                val editor = prefs.edit().clear()
                legacyKeys.forEach { editor.putBoolean(it, true) }
                if (editor.commit()) {
                    legacy.edit().clear().apply()
                    keys = legacyKeys
                }
            }
        }
        pending = keys
        return keys
    }

    private fun save(context: Context, target: String, blocked: Boolean): Boolean {
        val old = entries(context)
        val updated = if (blocked) old + target else old - target
        val editor = journal(context).edit().clear()
        updated.forEach { editor.putBoolean(it, true) }
        if (!editor.commit()) return false
        pending = updated
        main.post { onChanged?.invoke(snapshot(context)) }
        return true
    }

    private fun key(path: String): String {
        val normalized = path.trimEnd('/')
        // Treat case aliases conservatively on Android's emulated storage,
        // including the interval before mkdir makes its final casing observable.
        return if (contains(SafPaths.sharedStorageRoot.toString(), normalized)) {
            normalized.lowercase(Locale.ROOT)
        } else {
            normalized
        }
    }

    private fun contains(parent: String, child: String): Boolean =
        child == parent || child.startsWith("$parent/")

    private fun aliases(path: String): List<String> {
        val file = File(path).absoluteFile
        return listOf(file.toPath().normalize().toString(), file.canonicalPath).map(::key)
    }

    private fun isHiddenPath(path: String): Boolean =
        path.split('/').any { part ->
            val lower = part.lowercase(Locale.ROOT)
            lower in hiddenSegments || hiddenPrefixes.any { lower.startsWith(it) }
        }

    @Synchronized
    fun snapshot(context: Context): List<String> = entries(context).toList()

    @Synchronized
    fun isBlocked(context: Context, target: Path): Boolean {
        val name = key(target.toString())
        return entries(context).any { contains(key(it), name) }
    }

    @Synchronized
    fun visible(context: Context, paths: List<String>): List<String> {
        val blocked = entries(context).map(::key)
        return paths.filter { path ->
            val names = if (blocked.isEmpty()) listOf(key(path)) else aliases(path)
            names.none { isHiddenPath(it) || blocked.any { blockedPath -> contains(blockedPath, it) } }
        }
    }

    @Synchronized
    fun acquire(context: Context, paths: List<String>): Int? {
        val requested = paths.flatMap(::aliases)
        if (requested.any(::isHiddenPath)) return null
        if (conflicts(context, requested)) {
            forgetMissing(context)
            if (conflicts(context, requested)) return null
        }
        return (++nextLease).also { leases[it] = requested }
    }

    private fun conflicts(context: Context, requested: List<String>): Boolean =
        entries(context).map(::key).any { target ->
            requested.any { contains(it, target) || contains(target, it) }
        }

    @Synchronized
    fun release(lease: Int) {
        leases.remove(lease)
    }

    @Synchronized
    fun reserve(context: Context, target: Path): Boolean {
        val path = target.toString()
        val name = key(path)
        if (isBlocked(context, target) || leases.values.flatten().any {
                contains(it, name) || contains(name, it)
            }
        ) return false
        if (!save(context, path, blocked = true)) return false
        liveReservation = path
        return true
    }

    @Synchronized
    fun releaseReservation(context: Context, target: Path): Boolean =
        save(context, target.toString(), blocked = false)

    @Synchronized
    fun finishReservation() {
        liveReservation = null
    }

    @Synchronized
    fun forgetMissing(context: Context) {
        // A surviving tree may have been replaced; never traverse it.
        for (target in entries(context)) {
            if (target != liveReservation && Files.notExists(File(target).toPath(), NOFOLLOW_LINKS)) {
                save(context, target, blocked = false)
            }
        }
    }
}

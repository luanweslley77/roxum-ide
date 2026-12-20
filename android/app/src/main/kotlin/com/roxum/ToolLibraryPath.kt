package com.roxum

import android.content.pm.ApplicationInfo
import android.os.Build
import java.io.File

/**
 * Directory holding the bundled tool libraries (`libloader.so`, `libgit.so`, ...).
 *
 * Normally that is the primary ABI's native library directory. When it has no
 * `libloader.so` - an x86_64 build carrying the ARM64 tools, extracted by
 * legacy packaging next to the x86_64 libs - fall back to the sibling
 * directory of a supported ABI that does contain it. Executing those tools
 * then relies on the platform's native-bridge translation (present on the
 * x86_64 emulator); without a bridge the exec fails exactly as it would
 * with the files simply missing, so this never makes a device worse.
 */
internal object ToolLibraryPath {
    fun resolve(app: ApplicationInfo): String {
        val nativeDir = app.nativeLibraryDir ?: return ""
        if (File(nativeDir, "libloader.so").exists()) return nativeDir
        val parent = File(nativeDir).parent ?: return nativeDir
        return Build.SUPPORTED_ABIS.firstOrNull { abi ->
            File(parent, "$abi/libloader.so").exists()
        }?.let { File(parent, it).path } ?: nativeDir
    }
}

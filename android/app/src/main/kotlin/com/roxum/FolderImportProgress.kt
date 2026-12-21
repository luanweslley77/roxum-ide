package com.roxum

import java.util.Locale

internal fun formatProgressBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1024.0 && unit < units.lastIndex) {
        value /= 1024.0
        unit++
    }
    if (unit == 0) return "$bytes B"
    // Keep the megabyte digit visible at GB/TB scale (e.g. 1.956 GB).
    val decimals = if (unit >= 3) 3 else 1
    return String.format(Locale.US, "%.${decimals}f %s", value, units[unit])
}

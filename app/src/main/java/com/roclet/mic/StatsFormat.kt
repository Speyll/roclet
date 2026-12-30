package com.roclet.mic

import java.util.Locale

/** Formats lightweight session statistics for the activity's stats panel. */
internal object StatsFormat {

    /** Formats elapsed milliseconds as MM:SS, or H:MM:SS once at least an hour has elapsed. */
    fun formatDuration(elapsedMs: Long): String {
        val totalSeconds = elapsedMs.coerceAtLeast(0L) / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    /** Formats a byte count using binary units, e.g. "1.5 MiB". */
    fun formatBytes(bytes: Long): String {
        val safeBytes = bytes.coerceAtLeast(0L)
        if (safeBytes < 1024L) return "$safeBytes B"

        val units = arrayOf("KiB", "MiB", "GiB", "TiB")
        var value = safeBytes.toDouble() / 1024.0
        var unitIndex = 0
        while (value >= 1024.0 && unitIndex < units.lastIndex) {
            value /= 1024.0
            unitIndex++
        }
        return String.format(Locale.US, "%.1f %s", value, units[unitIndex])
    }
}

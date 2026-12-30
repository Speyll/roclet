package com.roclet.mic

import org.junit.Assert.assertEquals
import org.junit.Test

class StatsFormatTest {

    @Test
    fun durationFormatsMinutesAndSeconds() {
        assertEquals("00:00", StatsFormat.formatDuration(0))
        assertEquals("00:59", StatsFormat.formatDuration(59_999))
        assertEquals("01:00", StatsFormat.formatDuration(60_000))
        assertEquals("59:59", StatsFormat.formatDuration(3_599_000))
        assertEquals("00:00", StatsFormat.formatDuration(-1))
    }

    @Test
    fun durationAddsHoursAfterOneHour() {
        assertEquals("1:00:00", StatsFormat.formatDuration(3_600_000))
        assertEquals("1:01:01", StatsFormat.formatDuration(3_661_000))
        assertEquals("25:00:00", StatsFormat.formatDuration(90_000_000))
    }

    @Test
    fun bytesUseBinaryUnits() {
        assertEquals("0 B", StatsFormat.formatBytes(0))
        assertEquals("1023 B", StatsFormat.formatBytes(1023))
        assertEquals("1.0 KiB", StatsFormat.formatBytes(1024))
        assertEquals("1.5 KiB", StatsFormat.formatBytes(1536))
        assertEquals("1.0 MiB", StatsFormat.formatBytes(1_048_576))
        assertEquals("1.5 GiB", StatsFormat.formatBytes(1_610_612_736))
        assertEquals("0 B", StatsFormat.formatBytes(-5))
    }
}

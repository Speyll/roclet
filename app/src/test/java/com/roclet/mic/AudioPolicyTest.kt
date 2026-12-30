package com.roclet.mic

import org.junit.Assert.assertEquals
import org.junit.Test

class AudioPolicyTest {

    @Test
    fun wifiLockModeUsesHighPerformanceBeforeAndroid14() {
        // WifiManager.WIFI_MODE_FULL_HIGH_PERF
        assertEquals(3, AudioStreamLocks.wifiLockModeForSdk(29))
        assertEquals(3, AudioStreamLocks.wifiLockModeForSdk(33))
    }

    @Test
    fun wifiLockModeUsesLowLatencyFromAndroid14() {
        // WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        assertEquals(4, AudioStreamLocks.wifiLockModeForSdk(34))
        assertEquals(4, AudioStreamLocks.wifiLockModeForSdk(36))
    }

    @Test
    fun pcm16ConvertsToInterleavedStereoFloat() {
        val source = shortArrayOf(0, 32767, -32768, 16384)
        val destination = FloatArray(source.size * 2)

        pcm16ToStereoFloat(source, destination)

        assertEquals(0f, destination[0], 0f)
        assertEquals(0f, destination[1], 0f)
        assertEquals(32767f / 32768f, destination[2], 1e-6f)
        assertEquals(32767f / 32768f, destination[3], 1e-6f)
        assertEquals(-1f, destination[4], 0f)
        assertEquals(-1f, destination[5], 0f)
        assertEquals(0.5f, destination[6], 0f)
        assertEquals(0.5f, destination[7], 0f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun pcm16RejectsUndersizedDestination() {
        pcm16ToStereoFloat(shortArrayOf(1, 2), FloatArray(3))
    }
}

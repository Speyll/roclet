package com.roclet.mic

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log

/**
 * Holds the CPU and Wi-Fi locks for one active streaming session.
 *
 * The partial wake lock is acquired with a bounded timeout and renewed while the
 * session is active. This keeps the CPU running for long screen-off sessions while
 * still guaranteeing that a missed cleanup path cannot keep the device awake
 * forever. [release] cancels renewal and releases both locks and is safe to call
 * repeatedly.
 *
 * Lock acquisition is best-effort: if a platform policy refuses one of the locks,
 * streaming still proceeds and the failure is logged.
 */
class AudioStreamLocks(
    context: Context,
    private val wakeLockTag: String,
    private val wifiLockTag: String
) {
    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var active = false

    private val renewWakeLock = object : Runnable {
        override fun run() {
            if (!active) return
            val lock = wakeLock
            if (lock != null) {
                try {
                    lock.acquire(WAKE_LOCK_TIMEOUT_MS)
                } catch (t: Throwable) {
                    Log.w(TAG, "Unable to renew wake lock", t)
                }
            }
            if (active) {
                handler.postDelayed(this, WAKE_LOCK_RENEW_INTERVAL_MS)
            }
        }
    }

    fun acquire() {
        if (active) return
        active = true

        try {
            val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (powerManager != null) {
                val lock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    wakeLockTag
                )
                lock.setReferenceCounted(false)
                lock.acquire(WAKE_LOCK_TIMEOUT_MS)
                wakeLock = lock
                handler.postDelayed(renewWakeLock, WAKE_LOCK_RENEW_INTERVAL_MS)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to acquire wake lock", t)
        }

        try {
            val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wifiManager != null) {
                val lock = wifiManager.createWifiLock(wifiLockModeForSdk(Build.VERSION.SDK_INT), wifiLockTag)
                lock.setReferenceCounted(false)
                lock.acquire()
                wifiLock = lock
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to acquire Wi-Fi lock", t)
        }
    }

    fun release() {
        active = false
        handler.removeCallbacks(renewWakeLock)

        val wake = wakeLock
        wakeLock = null
        if (wake != null) {
            try {
                if (wake.isHeld) wake.release()
            } catch (_: Throwable) {
            }
        }

        val wifi = wifiLock
        wifiLock = null
        if (wifi != null) {
            try {
                if (wifi.isHeld) wifi.release()
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        private const val TAG = "AudioStreamLocks"
        private const val WAKE_LOCK_TIMEOUT_MS = 10 * 60 * 1000L
        private const val WAKE_LOCK_RENEW_INTERVAL_MS = 5 * 60 * 1000L

        /**
         * Android 10-13 keep Wi-Fi out of power save with the high-performance lock
         * while the screen is off, which is when a continuous stream needs it most.
         * Android 14 deprecated that lock and maps it to the low-latency lock, which
         * is only active while the app is in the foreground with the screen on and
         * has less impact on power use. Select the platform's intended mode directly.
         */
        @Suppress("DEPRECATION")
        fun wifiLockModeForSdk(sdkInt: Int): Int {
            return if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
        }
    }
}

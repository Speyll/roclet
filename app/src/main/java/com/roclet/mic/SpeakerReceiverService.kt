package com.roclet.mic

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioTrack
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class SpeakerReceiverService : Service() {

    /** Lifecycle state of the receiving service, published to bound UI listeners. */
    enum class State { STOPPED, STARTING, LISTENING, PAUSED, SUSPENDED, STOPPING, ERROR }

    /** Callback delivered on the main thread with the current state and last error. */
    fun interface StateListener {
        fun onStateChanged(state: State, error: String?)
    }

    private val binder = LocalBinder()

    @Volatile
    private var activeRun: PlaybackRun? = null

    @Volatile
    private var state: State = State.STOPPED

    @Volatile
    private var lastError: String? = null

    @Volatile
    private var sessionStartElapsedMs = 0L

    @Volatile
    private var bytesTransferred = 0L

    private val stateListeners = CopyOnWriteArrayList<StateListener>()

    private var locks: AudioStreamLocks? = null

    private lateinit var audioManager: AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private var focusGrantPending = false

    private var sourcePort = RocAudioReceiver.DEFAULT_SOURCE_PORT
    private var repairPort = RocAudioReceiver.DEFAULT_REPAIR_PORT

    /** True when a prolonged transient-focus pause released the receiver and locks. */
    private var suspendedPaused = false
    /** True when focus was regained while a suspension was already in flight. */
    private var pendingResume = false
    /** True after permanent focus loss; waits for other apps' playback to stop. */
    private var waitingForFocusRegain = false
    private var resumeInProgress = false
    private var playbackCallbackRegistered = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val suspendPausedRunnable = Runnable { suspendPausedPlayback() }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        mainExecutor.execute { handleAudioFocusChange(change) }
    }

    /**
     * Watches other apps' playback while suspended after a permanent focus loss.
     * This is only consulted after Roclet's own AudioTrack has been released, so
     * any active playback reported here belongs to another app. Roclet never
     * re-registers it while its own track is alive, avoiding self-triggered resumes.
     */
    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            if (!waitingForFocusRegain || state != State.SUSPENDED || activeRun != null) return
            if (configs != null && configs.isEmpty()) {
                tryResumeAfterFocusLoss()
            }
        }
    }

    inner class LocalBinder : Binder() {
        val isRunning: Boolean
            get() = activeRun != null

        val state: State
            get() = this@SpeakerReceiverService.state

        val lastError: String?
            get() = this@SpeakerReceiverService.lastError

        val sessionStartElapsedMs: Long
            get() = this@SpeakerReceiverService.sessionStartElapsedMs

        val bytesTransferred: Long
            get() = this@SpeakerReceiverService.bytesTransferred

        fun addStateListener(listener: StateListener) {
            if (!stateListeners.contains(listener)) {
                stateListeners.add(listener)
            }
            listener.onStateChanged(this@SpeakerReceiverService.state, this@SpeakerReceiverService.lastError)
        }

        fun removeStateListener(listener: StateListener) {
            stateListeners.remove(listener)
        }
    }

    private fun setState(newState: State, error: String? = null) {
        state = newState
        lastError = error
        for (listener in stateListeners) {
            try {
                listener.onStateChanged(newState, error)
            } catch (t: Throwable) {
                Log.e(TAG, "State listener failed", t)
            }
        }
    }

    /**
     * Owns the resources of a single receiving run. The audio worker is the only
     * component allowed to release the track or close the ROC receiver, and it does
     * so in its own `finally` path after the playback loop has exited.
     */
    private class PlaybackRun(
        val receiver: RocAudioReceiver,
        val track: AudioTrack,
        val buffer: FloatArray,
        val pauseBuffer: FloatArray
    ) {
        @Volatile
        var cancelled = false
            private set

        /** When set, received audio is drained and discarded and the track is paused. */
        @Volatile
        var paused = false

        /** Set when a long pause should tear down the receiver and track to save power. */
        @Volatile
        var suspendRequested = false

        /** Human-readable reason set by the worker when playback fails; null on a normal stop. */
        @Volatile
        var failureMessage: String? = null

        var thread: Thread? = null

        private val released = AtomicBoolean(false)

        /** Signals this run to stop and unblocks a blocking [AudioTrack.write]. */
        fun requestStop() {
            cancelled = true
            try {
                track.stop()
            } catch (_: Throwable) {
            }
        }

        /** Stops audible output immediately and tears down the run without ending the session. */
        fun requestSuspend() {
            suspendRequested = true
            try {
                track.pause()
            } catch (_: Throwable) {
            }
            try {
                track.flush()
            } catch (_: Throwable) {
            }
            try {
                track.stop()
            } catch (_: Throwable) {
            }
        }

        /** Releases native resources. Safe to call more than once; only the first call acts. */
        fun releaseResources() {
            if (!released.compareAndSet(false, true)) return
            try {
                track.stop()
            } catch (_: Throwable) {
            }
            try {
                track.release()
            } catch (_: Throwable) {
            }
            try {
                receiver.close()
            } catch (_: Throwable) {
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.getStringExtra(EXTRA_ACTION)
        val sourcePort = intent?.getIntExtra(
            EXTRA_SOURCE_PORT,
            RocAudioReceiver.DEFAULT_SOURCE_PORT
        ) ?: RocAudioReceiver.DEFAULT_SOURCE_PORT
        val repairPort = intent?.getIntExtra(
            EXTRA_REPAIR_PORT,
            RocAudioReceiver.DEFAULT_REPAIR_PORT
        ) ?: RocAudioReceiver.DEFAULT_REPAIR_PORT

        when (action) {
            ACTION_START -> {
                if (activeRun == null && state != State.STARTING) {
                    startReceiving(sourcePort, repairPort)
                }
            }
            ACTION_STOP -> {
                stopReceiving()
            }
        }
        return START_NOT_STICKY
    }

    private fun startReceiving(sourcePort: Int, repairPort: Int) {
        if (activeRun != null || state == State.STARTING || state == State.PAUSED || state == State.SUSPENDED) return

        this.sourcePort = sourcePort
        this.repairPort = repairPort
        clearPauseState()
        clearFocusWaitState()
        sessionStartElapsedMs = SystemClock.elapsedRealtime()
        bytesTransferred = 0L
        setState(State.STARTING)

        var run: PlaybackRun? = null
        var startError: String? = null
        try {
            createNotificationChannel()
            val notification = buildNotification()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }

            acquireLocks()

            if (requestAudioFocus() != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                startError = getString(R.string.error_audio_focus)
                throw IllegalStateException("audio focus unavailable")
            }

            val createdRun = createPlaybackRun(paused = false)
            run = createdRun
            activeRun = createdRun
            createdRun.thread?.start()
            setState(State.LISTENING)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start receiving", t)
            val partiallyStartedRun = run
            if (partiallyStartedRun != null) {
                activeRun = null
                partiallyStartedRun.releaseResources()
            }
            releaseLocks()
            abandonAudioFocus()
            clearPauseState()
            clearFocusWaitState()
            resetSessionStats()
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Throwable) {
            }
            setState(
                State.ERROR,
                startError ?: getString(R.string.error_receive_start_failed)
            )
            stopSelf()
        }
    }

    /** Creates the ROC receiver and AudioTrack pair; partial resources are cleaned up on failure. */
    private fun createPlaybackRun(paused: Boolean): PlaybackRun {
        var receiver: RocAudioReceiver? = null
        var track: AudioTrack? = null
        try {
            val createdReceiver = RocAudioReceiver(
                sourcePort = sourcePort,
                repairPort = repairPort
            )
            receiver = createdReceiver
            createdReceiver.start()

            val createdTrack = createAudioTrack()
            track = createdTrack
            createdTrack.play()

            val run = PlaybackRun(
                createdReceiver,
                createdTrack,
                FloatArray(RocAudioReceiver.FRAME_FLOATS),
                FloatArray(RocAudioReceiver.FRAME_FLOATS * PAUSE_DRAIN_FRAMES)
            ).apply {
                this.paused = paused
            }
            run.thread = Thread { runWorker(run) }.apply {
                name = "SpeakerReceiverAudioThread"
            }
            receiver = null
            track = null
            return run
        } catch (t: Throwable) {
            try {
                track?.stop()
            } catch (_: Throwable) {
            }
            try {
                track?.release()
            } catch (_: Throwable) {
            }
            try {
                receiver?.close()
            } catch (_: Throwable) {
            }
            throw t
        }
    }

    private fun createAudioTrack(): AudioTrack {
        val minBufferSize = AudioTrack.getMinBufferSize(
            RocAudioReceiver.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_FLOAT
        )
        if (minBufferSize <= 0) {
            throw IllegalStateException("invalid AudioTrack buffer size: $minBufferSize")
        }

        val frameBytes = RocAudioReceiver.FRAME_FLOATS * Float.SIZE_BYTES
        val targetBytes = maxOf(minBufferSize, frameBytes * 2)
        val bufferBytes = ((targetBytes + frameBytes - 1) / frameBytes) * frameBytes

        // Use the default AudioTrack performance mode: ROC's 120 ms target latency,
        // not the output buffer, absorbs network jitter. Low-latency mode selects the
        // fast mixer path, which adds power and device-specific constraints without a
        // useful latency benefit for this stream.
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(RocAudioReceiver.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(bufferBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    private fun runWorker(run: PlaybackRun) {
        val samples = run.buffer
        try {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            } catch (t: Throwable) {
                Log.w(TAG, "Unable to set audio thread priority", t)
            }
            var outputPaused = false
            var pauseDeadlineNanos = 0L
            while (!run.cancelled && !run.suspendRequested) {
                val wantPaused = run.paused
                if (wantPaused != outputPaused) {
                    if (wantPaused) {
                        try {
                            run.track.pause()
                        } catch (_: Throwable) {
                        }
                        try {
                            run.track.flush()
                        } catch (_: Throwable) {
                        }
                        pauseDeadlineNanos = System.nanoTime()
                    } else {
                        try {
                            run.track.flush()
                        } catch (_: Throwable) {
                        }
                        try {
                            run.track.play()
                        } catch (_: Throwable) {
                        }
                    }
                    outputPaused = wantPaused
                }

                if (outputPaused) {
                    // Keep draining ROC at real-time pace so its queues stay fresh,
                    // but discard audio and keep the output path paused. Larger,
                    // deadline-paced drains reduce wakeups during an interruption
                    // without letting the receiver queue drift.
                    run.receiver.readFloats(run.pauseBuffer)
                    bytesTransferred += run.pauseBuffer.size.toLong() * Float.SIZE_BYTES
                    if (run.cancelled || run.suspendRequested) break
                    if (run.paused) {
                        pauseDeadlineNanos += PAUSE_DRAIN_INTERVAL_NANOS
                        val remainingNanos = pauseDeadlineNanos - System.nanoTime()
                        if (remainingNanos > 0) {
                            try {
                                Thread.sleep(
                                    remainingNanos / 1_000_000L,
                                    (remainingNanos % 1_000_000L).toInt()
                                )
                            } catch (e: InterruptedException) {
                                Thread.currentThread().interrupt()
                                break
                            }
                        } else if (remainingNanos < -PAUSE_DRAIN_INTERVAL_NANOS) {
                            pauseDeadlineNanos = System.nanoTime()
                        }
                    }
                    continue
                }

                run.receiver.readFloats(samples)
                bytesTransferred += samples.size.toLong() * Float.SIZE_BYTES
                if (run.cancelled || run.suspendRequested) break
                if (run.paused) continue

                var offset = 0
                while (offset < samples.size && !run.cancelled) {
                    val written = run.track.write(
                        samples,
                        offset,
                        samples.size - offset,
                        AudioTrack.WRITE_BLOCKING
                    )
                    if (written < 0) {
                        if (!run.cancelled && !run.suspendRequested) {
                            Log.e(TAG, "AudioTrack.write() failed with error $written")
                            run.failureMessage = getString(R.string.error_playback_failed)
                        }
                        return
                    }
                    if (written == 0) {
                        Thread.yield()
                    } else {
                        offset += written
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Playback worker failed", t)
            if (!run.cancelled && !run.suspendRequested) {
                run.failureMessage = getString(R.string.error_receive_failed)
            }
        } finally {
            val suspended = run.suspendRequested && !run.cancelled && run.failureMessage == null
            run.releaseResources()
            mainExecutor.execute { finishRun(run, suspended) }
        }
    }

    private fun finishRun(run: PlaybackRun, suspended: Boolean) {
        if (activeRun !== run) return
        activeRun = null
        val failure = run.failureMessage

        if (waitingForFocusRegain && run.suspendRequested && failure == null) {
            // Permanent focus loss: the pipeline is gone and locks are released.
            // Keep the foreground service and wait for other playback to finish.
            releaseLocks()
            beginWaitingForFocusRegain()
            return
        }

        if (suspended && state == State.PAUSED && failure == null) {
            // Long transient pause: the receiver and track are gone and locks are
            // released, but keep the foreground service and audio-focus request so
            // playback can resume as soon as focus returns.
            suspendedPaused = true
            releaseLocks()
            setState(State.SUSPENDED)
            if (pendingResume) {
                pendingResume = false
                resumePlaybackAfterSuspension()
            }
            return
        }

        clearPauseState()
        clearFocusWaitState()
        resetSessionStats()
        releaseLocks()
        abandonAudioFocus()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        if (failure != null) {
            setState(State.ERROR, failure)
        } else {
            setState(State.STOPPED)
        }
        stopSelf()
    }

    private fun stopReceiving() {
        clearPauseState()
        clearFocusWaitState()
        val run = activeRun
        if (run != null) {
            setState(State.STOPPING)
            run.requestStop()
        } else {
            resetSessionStats()
            releaseLocks()
            abandonAudioFocus()
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Throwable) {
            }
            setState(State.STOPPED)
            stopSelf()
        }
    }

    private fun clearPauseState() {
        mainHandler.removeCallbacks(suspendPausedRunnable)
        suspendedPaused = false
        pendingResume = false
    }

    private fun clearFocusWaitState() {
        waitingForFocusRegain = false
        focusGrantPending = false
        unregisterPlaybackCallback()
    }

    private fun resetSessionStats() {
        sessionStartElapsedMs = 0L
        bytesTransferred = 0L
    }

    private fun schedulePauseSuspension() {
        mainHandler.removeCallbacks(suspendPausedRunnable)
        mainHandler.postDelayed(suspendPausedRunnable, PAUSE_SUSPEND_DELAY_MS)
    }

    private fun suspendPausedPlayback() {
        if (state != State.PAUSED || suspendedPaused) return
        val run = activeRun ?: return
        run.suspendRequested = true
    }

    private fun beginWaitingForFocusRegain() {
        if (!waitingForFocusRegain || state != State.SUSPENDED || activeRun != null) return
        releaseLocks()
        if (!playbackCallbackRegistered) {
            // Mark registered before the call so an immediately delivered
            // callback can safely unregister through the normal path.
            playbackCallbackRegistered = true
            try {
                audioManager.registerAudioPlaybackCallback(playbackCallback, mainHandler)
            } catch (t: Throwable) {
                playbackCallbackRegistered = false
                Log.w(TAG, "Unable to observe audio playback", t)
            }
        }
        // Query once after Roclet's own AudioTrack has been released, in case the
        // competing playback ended while the pipeline was tearing down.
        val configs = try {
            audioManager.getActivePlaybackConfigurations()
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to query active audio playback", t)
            return
        }
        if (configs.isEmpty()) {
            tryResumeAfterFocusLoss()
        }
    }

    private fun unregisterPlaybackCallback() {
        if (!playbackCallbackRegistered) return
        try {
            audioManager.unregisterAudioPlaybackCallback(playbackCallback)
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to unregister audio playback callback", t)
        } finally {
            playbackCallbackRegistered = false
        }
    }

    private fun tryResumeAfterFocusLoss() {
        if (!waitingForFocusRegain || state != State.SUSPENDED || activeRun != null) return
        if (resumeInProgress || focusGrantPending) return

        val result = try {
            requestAudioFocus(acceptDelayedGain = true)
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to request audio focus", t)
            return
        }

        if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            waitingForFocusRegain = false
            unregisterPlaybackCallback()
            resumePlaybackAfterSuspension()
        }
        // DELAYED waits for the focus listener's AUDIOFOCUS_GAIN callback.
        // Any other result leaves the playback callback registered for a later change.
    }

    private fun resumePlaybackAfterSuspension() {
        if (resumeInProgress) return
        resumeInProgress = true
        mainHandler.removeCallbacks(suspendPausedRunnable)
        suspendedPaused = false
        pendingResume = false
        waitingForFocusRegain = false
        focusGrantPending = false
        unregisterPlaybackCallback()
        var run: PlaybackRun? = null
        try {
            acquireLocks()
            val createdRun = createPlaybackRun(paused = false)
            run = createdRun
            activeRun = createdRun
            createdRun.thread?.start()
            setState(State.LISTENING)
            updatePausedNotification(false)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to resume receiving", t)
            val partiallyStartedRun = run
            if (partiallyStartedRun != null) {
                activeRun = null
                partiallyStartedRun.releaseResources()
            }
            clearPauseState()
            clearFocusWaitState()
            resetSessionStats()
            releaseLocks()
            abandonAudioFocus()
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Throwable) {
            }
            setState(State.ERROR, getString(R.string.error_receive_failed))
            stopSelf()
        } finally {
            resumeInProgress = false
        }
    }

    private fun requestAudioFocus(acceptDelayedGain: Boolean = false): Int {
        abandonAudioFocus()
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        val builder = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attributes)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener(focusListener, Handler(Looper.getMainLooper()))
        if (acceptDelayedGain) {
            builder.setAcceptsDelayedFocusGain(true)
        }
        val request = builder.build()

        audioFocusRequest = request
        val result = audioManager.requestAudioFocus(request)
        hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        focusGrantPending = result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED
        return result
    }

    private fun abandonAudioFocus() {
        val request = audioFocusRequest
        audioFocusRequest = null
        if (request != null) {
            try {
                audioManager.abandonAudioFocusRequest(request)
            } catch (_: Throwable) {
            }
        }
        hasAudioFocus = false
        focusGrantPending = false
    }

    private fun handlePermanentFocusLoss() {
        if (state == State.STOPPED || state == State.STARTING ||
            state == State.STOPPING || state == State.ERROR
        ) {
            return
        }
        if (waitingForFocusRegain) return
        if (state == State.SUSPENDED && !suspendedPaused) return

        clearPauseState()
        abandonAudioFocus()
        waitingForFocusRegain = true
        setState(State.SUSPENDED)
        updatePausedNotification(true)

        val run = activeRun
        if (run != null) {
            run.requestSuspend()
        } else {
            releaseLocks()
            beginWaitingForFocusRegain()
        }
    }

    private fun handleAudioFocusChange(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                setTrackVolume(1f)
                if (waitingForFocusRegain) {
                    if (focusGrantPending) {
                        hasAudioFocus = true
                        focusGrantPending = false
                        resumePlaybackAfterSuspension()
                    }
                    return
                }
                mainHandler.removeCallbacks(suspendPausedRunnable)
                if (suspendedPaused) {
                    resumePlaybackAfterSuspension()
                    return
                }
                val run = activeRun
                if (run != null && state == State.PAUSED) {
                    if (run.suspendRequested) {
                        // The worker is already tearing down for a long pause;
                        // resume as soon as its cleanup finishes.
                        pendingResume = true
                    } else {
                        run.paused = false
                        setState(State.LISTENING)
                        updatePausedNotification(false)
                    }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                handlePermanentFocusLoss()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                val run = activeRun
                if (run != null && state == State.LISTENING) {
                    run.paused = true
                    setState(State.PAUSED)
                    updatePausedNotification(true)
                    schedulePauseSuspension()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                setTrackVolume(DUCK_VOLUME)
            }
        }
    }

    private fun setTrackVolume(volume: Float) {
        try {
            activeRun?.track?.setVolume(volume)
        } catch (_: Throwable) {
        }
    }

    private fun acquireLocks() {
        val activeLocks = locks ?: AudioStreamLocks(
            applicationContext,
            "RocletSpeaker::WakeLock",
            "RocletSpeaker::WifiLock"
        ).also { locks = it }
        activeLocks.acquire()
    }

    private fun releaseLocks() {
        locks?.release()
        locks = null
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_speaker_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_speaker_text)
            enableLights(false)
            enableVibration(false)
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(paused: Boolean = false): Notification {
        val stopIntent = Intent(this, SpeakerReceiverService::class.java).apply {
            putExtra(EXTRA_ACTION, ACTION_STOP)
        }
        val stopPending = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openPending = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(
                getString(
                    if (paused) R.string.notification_speaker_paused
                    else R.string.notification_speaker_text
                )
            )
            .setContentIntent(openPending)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.stop),
                stopPending
            )
            .build()
    }

    private fun updatePausedNotification(paused: Boolean) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification(paused))
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        stopReceiving()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_ACTION = "EXTRA_ACTION"
        const val EXTRA_SOURCE_PORT = "EXTRA_SOURCE_PORT"
        const val EXTRA_REPAIR_PORT = "EXTRA_REPAIR_PORT"
        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        private const val NOTIFICATION_ID = 102
        private const val CHANNEL_ID = "roc_speaker_channel"
        private const val TAG = "SpeakerReceiverService"
        private const val DUCK_VOLUME = 0.2f
        /** Pause time before releasing the receiver and locks during a long interruption. */
        private const val PAUSE_SUSPEND_DELAY_MS = 30_000L
        /** Size of the drain buffer used while paused, in 10 ms frames. */
        private const val PAUSE_DRAIN_FRAMES = 4
        private const val PAUSE_DRAIN_INTERVAL_NANOS = PAUSE_DRAIN_FRAMES * 10_000_000L
    }
}

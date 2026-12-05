package xyz.exoticnodes.earpiece

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.util.Log

class AudioRouteService : Service() {
    private lateinit var audio: AudioManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var pausedForRecording = false
    private var originalMode = AudioManager.MODE_NORMAL
    private var originalSpeakerphone = false
    private var capturedOriginalRoute = false
    private var routeActive = false
    private var applyingRoute = false
    private var deviceCallbackRegistered = false
    private var suspendedForExternalAudio = false
    private var keepAliveTrack: AudioTrack? = null
    private var keepAliveThread: Thread? = null

    private val handler = Handler(Looper.getMainLooper())
    private val repairRoute = Runnable {
        if (routeActive && !pausedForRecording) applyRoute()
    }
    // AudioTrack can remain in PLAYSTATE_PLAYING after its writer thread dies.
    // In that state Android may drain the silent buffer and the communication
    // requester can become inactive even though a superficial state check passes.
    private val keepAliveWatchdog = object : Runnable {
        override fun run() {
            if (!routeActive || pausedForRecording || hasExternalAudioOutput()) return
            val trackPlaying = keepAliveTrack?.playState == AudioTrack.PLAYSTATE_PLAYING
            val writerAlive = keepAliveThread?.isAlive == true
            if (!trackPlaying || !writerAlive) {
                Log.w(TAG, "Keepalive unhealthy: trackPlaying=$trackPlaying writerAlive=$writerAlive; restarting")
                DiagnosticLog.add("KEEPALIVE_UNHEALTHY trackPlaying=" + trackPlaying + " writerAlive=" + writerAlive)
                startCommunicationKeepAlive()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                audio.mode == AudioManager.MODE_IN_COMMUNICATION &&
                audio.communicationDevice?.type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            ) {
                scheduleRouteRepair("watchdog detected lost communication route")
            }
            logAudioState("periodic watchdog")
            handler.postDelayed(this, KEEPALIVE_WATCHDOG_MS)
        }
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
            DiagnosticLog.add("DEVICE_ADDED " + addedDevices.joinToString { describeDevice(it) })
            if (routeActive && !pausedForRecording && hasExternalAudioOutput()) suspendForExternalAudio()
            else if (routeActive && !pausedForRecording) scheduleRouteRepair("outputs added")
        }
        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) {
            DiagnosticLog.add("DEVICE_REMOVED " + removedDevices.joinToString { describeDevice(it) })
            handler.postDelayed({
                if (routeActive && !pausedForRecording && !hasExternalAudioOutput()) {
                    suspendedForExternalAudio = false
                    DiagnosticLog.add("EXTERNAL_AUDIO_DISCONNECTED_RESTORING_EARPIECE")
                    applyRoute()
                }
            }, DEVICE_SETTLE_DELAY_MS)
        }
    }

    private val modeListener = AudioManager.OnModeChangedListener { mode ->
        Log.i(TAG, "Audio mode changed: $mode")
        DiagnosticLog.add("MODE_CHANGED mode=" + mode)
        scheduleVerification("mode changed")
        // Another app or the system took audio-mode ownership. Repair only
        // when the mode falls back to NORMAL; never steal an active phone or
        // VoIP call from its owning application.
        if (routeActive && !pausedForRecording && !hasExternalAudioOutput() && mode == AudioManager.MODE_NORMAL) {
            handler.removeCallbacks(repairRoute)
            handler.postDelayed(repairRoute, ROUTE_REPAIR_DELAY_MS)
        }
    }

    private val communicationDeviceListener =
        AudioManager.OnCommunicationDeviceChangedListener { device ->
            Log.i(TAG, "Communication device changed: ${device?.type ?: "none"}")
            DiagnosticLog.add("COMMUNICATION_DEVICE_CHANGED " + (device?.let { describeDevice(it) } ?: "none"))
            scheduleVerification("communication device changed")
            if (routeActive && !pausedForRecording && !hasExternalAudioOutput() &&
                audio.mode == AudioManager.MODE_IN_COMMUNICATION &&
                device?.type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            ) {
                scheduleRouteRepair("communication output changed")
            }
        }

    override fun onCreate() {
        super.onCreate()
        audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Earpiece routing", NotificationManager.IMPORTANCE_LOW)
        )
        startForeground(NOTIFICATION_ID, buildNotification())
        audio.registerAudioDeviceCallback(audioDeviceCallback, handler)
        deviceCallbackRegistered = true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audio.addOnModeChangedListener(mainExecutor, modeListener)
            audio.addOnCommunicationDeviceChangedListener(mainExecutor, communicationDeviceListener)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                prefs().edit().putBoolean(KEY_ROUTE_ACTIVE, false).putBoolean(KEY_WAKE_LOCK_ENABLED, false).apply()
                releaseRoute()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RECORDING -> pauseForVoiceRecording()
            ACTION_RESUME -> resumeRoute()
            ACTION_WAKE_ON -> {
                prefs().edit()
                    .putBoolean(KEY_ROUTE_ACTIVE, true)
                    .putBoolean(KEY_WAKE_LOCK_ENABLED, true)
                    .apply()
                routeActive = true
                acquireWakeLock()
                applyRoute()
            }
            ACTION_WAKE_OFF -> {
                prefs().edit().putBoolean(KEY_WAKE_LOCK_ENABLED, false).apply()
                releaseWakeLock()
            }
            null -> {
                // START_STICKY restarts the service with a null Intent after process death.
                routeActive = prefs().getBoolean(KEY_ROUTE_ACTIVE, false)
                if (routeActive) {
                    if (prefs().getBoolean(KEY_WAKE_LOCK_ENABLED, false)) acquireWakeLock()
                    applyRoute()
                } else {
                    stopSelf(startId)
                }
            }
            else -> {
                prefs().edit().putBoolean(KEY_ROUTE_ACTIVE, true).apply()
                routeActive = true
                if (prefs().getBoolean(KEY_WAKE_LOCK_ENABLED, false)) acquireWakeLock()
                applyRoute()
            }
        }
        return START_STICKY
    }

    @Suppress("DEPRECATION")
    private fun applyRoute() {
        if (!routeActive || pausedForRecording || applyingRoute) return
        if (hasExternalAudioOutput()) {
            suspendForExternalAudio()
            return
        }
        suspendedForExternalAudio = false
        applyingRoute = true
        try {
            if (!capturedOriginalRoute) {
                originalMode = audio.mode
                originalSpeakerphone = audio.isSpeakerphoneOn
                capturedOriginalRoute = true
            }

            if (audio.mode != AudioManager.MODE_IN_COMMUNICATION) {
                audio.mode = AudioManager.MODE_IN_COMMUNICATION
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val earpiece = audio.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                }
                if (earpiece == null) {
                    Log.e(TAG, "Built-in earpiece is not listed as a communication output")
                    logAudioState("earpiece unavailable")
                    return
                }
                val current = audio.communicationDevice
                if (current?.id != earpiece.id) {
                    val accepted = audio.setCommunicationDevice(earpiece)
                    Log.i(TAG, "Earpiece route request accepted=$accepted id=${earpiece.id}")
                    DiagnosticLog.add("SET_COMMUNICATION_DEVICE accepted=" + accepted + " target=" + describeDevice(earpiece))
                    if (!accepted) Log.e(TAG, "Android rejected earpiece route request")
                }
            } else if (audio.isSpeakerphoneOn) {
                audio.isSpeakerphoneOn = false
            }
            startCommunicationKeepAlive()
            handler.removeCallbacks(keepAliveWatchdog)
            handler.postDelayed(keepAliveWatchdog, KEEPALIVE_WATCHDOG_MS)
            scheduleVerification("route applied")
        } catch (error: Exception) {
            Log.e(TAG, "Failed to apply earpiece route", error)
        } finally {
            applyingRoute = false
        }
    }

    @Suppress("DEPRECATION")
    private fun pauseForVoiceRecording() {
        if (!routeActive || pausedForRecording) return
        pausedForRecording = true
        DiagnosticLog.add("PAUSE_FOR_RECORDING")
        handler.removeCallbacks(repairRoute)
        handler.removeCallbacks(keepAliveWatchdog)
        stopCommunicationKeepAlive()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audio.clearCommunicationDevice()
        }
        audio.isSpeakerphoneOn = true
        audio.mode = AudioManager.MODE_NORMAL
    }

    private fun resumeRoute() {
        // Accessibility can restart independently of this service. Restore the
        // persisted routing request even when this process never saw RECORDING.
        if (!prefs().getBoolean(KEY_ROUTE_ACTIVE, false)) return
        pausedForRecording = false
        routeActive = true
        DiagnosticLog.add("RESUME_ROUTE")
        applyRoute()
    }

    @Suppress("DEPRECATION")
    private fun releaseRoute() {
        routeActive = false
        handler.removeCallbacksAndMessages(null)
        stopCommunicationKeepAlive()
        if (capturedOriginalRoute) {
            // Clear only this app's communication-device request. Restore the
            // global mode only if it is still the mode this service requested.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audio.clearCommunicationDevice()
            }
            if (audio.mode == AudioManager.MODE_IN_COMMUNICATION) {
                audio.isSpeakerphoneOn = originalSpeakerphone
                audio.mode = originalMode
            }
            capturedOriginalRoute = false
        }
        pausedForRecording = false
        releaseWakeLock()
    }

    private fun scheduleRouteRepair(reason: String) {
        if (!routeActive || pausedForRecording) return
        handler.removeCallbacks(repairRoute)
        handler.postDelayed(repairRoute, ROUTE_REPAIR_DELAY_MS)
        Log.d(TAG, "Route repair queued: " + reason)
    }

    private fun scheduleVerification(reason: String) {
        handler.removeCallbacks(verifyRoute)
        handler.postDelayed(verifyRoute, VERIFY_DELAY_MS)
        Log.d(TAG, "Route verification queued: " + reason)
    }

    private val verifyRoute = Runnable {
        if (routeActive && !pausedForRecording && !hasExternalAudioOutput()) {
            logAudioState("delayed verification")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val selected = audio.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                if (!selected) scheduleRouteRepair("verification found non-earpiece communication route")
            }
        }
    }

    /**
     * Never claim the communication route while a physical/Bluetooth output is
     * connected. This check is made both on device callbacks and immediately
     * before every route application to close callback timing races.
     */
    private fun hasExternalAudioOutput(): Boolean {
        val externalTypes = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_BLE_BROADCAST
        )
        return audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in externalTypes }
    }

    @Suppress("DEPRECATION")
    private fun suspendForExternalAudio() {
        if (!routeActive || suspendedForExternalAudio) return
        suspendedForExternalAudio = true
        DiagnosticLog.add("ROUTING_SUSPENDED_EXTERNAL_AUDIO")
        handler.removeCallbacks(repairRoute)
        handler.removeCallbacks(keepAliveWatchdog)
        stopCommunicationKeepAlive()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audio.clearCommunicationDevice()
        }
        // Restore only the mode this service requested; don't overwrite a call
        // or another app's mode ownership.
        if (capturedOriginalRoute && audio.mode == AudioManager.MODE_IN_COMMUNICATION) {
            audio.isSpeakerphoneOn = originalSpeakerphone
            audio.mode = originalMode
        }
        capturedOriginalRoute = false
        logAudioState("suspended for external audio")
    }

    private fun describeDevice(device: AudioDeviceInfo): String =
        "type=" + device.type + ",id=" + device.id + ",name=" + device.productName

    @Suppress("NewApi")
    private fun logAudioState(reason: String) {
        val communication = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            audio.communicationDevice?.let { describeDevice(it) } ?: "none"
        else "legacy speakerphoneOn=" + audio.isSpeakerphoneOn
        val mediaTargets = if (Build.VERSION.SDK_INT >= 33) {
            try {
                audio.getAudioDevicesForAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
                ).joinToString { describeDevice(it) }.ifEmpty { "none" }
            } catch (e: Exception) {
                "query failed: " + e.javaClass.simpleName + ": " + e.message
            }
        } else "API 33+ media route query unavailable"
        val availableCommunication = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audio.availableCommunicationDevices.joinToString { describeDevice(it) }.ifEmpty { "none" }
        } else "API 31+ unavailable"
        val connectedOutputs = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .joinToString { describeDevice(it) }.ifEmpty { "none" }
        @Suppress("DEPRECATION")
        fun streamState(stream: Int): String = try {
            "volume=" + audio.getStreamVolume(stream) + "/" + audio.getStreamMaxVolume(stream) +
                ",muted=" + audio.isStreamMute(stream)
        } catch (e: Exception) {
            "queryFailed=" + e.javaClass.simpleName
        }
        val track = keepAliveTrack
        val underruns = if (Build.VERSION.SDK_INT >= 24) {
            try { track?.underrunCount ?: -1 } catch (_: Exception) { -1 }
        } else -1
        val keepAlive = "trackState=" + (track?.state ?: -1) +
            ",playState=" + (track?.playState ?: -1) +
            ",underruns=" + underruns +
            ",writerAlive=" + (keepAliveThread?.isAlive == true)
        val diagnostic = "ROUTE_DIAG reason=" + reason +
            " active=" + routeActive + " pausedForRecording=" + pausedForRecording +
            " applyingRoute=" + applyingRoute + " mode=" + audio.mode +
            " communication=[" + communication + "] availableCommunication=[" +
            availableCommunication + "] mediaTargets=[" + mediaTargets +
            "] connectedOutputs=[" + connectedOutputs + "] music=[" +
            streamState(AudioManager.STREAM_MUSIC) + "] voiceCall=[" +
            streamState(AudioManager.STREAM_VOICE_CALL) + "] keepAlive=[" + keepAlive + "]"
        Log.i(TAG, diagnostic)
        DiagnosticLog.add(diagnostic)
    }

    /**
     * Android 15 only keeps an ordinary MODE_IN_COMMUNICATION requester active
     * while that UID has VOICE_COMMUNICATION playback or recording. Keep a
     * zero-sample AudioTrack alive (no microphone, no audible signal) so the
     * communication route does not immediately lose mode ownership.
     */
    private fun startCommunicationKeepAlive() {
        if (keepAliveTrack?.state == AudioTrack.STATE_INITIALIZED &&
            keepAliveTrack?.playState == AudioTrack.PLAYSTATE_PLAYING &&
            keepAliveThread?.isAlive == true
        ) return

        stopCommunicationKeepAlive()
        val sampleRate = 8000
        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            Log.e(TAG, "Cannot create communication keepalive: min buffer=$minBuffer")
            return
        }

        try {
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val format = AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build()
            val track = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuffer, 640))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            if (track.state != AudioTrack.STATE_INITIALIZED) {
                Log.e(TAG, "Communication keepalive AudioTrack failed to initialize")
                track.release()
                return
            }

            // Keep client volume non-zero so Android 15 counts this VOICE_COMMUNICATION
            // player as active. AudioPlaybackConfiguration excludes players muted by
            // client volume from communication-mode activity checks. The PCM buffer
            // written below contains only zero samples, so playback remains silent.
            track.setVolume(1f)
            track.play()
            keepAliveTrack = track
            val worker = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                val silence = ByteArray(320)
                while (!Thread.currentThread().isInterrupted &&
                    keepAliveTrack === track &&
                    track.playState == AudioTrack.PLAYSTATE_PLAYING
                ) {
                    val written = track.write(silence, 0, silence.size, AudioTrack.WRITE_BLOCKING)
                    if (written < 0) {
                        Log.e(TAG, "Communication keepalive write failed: $written")
                        DiagnosticLog.add("KEEPALIVE_WRITE_FAILED result=" + written)
                        break
                    }
                }
            }, "Earpiece-Comm-Keepalive")
            keepAliveThread = worker
            worker.start()
            Log.i(TAG, "Silent VOICE_COMMUNICATION playback keepalive started")
            DiagnosticLog.add("KEEPALIVE_STARTED trackState=" + track.state + " playState=" + track.playState)
        } catch (error: Exception) {
            Log.e(TAG, "Could not start communication keepalive", error)
            stopCommunicationKeepAlive()
        }
    }

    private fun stopCommunicationKeepAlive() {
        val worker = keepAliveThread
        keepAliveThread = null
        worker?.interrupt()
        val track = keepAliveTrack
        keepAliveTrack = null
        if (track != null) {
            try {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.stop()
            } catch (error: Exception) {
                Log.w(TAG, "Keepalive stop failed", error)
            }
            track.release()
        }
    }

    private fun prefs() = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) {
            updateNotification()
            return
        }
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "xyz.exoticnodes.earpiece::AudioRoute"
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
            Log.i(TAG, "PARTIAL_WAKE_LOCK acquired; held=${wakeLock?.isHeld}")
        } catch (error: Exception) {
            wakeLock = null
            Log.e(TAG, "Could not acquire PARTIAL_WAKE_LOCK", error)
        }
        updateNotification()
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        Log.i(TAG, "PARTIAL_WAKE_LOCK released")
        updateNotification()
    }

    private fun buildNotification(): Notification {
        val wakeHeld = wakeLock?.isHeld == true
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(if (wakeHeld) "Earpiece is active • Wake lock held" else "Earpiece is active")
            .setContentText(if (wakeHeld) "Partial wake lock is keeping the CPU awake" else "Wake lock is off")
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
    }

    override fun onDestroy() {
        releaseRoute()
        if (deviceCallbackRegistered) {
            audio.unregisterAudioDeviceCallback(audioDeviceCallback)
            deviceCallbackRegistered = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audio.removeOnModeChangedListener(modeListener)
            audio.removeOnCommunicationDeviceChangedListener(communicationDeviceListener)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "EarpieceRoute"
        private const val PREFS_NAME = "earpiece"
        private const val KEY_ROUTE_ACTIVE = "route_active"
        private const val KEY_WAKE_LOCK_ENABLED = "wake_lock_enabled"
        private const val ROUTE_REPAIR_DELAY_MS = 350L
        private const val VERIFY_DELAY_MS = 700L
        private const val KEEPALIVE_WATCHDOG_MS = 1500L
        private const val DEVICE_SETTLE_DELAY_MS = 500L
        private const val NOTIFICATION_ID = 1
        const val CHANNEL = "earpiece_route"
        const val ACTION_STOP = "xyz.exoticnodes.earpiece.STOP"
        const val ACTION_RECORDING = "xyz.exoticnodes.earpiece.RECORDING"
        const val ACTION_RESUME = "xyz.exoticnodes.earpiece.RESUME"
        const val ACTION_WAKE_ON = "xyz.exoticnodes.earpiece.WAKE_ON"
        const val ACTION_WAKE_OFF = "xyz.exoticnodes.earpiece.WAKE_OFF"

        fun start(context: Context, action: String? = null) {
            val i = Intent(context, AudioRouteService::class.java).apply {
                if (action != null) this.action = action
            }
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
        }
    }
}

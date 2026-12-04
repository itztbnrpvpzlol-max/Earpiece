package xyz.exoticnodes.earpiece

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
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

    private val handler = Handler(Looper.getMainLooper())
    private val repairRoute = Runnable {
        if (routeActive && !pausedForRecording) applyRoute()
    }

    private val modeListener = AudioManager.OnModeChangedListener { mode ->
        Log.i(TAG, "Audio mode changed: $mode")
        // Another app or the system took audio-mode ownership. Repair only
        // when the mode falls back to NORMAL; never steal an active phone or
        // VoIP call from its owning application.
        if (routeActive && !pausedForRecording && mode == AudioManager.MODE_NORMAL) {
            handler.removeCallbacks(repairRoute)
            handler.postDelayed(repairRoute, ROUTE_REPAIR_DELAY_MS)
        }
    }

    private val communicationDeviceListener =
        AudioManager.OnCommunicationDeviceChangedListener { device ->
            Log.i(TAG, "Communication device changed: ${device?.type ?: "none"}")
            if (routeActive && !pausedForRecording &&
                audio.mode == AudioManager.MODE_IN_COMMUNICATION &&
                device?.type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            ) {
                handler.removeCallbacks(repairRoute)
                handler.postDelayed(repairRoute, ROUTE_REPAIR_DELAY_MS)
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
                    return
                }
                val current = audio.communicationDevice
                if (current?.id != earpiece.id) {
                    val accepted = audio.setCommunicationDevice(earpiece)
                    Log.i(TAG, "Earpiece route request accepted=$accepted id=${earpiece.id}")
                }
            } else if (audio.isSpeakerphoneOn) {
                audio.isSpeakerphoneOn = false
            }
        } catch (error: Exception) {
            Log.e(TAG, "Failed to apply earpiece route", error)
        } finally {
            applyingRoute = false
        }
    }

    @Suppress("DEPRECATION")
    private fun pauseForVoiceRecording() {
        if (pausedForRecording) return
        pausedForRecording = true
        handler.removeCallbacks(repairRoute)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audio.clearCommunicationDevice()
        }
        audio.isSpeakerphoneOn = true
        audio.mode = AudioManager.MODE_NORMAL
    }

    private fun resumeRoute() {
        if (!pausedForRecording) return
        pausedForRecording = false
        routeActive = true
        applyRoute()
    }

    @Suppress("DEPRECATION")
    private fun releaseRoute() {
        routeActive = false
        handler.removeCallbacksAndMessages(null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audio.clearCommunicationDevice()
        }
        if (capturedOriginalRoute) {
            audio.isSpeakerphoneOn = originalSpeakerphone
            audio.mode = originalMode
            capturedOriginalRoute = false
        } else {
            audio.isSpeakerphoneOn = false
            audio.mode = AudioManager.MODE_NORMAL
        }
        pausedForRecording = false
        releaseWakeLock()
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

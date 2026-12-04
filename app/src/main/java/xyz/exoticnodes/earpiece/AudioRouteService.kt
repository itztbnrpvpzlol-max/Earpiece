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
import android.os.IBinder
import android.os.PowerManager

class AudioRouteService : Service() {
    private lateinit var audio: AudioManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var pausedForRecording = false
    private var originalMode = AudioManager.MODE_NORMAL
    private var originalSpeakerphone = false
    private var capturedOriginalRoute = false
    private var communicationRouteRequested = false

    override fun onCreate() {
        super.onCreate()
        audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Earpiece routing", NotificationManager.IMPORTANCE_LOW)
        )
        startForeground(NOTIFICATION_ID, buildNotification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                releaseRoute()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RECORDING -> pauseForVoiceRecording()
            ACTION_RESUME -> resumeRoute()
            ACTION_WAKE_ON -> {
                acquireWakeLock()
                applyRoute()
            }
            ACTION_WAKE_OFF -> releaseWakeLock()
            else -> applyRoute()
        }
        return START_STICKY
    }

    @Suppress("DEPRECATION")
    private fun applyRoute() {
        if (pausedForRecording) return
        if (!capturedOriginalRoute) {
            originalMode = audio.mode
            originalSpeakerphone = audio.isSpeakerphoneOn
            capturedOriginalRoute = true
        }

        if (audio.mode != AudioManager.MODE_IN_COMMUNICATION) {
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Android 12+ provides an explicit communication-device route.
            // Prefer the built-in earpiece instead of relying only on the
            // deprecated speakerphone toggle.
            val earpiece = audio.availableCommunicationDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            }
            if (earpiece != null) {
                communicationRouteRequested = audio.setCommunicationDevice(earpiece)
            }
        } else {
            if (audio.isSpeakerphoneOn) audio.isSpeakerphoneOn = false
        }
    }

    @Suppress("DEPRECATION")
    private fun pauseForVoiceRecording() {
        if (pausedForRecording) return
        pausedForRecording = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && communicationRouteRequested) {
            audio.clearCommunicationDevice()
            communicationRouteRequested = false
        }
        audio.isSpeakerphoneOn = true
        audio.mode = AudioManager.MODE_NORMAL
    }

    private fun resumeRoute() {
        if (!pausedForRecording) return
        pausedForRecording = false
        applyRoute()
    }

    @Suppress("DEPRECATION")
    private fun releaseRoute() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && communicationRouteRequested) {
            audio.clearCommunicationDevice()
            communicationRouteRequested = false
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

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Earpiece::RouteLock").also {
            it.setReferenceCounted(false)
            it.acquire()
        }
        updateNotification()
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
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
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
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

package xyz.exoticnodes.earpiece

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Detects WhatsApp voice-note recording from the live accessibility tree.
 * WhatsApp can publish the recording controls a few frames after the initial
 * press, so scan briefly after relevant UI events instead of relying on one
 * event containing one exact English label.
 */
class WhatsAppRecordingAccessibility : AccessibilityService() {
    private var recording = false
    private var foregroundPackage: String? = null
    private var scanAttempts = 0
    private val handler = Handler(Looper.getMainLooper())

    private val delayedResume = Runnable { setRecording(false) }
    private val delayedLeaveResume = Runnable {
        if (foregroundPackage != WHATSAPP_PACKAGE) setRecording(false)
    }
    private val scanRecordingUi = object : Runnable {
        override fun run() {
            if (foregroundPackage != WHATSAPP_PACKAGE || recording) return
            if (scanActiveWindow()) return
            scanAttempts++
            if (scanAttempts < MAX_SCAN_ATTEMPTS) {
                handler.postDelayed(this, RECORDING_SCAN_INTERVAL_MS)
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val eventPackage = event.packageName?.toString()

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            foregroundPackage = eventPackage
            if (foregroundPackage != WHATSAPP_PACKAGE) {
                cancelRecordingScans()
                if (recording) {
                    handler.removeCallbacks(delayedLeaveResume)
                    handler.postDelayed(delayedLeaveResume, LEAVE_APP_DEBOUNCE_MS)
                }
                return
            }
            handler.removeCallbacks(delayedLeaveResume)
        }

        // Only WhatsApp events can trigger recording scans. Content changes,
        // clicks and focus changes are all useful: the recording UI often
        // appears after the initial button press rather than in that event.
        if (eventPackage != WHATSAPP_PACKAGE) return
        if (foregroundPackage != WHATSAPP_PACKAGE) {
            // Recover if Android omitted a window-state event but delivered a
            // WhatsApp-owned interaction while its window is active.
            foregroundPackage = WHATSAPP_PACKAGE
        }

        if (scanActiveWindow()) return
        if (!recording && event.eventType in SCAN_TRIGGER_EVENTS) {
            scheduleRecordingScans()
        }
    }

    private fun scheduleRecordingScans() {
        handler.removeCallbacks(scanRecordingUi)
        scanAttempts = 0
        handler.post(scanRecordingUi)
    }

    private fun cancelRecordingScans() {
        handler.removeCallbacks(scanRecordingUi)
        scanAttempts = 0
    }

    private fun scanActiveWindow(): Boolean {
        val root = rootInActiveWindow ?: return false
        try {
            if (root.packageName?.toString() != WHATSAPP_PACKAGE) return false
            val labels = ArrayList<String>()
            collectText(root, labels)
            val text = labels.joinToString(" ").lowercase()
            if (isRecordingUi(text)) {
                handler.removeCallbacks(scanRecordingUi)
                handler.removeCallbacks(delayedResume)
                handler.removeCallbacks(delayedLeaveResume)
                setRecording(true)
                return true
            }
            if (recording) {
                handler.removeCallbacks(delayedResume)
                handler.postDelayed(delayedResume, RECORDING_END_DEBOUNCE_MS)
            }
            return false
        } finally {
            root.recycle()
        }
    }

    private fun isRecordingUi(text: String): Boolean {
        // Include common WhatsApp variants and localized/alternate control
        // wording. Do not use a bare timer or microphone icon as a signal:
        // those can also be present during voice-message playback.
        // Keep this list deliberately strict. Generic phrases such as
        // "recording audio" or "stop recording" can appear in message rows,
        // playback accessibility descriptions, or other WhatsApp UI and
        // incorrectly mute foreground voice-message playback.
        val recordingSignals = listOf(
            "slide to cancel",
            "swipe to cancel",
            "release to send",
            "recording voice message",
            "slide up to lock"
        )
        return recordingSignals.any(text::contains)
    }

    private fun setRecording(active: Boolean) {
        if (recording == active) return
        recording = active
        AudioRouteService.start(
            this,
            if (active) AudioRouteService.ACTION_RECORDING else AudioRouteService.ACTION_RESUME
        )
    }

    private fun collectText(node: AccessibilityNodeInfo, out: MutableList<String>) {
        node.text?.toString()?.let(out::add)
        node.contentDescription?.toString()?.let(out::add)
        node.viewIdResourceName?.let(out::add)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try {
                collectText(child, out)
            } finally {
                child.recycle()
            }
        }
    }

    override fun onInterrupt() {
        cancelRecordingScans()
        if (recording) {
            handler.removeCallbacks(delayedResume)
            handler.postDelayed(delayedResume, RECORDING_END_DEBOUNCE_MS)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (recording) {
            recording = false
            AudioRouteService.start(this, AudioRouteService.ACTION_RESUME)
        }
        super.onDestroy()
    }

    companion object {
        private const val WHATSAPP_PACKAGE = "com.whatsapp"
        private const val RECORDING_END_DEBOUNCE_MS = 1400L
        private const val LEAVE_APP_DEBOUNCE_MS = 1800L
        private const val RECORDING_SCAN_INTERVAL_MS = 180L
        private const val MAX_SCAN_ATTEMPTS = 9
        private val SCAN_TRIGGER_EVENTS = setOf(
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED
        )
    }
}

package xyz.exoticnodes.earpiece

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Uses window-state events to track the foreground app.
 * Content events from background WhatsApp processes are ignored.
 */
class WhatsAppRecordingAccessibility : AccessibilityService() {
    private var recording = false
    private var foregroundPackage: String? = null
    private val handler = Handler(Looper.getMainLooper())

    private val delayedResume = Runnable { setRecording(false) }
    private val delayedLeaveResume = Runnable {
        if (foregroundPackage != WHATSAPP_PACKAGE) setRecording(false)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        // Only window-state changes are allowed to change which app we
        // consider foreground. Background content/click events must never
        // switch the audio route.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            foregroundPackage = event.packageName?.toString()
            if (foregroundPackage != WHATSAPP_PACKAGE) {
                if (recording) {
                    handler.removeCallbacks(delayedLeaveResume)
                    handler.postDelayed(delayedLeaveResume, LEAVE_APP_DEBOUNCE_MS)
                }
                return
            }
            handler.removeCallbacks(delayedLeaveResume)
        }

        // Ignore every WhatsApp content event unless a WhatsApp window was
        // most recently reported as the foreground application.
        if (foregroundPackage != WHATSAPP_PACKAGE) return
        if (event.packageName?.toString() != WHATSAPP_PACKAGE) return

        val root = rootInActiveWindow
        if (root == null || root.packageName?.toString() != WHATSAPP_PACKAGE) {
            if (recording) {
                handler.removeCallbacks(delayedResume)
                handler.postDelayed(delayedResume, RECORDING_END_DEBOUNCE_MS)
            }
            return
        }

        val labels = ArrayList<String>()
        collectText(root, labels)
        val text = labels.joinToString(" ").lowercase()

        val nowRecording = text.contains("slide to cancel") ||
            text.contains("release to send") ||
            text.contains("recording voice message")

        if (nowRecording) {
            handler.removeCallbacks(delayedResume)
            setRecording(true)
        } else if (recording) {
            handler.removeCallbacks(delayedResume)
            handler.postDelayed(delayedResume, RECORDING_END_DEBOUNCE_MS)
        }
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
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { child ->
                collectText(child, out)
                child.recycle()
            }
        }
    }

    override fun onInterrupt() {
        // Do not leave the route paused indefinitely if Android interrupts
        // accessibility delivery while WhatsApp is changing windows.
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
        private const val RECORDING_END_DEBOUNCE_MS = 1800L
        private const val LEAVE_APP_DEBOUNCE_MS = 2200L
    }
}

package xyz.exoticnodes.earpiece

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Detects WhatsApp voice-note recording without reacting to unrelated
 * accessibility events or transient UI updates.
 */
class WhatsAppRecordingAccessibility : AccessibilityService() {
    private var recording = false
    private val handler = Handler(Looper.getMainLooper())

    private val delayedResume = Runnable {
        setRecording(false)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        val packageName = event.packageName?.toString()
        if (packageName != WHATSAPP_PACKAGE) {
            // Only a real window/app switch means the user left WhatsApp.
            // Ignore notifications, overlays and unrelated content events.
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && recording) {
                handler.removeCallbacks(delayedResume)
                setRecording(false)
            }
            return
        }

        val root = rootInActiveWindow ?: return
        val labels = ArrayList<String>()
        collectText(root, labels)
        val text = labels.joinToString(" ").lowercase()

        val nowRecording = text.contains("slide to cancel") ||
            text.contains("release to send") ||
            text.contains("recording voice message")

        if (nowRecording) {
            // Positive recording evidence is immediate.
            handler.removeCallbacks(delayedResume)
            setRecording(true)
        } else if (recording) {
            // WhatsApp emits intermediate UI updates while recording. Require
            // the recording controls to remain absent before resuming routing.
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
        handler.removeCallbacks(delayedResume)
        setRecording(false)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        private const val WHATSAPP_PACKAGE = "com.whatsapp"
        private const val RECORDING_END_DEBOUNCE_MS = 1200L
    }
}

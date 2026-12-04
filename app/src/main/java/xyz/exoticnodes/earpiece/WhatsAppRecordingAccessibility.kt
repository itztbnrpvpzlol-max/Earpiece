package xyz.exoticnodes.earpiece

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Detects WhatsApp voice-note recording UI and always restores routing when
 * the user leaves WhatsApp. Incoming voice-note playback does not pause routing.
 */
class WhatsAppRecordingAccessibility : AccessibilityService() {
    private var recording = false

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        val packageName = event.packageName?.toString()
        if (packageName != WHATSAPP_PACKAGE) {
            // Critical recovery path: WhatsApp may close or lose focus before
            // its recording controls emit a final content-changed event.
            if (recording) setRecording(false)
            return
        }

        val root = rootInActiveWindow
        if (root == null) {
            // Do not assume recording ended from a transient missing window.
            return
        }

        val labels = ArrayList<String>()
        collectText(root, labels)
        val text = labels.joinToString(" ").lowercase()

        // Use only recording-specific controls. Generic "recording audio"
        // labels can appear elsewhere and incorrectly leave routing paused.
        val nowRecording = text.contains("slide to cancel") ||
            text.contains("release to send") ||
            text.contains("recording voice message")

        if (nowRecording != recording) setRecording(nowRecording)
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
        setRecording(false)
    }

    companion object {
        private const val WHATSAPP_PACKAGE = "com.whatsapp"
    }
}

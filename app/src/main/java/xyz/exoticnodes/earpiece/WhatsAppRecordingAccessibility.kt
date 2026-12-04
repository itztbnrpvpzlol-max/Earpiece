package xyz.exoticnodes.earpiece

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Watches only WhatsApp's visible accessibility text for voice-note recording UI.
 * Playback controls and ordinary chat screens do not trigger a pause.
 */
class WhatsAppRecordingAccessibility : AccessibilityService() {
    private var recording = false

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.packageName?.toString() != "com.whatsapp") return
        val root = rootInActiveWindow ?: return
        val labels = ArrayList<String>()
        collectText(root, labels)
        val text = labels.joinToString(" ").lowercase()
        // WhatsApp's recording UI exposes recording/cancel/send affordances on many versions.
        val nowRecording = listOf("slide to cancel", "release to send", "recording audio", "recording voice message")
            .any { text.contains(it) }
        if (nowRecording != recording) {
            recording = nowRecording
            AudioRouteService.start(this, if (recording) AudioRouteService.ACTION_RECORDING else AudioRouteService.ACTION_RESUME)
        }
    }

    private fun collectText(node: AccessibilityNodeInfo, out: MutableList<String>) {
        node.text?.toString()?.let(out::add)
        node.contentDescription?.toString()?.let(out::add)
        for (i in 0 until node.childCount) node.getChild(i)?.let { child ->
            collectText(child, out)
            child.recycle()
        }
    }

    override fun onInterrupt() {
        if (recording) AudioRouteService.start(this, AudioRouteService.ACTION_RESUME)
        recording = false
    }
}

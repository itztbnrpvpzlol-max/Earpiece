package xyz.exoticnodes.earpiece

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 48, 32, 32)
        }
        layout.addView(TextView(this).apply { text = "EARPIECE"; textSize = 28f })
        layout.addView(TextView(this).apply {
            text = "Route media audio to your phone's earpiece. WhatsApp recording detection is separate from voice-message playback."
        })
        layout.addView(Button(this).apply {
            text = "Enable earpiece"
            setOnClickListener { showWakeLockPrompt() }
        })
        layout.addView(Button(this).apply {
            text = "Copy diagnostics"
            setOnClickListener {
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(
                    android.content.ClipData.newPlainText("Earpiece diagnostics", DiagnosticLog.snapshot())
                )
                AlertDialog.Builder(this@MainActivity)
                    .setMessage("Diagnostics copied. Reproduce the audio dropout first, then tap this button and paste the log here.")
                    .setPositiveButton("OK", null)
                    .show()
            }
        })
        layout.addView(Button(this).apply {
            text = "Stop routing"
            setOnClickListener { AudioRouteService.start(this@MainActivity, AudioRouteService.ACTION_STOP) }
        })
        layout.addView(TextView(this).apply {
            text = "WHATSAPP RECORDING DETECTION\nIf Android says access is denied, open Earpiece app settings below, tap ⋮, choose Allow restricted settings, then enable Earpiece under Accessibility. This Android security step cannot be bypassed by the app."
            setPadding(0, 24, 0, 8)
        })
        layout.addView(Button(this).apply {
            text = "Open Earpiece app settings"
            setOnClickListener {
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            }
        })
        layout.addView(Button(this).apply {
            text = "Open Accessibility settings"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        })
        layout.addView(Button(this).apply {
            text = "Acquire wake lock"
            setOnClickListener { showWakeLockPrompt() }
        })
        layout.addView(Button(this).apply {
            text = "Disable wake lock"
            setOnClickListener { AudioRouteService.start(this@MainActivity, AudioRouteService.ACTION_WAKE_OFF) }
        })
        setContentView(layout)
    }

    private fun showWakeLockPrompt() {
        AlertDialog.Builder(this)
            .setTitle("Keep Earpiece running?")
            .setMessage("Acquire a partial wake lock, like Termux, to keep the CPU awake while the screen is off. This can use more battery. You can release it at any time.")
            .setPositiveButton("Enable & acquire") { _, _ ->
                AudioRouteService.start(this, AudioRouteService.ACTION_WAKE_ON)
            }
            .setNegativeButton("Enable without") { _, _ ->
                AudioRouteService.start(this)
            }
            .setNeutralButton("Cancel", null)
            .show()
    }
}

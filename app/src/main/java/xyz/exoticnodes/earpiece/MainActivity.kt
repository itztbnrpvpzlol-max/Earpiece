package xyz.exoticnodes.earpiece

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 48, 32, 32) }
        layout.addView(TextView(this).apply { text = "EARPIECE"; textSize = 28f })
        layout.addView(TextView(this).apply { text = "Route media audio to your phone's earpiece. WhatsApp voice-message recording is detected separately." })
        layout.addView(Button(this).apply { text = "Enable earpiece"; setOnClickListener { AudioRouteService.start(this@MainActivity) } })
        layout.addView(Button(this).apply { text = "Stop routing"; setOnClickListener { AudioRouteService.start(this@MainActivity, AudioRouteService.ACTION_STOP) } })
        layout.addView(Button(this).apply { text = "Enable WhatsApp recording detection"; setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } })
        layout.addView(Button(this).apply { text = "Enable wake lock"; setOnClickListener { AudioRouteService.start(this@MainActivity, AudioRouteService.ACTION_WAKE_ON) } })
        layout.addView(Button(this).apply { text = "Disable wake lock"; setOnClickListener { AudioRouteService.start(this@MainActivity, AudioRouteService.ACTION_WAKE_OFF) } })
        setContentView(layout)
    }
}

package xyz.exoticnodes.earpiece

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED &&
            context.getSharedPreferences("earpiece", Context.MODE_PRIVATE).getBoolean("restore_on_boot", true)) {
            AudioRouteService.start(context)
        }
    }
}

package com.viptv.app.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.viptv.app.VIPTVApplication
import com.viptv.app.ui.MainActivity

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action
        if (action == Intent.ACTION_BOOT_COMPLETED || action == "android.intent.action.QUICKBOOT_POWERON") {
            try {
                val repository = (context.applicationContext as? VIPTVApplication)?.channelRepository
                if (repository?.isAutoBootEnabled() == true) {
                    val launchIntent = Intent(context, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    }
                    context.startActivity(launchIntent)
                }
            } catch (e: Exception) {
                // Background activity launch restrictions on Android 10+
                e.printStackTrace()
            }
        }
    }
}

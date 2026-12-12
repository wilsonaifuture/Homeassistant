package com.example.tabletguard

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Backup start: opens TabletGuard when the tablet finishes booting. The main way is
 * setting TabletGuard as the default Home app (Android then starts it itself).
 * Only BOOT_COMPLETED (after unlock), never LOCKED_BOOT_COMPLETED.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        try {
            context.startActivity(
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Log.w("BootReceiver", "Could not start the app: $e")
        }
    }
}

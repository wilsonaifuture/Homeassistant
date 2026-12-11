package com.example.tabletguardfire

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Opens TabletGuard when the Fire tablet finishes booting (e.g. after a power cut).
 * Fire OS 7 is Android 9, which still allows starting an activity from boot.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED) return
        context.startActivity(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}

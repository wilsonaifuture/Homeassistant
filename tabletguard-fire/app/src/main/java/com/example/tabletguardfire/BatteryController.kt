package com.example.tabletguardfire

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Watches the battery and keeps it between lowPercent and highPercent by
 * switching a smart plug on/off through a webhook (e.g. Home Assistant).
 *
 * Android does not let normal apps stop charging, so the plug cuts the power.
 */
class BatteryController(
    private val ctx: Context,
    private val prefs: Prefs,
    private val onUpdate: (String) -> Unit,
) {
    private var lastRequest: Boolean? = null   // true = asked ON, false = asked OFF
    private var lastRequestAt = 0L

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) = handle(intent)
    }

    fun start() {
        val sticky = ContextCompat.registerReceiver(
            ctx, receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        sticky?.let { handle(it) }
    }

    fun stop() {
        try { ctx.unregisterReceiver(receiver) } catch (_: IllegalArgumentException) {}
    }

    private fun handle(i: Intent) {
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (level < 0 || scale <= 0) return
        val pct = level * 100 / scale
        val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val tempC = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f

        val tooHot = tempC >= prefs.maxTempC
        when {
            plugged && (pct >= prefs.highPercent || tooHot) -> requestCharging(false, pct)
            !plugged && pct <= prefs.lowPercent && !tooHot -> requestCharging(true, pct)
        }

        val plugText = if (plugged) "charging" else "on battery"
        val warn = if (tooHot) " HOT!" else ""
        onUpdate("Battery $pct% · $plugText · ${"%.1f".format(tempC)}°C$warn")
    }

    /**
     * Sends the webhook. Battery broadcasts arrive often, so we only resend the
     * same request every 5 minutes (in case the plug missed it).
     */
    private fun requestCharging(on: Boolean, pct: Int) {
        val now = SystemClock.elapsedRealtime()
        if (lastRequest == on && now - lastRequestAt < 5 * 60_000) return
        val url = if (on) prefs.chargeOnUrl else prefs.chargeOffUrl
        if (url.isBlank()) return
        lastRequest = on
        lastRequestAt = now
        thread(name = "charge-webhook") {
            try {
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                val body = """{"action":"${if (on) "on" else "off"}","battery":$pct}"""
                conn.outputStream.use { it.write(body.toByteArray()) }
                Log.i(TAG, "Charge ${if (on) "ON" else "OFF"} -> HTTP ${conn.responseCode}")
                conn.disconnect()
            } catch (e: Exception) {
                Log.w(TAG, "Webhook failed: $e")
                lastRequestAt = 0L // retry on next battery update
            }
        }
    }

    companion object { private const val TAG = "BatteryController" }
}

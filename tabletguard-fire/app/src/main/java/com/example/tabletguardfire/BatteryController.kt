package com.example.tabletguardfire

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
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
    private val handler = Handler(Looper.getMainLooper())

    // These are only touched on the main thread (the worker thread posts back to it).
    private var lastRequest: Boolean? = null   // true = asked ON, false = asked OFF
    private var lastRequestAt = 0L
    private var lastFailed = false             // true = the last webhook did not succeed
    private var requestSeq = 0                 // id of the newest webhook; older answers are ignored
    private var stopped = false

    // Last known battery state, so a retry can run without a new battery broadcast.
    private var haveState = false
    private var lastPct = 0
    private var lastPlugged = false
    private var lastTempC = 0f

    /** A copy of the battery state for reporting to Home Assistant. */
    data class Snapshot(val pct: Int, val plugged: Boolean, val tempC: Float, val plugError: Boolean)

    /** Latest battery state, or null before the first battery broadcast. Main thread only. */
    fun snapshot(): Snapshot? =
        if (haveState) Snapshot(lastPct, lastPlugged, lastTempC, lastFailed) else null

    private val retry = Runnable { evaluate() }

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
        stopped = true
        handler.removeCallbacksAndMessages(null)
        try { ctx.unregisterReceiver(receiver) } catch (_: IllegalArgumentException) {}
    }

    private fun handle(i: Intent) {
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (level < 0 || scale <= 0) return
        lastPct = level * 100 / scale
        lastPlugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        lastTempC = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f
        haveState = true
        evaluate()
    }

    /** Decides what the plug should do from the last known battery state, then updates the chip. */
    private fun evaluate() {
        if (!haveState) return
        val tooHot = lastTempC >= prefs.maxTempC
        when {
            lastPlugged && (lastPct >= prefs.highPercent || tooHot) -> requestCharging(false, lastPct)
            !lastPlugged && lastPct <= prefs.lowPercent && !tooHot -> requestCharging(true, lastPct)
            // Nothing to switch any more (e.g. the plug changed by itself): drop an old error.
            else -> { lastFailed = false; handler.removeCallbacks(retry) }
        }
        publish()
    }

    /** Builds the status text for the chip. */
    private fun publish() {
        if (!haveState) return
        val tooHot = lastTempC >= prefs.maxTempC
        val plugText = if (lastPlugged) "charging" else "on battery"
        val warn = if (tooHot) " HOT!" else ""
        val plugErr = if (lastFailed) " · plug ERR" else ""
        onUpdate("Battery $lastPct% · $plugText · ${"%.1f".format(lastTempC)}°C$warn$plugErr")
    }

    /**
     * Sends the webhook. Battery broadcasts arrive often, so we only resend the
     * same request every 5 minutes (in case the plug missed it). Only HTTP 2xx
     * counts as success; on failure we try again after 60 seconds.
     */
    private fun requestCharging(on: Boolean, pct: Int) {
        val now = SystemClock.elapsedRealtime()
        if (lastRequest == on && now - lastRequestAt < 5 * 60_000) return
        val url = if (on) prefs.chargeOnUrl else prefs.chargeOffUrl
        if (url.isBlank()) return
        lastRequest = on
        lastRequestAt = now
        val seq = ++requestSeq
        thread(name = "charge-webhook") {
            var ok = false
            var conn: HttpURLConnection? = null
            try {
                val c = URL(url).openConnection() as HttpURLConnection
                conn = c
                c.requestMethod = "POST"
                c.connectTimeout = 5000
                c.readTimeout = 5000
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                val body = """{"action":"${if (on) "on" else "off"}","battery":$pct}"""
                c.outputStream.use { it.write(body.toByteArray()) }
                val code = c.responseCode
                // Read and close the answer so the connection is released cleanly.
                try {
                    (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes() }
                } catch (_: Exception) {}
                ok = code in 200..299
                Log.i(TAG, "Charge ${if (on) "ON" else "OFF"} -> HTTP $code")
            } catch (e: Exception) {
                Log.w(TAG, "Webhook failed: $e")
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
            // Back on the main thread: remember the result and refresh the chip.
            handler.post {
                if (stopped || seq != requestSeq) return@post // a newer request took over
                lastFailed = !ok
                handler.removeCallbacks(retry)
                if (!ok) {
                    // Let the same request go out again after 60 s (not 5 min), but not sooner,
                    // even if more battery broadcasts arrive in between.
                    lastRequestAt = SystemClock.elapsedRealtime() - (5 * 60_000L - 60_000L)
                    handler.postDelayed(retry, 60_000)
                }
                publish()
            }
        }
    }

    companion object { private const val TAG = "BatteryController" }
}

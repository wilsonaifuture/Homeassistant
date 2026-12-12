package com.example.tabletguardfire

import android.content.Context
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView

/**
 * Loud alarm on the tablet itself, used for the cooking timer and for emergency alerts
 * (water leak, doorbell). start(message) sets the text shown on the big red overlay.
 *
 * Cooking timer:
 *
 * Home Assistant turns input_boolean.kitchen_timer_alarm ON when timer.cooking_timer
 * finishes. The page JavaScript (see MainActivity.TIMER_JS) tells us, and we:
 *  - play the system alarm sound in a loop on the ALARM volume, turned up to max,
 *  - show a big "Timer done – tap to stop" over the whole screen.
 * Tapping it calls onStopTapped (which turns the HA helper off). If HA turns the
 * helper off (Stop button on the dashboard, or its 2-minute timeout) we stop too.
 * As a last safety it stops by itself after 3 minutes.
 */
class CookingAlarm(
    private val ctx: Context,
    private val root: FrameLayout,
    private val onStopTapped: () -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var oldAlarmVolume = -1
    var ringing = false
        private set

    /** Called when the alarm stops by itself after 3 minutes (not when tapped). */
    var onAutoStopped: (() -> Unit)? = null

    private val overlay = TextView(ctx).apply {
        text = ""
        textSize = 48f
        setTextColor(Color.WHITE)
        setBackgroundColor(Color.argb(235, 200, 40, 40))
        gravity = Gravity.CENTER
        visibility = View.GONE
        isClickable = true
        setOnClickListener {
            stop()
            onStopTapped()
        }
    }

    private val autoStop = Runnable {
        stop()
        onAutoStopped?.invoke()
    }

    init {
        root.addView(
            overlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    /** Starts the overlay and sound. If it is already ringing, only the text changes. */
    fun start(message: String) {
        overlay.text = message
        if (ringing) return
        ringing = true
        overlay.visibility = View.VISIBLE
        overlay.bringToFront()
        val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        try {
            oldAlarmVolume = audio.getStreamVolume(AudioManager.STREAM_ALARM)
            audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
        } catch (e: Exception) {
            Log.w(TAG, "Could not set alarm volume: $e")
        }
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        try {
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(ctx, uri)
                isLooping = true
                prepare()
                start()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not play alarm sound: $e")
            player?.release()
            player = null
        }
        handler.removeCallbacks(autoStop)
        handler.postDelayed(autoStop, 3 * 60_000L)
    }

    fun stop() {
        if (!ringing) return
        ringing = false
        handler.removeCallbacks(autoStop)
        overlay.visibility = View.GONE
        try { player?.stop() } catch (_: Exception) {}
        player?.release()
        player = null
        if (oldAlarmVolume >= 0) {
            try {
                (ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
                    .setStreamVolume(AudioManager.STREAM_ALARM, oldAlarmVolume, 0)
            } catch (_: Exception) {}
            oldAlarmVolume = -1
        }
    }

    companion object { private const val TAG = "CookingAlarm" }
}

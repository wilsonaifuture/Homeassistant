package com.example.tabletguardfire

import android.content.Context

/** All user settings, stored in SharedPreferences. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("tabletguardfire", Context.MODE_PRIVATE)

    var dashboardUrl: String
        get() = sp.getString("dashboardUrl", "http://10.127.1.248/")!!
        set(v) = sp.edit().putString("dashboardUrl", v).apply()

    /** Seconds with nobody looking before the screen goes dark. */
    var idleSeconds: Int
        get() = sp.getInt("idleSeconds", 60)
        set(v) = sp.edit().putInt("idleSeconds", v).apply()

    /** Turn the charger ON at or below this %. */
    var lowPercent: Int
        get() = sp.getInt("lowPercent", 20)
        set(v) = sp.edit().putInt("lowPercent", v).apply()

    /** Turn the charger OFF at or above this %. */
    var highPercent: Int
        get() = sp.getInt("highPercent", 80)
        set(v) = sp.edit().putInt("highPercent", v).apply()

    /** Turn the charger OFF if the battery gets hotter than this (°C). */
    var maxTempC: Int
        get() = sp.getInt("maxTempC", 42)
        set(v) = sp.edit().putInt("maxTempC", v).apply()

    /** URL called (HTTP POST) to switch the smart plug ON. Empty = disabled. */
    var chargeOnUrl: String
        get() = sp.getString("chargeOnUrl", "http://10.127.1.248/api/webhook/fire2_charge_on")!!
        set(v) = sp.edit().putString("chargeOnUrl", v).apply()

    /** URL called (HTTP POST) to switch the smart plug OFF. Empty = disabled. */
    var chargeOffUrl: String
        get() = sp.getString("chargeOffUrl", "http://10.127.1.248/api/webhook/fire2_charge_off")!!
        set(v) = sp.edit().putString("chargeOffUrl", v).apply()

    /** Hide Home Assistant's own sidebar and top bar so the dashboard fills the screen. */
    var fullScreen: Boolean
        get() = sp.getBoolean("fullScreen", true)
        set(v) = sp.edit().putBoolean("fullScreen", v).apply()

    /** Page zoom in %, 100 = normal. Bigger numbers make the whole dashboard bigger. */
    var zoomPercent: Int
        get() = sp.getInt("zoomPercent", 100)
        set(v) = sp.edit().putInt("zoomPercent", v).apply()

    /** Night mode: camera off and the screen stays dark (touch still wakes it for a while). */
    var nightEnabled: Boolean
        get() = sp.getBoolean("nightEnabled", true)
        set(v) = sp.edit().putBoolean("nightEnabled", v).apply()

    /** Night starts at this local time, "HH:MM". */
    var nightStart: String
        get() = sp.getString("nightStart", "23:00")!!
        set(v) = sp.edit().putString("nightStart", v).apply()

    /** Night ends at this local time, "HH:MM". May be earlier than nightStart (crosses midnight). */
    var nightEnd: String
        get() = sp.getString("nightEnd", "06:00")!!
        set(v) = sp.edit().putString("nightEnd", v).apply()

    /** URL called (HTTP POST, JSON) with the tablet status every few minutes. Empty = off. */
    var statusUrl: String
        get() = sp.getString("statusUrl", "http://10.127.1.248/api/webhook/fire2_status")!!
        set(v) = sp.edit().putString("statusUrl", v).apply()

    /** Comma-separated HA entity ids; when one turns on, wake the screen and sound the alarm. */
    var alertEntities: String
        get() = sp.getString("alertEntities", "binary_sensor.basement_water_leak")!!
        set(v) = sp.edit().putString("alertEntities", v).apply()

    /** Size of the HA clock card's big digits in px (0 = HA's own size). */
    var clockSizePx: Int
        get() = sp.getInt("clockSizePx", 120)
        set(v) = sp.edit().putInt("clockSizePx", v).apply()

    /** Dim hours: while awake in this window the screen runs at dimPercent of normal brightness. */
    var dimEnabled: Boolean
        get() = sp.getBoolean("dimEnabled", true)
        set(v) = sp.edit().putBoolean("dimEnabled", v).apply()

    var dimStart: String
        get() = sp.getString("dimStart", "23:00")!!
        set(v) = sp.edit().putString("dimStart", v).apply()

    var dimEnd: String
        get() = sp.getString("dimEnd", "06:15")!!
        set(v) = sp.edit().putString("dimEnd", v).apply()

    var dimPercent: Int
        get() = sp.getInt("dimPercent", 50)
        set(v) = sp.edit().putInt("dimPercent", v).apply()

    /** Wake the screen at once (no alarm) while any of these HA entities is on, e.g. the doorbell. */
    var wakeEntities: String
        get() = sp.getString("wakeEntities", "input_boolean.doorbell_ringing")!!
        set(v) = sp.edit().putString("wakeEntities", v).apply()

    /** Wake distance: a face must fill at least this % of the camera picture width. Bigger = closer. */
    var minFacePercent: Int
        get() = sp.getInt("minFacePercent", 15)
        set(v) = sp.edit().putInt("minFacePercent", v).apply()
}

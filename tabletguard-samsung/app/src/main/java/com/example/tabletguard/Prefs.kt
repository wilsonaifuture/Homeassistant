package com.example.tabletguard

import android.content.Context

/** All user settings, stored in SharedPreferences. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("tabletguard", Context.MODE_PRIVATE)

    var dashboardUrl: String
        get() = sp.getString("dashboardUrl", "http://10.127.1.248/dashboard-living-room/home")!!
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
        get() = sp.getString("chargeOnUrl", "http://10.127.1.248/api/webhook/samsung_charge_on")!!
        set(v) = sp.edit().putString("chargeOnUrl", v).apply()

    /** URL called (HTTP POST) to switch the smart plug OFF. Empty = disabled. */
    var chargeOffUrl: String
        get() = sp.getString("chargeOffUrl", "http://10.127.1.248/api/webhook/samsung_charge_off")!!
        set(v) = sp.edit().putString("chargeOffUrl", v).apply()

    /** Hide Home Assistant's own sidebar and top bar so the dashboard fills the screen. */
    var fullScreen: Boolean
        get() = sp.getBoolean("fullScreen", true)
        set(v) = sp.edit().putBoolean("fullScreen", v).apply()

    /** Page zoom in %, 100 = normal. Bigger numbers make the whole dashboard bigger. */
    var zoomPercent: Int
        get() = sp.getInt("zoomPercent", 100)
        set(v) = sp.edit().putInt("zoomPercent", v).apply()

    /** Swipe left/right on the dashboard to go to the next/previous view. */
    var swipeViews: Boolean
        get() = sp.getBoolean("swipeViews", true)
        set(v) = sp.edit().putBoolean("swipeViews", v).apply()

    /** Wake the screen (and show doorbellView) while doorbellEntity is "on". */
    var doorbellWake: Boolean
        get() = sp.getBoolean("doorbellWake", true)
        set(v) = sp.edit().putBoolean("doorbellWake", v).apply()

    var doorbellEntity: String
        get() = sp.getString("doorbellEntity", "input_boolean.doorbell_ringing")!!
        set(v) = sp.edit().putString("doorbellEntity", v).apply()

    /** View path of the dashboard to switch to when it rings; empty = stay on the page. */
    var doorbellView: String
        get() = sp.getString("doorbellView", "info")!!
        set(v) = sp.edit().putString("doorbellView", v).apply()
}

package com.example.tabletguardfire

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Kiosk screen: shows a web dashboard full-screen, keeps the battery between
 * 20-80 % via a smart plug, and blacks out the screen when nobody is looking.
 *
 * LONG-PRESS the status chip (bottom-right) to open settings.
 */
class MainActivity : ComponentActivity() {

    private lateinit var prefs: Prefs
    private lateinit var web: WebView
    private lateinit var status: TextView
    private lateinit var dim: View

    private var battery: BatteryController? = null
    private var presence: PresenceDetector? = null
    private val handler = Handler(Looper.getMainLooper())
    private var wifiLock: WifiManager.WifiLock? = null

    // False once the WebView is destroyed (renderer crash or onDestroy): it must not be touched after that.
    private var webAlive = true

    private fun loadDashboard() {
        if (!webAlive || isDestroyed) return
        // Reset here, not in onPageStarted: Chromium can call onPageStarted AFTER an
        // error callback, which would wipe the error and hide "HA unreachable".
        loadHadError = false
        web.loadUrl(prefs.dashboardUrl)
    }

    /** Stops all pending reloads, then removes and frees the WebView. Safe to call twice. */
    private fun destroyWeb() {
        if (!webAlive) return
        webAlive = false
        handler.removeCallbacks(reloadPage)
        handler.removeCallbacks(reloadIfError)
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
    }

    private val reloadPage = Runnable { loadDashboard() }

    // True while the dashboard page failed to load (HA down, Wi-Fi gone, HTTP 5xx).
    private var pageError = false
    // True if the load that is running right now has already hit an error.
    private var loadHadError = false

    private var connectivity: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    // Network came back: reload, but only if the page was in error.
    private val reloadIfError = Runnable { if (pageError) loadDashboard() }

    /** Every 5 minutes: if the page is still in error, try again (cheap safety net). */
    private val watchdog = object : Runnable {
        override fun run() {
            if (pageError) loadDashboard()
            handler.postDelayed(this, 5 * 60_000L)
        }
    }

    private val recreateLater = Runnable { if (!isFinishing && !isDestroyed) recreate() }

    /** Marks the main page as failed, shows it on the chip and retries in 15 s. */
    private fun markPageError() {
        if (!webAlive) return
        loadHadError = true
        pageError = true
        updateStatus()
        handler.removeCallbacks(reloadPage)
        handler.postDelayed(reloadPage, 15_000)
    }

    private var lastSeenAt = SystemClock.elapsedRealtime()
    private var dimmed = false
    private var lookingStreak = 0
    private lateinit var cookingAlarm: CookingAlarm
    // True while HA's timer.cooking_timer is running (reported by TIMER_JS).
    private var timerActive = false
    // True while HA's input_boolean.kitchen_timer_alarm is on (reported by TIMER_JS).
    private var timerAlarm = false
    private var batteryText = "Battery …"
    private var faceText = "Camera starting…"
    // True while night mode is active (camera off). Updated once a second by idleCheck.
    private var nightActive = false
    private var dimHoursActive = false
    // Wake entities (doorbell) that are on right now: keep the screen awake and bright.
    private val wakeHolds = HashSet<String>()
    // Which alert the alarm is showing now: an entity id, or null for the cooking timer.
    private var alarmSource: String? = null
    // Alert entities the user tapped "stop" on; they stay quiet until they go off again.
    private val dismissedAlerts = HashSet<String>()

    // Last values sent to the status webhook, to notice changes.
    private var lastStatusAt = 0L
    private var lastSentPct = -1
    private var lastSentPlugError = false
    private val versionName: String by lazy {
        try { packageManager.getPackageInfo(packageName, 0).versionName ?: "" } catch (e: Exception) { "" }
    }

    /** Every 5 minutes: report the tablet status to Home Assistant. */
    private val statusTick = object : Runnable {
        override fun run() {
            sendStatus()
            handler.postDelayed(this, 5 * 60_000L)
        }
    }
    private val statusSoon = Runnable { sendStatus() }

    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startPresence() else { faceText = "No camera permission (touch only)"; updateStatus() }
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Screen never sleeps on its own; we decide when to go dark.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Fire OS: show over the lock screen and dismiss it if there is no PIN
        // (so the kiosk comes straight back after a reboot).
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        (getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).requestDismissKeyguard(this, null)
        // Fire OS turns Wi-Fi down aggressively; keep it up so the dashboard and
        // the smart-plug webhook still work while the screen is dark.
        @Suppress("DEPRECATION")
        wifiLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "TabletGuard:wifi")
            .apply { setReferenceCounted(false); acquire() }
        setContentView(R.layout.activity_main)

        prefs = Prefs(this)
        web = findViewById(R.id.web)
        status = findViewById(R.id.status)
        dim = findViewById(R.id.dim)
        cookingAlarm = CookingAlarm(this, web.parent as FrameLayout) {
            // "Tap to stop". For an alert: only silence it here and keep it quiet until the
            // entity goes off and on again. For the cooking timer: also turn the HA helper off.
            val src = alarmSource
            alarmSource = null
            if (src == null) {
                if (webAlive) web.evaluateJavascript(STOP_ALARM_JS, null)
            } else {
                if (!src.startsWith("event.")) dismissedAlerts.add(src)
                ringTimerIfPending() // a cooking alarm that came in during the alert
            }
        }
        // Stopped by the 3-minute safety timeout: treat it like a tap on an alert.
        cookingAlarm.onAutoStopped = {
            val src = alarmSource
            alarmSource = null
            if (src != null && !src.startsWith("event.")) dismissedAlerts.add(src)
        }
        // The page tells us about the cooking timer through window.TabletGuard.
        web.addJavascriptInterface(object {
            @JavascriptInterface
            fun timerState(active: Boolean, alarm: Boolean) {
                // Runs on a WebView background thread; a late call after onDestroy is dropped.
                runOnUiThread { if (!isDestroyed) onTimerState(active, alarm) }
            }

            // Nullable: JS may pass null/undefined, which must not throw on the bridge thread.
            @JavascriptInterface
            fun wakeState(entityId: String?, on: Boolean) {
                if (entityId.isNullOrEmpty()) return
                runOnUiThread { if (!isDestroyed) onWakeState(entityId, on) }
            }

            @JavascriptInterface
            fun alertState(entityId: String?, on: Boolean, name: String?) {
                if (entityId.isNullOrEmpty()) return
                runOnUiThread { if (!isDestroyed) onAlertState(entityId, on, name ?: "") }
            }
        }, "TabletGuard")

        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        // Let the doorbell live view (video) start without a tap.
        web.settings.mediaPlaybackRequiresUserGesture = false
        // Needed for video (doorbell live view) and page pop-ups.
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            // HA restarting or Wi-Fi dropping shows an error page; try again every 15 s
            // instead of staying stuck on it.
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) markPageError()
            }
            // The server answered but with a server error (for example 502 while HA restarts).
            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                if (request.isForMainFrame && errorResponse.statusCode >= 500) markPageError()
            }
            // A load that finished without any error means the dashboard is back.
            override fun onPageFinished(view: WebView, url: String?) {
                if (prefs.fullScreen) view.evaluateJavascript(HIDE_HA_CHROME_JS, null)
                applyZoom(view)
                view.evaluateJavascript(alertIdsJs(), null)
                view.evaluateJavascript(wakeIdsJs(), null)
                view.evaluateJavascript(TIMER_JS, null)
                if (!loadHadError && pageError) {
                    pageError = false
                    updateStatus()
                }
            }
            // If the page's renderer crashes (low memory), restart the app screen
            // instead of letting the whole app close. If it keeps crashing
            // (more than 3 times in 10 minutes) wait a minute first so we do not spin.
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                val now = SystemClock.elapsedRealtime()
                synchronized(crashTimes) {
                    crashTimes.add(now)
                    crashTimes.removeAll { now - it > 10 * 60_000L }
                }
                val tooMany = synchronized(crashTimes) { crashTimes.size > 3 }
                // The dead WebView must not be used or drawn again: free it now.
                destroyWeb()
                pageError = true
                updateStatus()
                if (tooMany) handler.postDelayed(recreateLater, 60_000) else recreate()
                return true
            }
        }
        loadDashboard()

        status.setOnLongClickListener { showSettings(); true }
        // Back never leaves the kiosk: it only goes back inside the web page.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (webAlive && web.canGoBack()) web.goBack() }
        })
        hideSystemBars()

        // When Wi-Fi / network returns, reload the dashboard if it was showing an error.
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // Called on a background thread: hop to the main thread, wait 3 s for the link to settle.
                handler.post {
                    handler.removeCallbacks(reloadIfError)
                    handler.postDelayed(reloadIfError, 3_000)
                }
            }
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            connectivity = cm
            networkCallback = cb
        } catch (e: Exception) {
            Log.w("MainActivity", "Network callback failed: $e")
        }
        handler.postDelayed(watchdog, 5 * 60_000L)

        battery = BatteryController(this, prefs) {
            batteryText = it
            updateStatus()
            onBatteryChanged()
        }.also { it.start() }
        // First status report shortly after start, then every 5 minutes.
        handler.postDelayed(statusTick, 10_000L)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startPresence()
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
        handler.post(idleCheck)
    }

    private fun startPresence() {
        presence = PresenceDetector(this, onError = { faceText = it; updateStatus() }) { faces, looking ->
            // Camera results are ignored at night (a late frame can still arrive after pause()).
            if (!nightActive) {
                faceText = when {
                    looking > 0 -> "👀 $looking looking"
                    faces > 0 -> "Face seen, not looking"
                    else -> "Nobody"
                }
                // Only someone LOOKING (face toward the screen, eyes open) wakes it or keeps it on.
                // A face walking past is not enough, so it does not wake too often.
                // Must be seen in 2 checks in a row: a single false hit (a poster, a photo,
                // a TV) no longer keeps the screen on.
                lookingStreak = if (looking > 0) lookingStreak + 1 else 0
                if (lookingStreak >= 2) markPresent()
                updateStatus()
            }
        }.also {
            it.minFaceFraction = prefs.minFacePercent / 100f
            it.start()
            if (nightActive) it.pause() // permission came late, but it is night already
        }
    }

    /** Runs every second: go dark after idleSeconds with nobody looking. */
    private val idleCheck = object : Runnable {
        override fun run() {
            // Night mode: switch the camera off and on only when the state changes.
            val night = isNight()
            if (night != nightActive) {
                nightActive = night
                lookingStreak = 0
                if (night) presence?.pause() else presence?.resume()
            }
            // Dim hours: switch between half and normal brightness only when the state changes.
            val dimHours = isDimHours()
            if (dimHours != dimHoursActive) {
                dimHoursActive = dimHours
                if (!dimmed) applyAwakeBrightness()
            }
            if (wakeHolds.isNotEmpty()) lastSeenAt = SystemClock.elapsedRealtime() // doorbell: stay awake
            val idleMs = SystemClock.elapsedRealtime() - lastSeenAt
            if (!dimmed && !cookingAlarm.ringing && idleMs > prefs.idleSeconds * 1000L) goDark()
            updateStatus() // refresh the countdown every second
            handler.postDelayed(this, 1000)
        }
    }

    /** Cooking timer news from the page: ring when HA's alarm helper turns on. */
    private fun onTimerState(active: Boolean, alarm: Boolean) {
        timerActive = active
        timerAlarm = alarm
        if (alarm) {
            // An emergency alert that is ringing is more important: leave it alone.
            if (cookingAlarm.ringing && alarmSource != null) return
            markPresent() // wake the screen
            alarmSource = null
            cookingAlarm.start("⏰  Timer done\n\nTap to stop")
        } else if (alarmSource == null) {
            cookingAlarm.stop() // only the cooking alarm; an alert keeps ringing
        }
    }

    /** An emergency alert from the page: wake the screen and ring, or stop when it clears. */
    private fun onAlertState(entityId: String, on: Boolean, name: String) {
        // Ignore entities that are no longer in the settings list.
        if (entityId !in alertIds()) return
        val oneShot = entityId.startsWith("event.")
        if (on) {
            if (!oneShot && entityId in dismissedAlerts) return
            markPresent() // wake the screen, also at night
            alarmSource = entityId
            cookingAlarm.start("⚠️  ${name.ifBlank { entityId }} \n\nTap to stop")
        } else {
            dismissedAlerts.remove(entityId)
            if (alarmSource == entityId) {
                alarmSource = null
                cookingAlarm.stop()
                ringTimerIfPending()
            }
        }
    }

    /** The cooking alarm was held back by an alert: ring it now if HA's helper is still on. */
    private fun ringTimerIfPending() {
        if (!timerAlarm || cookingAlarm.ringing) return
        markPresent()
        alarmSource = null
        cookingAlarm.start("⏰  Timer done\n\nTap to stop")
    }

    /** The alert entity ids from the settings (comma separated, blanks removed). */
    /** Doorbell etc.: wake the screen at once and keep it awake and bright while it is on. */
    private fun onWakeState(entityId: String, on: Boolean) {
        if (entityId !in wakeIds()) return
        if (on) {
            wakeHolds.add(entityId)
            markPresent()
        } else {
            wakeHolds.remove(entityId)
            lastSeenAt = SystemClock.elapsedRealtime() // then the normal idle countdown
        }
        if (!dimmed) applyAwakeBrightness()
    }

    private fun wakeIds(): List<String> =
        prefs.wakeEntities.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    private fun wakeIdsJs(): String {
        val arr = JSONArray()
        wakeIds().forEach { arr.put(it) }
        return "window.__tgWakeIds = $arr;"
    }

    private fun alertIds(): List<String> =
        prefs.alertEntities.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    /** JavaScript that hands the alert entity list to the page. JSONArray escapes the text safely. */
    private fun alertIdsJs(): String {
        val arr = JSONArray()
        alertIds().forEach { arr.put(it) }
        return "window.__tgAlertIds = $arr;"
    }

    /** True inside the night window (local time), if night mode is on. Handles windows past midnight. */
    private fun isNight(): Boolean =
        prefs.nightEnabled && inTimeWindow(prefs.nightStart, prefs.nightEnd)

    private fun isDimHours(): Boolean =
        prefs.dimEnabled && inTimeWindow(prefs.dimStart, prefs.dimEnd)

    /** True if the local time is between startText and endText (HH:MM), also across midnight. */
    private fun inTimeWindow(startText: String, endText: String): Boolean {
        val start = parseHm(startText) ?: return false
        val end = parseHm(endText) ?: return false
        if (start == end) return false
        val c = Calendar.getInstance()
        val now = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
        return if (start < end) now in start until end else now >= start || now < end
    }

    /** The battery % or the plug error changed: report soon, but at most once per 30 seconds. */
    private fun onBatteryChanged() {
        val snap = battery?.snapshot() ?: return
        if (snap.pct == lastSentPct && snap.plugError == lastSentPlugError) return
        val wait = 30_000L - (SystemClock.elapsedRealtime() - lastStatusAt)
        handler.removeCallbacks(statusSoon)
        if (wait <= 0L) sendStatus() else handler.postDelayed(statusSoon, wait)
    }

    /** Posts the tablet status as JSON to the status webhook, on a background thread. */
    private fun sendStatus() {
        if (isFinishing || isDestroyed) return
        val url = prefs.statusUrl.trim()
        if (url.isEmpty()) return
        val snap = battery?.snapshot() ?: return
        handler.removeCallbacks(statusSoon)
        lastStatusAt = SystemClock.elapsedRealtime()
        lastSentPct = snap.pct
        lastSentPlugError = snap.plugError
        val body = try {
            JSONObject()
                .put("battery", snap.pct)
                .put("charging", snap.plugged)
                .put("temperature", String.format(Locale.US, "%.1f", snap.tempC).toDouble())
                .put("plug_error", snap.plugError)
                .put("night", isNight())
                .put("screen_on", !dimmed)
                .put("page_error", pageError)
                .put("version", versionName)
                .toString()
        } catch (e: Exception) {
            Log.w("MainActivity", "Status JSON failed: $e")
            return
        }
        thread(name = "status-webhook") {
            var conn: HttpURLConnection? = null
            try {
                val c = URL(url).openConnection() as HttpURLConnection
                conn = c
                c.requestMethod = "POST"
                c.connectTimeout = 5000
                c.readTimeout = 5000
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toByteArray()) }
                val code = c.responseCode
                try {
                    (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes() }
                } catch (_: Exception) {}
            } catch (e: Exception) {
                Log.w("MainActivity", "Status webhook failed: $e")
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }
    }

    private fun markPresent() {
        lastSeenAt = SystemClock.elapsedRealtime()
        if (dimmed) wakeUp()
    }

    private fun goDark() {
        dimmed = true
        presence?.fastMode = true
        dim.visibility = View.VISIBLE
        setBrightness(0f) // backlight as low as it goes; camera keeps watching
        // Save battery: stop the dashboard drawing and running JavaScript while nobody
        // can see it. The HA page reconnects by itself when it resumes.
        // ...but not while the cooking timer runs: the page must stay awake to see it finish.
        // Same when alert entities are set: the page must keep watching them (uses more battery).
        if (webAlive && !timerActive && alertIds().isEmpty() && wakeIds().isEmpty()) { web.onPause(); web.pauseTimers() }
    }

    private fun wakeUp() {
        dimmed = false
        presence?.fastMode = false
        dim.visibility = View.GONE
        applyAwakeBrightness()
        if (webAlive) { web.resumeTimers(); web.onResume() }
    }

    /** Normal system brightness, or dimPercent of it during dim hours. */
    private fun applyAwakeBrightness() {
        if (!isDimHours() || wakeHolds.isNotEmpty()) {
            setBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) // back to system brightness
            return
        }
        val system = try {
            Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f
        } catch (e: Exception) {
            0.5f
        }
        setBrightness((system * prefs.dimPercent / 100f).coerceIn(0.02f, 1f))
    }

    private fun setBrightness(value: Float) {
        window.attributes = window.attributes.apply { screenBrightness = value }
    }

    /** Any touch also counts as "someone is here". A touch on the dark screen only wakes it. */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val wasDimmed = dimmed
        markPresent()
        if (wasDimmed) return true
        return super.dispatchTouchEvent(ev)
    }

    private fun updateStatus() {
        val third = if (pageError) "\nHA unreachable – retrying" else ""
        // Countdown to the screen going dark, e.g. "Nobody · dark in 25s".
        val leftSec = prefs.idleSeconds - ((SystemClock.elapsedRealtime() - lastSeenAt) / 1000L).toInt()
        val countdown = if (dimmed) "" else " · dark in ${leftSec.coerceAtLeast(0)}s"
        val second = if (nightActive) "Night mode" else faceText
        status.text = "$batteryText\n$second$countdown$third"
    }

    private fun hideSystemBars() {
        val c = WindowCompat.getInsetsController(window, window.decorView)
        c.hide(WindowInsetsCompat.Type.systemBars())
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun showSettings() {
        fun field(hint: String, value: String, number: Boolean = false) = EditText(this).apply {
            this.hint = hint
            setText(value)
            inputType = if (number) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            // Fire OS sometimes does not open the keyboard by itself inside this kiosk
            // dialog, so ask for it whenever a field is focused or tapped.
            setOnFocusChangeListener { v, hasFocus -> if (hasFocus) showKeyboard(v) }
            setOnClickListener { v -> showKeyboard(v) }
        }
        fun label(text: String) = TextView(this).apply { this.text = text; setPadding(0, 24, 0, 0) }

        // Read-only info line: which build is installed.
        val versionLine = try {
            val info = packageManager.getPackageInfo(packageName, 0)
            "Version ${info.versionName} (${PackageInfoCompat.getLongVersionCode(info)})"
        } catch (e: Exception) {
            "Version unknown"
        }

        val url = field("https://…", prefs.dashboardUrl)
        val idle = field("60", prefs.idleSeconds.toString(), true)
        val low = field("20", prefs.lowPercent.toString(), true)
        val high = field("80", prefs.highPercent.toString(), true)
        val temp = field("42", prefs.maxTempC.toString(), true)
        val onUrl = field("http://10.127.1.248/api/webhook/fire2_charge_on", prefs.chargeOnUrl)
        val offUrl = field("http://10.127.1.248/api/webhook/fire2_charge_off", prefs.chargeOffUrl)
        val zoom = field("100", prefs.zoomPercent.toString(), true)
        val minFace = field("15", prefs.minFacePercent.toString(), true)
        val clockSize = field("120", prefs.clockSizePx.toString(), true)
        val statusUrlField = field("http://10.127.1.248/api/webhook/fire2_status", prefs.statusUrl)
        val alerts = field("binary_sensor.basement_water_leak", prefs.alertEntities)
        val wakes = field("input_boolean.doorbell_ringing", prefs.wakeEntities)
        val nightOn = CheckBox(this).apply {
            text = "Night mode: camera off, stays dark"
            isChecked = prefs.nightEnabled
        }
        val nightStartField = field("23:00", prefs.nightStart)
        val nightEndField = field("06:00", prefs.nightEnd)
        val dimOn = CheckBox(this).apply {
            text = "Dim hours: lower brightness while awake"
            isChecked = prefs.dimEnabled
        }
        val dimStartField = field("23:00", prefs.dimStart)
        val dimEndField = field("06:15", prefs.dimEnd)
        val dimPercentField = field("50", prefs.dimPercent.toString(), true)
        val fullScreen = CheckBox(this).apply {
            text = "Full screen (hide the HA sidebar and top bar)"
            isChecked = prefs.fullScreen
        }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 16, 48, 16)
            addView(TextView(this@MainActivity).apply { text = versionLine })
            addView(fullScreen)
            addView(label("Page zoom % (100 = normal, 125 = bigger)")); addView(zoom)
            addView(label("Wake distance: face size % (15 = normal, 25 = closer, 35 = very close)")); addView(minFace)
            addView(label("Clock size in px (0 = HA default)")); addView(clockSize)
            addView(label("Dashboard URL")); addView(url)
            // No typing needed: open the wanted dashboard in HA first, then press this.
            addView(Button(this@MainActivity).apply {
                text = "Use the page shown now"
                setOnClickListener { if (webAlive) web.url?.let { url.setText(it) } }
            })
            addView(label("Go dark after N seconds with nobody looking")); addView(idle)
            addView(label("Charger ON at or below %")); addView(low)
            addView(label("Charger OFF at or above %")); addView(high)
            addView(label("Charger OFF if hotter than °C")); addView(temp)
            addView(label("Webhook to turn plug ON (empty = off)")); addView(onUrl)
            addView(label("Webhook to turn plug OFF (empty = off)")); addView(offUrl)
            addView(label("Webhook for tablet status (empty = off)")); addView(statusUrlField)
            addView(label("Wake + alarm when these turn on (comma separated)")); addView(alerts)
            addView(label("Wake screen only (no alarm) while these are on, e.g. doorbell")); addView(wakes)
            addView(nightOn)
            addView(label("Night starts (HH:MM)")); addView(nightStartField)
            addView(label("Night ends (HH:MM)")); addView(nightEndField)
            addView(dimOn)
            addView(label("Dim starts (HH:MM)")); addView(dimStartField)
            addView(label("Dim ends (HH:MM)")); addView(dimEndField)
            addView(label("Dim brightness % of normal")); addView(dimPercentField)
        }

        AlertDialog.Builder(this)
            .setTitle("TabletGuard Fire settings")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Save") { _, _ ->
                // Only accept a real web address; otherwise keep the old one.
                val newUrl = url.text.toString().trim()
                if (newUrl.startsWith("http://", ignoreCase = true) ||
                    newUrl.startsWith("https://", ignoreCase = true)) {
                    prefs.dashboardUrl = newUrl
                }
                prefs.idleSeconds = idle.text.toString().toIntOrNull()?.coerceAtLeast(5) ?: 60
                prefs.lowPercent = low.text.toString().toIntOrNull()?.coerceIn(5, 95) ?: 20
                prefs.highPercent = high.text.toString().toIntOrNull()?.coerceIn(prefs.lowPercent + 5, 100) ?: 80
                prefs.maxTempC = temp.text.toString().toIntOrNull()?.coerceIn(30, 60) ?: 42
                prefs.chargeOnUrl = onUrl.text.toString().trim()
                prefs.chargeOffUrl = offUrl.text.toString().trim()
                prefs.statusUrl = statusUrlField.text.toString().trim()
                prefs.alertEntities = alerts.text.toString().trim()
                prefs.wakeEntities = wakes.text.toString().trim()
                prefs.nightEnabled = nightOn.isChecked
                // Only accept a valid HH:MM; otherwise keep the old time.
                parseHm(nightStartField.text.toString())?.let { prefs.nightStart = formatHm(it) }
                parseHm(nightEndField.text.toString())?.let { prefs.nightEnd = formatHm(it) }
                prefs.dimEnabled = dimOn.isChecked
                parseHm(dimStartField.text.toString())?.let { prefs.dimStart = formatHm(it) }
                parseHm(dimEndField.text.toString())?.let { prefs.dimEnd = formatHm(it) }
                prefs.dimPercent = dimPercentField.text.toString().toIntOrNull()?.coerceIn(5, 100) ?: 50
                dimHoursActive = isDimHours()
                if (!dimmed) applyAwakeBrightness()
                if (prefs.fullScreen && !fullScreen.isChecked && webAlive) {
                    // Turning full screen off: bring HA's sidebar back (takes effect on the reload below).
                    web.evaluateJavascript(SHOW_HA_CHROME_JS, null)
                }
                prefs.fullScreen = fullScreen.isChecked
                prefs.zoomPercent = zoom.text.toString().toIntOrNull()?.coerceIn(50, 200) ?: 100
                prefs.minFacePercent = minFace.text.toString().toIntOrNull()?.coerceIn(5, 60) ?: 15
                presence?.minFaceFraction = prefs.minFacePercent / 100f
                prefs.clockSizePx = clockSize.text.toString().toIntOrNull()?.coerceIn(0, 400) ?: 120
                loadDashboard()
            }
            .setNegativeButton("Cancel", null)
            .show()
            .also { dialog ->
                // Make sure the dialog may take keyboard input and moves up for the keyboard.
                dialog.window?.clearFlags(
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
                )
                dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
    }

    /** Makes the whole page bigger or smaller (Settings > Page zoom %). */
    private fun applyZoom(view: WebView) {
        val z = prefs.zoomPercent / 100.0
        view.evaluateJavascript("document.documentElement.style.zoom = '$z';", null)
        // Bigger clock digits: the HA clock card reads this CSS variable (it passes into shadow DOM).
        val clock = prefs.clockSizePx
        val js = if (clock > 0)
            "document.documentElement.style.setProperty('--ha-clock-card-digital-font-size-large', '${clock}px');"
        else
            "document.documentElement.style.removeProperty('--ha-clock-card-digital-font-size-large');"
        view.evaluateJavascript(js, null)
    }

    private fun showKeyboard(v: View) {
        v.post {
            v.requestFocus()
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    override fun onPause() {
        if (webAlive) web.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        // Stay paused if the screen is dark; wakeUp() resumes the page.
        if (webAlive && !dimmed) { web.resumeTimers(); web.onResume() }
        hideSystemBars()
    }

    override fun onDestroy() {
        cookingAlarm.stop()
        handler.removeCallbacks(idleCheck)
        handler.removeCallbacks(reloadPage)
        handler.removeCallbacks(reloadIfError)
        handler.removeCallbacks(watchdog)
        handler.removeCallbacks(recreateLater)
        handler.removeCallbacks(statusTick)
        handler.removeCallbacks(statusSoon)
        try {
            networkCallback?.let { connectivity?.unregisterNetworkCallback(it) }
        } catch (_: Exception) {}
        presence?.stop()
        battery?.stop()
        wifiLock?.release()
        // Free the WebView (it holds a lot of memory on this tablet).
        destroyWeb()
        super.onDestroy()
    }

    companion object {
        // Renderer crash times; lives in the companion so it survives recreate().
        private val crashTimes = ArrayList<Long>()

        /** "H:MM" or "HH:MM" to minutes since midnight, or null if it is not a valid time. */
        private fun parseHm(text: String): Int? {
            val parts = text.trim().split(":")
            if (parts.size != 2) return null
            val h = parts[0].trim().toIntOrNull() ?: return null
            val m = parts[1].trim().toIntOrNull() ?: return null
            if (h !in 0..23 || m !in 0..59) return null
            return h * 60 + m
        }

        private fun formatHm(minutes: Int): String =
            String.format(Locale.US, "%02d:%02d", minutes / 60, minutes % 60)

        /**
         * Hides Home Assistant's sidebar and top bar (like the "kiosk mode" add-on, but
         * built in). Safe to run many times. It keeps re-applying every second because
         * HA redraws these parts when you change view. If HA changes its page layout in
         * a future version, this simply does nothing and HA looks normal.
         */
        private const val HIDE_HA_CHROME_JS = """
(function () {
  try { localStorage.setItem('dockedSidebar', '"always_hidden"'); } catch (e) {}
  if (window.__tgFullScreen) return;
  window.__tgFullScreen = true;
  function addStyle(root, css) {
    if (!root || root.querySelector('#tg-full')) return;
    var s = document.createElement('style');
    s.id = 'tg-full';
    s.textContent = css;
    root.appendChild(s);
  }
  function sr(el) { return el && el.shadowRoot; }
  function apply() {
    var ha = document.querySelector('home-assistant');
    // HA's own built-in kiosk mode: hides the sidebar completely and the header buttons.
    if (ha && ha.hass && !ha.hass.kioskMode) {
      window.dispatchEvent(new CustomEvent('hass-kiosk-mode', { detail: { enable: true } }));
    }
    var main = sr(ha);
    main = main && sr(main.querySelector('home-assistant-main'));
    if (!main) return;
    addStyle(main, ':host{--ha-sidebar-width:0px!important;--ha-top-app-bar-width:100%!important}' +
      ' ha-sidebar{display:none!important}');
    // Every dashboard panel (Overview home panel, normal dashboards) draws its top bar
    // inside a "hui-root" element, so look inside whatever panel is open.
    var resolver = main.querySelector('partial-panel-resolver');
    var panels = resolver ? resolver.children : [];
    for (var i = 0; i < panels.length; i++) {
      var root = sr(panels[i]);
      root = root && sr(root.querySelector('hui-root'));
      // Hide the top bar (title, search, Assist) and remove the space it used.
      addStyle(root, ':host{--header-height:0px!important}' +
        ' .header{display:none!important}' +
        ' hui-view-container{padding-top:0!important}');
    }
  }
  apply();
  setInterval(apply, 1000);
})();
"""

        /**
         * Watches HA's cooking timer once a second and tells the app (window.TabletGuard)
         * when timer.cooking_timer starts/stops or input_boolean.kitchen_timer_alarm
         * turns on/off. Also watches the alert entities listed in window.__tgAlertIds
         * (set by the app before this runs) and reports each change with alertState().
         * Reads the states HA already has in the page, so no token is needed.
         */
        private const val TIMER_JS = """
(function () {
  if (window.__tgTimer) return;
  window.__tgTimer = true;
  var last = '';
  var alertLast = {};
  var wakeLast = {};
  setInterval(function () {
    try {
      var ha = document.querySelector('home-assistant');
      var st = ha && ha.hass && ha.hass.states;
      if (!st || !window.TabletGuard) return;
      var t = st['timer.cooking_timer'];
      var a = st['input_boolean.kitchen_timer_alarm'];
      var active = !!t && t.state === 'active';
      var alarm = !!a && a.state === 'on';
      var key = active + '/' + alarm;
      if (key !== last) { last = key; window.TabletGuard.timerState(active, alarm); }
      // Wake-only entities (doorbell ringing): report on/off changes.
      var wids = window.__tgWakeIds || [];
      for (var w = 0; w < wids.length; w++) {
        var we = st[wids[w]];
        if (!we) continue;
        var won = we.state === 'on';
        if (wakeLast[wids[w]] !== won) { wakeLast[wids[w]] = won; window.TabletGuard.wakeState(wids[w], won); }
      }
      // Emergency alerts (water leak). The app puts the entity ids in __tgAlertIds.
      var ids = window.__tgAlertIds || [];
      for (var i = 0; i < ids.length; i++) {
        var id = ids[i];
        var e = st[id];
        if (!e) continue;
        var name = (e.attributes && e.attributes.friendly_name) || id;
        if (id.indexOf('event.') === 0) {
          // An event entity's state is the time of its last event: a change is a one-shot "on".
          // Not when it only comes back from 'unavailable' (HA restart restores the old time).
          if (!(id in alertLast)) { alertLast[id] = e.state; continue; }
          if (e.state !== alertLast[id]) {
            var prev = alertLast[id];
            alertLast[id] = e.state;
            if (e.state !== 'unavailable' && e.state !== 'unknown' && prev !== 'unavailable') {
              window.TabletGuard.alertState(id, true, String(name));
            }
          }
        } else {
          var on = e.state === 'on';
          if (alertLast[id] !== on) { alertLast[id] = on; window.TabletGuard.alertState(id, on, String(name)); }
        }
      }
    } catch (e) {}
  }, 1000);
})();
"""

        /** "Tap to stop": turn HA's alarm helper off. */
        private const val STOP_ALARM_JS = """
(function () {
  try {
    document.querySelector('home-assistant').hass.callService('input_boolean', 'turn_off',
      { entity_id: 'input_boolean.kitchen_timer_alarm' });
  } catch (e) {}
})();
"""

        /** Undo for HIDE_HA_CHROME_JS: let HA show its sidebar again after the reload. */
        private const val SHOW_HA_CHROME_JS =
            "try { localStorage.setItem('dockedSidebar', '\"docked\"'); } catch (e) {}" +
                "window.dispatchEvent(new CustomEvent('hass-kiosk-mode', { detail: { enable: false } }));"
    }
}

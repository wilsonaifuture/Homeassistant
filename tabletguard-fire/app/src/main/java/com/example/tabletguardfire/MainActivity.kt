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
    private var batteryText = "Battery …"
    private var faceText = "Camera starting…"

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
            // "Tap to stop": also turn the HA helper off so the dashboard knows.
            if (webAlive) web.evaluateJavascript(STOP_ALARM_JS, null)
        }
        // The page tells us about the cooking timer through window.TabletGuard.
        web.addJavascriptInterface(object {
            @JavascriptInterface
            fun timerState(active: Boolean, alarm: Boolean) {
                runOnUiThread { onTimerState(active, alarm) }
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

        battery = BatteryController(this, prefs) { batteryText = it; updateStatus() }.also { it.start() }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startPresence()
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
        handler.post(idleCheck)
    }

    private fun startPresence() {
        presence = PresenceDetector(this, onError = { faceText = it; updateStatus() }) { faces, looking ->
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
        }.also { it.start() }
    }

    /** Runs every second: go dark after idleSeconds with nobody looking. */
    private val idleCheck = object : Runnable {
        override fun run() {
            val idleMs = SystemClock.elapsedRealtime() - lastSeenAt
            if (!dimmed && !cookingAlarm.ringing && idleMs > prefs.idleSeconds * 1000L) goDark()
            updateStatus() // refresh the countdown every second
            handler.postDelayed(this, 1000)
        }
    }

    /** Cooking timer news from the page: ring when HA's alarm helper turns on. */
    private fun onTimerState(active: Boolean, alarm: Boolean) {
        timerActive = active
        if (alarm) {
            markPresent() // wake the screen
            cookingAlarm.start()
        } else {
            cookingAlarm.stop()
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
        if (webAlive && !timerActive) { web.onPause(); web.pauseTimers() }
    }

    private fun wakeUp() {
        dimmed = false
        presence?.fastMode = false
        dim.visibility = View.GONE
        setBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) // back to system brightness
        if (webAlive) { web.resumeTimers(); web.onResume() }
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
        status.text = "$batteryText\n$faceText$countdown$third"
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
                if (prefs.fullScreen && !fullScreen.isChecked && webAlive) {
                    // Turning full screen off: bring HA's sidebar back (takes effect on the reload below).
                    web.evaluateJavascript(SHOW_HA_CHROME_JS, null)
                }
                prefs.fullScreen = fullScreen.isChecked
                prefs.zoomPercent = zoom.text.toString().toIntOrNull()?.coerceIn(50, 200) ?: 100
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
         * turns on/off. Reads the states HA already has in the page, so no token is needed.
         */
        private const val TIMER_JS = """
(function () {
  if (window.__tgTimer) return;
  window.__tgTimer = true;
  var last = '';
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

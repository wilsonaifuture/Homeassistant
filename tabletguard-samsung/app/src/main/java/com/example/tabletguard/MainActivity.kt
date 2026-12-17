package com.example.tabletguard

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.content.pm.PackageManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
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
import org.json.JSONObject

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
    @Volatile private var webAlive = true

    @Suppress("DEPRECATION")
    private fun wifiLockMode(): Int =
        if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        else WifiManager.WIFI_MODE_FULL_HIGH_PERF

    private fun loadDashboard() {
        if (!webAlive || isDestroyed) return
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
    @Volatile private var pageError = false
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

    @Volatile private var lastSeenAt = SystemClock.elapsedRealtime()
    /** True while the doorbell entity is on: the screen stays awake. */
    private var doorbellOn = false
    @Volatile private var dimmed = false
    private var lookingStreak = 0
    @Volatile private var batteryText = "Battery …"
    @Volatile private var faceText = "Camera starting…"

    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startPresence() else { faceText = "No camera permission (touch only)"; updateStatus() }
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Screen never sleeps on its own; we decide when to go dark.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Show over the lock screen and dismiss it if there is no PIN
        // (so the kiosk comes straight back after a reboot).
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        (getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).requestDismissKeyguard(this, null)
        // Keep Wi-Fi up (and low-latency) so the dashboard and the smart-plug webhook
        // still work while the screen is dark. Released in onDestroy.
        try {
            val mode = wifiLockMode()
            wifiLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createWifiLock(mode, "TabletGuard:wifi")
                .apply { setReferenceCounted(false); acquire() }
        } catch (e: Exception) {
            Log.w("MainActivity", "Wi-Fi lock failed: $e")
        }
        setContentView(R.layout.activity_main)

        prefs = Prefs(this)
        web = findViewById(R.id.web)
        status = findViewById(R.id.status)
        dim = findViewById(R.id.dim)

        // The page tells us when the doorbell rings through window.TabletGuard.
        web.addJavascriptInterface(object {
            // Runs on a WebView background thread; a late call after onDestroy is dropped.
            @JavascriptInterface
            fun doorbell(on: Boolean) {
                runOnUiThread { if (!isDestroyed) onDoorbell(on) }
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
                if (prefs.swipeViews) view.evaluateJavascript(SWIPE_VIEWS_JS, null)
                if (prefs.doorbellWake) {
                    view.evaluateJavascript("window.__tgDoorbellId = " + JSONObject.quote(prefs.doorbellEntity) + ";", null)
                    view.evaluateJavascript(DOORBELL_JS, null)
                }
                applyZoom(view)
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
    }

    private fun startPresence() {
        presence = PresenceDetector(this, onError = { faceText = it; updateStatus() }) { faces, looking ->
            faceText = when {
                looking > 0 -> "👀 $looking looking"
                faces > 0 -> "Face seen, not looking"
                else -> "Nobody"
            }
            // Only someone looking at the screen (face toward it, eyes open) wakes it or keeps it on.
            // Must be seen in 2 checks in a row: a single false hit (a poster, a photo,
            // a TV) no longer keeps the screen on.
            lookingStreak = if (looking > 0) lookingStreak + 1 else 0
            if (lookingStreak >= 2) markPresent()
            updateStatus()
        }.also {
            it.minIntervalMs = if (dimmed) 300L else 500L
            it.start()
        }
    }

    /** Runs every second: go dark after idleSeconds with nobody looking. */
    private val idleCheck = object : Runnable {
        override fun run() {
            // Stay awake while it rings, and while Settings is open.
            if (doorbellOn || settingsOpen) lastSeenAt = SystemClock.elapsedRealtime()
            val idleMs = SystemClock.elapsedRealtime() - lastSeenAt
            if (!dimmed && idleMs > prefs.idleSeconds * 1000L) goDark()
            handler.postDelayed(this, 1000)
        }
    }

    // Pause the 1 s idle loop while the app is in the background; start counting afresh on return.
    override fun onStart() {
        super.onStart()
        lastSeenAt = SystemClock.elapsedRealtime()
        handler.removeCallbacks(idleCheck)
        handler.post(idleCheck)
    }

    override fun onStop() {
        handler.removeCallbacks(idleCheck)
        super.onStop()
    }

    /** Doorbell rang (on) or stopped (off): wake at once, show the doorbell view. */
    private fun onDoorbell(on: Boolean) {
        if (on == doorbellOn) return
        doorbellOn = on
        if (!on) {
            // Ringing is over (HA keeps it on 30 s): go dark soon unless someone is looking.
            lastSeenAt = SystemClock.elapsedRealtime() - prefs.idleSeconds * 1000L + 2000L
            return
        }
        markPresent()
        val v = prefs.doorbellView.trim()
        if (v.isNotEmpty() && webAlive) {
            web.evaluateJavascript("window.__tgGoView = " + JSONObject.quote(v) + ";", null)
            web.evaluateJavascript(GO_VIEW_JS, null)
        }
    }

    private fun markPresent() {
        lastSeenAt = SystemClock.elapsedRealtime()
        if (dimmed) wakeUp()
    }

    private fun goDark() {
        dimmed = true
        dim.visibility = View.VISIBLE
        setBrightness(0f) // backlight as low as it goes; camera keeps watching
        presence?.minIntervalMs = 300L // dark: check ~3x a second so it wakes quickly
        // Save battery: stop the dashboard drawing and running JavaScript while nobody
        // can see it. The HA page reconnects by itself when it resumes.
        // (Not when doorbell wake is on: the page must keep watching the doorbell.)
        // Only after 3 minutes dark: a quick wake then shows the page at once instead of
        // waiting for HA to reconnect and redraw.
        handler.removeCallbacks(pauseWeb)
        if (!prefs.doorbellWake) handler.postDelayed(pauseWeb, 3 * 60_000L)
    }

    private var webPausedWhileDark = false
    private val pauseWeb = Runnable {
        if (dimmed && webAlive) { web.onPause(); web.pauseTimers(); webPausedWhileDark = true }
    }

    private fun wakeUp() {
        dimmed = false
        dim.visibility = View.GONE
        setBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) // back to system brightness
        presence?.minIntervalMs = if (settingsOpen) 60_000L else 500L // awake: about 2 frames per second
        handler.removeCallbacks(pauseWeb)
        if (webPausedWhileDark && webAlive) { web.resumeTimers(); web.onResume() }
        webPausedWhileDark = false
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
        status.text = "$batteryText\n$faceText$third"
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

    /** True while the Settings dialog is open: the camera rests so typing stays smooth. */
    private var settingsOpen = false

    private fun showSettings() {
        settingsOpen = true
        markPresent()
        presence?.minIntervalMs = 60_000L // free the slow CPU for the keyboard
        fun field(hint: String, value: String, number: Boolean = false) = EditText(this).apply {
            this.hint = hint
            setText(value)
            inputType = if (number) InputType.TYPE_CLASS_NUMBER
                        else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            // The kiosk dialog sometimes doesn't open the keyboard by itself, so ask for it
            // whenever a field is focused or tapped.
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
        val onUrl = field("http://10.127.1.248/api/webhook/samsung_charge_on", prefs.chargeOnUrl)
        val offUrl = field("http://10.127.1.248/api/webhook/samsung_charge_off", prefs.chargeOffUrl)
        val zoom = field("100", prefs.zoomPercent.toString(), true)
        val doorbell = CheckBox(this).apply {
            text = "Wake the screen when the doorbell rings"
            isChecked = prefs.doorbellWake
        }
        val doorbellEntity = field("input_boolean.doorbell_ringing", prefs.doorbellEntity)
        val doorbellView = field("info", prefs.doorbellView)
        val swipe = CheckBox(this).apply {
            text = "Swipe left/right to change dashboard page"
            isChecked = prefs.swipeViews
        }
        val fullScreen = CheckBox(this).apply {
            text = "Full screen (hide the HA sidebar and top bar)"
            isChecked = prefs.fullScreen
        }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 16, 48, 16)
            addView(TextView(this@MainActivity).apply { text = versionLine })
            addView(fullScreen)
            addView(swipe)
            addView(doorbell)
            addView(label("Doorbell entity (on = ringing)")); addView(doorbellEntity)
            addView(label("Dashboard view to show when it rings (empty = stay)")); addView(doorbellView)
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
            addView(Button(this@MainActivity).apply {
                text = "Battery settings"
                setOnClickListener { openBatterySettings() }
            })
            addView(Button(this@MainActivity).apply {
                text = "Exit kiosk (open Home settings)"
                setOnClickListener { openHomeSettings() }
            })
        }

        AlertDialog.Builder(this)
            .setTitle("TabletGuard Samsung settings")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Save") { _, _ ->
                // Validate everything first; if anything is wrong, show why and save nothing.
                fun validUrl(u: String) =
                    (u.startsWith("http://", ignoreCase = true) || u.startsWith("https://", ignoreCase = true)) &&
                        !Uri.parse(u).host.isNullOrBlank()
                val newUrl = url.text.toString().trim()
                val newOnUrl = onUrl.text.toString().trim()
                val newOffUrl = offUrl.text.toString().trim()
                if (!validUrl(newUrl)) {
                    Toast.makeText(this, "Dashboard URL must start with http:// or https://", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                if ((newOnUrl.isNotEmpty() && !validUrl(newOnUrl)) || (newOffUrl.isNotEmpty() && !validUrl(newOffUrl))) {
                    Toast.makeText(this, "Webhook URLs must be empty or start with http:// or https://. Nothing saved.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                // Empty or invalid numbers fall back to the CURRENT values, not to fixed defaults.
                val newIdle = (idle.text.toString().toIntOrNull() ?: prefs.idleSeconds).coerceAtLeast(5)
                val newLow = (low.text.toString().toIntOrNull() ?: prefs.lowPercent).coerceIn(5, 95)
                val newHigh = (high.text.toString().toIntOrNull() ?: prefs.highPercent).coerceIn(10, 100)
                val newTemp = (temp.text.toString().toIntOrNull() ?: prefs.maxTempC).coerceIn(30, 60)
                if (newHigh < newLow + 5) {
                    Toast.makeText(this, "OFF % must be at least 5 above ON %. Nothing saved.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                prefs.dashboardUrl = newUrl
                prefs.idleSeconds = newIdle
                prefs.lowPercent = newLow
                prefs.highPercent = newHigh
                prefs.maxTempC = newTemp
                prefs.chargeOnUrl = newOnUrl
                prefs.chargeOffUrl = newOffUrl
                if (prefs.fullScreen && !fullScreen.isChecked && webAlive) {
                    // Turning full screen off: bring HA's sidebar back (takes effect on the reload below).
                    web.evaluateJavascript(SHOW_HA_CHROME_JS, null)
                }
                prefs.fullScreen = fullScreen.isChecked
                prefs.swipeViews = swipe.isChecked
                prefs.doorbellWake = doorbell.isChecked
                prefs.doorbellEntity = doorbellEntity.text.toString().trim().ifEmpty { "input_boolean.doorbell_ringing" }
                prefs.doorbellView = doorbellView.text.toString().trim().trim('/')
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
                dialog.setOnDismissListener {
                    settingsOpen = false
                    presence?.minIntervalMs = if (dimmed) 300L else 500L
                    lastSeenAt = SystemClock.elapsedRealtime()
                }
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

    /** Opens this app's info page, where Battery -> "Unrestricted" can be chosen. */
    private fun openBatterySettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            )
        } catch (e: Exception) {
            Log.w("MainActivity", "Battery settings failed: $e")
        }
    }

    /** Lets the user pick another Home app (One UI Home) to leave the kiosk. */
    private fun openHomeSettings() {
        try {
            startActivity(Intent(Settings.ACTION_HOME_SETTINGS))
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (e2: Exception) {
                Log.w("MainActivity", "Home settings failed: $e2")
            }
        }
    }

    override fun onPause() {
        if (webAlive) web.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        // Stay paused if the screen is dark; wakeUp() resumes the page.
        if (webAlive && (!dimmed || prefs.doorbellWake || !webPausedWhileDark)) { web.resumeTimers(); web.onResume() }
        hideSystemBars()
    }

    override fun onDestroy() {
        handler.removeCallbacks(idleCheck)
        handler.removeCallbacks(reloadPage)
        handler.removeCallbacks(reloadIfError)
        handler.removeCallbacks(watchdog)
        handler.removeCallbacks(recreateLater)
        try {
            networkCallback?.let { connectivity?.unregisterNetworkCallback(it) }
        } catch (ignored: Exception) {}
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

        /** Undo for HIDE_HA_CHROME_JS: let HA show its sidebar again after the reload. */
        /**
         * Swipe left/right anywhere on the dashboard to go to the next/previous view
         * (HA has no swipe of its own). It cycles through the dashboard's normal views
         * in order, skipping subviews and hidden views, and wraps around. Only a long,
         * mostly sideways, quick swipe counts, so tapping a light icon never changes
         * page, and swipes that start on a slider, map, text box or pop-up are ignored.
         */
        /**
         * Watches the doorbell entity in the page's live HA state (no token needed: the
         * page is already logged in) and tells the app through window.TabletGuard when it
         * turns on or off. The app puts the entity id in window.__tgDoorbellId.
         */
        private const val DOORBELL_JS = """
(function () {
  if (window.__tgDoorbell) return;
  window.__tgDoorbell = true;
  var last = null;
  setInterval(function () {
    var ha = document.querySelector('home-assistant');
    var st = ha && ha.hass && ha.hass.states;
    if (!st) return;
    var e = st[window.__tgDoorbellId];
    var on = !!e && e.state === 'on';
    if (on !== last) {
      last = on;
      try { window.TabletGuard.doorbell(on); } catch (x) {}
    }
  }, 500);
})();
"""

        /** Goes to view window.__tgGoView of the dashboard shown now (no reload). */
        private const val GO_VIEW_JS = """
(function () {
  var v = window.__tgGoView;
  var parts = location.pathname.split('/').filter(function (p) { return p; });
  if (!v || !parts.length || parts[1] === v) return;
  history.pushState(null, '', '/' + parts[0] + '/' + v);
  window.dispatchEvent(new CustomEvent('location-changed', { detail: { replace: false } }));
})();
"""

        private const val SWIPE_VIEWS_JS = """
(function () {
  if (window.__tgSwipe) return;
  window.__tgSwipe = true;
  function sr(el) { return el && el.shadowRoot; }
  function huiRoot() {
    var main = sr(document.querySelector('home-assistant'));
    main = main && sr(main.querySelector('home-assistant-main'));
    var resolver = main && main.querySelector('partial-panel-resolver');
    if (!resolver) return null;
    for (var i = 0; i < resolver.children.length; i++) {
      var r = sr(resolver.children[i]);
      r = r && r.querySelector('hui-root');
      if (r) return r;
    }
    return null;
  }
  function go(step) {
    var root = huiRoot();
    var views = root && root.lovelace && root.lovelace.config && root.lovelace.config.views;
    if (!views || !views.length) return;
    var parts = location.pathname.split('/').filter(function (p) { return p; });
    if (!parts.length) return;
    var dash = parts[0], cur = parts[1] || '0';
    var list = [];
    views.forEach(function (v, i) {
      if (v.subview || v.visible === false) return;
      list.push({ key: v.path || String(i), index: i });
    });
    if (list.length < 2) return;
    var pos = -1;
    for (var j = 0; j < list.length; j++) {
      if (list[j].key === cur || String(list[j].index) === cur) { pos = j; break; }
    }
    if (pos < 0) return; // on a subview: leave it to HA's back arrow
    var next = list[(pos + step + list.length) % list.length];
    history.pushState(null, '', '/' + dash + '/' + next.key);
    window.dispatchEvent(new CustomEvent('location-changed', { detail: { replace: false } }));
  }
  var BLOCK = /slider|input|textarea|select|map|dialog|more-info|scroll|tab|carousel|swiper/i;
  var sx = 0, sy = 0, st = 0, ok = false;
  window.addEventListener('touchstart', function (e) {
    ok = e.touches.length === 1;
    if (!ok) return;
    var path = e.composedPath ? e.composedPath() : [];
    for (var i = 0; i < path.length; i++) {
      var n = path[i];
      if (n && n.tagName && (BLOCK.test(n.tagName) || (n.type && n.type === 'range'))) { ok = false; return; }
    }
    sx = e.touches[0].clientX; sy = e.touches[0].clientY; st = Date.now();
  }, { capture: true, passive: true });
  window.addEventListener('touchend', function (e) {
    if (!ok) return;
    ok = false;
    var t = e.changedTouches[0];
    var dx = t.clientX - sx, dy = t.clientY - sy;
    var min = Math.max(120, window.innerWidth * 0.2);
    if (Math.abs(dx) >= min && Math.abs(dy) < Math.abs(dx) * 0.5 && Date.now() - st < 800) {
      go(dx < 0 ? 1 : -1);
    }
  }, { capture: true, passive: true });
})();
"""

        private const val SHOW_HA_CHROME_JS =
            "try { localStorage.setItem('dockedSidebar', '\"docked\"'); } catch (e) {}" +
                "window.dispatchEvent(new CustomEvent('hass-kiosk-mode', { detail: { enable: false } }));"
    }
}

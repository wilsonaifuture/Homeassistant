package com.example.tabletguardfire

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.Context
import android.net.wifi.WifiManager
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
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

    private val reloadPage = Runnable { web.loadUrl(prefs.dashboardUrl) }

    private var lastSeenAt = SystemClock.elapsedRealtime()
    private var dimmed = false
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
                if (request.isForMainFrame) {
                    handler.removeCallbacks(reloadPage)
                    handler.postDelayed(reloadPage, 15_000)
                }
            }
            // If the page's renderer crashes (low memory), restart the app screen
            // instead of letting the whole app close.
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                recreate()
                return true
            }
        }
        web.loadUrl(prefs.dashboardUrl)

        status.setOnLongClickListener { showSettings(); true }
        // Back never leaves the kiosk: it only goes back inside the web page.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (web.canGoBack()) web.goBack() }
        })
        hideSystemBars()

        battery = BatteryController(this, prefs) { batteryText = it; updateStatus() }.also { it.start() }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startPresence()
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
        handler.post(idleCheck)
    }

    private fun startPresence() {
        presence = PresenceDetector(this) { faces, looking ->
            faceText = when {
                looking > 0 -> "👀 $looking looking"
                faces > 0 -> "Face seen, not looking"
                else -> "Nobody"
            }
            if (looking > 0) markPresent()
            updateStatus()
        }.also { it.start() }
    }

    /** Runs every second: go dark after idleSeconds with nobody looking. */
    private val idleCheck = object : Runnable {
        override fun run() {
            val idleMs = SystemClock.elapsedRealtime() - lastSeenAt
            if (!dimmed && idleMs > prefs.idleSeconds * 1000L) goDark()
            handler.postDelayed(this, 1000)
        }
    }

    private fun markPresent() {
        lastSeenAt = SystemClock.elapsedRealtime()
        if (dimmed) wakeUp()
    }

    private fun goDark() {
        dimmed = true
        dim.visibility = View.VISIBLE
        setBrightness(0.01f) // lowest backlight; camera keeps watching
    }

    private fun wakeUp() {
        dimmed = false
        dim.visibility = View.GONE
        setBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) // back to system brightness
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
        status.text = "$batteryText\n$faceText"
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
            inputType = if (number) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_TEXT_VARIATION_URI
        }
        fun label(text: String) = TextView(this).apply { this.text = text; setPadding(0, 24, 0, 0) }

        val url = field("https://…", prefs.dashboardUrl)
        val idle = field("60", prefs.idleSeconds.toString(), true)
        val low = field("20", prefs.lowPercent.toString(), true)
        val high = field("80", prefs.highPercent.toString(), true)
        val temp = field("42", prefs.maxTempC.toString(), true)
        val onUrl = field("http://10.127.1.248/api/webhook/fire2_charge_on", prefs.chargeOnUrl)
        val offUrl = field("http://10.127.1.248/api/webhook/fire2_charge_off", prefs.chargeOffUrl)

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 16, 48, 16)
            addView(label("Dashboard URL")); addView(url)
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
                prefs.dashboardUrl = url.text.toString().trim()
                prefs.idleSeconds = idle.text.toString().toIntOrNull()?.coerceAtLeast(5) ?: 60
                prefs.lowPercent = low.text.toString().toIntOrNull()?.coerceIn(5, 95) ?: 20
                prefs.highPercent = high.text.toString().toIntOrNull()?.coerceIn(prefs.lowPercent + 5, 100) ?: 80
                prefs.maxTempC = temp.text.toString().toIntOrNull()?.coerceIn(30, 60) ?: 42
                prefs.chargeOnUrl = onUrl.text.toString().trim()
                prefs.chargeOffUrl = offUrl.text.toString().trim()
                web.loadUrl(prefs.dashboardUrl)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onDestroy() {
        handler.removeCallbacks(idleCheck)
        handler.removeCallbacks(reloadPage)
        battery?.stop()
        presence?.stop()
        wifiLock?.release()
        super.onDestroy()
    }
}

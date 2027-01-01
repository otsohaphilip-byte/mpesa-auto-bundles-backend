package com.scanfordzion.bingwa

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject

/**
 * Self-contained Scanford Zion Enterprise host Activity (Redmi 14C / Android 14).
 * - Always loads the bundled dashboard at file:///android_asset/www/index.html (never remote HTML).
 * - Uses BuildConfig.CF_WORKER_BASE_URL strictly for API / D1 sync and C2B cloud queue polling.
 * - Single bottom status bar (RUNNING / PAUSED · Scanford Zion · Till 1731432 · queued/unsynced)
 *   with one Start/Stop toggle synced to the WebView (no floating Pause FAB).
 * - Surfaces permission & Path B SMS recovery actions whenever needed.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var db: OrderDatabaseHelper
    private lateinit var webView: WebView
    private lateinit var alertBanner: LinearLayout
    private lateinit var alertBannerText: TextView
    private lateinit var alertActionBtn: Button

    private lateinit var bottomBar: LinearLayout
    private lateinit var statusDotView: View
    private lateinit var statusTitleText: TextView
    private lateinit var statusMetaText: TextView
    private lateinit var startStopBtn: Button

    private var isWebAuthenticated = false
    private var activeWebScreen = "login"
    private lateinit var apiBaseUrl: String
    private lateinit var allowedHost: String

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        updateAlertBanner()
        if (missingPermissions().isEmpty()) {
            startServiceSafely(Intent(this, BingwaForegroundService::class.java).apply {
                action = BingwaForegroundService.ACTION_RESET_SMS_LISTENER
            })
        }
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                AutomationState.ACTION_STATE_CHANGED -> refreshBottomBar(pushToWeb = true)
                AutomationState.ACTION_BALANCE_UPDATED -> {
                    val bal = intent.getStringExtra(AutomationState.EXTRA_BALANCE)
                        ?: AutomationState.getAirtimeBalance(applicationContext)
                    pushJsCallback("onAirtimeBalanceUpdated", JSONObject.quote(bal))
                }
                AutomationState.ACTION_TEST_RESULT -> {
                    val log = intent.getStringExtra(AutomationState.EXTRA_TEST_LOG)
                        ?: AutomationState.getLastTestLog(applicationContext)
                    pushJsCallback("onTestUssdResult", JSONObject.quote(log))
                }
                AutomationState.ACTION_RECOVERY_ALERT -> {
                    val reason = intent.getStringExtra(AutomationState.EXTRA_RECOVERY_REASON).orEmpty()
                    updateAlertBanner()
                    pushJsCallback("onRecoveryAlert", JSONObject.quote(reason))
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        db = OrderDatabaseHelper(applicationContext)
        isWebAuthenticated = SessionVault.getOrRestore(applicationContext).isAuthenticated
        apiBaseUrl = resolveWorkerBaseUrl()
        allowedHost = Uri.parse(apiBaseUrl).host.orEmpty()

        val navyBg = ContextCompat.getColor(this, R.color.sze_navy_bg)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(navyBg)
        }

        // Top banner surfaced only when permissions are missing or Path B SMS recovery triggered
        alertBanner = buildAlertBanner()
        root.addView(
            alertBanner,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        webView = WebView(this).apply {
            setBackgroundColor(navyBg)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.allowFileAccess = true
            @Suppress("DEPRECATION")
            settings.allowFileAccessFromFileURLs = true
            @Suppress("DEPRECATION")
            settings.allowUniversalAccessFromFileURLs = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        }

        root.addView(
            webView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        // Single bottom control bar — hidden on login/unauthenticated & non-Home screens
        bottomBar = buildSingleBottomBar().apply { visibility = View.GONE }
        root.addView(
            bottomBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        setContentView(root)

        // Safe-area insets for status bar, display cutout, and gesture navigation bar (Android 14)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return true
                val isLocalAsset = uri.scheme == "file" && uri.toString().startsWith(LOCAL_ASSET_PREFIX)
                val isAllowedApiHost = uri.scheme == "https" && (allowedHost.isNotBlank() && uri.host == allowedHost)
                return !(isLocalAsset || isAllowedApiHost)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                val running = AutomationState.isRunning(applicationContext)
                pushJsCallback("onAutomationStateChanged", running.toString())
                pushJsCallback("onAirtimeBalanceUpdated", JSONObject.quote(AutomationState.getAirtimeBalance(applicationContext)))
                pushJsCallback("onRecoveryAlert", JSONObject.quote(AutomationState.getRecoveryReason(applicationContext)))
                val saved = SessionVault.getOrRestore(applicationContext)
                if (saved.isAuthenticated && saved.token.isNotBlank()) {
                    val sessionJson = JSONObject().apply {
                        put("authenticated", true)
                        put("token", saved.token)
                        put("phone", saved.phone)
                    }.toString()
                    pushJsCallback("onSessionRestored", sessionJson)
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        refreshBottomBar(pushToWeb = false)
        requestMissingPermissions()
        webView.loadUrl(LOCAL_DASHBOARD_URL)
        startServiceSafely(Intent(this, BingwaForegroundService::class.java).apply {
            action = BingwaForegroundService.ACTION_REFRESH_STATE
        })
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter().apply {
            addAction(AutomationState.ACTION_STATE_CHANGED)
            addAction(AutomationState.ACTION_BALANCE_UPDATED)
            addAction(AutomationState.ACTION_TEST_RESULT)
            addAction(AutomationState.ACTION_RECOVERY_ALERT)
        }
        ContextCompat.registerReceiver(
            this,
            stateReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onResume() {
        super.onResume()
        updateAlertBanner()
        refreshBottomBar(pushToWeb = true)
    }

    override fun onStop() {
        try {
            unregisterReceiver(stateReceiver)
        } catch (_: IllegalArgumentException) {
            // Already unregistered
        }
        super.onStop()
    }

    private fun requiredPermissions(): Array<String> {
        val list = mutableListOf(
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_SMS,
            Manifest.permission.RECEIVE_SMS
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list.toTypedArray()
    }

    private fun missingPermissions(): List<String> {
        return requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestMissingPermissions() {
        val missing = missingPermissions()
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }
        updateAlertBanner()
    }

    private fun updateAlertBanner() {
        val missing = missingPermissions()
        val recovery = AutomationState.getRecoveryReason(applicationContext)
        when {
            missing.isNotEmpty() -> {
                val names = missing.joinToString(", ") { it.substringAfterLast('.') }
                alertBannerText.text = "Permissions needed: $names"
                alertActionBtn.text = "Grant Permissions"
                alertActionBtn.setOnClickListener { openAppSettings() }
                alertBanner.visibility = View.VISIBLE
            }
            recovery.isNotBlank() -> {
                alertBannerText.text = recovery
                alertActionBtn.text = "Reset SMS"
                alertActionBtn.setOnClickListener { resetSmsListener() }
                alertBanner.visibility = View.VISIBLE
            }
            else -> alertBanner.visibility = View.GONE
        }
    }

    private fun openAppSettings() {
        startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", packageName, null)
            )
        )
    }

    private fun openAccessibilitySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        return try {
            val enabled = Settings.Secure.getString(
                contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            enabled.contains("$packageName/${BingwaAccessibilityService::class.java.name}") ||
                enabled.contains("$packageName/.BingwaAccessibilityService")
        } catch (_: Exception) {
            false
        }
    }

    private fun resetSmsListener() {
        startServiceSafely(Intent(this, BingwaForegroundService::class.java).apply {
            action = BingwaForegroundService.ACTION_RESET_SMS_LISTENER
        })
        updateAlertBanner()
        Toast.makeText(this, "SMS listener restarted & re-registered", Toast.LENGTH_SHORT).show()
    }

    private fun resolveWorkerBaseUrl(): String {
        val configured = BuildConfig.CF_WORKER_BASE_URL.trim().trimEnd('/')
        return when {
            configured.isBlank() -> DEFAULT_WORKER_URL
            configured.startsWith("https://") -> configured
            !configured.contains("://") -> "https://$configured"
            else -> DEFAULT_WORKER_URL
        }
    }

    private fun toggleAutomation(sourceView: View? = null) {
        val next = AutomationState.toggle(applicationContext)
        sourceView?.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        startServiceSafely(Intent(this, BingwaForegroundService::class.java).apply {
            action = if (next) {
                BingwaForegroundService.ACTION_SYNC_NOW
            } else {
                BingwaForegroundService.ACTION_REFRESH_STATE
            }
        })
        refreshBottomBar(pushToWeb = true)
        Toast.makeText(
            this,
            if (next) "Automation resumed" else "Automation paused",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun setAutomationRunningFromBridge(enabled: Boolean) {
        AutomationState.setRunning(applicationContext, enabled)
        startServiceSafely(Intent(this, BingwaForegroundService::class.java).apply {
            action = if (enabled) {
                BingwaForegroundService.ACTION_SYNC_NOW
            } else {
                BingwaForegroundService.ACTION_REFRESH_STATE
            }
        })
        refreshBottomBar(pushToWeb = true)
    }

    private fun refreshBottomBar(pushToWeb: Boolean) {
        val running = AutomationState.isRunning(applicationContext)
        val emerald = ContextCompat.getColor(this, R.color.sze_emerald)
        val amber = Color.parseColor("#F59E0B")
        val summary = db.getQueueSummary()

        statusDotView.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (running) emerald else amber)
        }
        val msisdn = AutomationState.getDialingMsisdn(applicationContext)
        val sim = AutomationState.getPreferredSimSlot(applicationContext)
        statusTitleText.text = "${if (running) "RUNNING" else "PAUSED"} · Scanford Zion · Till ${BuildConfig.MPESA_TILL}"
        statusTitleText.setTextColor(
            if (running) ContextCompat.getColor(this, R.color.sze_emerald_bright) else amber
        )
        statusMetaText.text = "${summary.queued} queued / ${summary.pendingSync} unsynced · $msisdn · SIM $sim · SC ${BuildConfig.MPESA_SHORTCODE}"

        startStopBtn.text = if (running) "Stop" else "Start"
        startStopBtn.setTextColor(if (running) Color.parseColor("#FEE2E2") else Color.parseColor("#042F2E"))
        startStopBtn.background = GradientDrawable().apply {
            setColor(if (running) Color.parseColor("#991B1B") else emerald)
            cornerRadius = dp(10).toFloat()
            if (running) setStroke(dp(1), Color.parseColor("#EF4444"))
        }

        if (pushToWeb) {
            pushJsCallback("onAutomationStateChanged", running.toString())
        }
    }

    private fun isTrustedAssetPage(): Boolean {
        val current = webView.url ?: return false
        return current.startsWith(LOCAL_ASSET_PREFIX)
    }

    private fun pushJsCallback(fnName: String, argLiteral: String) {
        val js = "if (typeof window.$fnName === 'function') { window.$fnName($argLiteral); }"
        webView.post {
            if (isTrustedAssetPage()) {
                webView.evaluateJavascript(js, null)
            }
        }
    }

    private fun buildAlertBanner(): LinearLayout {
        val banner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#3B1D0A"))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            visibility = View.GONE
        }
        alertBannerText = TextView(this).apply {
            setTextColor(Color.parseColor("#FDE68A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        banner.addView(alertBannerText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = dp(8)
        })
        alertActionBtn = Button(this).apply {
            text = "Grant Permissions"
            isAllCaps = false
            setTextColor(Color.parseColor("#0B1320"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            minimumHeight = dp(32)
            minHeight = dp(32)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F59E0B"))
                cornerRadius = dp(8).toFloat()
            }
        }
        banner.addView(alertActionBtn)
        return banner
    }

    private fun buildSingleBottomBar(): LinearLayout {
        val surfaceBg = ContextCompat.getColor(this, R.color.sze_navy_surface)
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(surfaceBg)
                setStroke(dp(1), Color.parseColor("#1E2F49"))
            }
        }

        statusDotView = View(this)
        bar.addView(statusDotView, LinearLayout.LayoutParams(dp(10), dp(10)).apply {
            rightMargin = dp(10)
        })

        val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        statusTitleText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        statusMetaText = TextView(this).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
        }
        textCol.addView(statusTitleText)
        textCol.addView(statusMetaText)
        bar.addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = dp(8)
        })

        startStopBtn = Button(this).apply {
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(18), dp(8), dp(18), dp(8))
            minimumHeight = dp(38)
            minHeight = dp(38)
            setOnClickListener { toggleAutomation(it) }
        }
        bar.addView(startStopBtn)
        return bar
    }

    private fun startServiceSafely(intent: Intent) {
        try {
            startForegroundService(intent)
        } catch (_: Exception) {
            // Avoid crashing if background launch is throttled by HyperOS
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    /**
     * JavaScript bridge exposed strictly to the bundled local asset dashboard
     * (file:///android_asset/www/index.html).
     */
    inner class AndroidBridge {

        @JavascriptInterface
        fun getWorkerBaseUrl(): String = apiBaseUrl

        @JavascriptInterface
        fun getDialingMsisdn(): String = AutomationState.getDialingMsisdn(applicationContext)

        @JavascriptInterface
        fun setDialingMsisdn(msisdn: String): Boolean {
            if (!AutomationState.setDialingMsisdn(applicationContext, msisdn)) return false
            runOnUiThread {
                if (isTrustedAssetPage()) refreshBottomBar(pushToWeb = true)
            }
            return true
        }

        @JavascriptInterface
        fun getPreferredSimSlot(): Int = AutomationState.getPreferredSimSlot(applicationContext)

        @JavascriptInterface
        fun setPreferredSimSlot(slot: Int): Boolean {
            if (slot !in 1..2) return false
            AutomationState.setPreferredSimSlot(applicationContext, slot)
            runOnUiThread {
                if (isTrustedAssetPage()) refreshBottomBar(pushToWeb = true)
            }
            return true
        }

        @JavascriptInterface
        fun dialUssd(ussdCode: String, simSlot: Int) {
            val clean = ussdCode.trim()
            if (clean.length !in 3..40 || !Regex("""^[*0-9#]+$""").matches(clean)) return
            val slot = 1
            val msisdn = AutomationState.getDialingMsisdn(applicationContext)
            runOnUiThread {
                if (!isTrustedAssetPage()) return@runOnUiThread
                startServiceSafely(Intent(this@MainActivity, BingwaForegroundService::class.java).apply {
                    action = BingwaForegroundService.ACTION_DIAL_USSD
                    putExtra(BingwaForegroundService.EXTRA_USSD_CODE, clean)
                    putExtra(BingwaForegroundService.EXTRA_SIM_SLOT, slot)
                })
                Toast.makeText(this@MainActivity, "Dialing $clean on SIM $slot ($msisdn)…", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun dialUssd(ussdCode: String) = dialUssd(ussdCode, AutomationState.getPreferredSimSlot(applicationContext))

        @JavascriptInterface
        fun setAutomationRunning(enabled: Boolean) {
            runOnUiThread {
                if (!isTrustedAssetPage()) return@runOnUiThread
                setAutomationRunningFromBridge(enabled)
            }
        }

        @JavascriptInterface
        fun syncPendingSms() {
            runOnUiThread {
                if (!isTrustedAssetPage()) return@runOnUiThread
                startServiceSafely(Intent(this@MainActivity, BingwaForegroundService::class.java).apply {
                    action = BingwaForegroundService.ACTION_SYNC_NOW
                })
            }
        }

        @JavascriptInterface
        fun resetSmsListener() {
            runOnUiThread {
                if (!isTrustedAssetPage()) return@runOnUiThread
                this@MainActivity.resetSmsListener()
            }
        }

        @JavascriptInterface
        fun refreshAirtimeBalance(ussdCode: String, simSlot: Int) {
            val clean = ussdCode.trim().ifBlank { "*144#" }
            if (clean.length !in 3..40 || !Regex("""^[*0-9#]+$""").matches(clean)) return
            val slot = 1
            runOnUiThread {
                if (!isTrustedAssetPage()) return@runOnUiThread
                startServiceSafely(Intent(this@MainActivity, BingwaForegroundService::class.java).apply {
                    action = BingwaForegroundService.ACTION_CHECK_BALANCE
                    putExtra(BingwaForegroundService.EXTRA_USSD_CODE, clean)
                    putExtra(BingwaForegroundService.EXTRA_SIM_SLOT, slot)
                })
            }
        }

        @JavascriptInterface
        fun refreshAirtimeBalance(ussdCode: String) =
            refreshAirtimeBalance(ussdCode, AutomationState.getPreferredSimSlot(applicationContext))

        @JavascriptInterface
        fun refreshAirtimeBalance() =
            refreshAirtimeBalance("*144#", AutomationState.getPreferredSimSlot(applicationContext))

        @JavascriptInterface
        fun setAuthenticated(authenticated: Boolean, screenName: String) {
            runOnUiThread {
                if (!isTrustedAssetPage()) return@runOnUiThread
                isWebAuthenticated = authenticated
                activeWebScreen = screenName.trim().lowercase()
                bottomBar.visibility = View.GONE
            }
        }

        @JavascriptInterface
        fun setAuthenticated(authenticated: Boolean) =
            setAuthenticated(authenticated, if (authenticated) "home" else "login")

        @JavascriptInterface
        fun setBottomBarVisible(visible: Boolean) {
            runOnUiThread {
                if (!isTrustedAssetPage()) return@runOnUiThread
                bottomBar.visibility = View.GONE
            }
        }

        @JavascriptInterface
        fun getWeeklyEatSeriesJson(): String {
            val buckets = db.getWeeklyEatBarSeries()
            val arr = org.json.JSONArray()
            buckets.forEach { b ->
                arr.put(JSONObject().apply {
                    put("label", b.label)
                    put("orders", b.total)
                    put("fulfilled", b.fulfilled)
                    put("sales_kes", b.revenueKes)
                    put("revenue_kes", b.revenueKes)
                })
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun runTestUssd(offerId: Int, customerPhone: String, simSlot: Int) {
            val slot = 1
            val msisdn = AutomationState.getDialingMsisdn(applicationContext)
            val validPhone = BingwaOffersCatalog.normalizeKenyanPhoneStrict(customerPhone)
            runOnUiThread {
                if (!isTrustedAssetPage()) return@runOnUiThread
                if (validPhone == null) {
                    Toast.makeText(this@MainActivity, "Enter a valid customer number (07..., 01..., 2547..., or 2541...)", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                startServiceSafely(Intent(this@MainActivity, BingwaForegroundService::class.java).apply {
                    action = BingwaForegroundService.ACTION_TEST_USSD
                    putExtra(BingwaForegroundService.EXTRA_OFFER_ID, offerId)
                    putExtra(BingwaForegroundService.EXTRA_PHONE, validPhone)
                    putExtra(BingwaForegroundService.EXTRA_SIM_SLOT, slot)
                })
                Toast.makeText(this@MainActivity, "Running Test USSD (SIM $slot · $msisdn)…", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun openAppSettings() {
            runOnUiThread {
                if (!isTrustedAssetPage()) return@runOnUiThread
                this@MainActivity.openAppSettings()
            }
        }

        @JavascriptInterface
        fun requestPermissions() {
            runOnUiThread {
                if (!isTrustedAssetPage()) return@runOnUiThread
                val missing = missingPermissions()
                if (missing.isEmpty()) {
                    Toast.makeText(this@MainActivity, "All SMS & call permissions granted", Toast.LENGTH_SHORT).show()
                } else {
                    permissionLauncher.launch(missing.toTypedArray())
                }
            }
        }

        @JavascriptInterface
        fun openAccessibilitySettings() {
            runOnUiThread {
                if (!isTrustedAssetPage()) return@runOnUiThread
                this@MainActivity.openAccessibilitySettings()
            }
        }

        @JavascriptInterface
        fun isAccessibilityEnabled(): Boolean = isAccessibilityServiceEnabled()

        @JavascriptInterface
        fun getPermissionsStatusJson(): String {
            val callOk = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
            val phoneOk = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
            val readSmsOk = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED
            val recvSmsOk = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
            val notifOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            } else true
            val missing = missingPermissions()
            return JSONObject().apply {
                put("call_phone", callOk)
                put("read_phone_state", phoneOk)
                put("read_sms", readSmsOk)
                put("receive_sms", recvSmsOk)
                put("post_notifications", notifOk)
                put("all_granted", missing.isEmpty())
                put("missing_count", missing.size)
                put("accessibility_enabled", isAccessibilityServiceEnabled())
                put("sms_listener_active", AutomationState.isSmsReceiverActive(applicationContext))
                put("recovery_reason", AutomationState.getRecoveryReason(applicationContext))
                put("last_sms_ms", AutomationState.getLastSmsHeartbeatMs(applicationContext))
                put("last_c2b_ms", AutomationState.getLastC2bPollTimeMs(applicationContext))
                put("last_balance_checked", AutomationState.formatAirtimeLastCheckedLabel(applicationContext))
            }.toString()
        }

        @JavascriptInterface
        fun isAutomationRunning(): Boolean = AutomationState.isRunning(applicationContext)

        @JavascriptInterface
        fun getLastSyncLabel(): String = AutomationState.formatLastSyncLabel(applicationContext)

        @JavascriptInterface
        fun getAirtimeBalance(): String = AutomationState.getAirtimeBalance(applicationContext)

        @JavascriptInterface
        fun getAirtimeLastCheckedLabel(): String = AutomationState.formatAirtimeLastCheckedLabel(applicationContext)

        @JavascriptInterface
        fun getDailyAirtimeUsed(): Double = db.getDailyAirtimeUsedKes()

        @JavascriptInterface
        fun getRecoveryReason(): String = AutomationState.getRecoveryReason(applicationContext)

        @JavascriptInterface
        fun getQueueSummaryJson(): String {
            val s = db.getQueueSummary()
            return JSONObject().apply {
                put("total", s.total)
                put("fulfilled", s.fulfilled)
                put("queued", s.queued)
                put("failed", s.failed)
                put("pending_sync", s.pendingSync)
                put("success_rate_pct", s.successRatePct)
                put("daily_airtime_used_kes", s.dailyAirtimeUsedKes)
                put("airtime_balance", AutomationState.getAirtimeBalance(applicationContext))
                put("airtime_last_checked", AutomationState.formatAirtimeLastCheckedLabel(applicationContext))
                put("last_sync", AutomationState.formatLastSyncLabel(applicationContext))
                put("dialing_msisdn", AutomationState.getDialingMsisdn(applicationContext))
                put("preferred_sim_slot", AutomationState.getPreferredSimSlot(applicationContext))
                put("mpesa_till", BuildConfig.MPESA_TILL)
                put("mpesa_shortcode", BuildConfig.MPESA_SHORTCODE)
            }.toString()
        }

        @JavascriptInterface
        fun saveSession(token: String, phone: String): Boolean {
            val saved = SessionVault.save(applicationContext, token, phone)
            if (saved) {
                isWebAuthenticated = true
            }
            return saved
        }

        @JavascriptInterface
        fun getSavedSessionJson(): String {
            val snap = SessionVault.getOrRestore(applicationContext)
            return JSONObject().apply {
                put("authenticated", snap.isAuthenticated)
                put("token", snap.token)
                put("phone", snap.phone)
            }.toString()
        }

        /** Called strictly on explicit user Sign out from Settings. */
        @JavascriptInterface
        fun clearSession(): Boolean {
            SessionVault.clear(applicationContext)
            isWebAuthenticated = false
            activeWebScreen = "login"
            return true
        }

        @JavascriptInterface
        fun getSmsInboxHistoryJson(limit: Int): String {
            val rows = db.getSmsInboxHistory(limit)
            val arr = org.json.JSONArray()
            rows.forEach { r ->
                arr.put(JSONObject().apply {
                    put("id", r.id)
                    put("trans_id", r.transId ?: "")
                    put("sender", r.sender)
                    put("raw_body", r.rawBody)
                    if (r.amountKes != null) put("amount_kes", r.amountKes) else put("amount_kes", JSONObject.NULL)
                    put("customer_msisdn", r.customerMsisdn ?: "")
                    put("received_at", r.receivedAtMs)
                    put("match_status", r.matchStatus)
                    put("order_status", r.orderStatus)
                    put("last_error", r.lastError ?: "")
                })
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun getSmsInboxHistoryJson(): String = getSmsInboxHistoryJson(100)

        @JavascriptInterface
        fun clearSmsInboxHistory(): Int = db.clearSmsInboxHistory()

        @JavascriptInterface
        fun clearQueuedOrders(): Int {
            val removed = db.clearQueuedOrders()
            AutomationState.notifyUi(applicationContext)
            return removed
        }

        @JavascriptInterface
        fun clearFailedReviewOrders(): Int {
            val removed = db.clearFailedReviewOrders()
            AutomationState.notifyUi(applicationContext)
            return removed
        }

        @JavascriptInterface
        fun getRetryDelaySeconds(): Int = AutomationState.getRetryDelaySeconds(applicationContext)

        @JavascriptInterface
        fun setRetryDelaySeconds(seconds: Int): Boolean =
            AutomationState.setRetryDelaySeconds(applicationContext, seconds)

        @JavascriptInterface
        fun getMaxRetries(): Int = AutomationState.getMaxRetries(applicationContext)

        @JavascriptInterface
        fun setMaxRetries(retries: Int): Boolean =
            AutomationState.setMaxRetries(applicationContext, retries)

        @JavascriptInterface
        fun isVisibleUssdDialing(): Boolean = AutomationState.isVisibleUssdDialing(applicationContext)

        @JavascriptInterface
        fun setVisibleUssdDialing(visible: Boolean): Boolean =
            AutomationState.setVisibleUssdDialing(applicationContext, visible)
    }

    companion object {
        private const val DEFAULT_WORKER_URL = "https://mpesa-auto-bundles-backend.otsohaphilip.workers.dev"
        private const val LOCAL_ASSET_PREFIX = "file:///android_asset/"
        private const val LOCAL_DASHBOARD_URL = "file:///android_asset/www/index.html"
    }
}

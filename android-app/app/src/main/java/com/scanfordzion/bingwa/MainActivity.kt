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
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Scanford Zion Enterprise host Activity for Redmi 14C (Android 14 / API 34+):
 * - Loads live Cloudflare Worker dashboard (CF_WORKER_BASE_URL with workers.dev fallback).
 * - Exposes @JavascriptInterface "AndroidBridge" for dialUssd, setAutomationRunning, syncPendingSms.
 * - Provides Bingwa Flash-style Start/Stop control bar + bottom-right Pause/Run FAB (tap = toast,
 *   long-press = haptic toggle persisted in SharedPreferences and mirrored to WebView).
 * - Replaces any network/offline error with a dark Retry + Offline Queue + native SalesChartView screen.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var db: OrderDatabaseHelper
    private lateinit var webView: WebView
    private lateinit var offlineScrollView: ScrollView
    private lateinit var offlineDetailText: TextView
    private lateinit var chartView: SalesChartView
    private lateinit var kpiTotalVal: TextView
    private lateinit var kpiRateVal: TextView
    private lateinit var kpiQueueVal: TextView
    private lateinit var lastSyncVal: TextView
    private lateinit var rangeButtons: Map<String, TextView>

    private lateinit var statusDotView: View
    private lateinit var controlStatusText: TextView
    private lateinit var controlSubText: TextView
    private lateinit var startStopBtn: Button
    private lateinit var fabButton: ImageButton

    private lateinit var dashboardUrl: String
    private lateinit var baseUrl: String
    private lateinit var allowedHost: String

    private var currentChartRange = "24H"
    private var mainFrameFailed = false

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AutomationState.ACTION_STATE_CHANGED) {
                refreshAutomationUi(pushToWeb = true)
                refreshOfflineMetrics()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        db = OrderDatabaseHelper(applicationContext)
        baseUrl = resolveWorkerBaseUrl()
        allowedHost = Uri.parse(baseUrl).host.orEmpty()
        dashboardUrl = "$baseUrl/admin"

        val navyBg = ContextCompat.getColor(this, R.color.sze_navy_bg)
        val root = FrameLayout(this).apply {
            setBackgroundColor(navyBg)
        }

        // Main content column: WebView / Offline area + slim Bingwa Flash-style Start/Stop bar
        val mainColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(navyBg)
        }

        val contentFrame = FrameLayout(this)

        webView = WebView(this).apply {
            setBackgroundColor(navyBg)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        }

        offlineScrollView = buildOfflineDashboard()

        contentFrame.addView(
            webView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        contentFrame.addView(
            offlineScrollView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        mainColumn.addView(
            contentFrame,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        mainColumn.addView(
            buildStartStopBar(),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        // Bottom-right Pause / Run FloatingActionButton (elevated above Start/Stop bar)
        fabButton = buildFloatingControlButton()
        val fabParams = FrameLayout.LayoutParams(dp(56), dp(56)).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            rightMargin = dp(18)
            bottomMargin = dp(78)
        }

        root.addView(
            mainColumn,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        root.addView(fabButton, fabParams)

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
                return uri.scheme != "https" || (allowedHost.isNotBlank() && uri.host != allowedHost)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    val reason = error?.description?.toString()?.takeIf { it.isNotBlank() }
                        ?: "Check your mobile data or Wi-Fi connection."
                    showOfflineState(reason)
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                if (request?.isForMainFrame == true && (errorResponse?.statusCode ?: 0) >= 500) {
                    showOfflineState("Server temporarily unavailable (HTTP ${errorResponse?.statusCode}).")
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (!mainFrameFailed) {
                    offlineScrollView.visibility = View.GONE
                    webView.visibility = View.VISIBLE
                    pushAutomationStateToWeb(AutomationState.isRunning(applicationContext))
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (offlineScrollView.visibility != View.VISIBLE && webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        requestRuntimePermissions()
        refreshAutomationUi(pushToWeb = false)
        refreshOfflineMetrics()
        loadDashboard()
        startServiceSafely(Intent(this, BingwaForegroundService::class.java).apply {
            action = BingwaForegroundService.ACTION_REFRESH_STATE
        })
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(AutomationState.ACTION_STATE_CHANGED)
        ContextCompat.registerReceiver(
            this,
            stateReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        refreshAutomationUi(pushToWeb = true)
        refreshOfflineMetrics()
    }

    override fun onStop() {
        try {
            unregisterReceiver(stateReceiver)
        } catch (_: IllegalArgumentException) {
            // Already unregistered
        }
        super.onStop()
    }

    private fun requestRuntimePermissions() {
        val required = mutableListOf(
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.READ_SMS,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_PHONE_STATE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            required.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = required.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQ_PERMISSIONS)
        }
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

    private fun loadDashboard() {
        mainFrameFailed = false
        offlineScrollView.visibility = View.GONE
        webView.visibility = View.VISIBLE
        webView.loadUrl(dashboardUrl)
    }

    private fun showOfflineState(reason: String) {
        mainFrameFailed = true
        offlineDetailText.text = reason
        refreshOfflineMetrics()
        webView.visibility = View.INVISIBLE
        offlineScrollView.visibility = View.VISIBLE
    }

    private fun toggleAutomationWithFeedback(sourceView: View? = null) {
        val next = AutomationState.toggle(applicationContext)
        sourceView?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        startServiceSafely(Intent(this, BingwaForegroundService::class.java).apply {
            action = if (next) {
                BingwaForegroundService.ACTION_SYNC_NOW
            } else {
                BingwaForegroundService.ACTION_REFRESH_STATE
            }
        })
        refreshAutomationUi(pushToWeb = true)
        Toast.makeText(
            this,
            if (next) "Automation RUNNING — SMS & USSD active" else "Automation PAUSED — SMS queued locally",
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
        refreshAutomationUi(pushToWeb = true)
    }

    private fun triggerSyncNow() {
        startServiceSafely(Intent(this, BingwaForegroundService::class.java).apply {
            action = BingwaForegroundService.ACTION_SYNC_NOW
        })
        Toast.makeText(this, "Syncing pending SMS queue…", Toast.LENGTH_SHORT).show()
    }

    private fun refreshAutomationUi(pushToWeb: Boolean) {
        val running = AutomationState.isRunning(applicationContext)
        val emerald = ContextCompat.getColor(this, R.color.sze_emerald)
        val amber = Color.parseColor("#F59E0B")
        val darkInk = Color.parseColor("#042F2E")
        val summary = db.getQueueSummary()

        statusDotView.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (running) emerald else amber)
        }
        controlStatusText.text = if (running) "RUNNING · Bingwa Auto" else "PAUSED · Queue Mode"
        controlStatusText.setTextColor(
            if (running) ContextCompat.getColor(this, R.color.sze_emerald_bright) else amber
        )
        controlSubText.text = "Till 1731432 · ${summary.queued} queued · ${summary.pendingSync} unsynced"

        startStopBtn.text = if (running) "STOP" else "START"
        startStopBtn.setTextColor(if (running) Color.parseColor("#FEE2E2") else darkInk)
        startStopBtn.background = GradientDrawable().apply {
            setColor(if (running) Color.parseColor("#991B1B") else emerald)
            cornerRadius = dp(10).toFloat()
            if (running) setStroke(dp(1), Color.parseColor("#EF4444"))
        }

        fabButton.setImageResource(
            if (running) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        )
        fabButton.setColorFilter(if (running) darkInk else Color.parseColor("#0B1320"))
        fabButton.contentDescription = if (running) "Automation running. Long-press to pause" else "Automation paused. Long-press to start"
        fabButton.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (running) emerald else amber)
            setStroke(dp(2), Color.parseColor("#0B1320"))
        }

        if (pushToWeb) {
            pushAutomationStateToWeb(running)
        }
    }

    private fun pushAutomationStateToWeb(running: Boolean) {
        val js = "if (typeof window.onAutomationStateChanged === 'function') { window.onAutomationStateChanged($running); }"
        webView.post {
            if (webView.url?.startsWith("https://$allowedHost") == true) {
                webView.evaluateJavascript(js, null)
            }
        }
    }

    private fun refreshOfflineMetrics() {
        val summary = db.getQueueSummary()
        kpiTotalVal.text = summary.total.toString()
        kpiRateVal.text = "${summary.successRatePct}%"
        kpiQueueVal.text = "${summary.queued}/${summary.pendingSync}"
        lastSyncVal.text = "Last M-Pesa sync: ${AutomationState.formatLastSyncLabel(applicationContext)}"
        chartView.setData(db.getChartSeries(currentChartRange))
    }

    private fun buildStartStopBar(): LinearLayout {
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

        val labelCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        controlStatusText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        controlSubText = TextView(this).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
        }
        labelCol.addView(controlStatusText)
        labelCol.addView(controlSubText)
        bar.addView(labelCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        startStopBtn = Button(this).apply {
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(20), dp(8), dp(20), dp(8))
            minimumHeight = dp(38)
            minHeight = dp(38)
            setOnClickListener { toggleAutomationWithFeedback(it) }
        }
        bar.addView(
            startStopBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        return bar
    }

    private fun buildFloatingControlButton(): ImageButton {
        return ImageButton(this).apply {
            elevation = dp(8).toFloat()
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(14), dp(14), dp(14), dp(14))
            isLongClickable = true
            setOnClickListener {
                val running = AutomationState.isRunning(applicationContext)
                Toast.makeText(
                    this@MainActivity,
                    if (running) "RUNNING · Long-press FAB to PAUSE" else "PAUSED · Long-press FAB to START",
                    Toast.LENGTH_SHORT
                ).show()
            }
            setOnLongClickListener { view ->
                toggleAutomationWithFeedback(view)
                true
            }
        }
    }

    private fun buildOfflineDashboard(): ScrollView {
        val navyBg = ContextCompat.getColor(this, R.color.sze_navy_bg)
        val surfaceBg = ContextCompat.getColor(this, R.color.sze_navy_surface)
        val emerald = ContextCompat.getColor(this, R.color.sze_emerald)
        val emeraldBright = ContextCompat.getColor(this, R.color.sze_emerald_bright)
        val textPrimary = ContextCompat.getColor(this, R.color.sze_text_primary)
        val textMuted = Color.parseColor("#94A3B8")

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(navyBg)
            setPadding(dp(16), dp(18), dp(16), dp(88))
        }

        // Brand + Offline Status Card
        val heroCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(20), dp(20), dp(20))
            background = GradientDrawable().apply {
                setColor(surfaceBg)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#24344D"))
            }
        }
        val icon = ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher_foreground)
            contentDescription = "Scanford Zion"
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        heroCard.addView(icon, LinearLayout.LayoutParams(dp(64), dp(64)))

        heroCard.addView(TextView(this).apply {
            text = "Scanford Zion Enterprise"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
        })
        heroCard.addView(TextView(this).apply {
            text = "Till 1731432 · Shortcode 1260696 · Offline Queue"
            setTextColor(emeraldBright)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(0, dp(3), 0, dp(10))
        })

        offlineDetailText = TextView(this).apply {
            text = "Offline mode — SMS parsing and local SQLite queue remain active."
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(14))
        }
        heroCard.addView(offlineDetailText)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val retryBtn = Button(this).apply {
            text = "Retry Live Dashboard"
            isAllCaps = false
            setTextColor(Color.parseColor("#042F2E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply {
                setColor(emerald)
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener { loadDashboard() }
        }
        val syncBtn = Button(this).apply {
            text = "Sync Queue"
            isAllCaps = false
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#334155"))
            }
            setOnClickListener { triggerSyncNow() }
        }
        btnRow.addView(retryBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = dp(8)
        })
        btnRow.addView(syncBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        heroCard.addView(btnRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        container.addView(heroCard)

        // KPI Row (Total Bundles / Success Rate / Queue & Unsynced)
        val kpiRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, dp(12))
        }
        kpiTotalVal = TextView(this)
        kpiRateVal = TextView(this)
        kpiQueueVal = TextView(this)
        kpiRow.addView(buildKpiTile("Total Bundles", kpiTotalVal, textPrimary), kpiParams(rightMargin = dp(8)))
        kpiRow.addView(buildKpiTile("Success Rate", kpiRateVal, emeraldBright), kpiParams(rightMargin = dp(8)))
        kpiRow.addView(buildKpiTile("Queued / Unsync", kpiQueueVal, Color.parseColor("#38BDF8")), kpiParams(0))
        container.addView(kpiRow)

        // Native Bingwa Auto-style Sales & Fulfillment Chart Card
        val chartCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = GradientDrawable().apply {
                setColor(surfaceBg)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#24344D"))
            }
        }
        val chartHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        chartHead.addView(TextView(this).apply {
            text = "Sales & Fulfillment"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val rangeGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0B1320"))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.parseColor("#1E2F49"))
            }
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        val ranges = listOf("24H", "7D", "30D")
        rangeButtons = ranges.associateWith { key ->
            TextView(this).apply {
                text = key
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(4), dp(10), dp(4))
                setOnClickListener {
                    currentChartRange = key
                    updateRangeTabStyles()
                    chartView.setData(db.getChartSeries(currentChartRange))
                }
            }
        }
        ranges.forEach { rangeGroup.addView(rangeButtons[it]) }
        updateRangeTabStyles()
        chartHead.addView(rangeGroup)
        chartCard.addView(chartHead)

        chartView = SalesChartView(this)
        chartCard.addView(
            chartView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(190))
        )

        lastSyncVal = TextView(this).apply {
            text = "Last M-Pesa sync: No sync yet"
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(8), 0, 0)
        }
        chartCard.addView(lastSyncVal)
        container.addView(chartCard)

        return ScrollView(this).apply {
            setBackgroundColor(navyBg)
            visibility = View.GONE
            addView(container)
        }
    }

    private fun updateRangeTabStyles() {
        val emerald = ContextCompat.getColor(this, R.color.sze_emerald)
        rangeButtons.forEach { (key, tv) ->
            val active = key == currentChartRange
            tv.setTextColor(if (active) Color.parseColor("#042F2E") else Color.parseColor("#94A3B8"))
            tv.typeface = Typeface.create(Typeface.MONOSPACE, if (active) Typeface.BOLD else Typeface.NORMAL)
            tv.background = if (active) {
                GradientDrawable().apply {
                    setColor(emerald)
                    cornerRadius = dp(6).toFloat()
                }
            } else null
        }
    }

    private fun buildKpiTile(label: String, valueView: TextView, valueColor: Int): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(this@MainActivity, R.color.sze_navy_surface))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#24344D"))
            }
            addView(TextView(this@MainActivity).apply {
                text = label
                setTextColor(Color.parseColor("#94A3B8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            })
            valueView.apply {
                text = "0"
                setTextColor(valueColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setPadding(0, dp(2), 0, 0)
            }
            addView(valueView)
        }
    }

    private fun kpiParams(rightMargin: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            this.rightMargin = rightMargin
        }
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
     * JavaScript bridge exposed as `window.AndroidBridge` exclusively on the trusted HTTPS Worker origin.
     */
    inner class AndroidBridge {

        @JavascriptInterface
        fun dialUssd(code: String) {
            val clean = code.trim()
            if (clean.length !in 3..40 || !Regex("""^[*0-9#]+$""").matches(clean)) return
            runOnUiThread {
                if (webView.url?.startsWith("https://$allowedHost") != true) return@runOnUiThread
                startServiceSafely(Intent(this@MainActivity, BingwaForegroundService::class.java).apply {
                    action = BingwaForegroundService.ACTION_DIAL_USSD
                    putExtra(BingwaForegroundService.EXTRA_USSD_CODE, clean)
                })
                Toast.makeText(this@MainActivity, "Dialing $clean…", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun setAutomationRunning(enabled: Boolean) {
            runOnUiThread {
                if (webView.url?.startsWith("https://$allowedHost") != true) return@runOnUiThread
                setAutomationRunningFromBridge(enabled)
            }
        }

        @JavascriptInterface
        fun syncPendingSms() {
            runOnUiThread {
                if (webView.url?.startsWith("https://$allowedHost") != true) return@runOnUiThread
                triggerSyncNow()
            }
        }

        @JavascriptInterface
        fun isAutomationRunning(): Boolean = AutomationState.isRunning(applicationContext)

        @JavascriptInterface
        fun getLastSyncLabel(): String = AutomationState.formatLastSyncLabel(applicationContext)
    }

    companion object {
        private const val DEFAULT_WORKER_URL = "https://mpesa-auto-bundles-backend.otsohaphilip.workers.dev"
        private const val REQ_PERMISSIONS = 1731
    }
}

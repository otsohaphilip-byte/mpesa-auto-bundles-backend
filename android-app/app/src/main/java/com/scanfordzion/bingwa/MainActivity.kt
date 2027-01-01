package com.scanfordzion.bingwa

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject

/**
 * Hybrid host activity launching the Scanford Zion 5-screen dashboard (served from
 * Cloudflare Worker HTTPS origin):
 * - Applies safe-area WindowInsets padding so nothing overlaps the Redmi 14C status bar or nav bar.
 * - Persists auth/session state OUTSIDE volatile WebView memory using BOTH:
 *   1) Android Keystore-encrypted private SharedPreferences (AES/GCM/NoPadding, allowBackup="false")
 *   2) Server-issued HttpOnly session cookie flushed via CookieManager.flush()
 *   so incoming SMS, Activity recreations, or transient 401/sync retries never log the user out.
 * - Exposes ScanfordBridge for persistent session restore, offline SQLite offer caching,
 *   live *144# / SMS airtime balance, visible Queue-to-SIM-1 dispatch triggers, and Accessibility status.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var db: OrderDatabaseHelper

    private val airtimeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BingwaForegroundService.ACTION_AIRTIME_RESULT) return
            val hasBal = intent.hasExtra(BingwaForegroundService.EXTRA_BALANCE_KES)
            val balArg = if (hasBal) {
                intent.getDoubleExtra(BingwaForegroundService.EXTRA_BALANCE_KES, 0.0).toString()
            } else {
                "null"
            }
            val msg = JSONObject.quote(intent.getStringExtra(BingwaForegroundService.EXTRA_MESSAGE) ?: "")
            val checkedIso = intent.getStringExtra(BingwaForegroundService.EXTRA_CHECKED_ISO)
            val isoArg = if (!checkedIso.isNullOrBlank()) JSONObject.quote(checkedIso) else "null"
            runOnUiThread {
                if (::webView.isInitialized) {
                    webView.evaluateJavascript(
                        "window.onAirtimeBalance && window.onAirtimeBalance($balArg, $msg, $isoArg);",
                        null
                    )
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = OrderDatabaseHelper(applicationContext)

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0B1320"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0B1320"))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(webView)
        setContentView(root)

        // Ensure nothing overlaps the status bar (clock, notifications, battery), cutout, or navigation bar.
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.navigationBars()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false // Tokens live in Keystore-encrypted native prefs + HttpOnly cookie
            allowFileAccess = false
        }

        // Persist HttpOnly session cookie across backgrounding/process restarts.
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.addJavascriptInterface(ScanfordBridge(), "ScanfordBridge")

        val targetUrl = BuildConfig.CF_WORKER_BASE_URL.trim().trimEnd('/')
        val allowedHost = targetUrl
            .removePrefix("https://")
            .substringBefore("/")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return true
                return uri.scheme != "https" || (allowedHost.isNotBlank() && uri.host != allowedHost)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                CookieManager.getInstance().flush()
                // Root container already applies native safe-area insets so keep WebView CSS var at 0px to avoid double-padding.
                view?.evaluateJavascript(
                    "document.documentElement.style.setProperty('--sat','0px');document.documentElement.style.setProperty('--sab','0px');",
                    null
                )
            }
        }

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState)
        } else if (targetUrl.startsWith("https://")) {
            webView.loadUrl("$targetUrl/admin")
        } else {
            val html = """
                <html><body style="font-family:sans-serif;padding:24px;background:#0B1320;color:#F8FAFC;">
                <h2>Scanford Zion Enterprise</h2>
                <p>Till 1731432 · Shortcode 1260696</p>
                <p>Unable to resolve worker URL. Check <code>CF_WORKER_BASE_URL</code> build configuration.</p>
                </body></html>
            """.trimIndent()
            webView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
        }

        ContextCompat.registerReceiver(
            this,
            airtimeReceiver,
            IntentFilter(BingwaForegroundService.ACTION_AIRTIME_RESULT),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        startServiceSafely(Intent(this, BingwaForegroundService::class.java))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::webView.isInitialized) {
            webView.saveState(outState)
        }
    }

    private fun startServiceSafely(intent: Intent) {
        try {
            startForegroundService(intent)
        } catch (_: Exception) {
            // Avoid crashing Activity lifecycle under aggressive HyperOS/Android 12+ restrictions
        }
    }

    override fun onResume() {
        super.onResume()
        val intent = Intent(this, BingwaForegroundService::class.java).apply {
            action = BingwaForegroundService.ACTION_SYNC_NOW
        }
        startServiceSafely(intent)
    }

    override fun onPause() {
        try {
            CookieManager.getInstance().flush()
        } catch (_: Exception) {
            // ignore
        }
        super.onPause()
    }

    override fun onStop() {
        try {
            CookieManager.getInstance().flush()
        } catch (_: Exception) {
            // ignore
        }
        super.onStop()
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(airtimeReceiver)
        } catch (_: Exception) {
            // already unregistered
        }
        super.onDestroy()
    }

    inner class ScanfordBridge {
        @JavascriptInterface
        fun saveSession(token: String?, phone: String?) {
            if (token.isNullOrBlank()) return
            try {
                SessionVault.save(applicationContext, token, phone)
            } catch (_: Throwable) {
                // Keep session alive safely without crashing WebView bridge
            }
        }

        @JavascriptInterface
        fun getSessionJson(): String {
            // Reads SessionVault in-memory singleton first, then Keystore-encrypted vault with 1 retry.
            // Never clears the session on transient Keystore errors — only explicit Sign out clears it.
            for (attempt in 0..1) {
                try {
                    val json = SessionVault.load(applicationContext)
                    if (json != null && json.optString("token", "").isNotBlank()) {
                        return json.toString()
                    }
                } catch (_: Throwable) {
                    // transient Keystore error — retry once
                }
                if (attempt == 0) {
                    try {
                        Thread.sleep(80L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
            return "{}"
        }

        @JavascriptInterface
        fun clearSession() {
            try {
                SessionVault.clear(applicationContext)
            } catch (_: Throwable) {
                // ignore
            }
        }

        @JavascriptInterface
        fun isAccessibilityEnabled(): Boolean = BingwaAccessibilityService.isConnected

        @JavascriptInterface
        fun refreshAirtime() {
            val intent = Intent(this@MainActivity, BingwaForegroundService::class.java).apply {
                action = BingwaForegroundService.ACTION_CHECK_AIRTIME
                putExtra(BingwaForegroundService.EXTRA_SIM_SLOT, 1)
            }
            startServiceSafely(intent)
        }

        @JavascriptInterface
        fun recordAirtimeBalance(amountKes: Double, source: String?) {
            if (!amountKes.isFinite() || amountKes < 0.0) return
            val src = source?.takeIf { it.isNotBlank() } ?: "manual_sync"
            val iso = AutomationState.recordAirtimeNumeric(this@MainActivity, amountKes, "Synced ($src)")
            val pushIntent = Intent(this@MainActivity, BingwaForegroundService::class.java).apply {
                action = BingwaForegroundService.ACTION_PUSH_AIRTIME
                putExtra(BingwaForegroundService.EXTRA_BALANCE_KES, amountKes)
                putExtra(BingwaForegroundService.EXTRA_CHECKED_ISO, iso)
                putExtra(BingwaForegroundService.EXTRA_MESSAGE, src)
            }
            startServiceSafely(pushIntent)
        }

        @JavascriptInterface
        fun getLastAirtimeJson(): String {
            return try {
                val bal = AutomationState.getAirtimeBalanceKes(this@MainActivity)
                val checkedMs = AutomationState.getAirtimeLastCheckedMs(this@MainActivity)
                val checkedIso = AutomationState.getAirtimeLastCheckedIso(this@MainActivity)
                JSONObject().apply {
                    if (bal != null) put("balance_kes", bal)
                    put("checked_ms", checkedMs)
                    if (!checkedIso.isNullOrBlank()) put("checked_iso", checkedIso)
                }.toString()
            } catch (_: Exception) {
                "{}"
            }
        }

        @JavascriptInterface
        fun getCachedOffers(): String {
            return try {
                db.getCachedOffersJson()
            } catch (_: Exception) {
                "[]"
            }
        }

        @JavascriptInterface
        fun saveCachedOffers(offersJson: String?) {
            if (offersJson.isNullOrBlank()) return
            try {
                db.saveCachedOffers(offersJson)
            } catch (_: Exception) {
                // ignore write failure
            }
        }

        @JavascriptInterface
        fun setServiceRunning(running: Boolean) {
            val intent = Intent(this@MainActivity, BingwaForegroundService::class.java).apply {
                action = if (running) BingwaForegroundService.ACTION_START_DISPATCH else BingwaForegroundService.ACTION_STOP_DISPATCH
            }
            startServiceSafely(intent)
        }

        @JavascriptInterface
        fun triggerDispatchQueue() {
            val intent = Intent(this@MainActivity, BingwaForegroundService::class.java).apply {
                action = BingwaForegroundService.ACTION_POLL_AND_DISPATCH
            }
            startServiceSafely(intent)
        }

        @JavascriptInterface
        fun syncNow() {
            val intent = Intent(this@MainActivity, BingwaForegroundService::class.java).apply {
                action = BingwaForegroundService.ACTION_SYNC_NOW
            }
            startServiceSafely(intent)
        }
    }
}

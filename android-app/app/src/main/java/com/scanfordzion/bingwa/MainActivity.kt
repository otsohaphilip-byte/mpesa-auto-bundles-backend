package com.scanfordzion.bingwa

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.TypedValue
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject

/**
 * Hybrid host activity loading the self-contained bundled dashboard (assets/www/index.html)
 * under the Cloudflare Worker HTTPS base URL.
 * - Durable encrypted session storage (Android Keystore AES-256-GCM SessionVault + CookieManager flush)
 *   so incoming SMS/notifications never log out or reload the WebView.
 * - Visible foreground-safe SIM 1 (sub-1 / 0181678731) USSD dispatch with raw response capture.
 * - Live hardened airtime balance sync via AirtimeBalanceParser without disturbing active sessions.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var dispatcher: UssdDispatcher
    private lateinit var db: OrderDatabaseHelper
    private var balanceReceiverRegistered = false

    private val balanceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val rawBal = intent?.getStringExtra(AutomationState.EXTRA_BALANCE).orEmpty()
            val numeric = AirtimeBalanceParser.parseNumericString(rawBal) ?: return
            val payload = JSONObject().apply {
                put("ok", true)
                put("balance", numeric)
                put("source", "native_sync")
            }
            emitToJs("window.__onAndroidAirtimeBalance && window.__onAndroidAirtimeBalance(${JSONObject.quote(payload.toString())});")
        }
    }

    private val deviceUnlockLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val unlocked = SessionVault.markUnlocked(applicationContext)
            val payload = JSONObject().apply {
                put("ok", unlocked != null)
                if (unlocked != null) {
                    put("token", unlocked.optString("token"))
                    put("phone", unlocked.optString("phone"))
                    put("offline", true)
                } else {
                    put("message", "No cached session found on this device.")
                }
            }
            emitToJs("window.__onAndroidOfflineUnlock && window.__onAndroidOfflineUnlock(${JSONObject.quote(payload.toString())});")
        } else {
            val payload = JSONObject().apply {
                put("ok", false)
                put("cancelled", true)
                put("message", "Device unlock cancelled.")
            }
            emitToJs("window.__onAndroidOfflineUnlock && window.__onAndroidOfflineUnlock(${JSONObject.quote(payload.toString())});")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        dispatcher = UssdDispatcher(applicationContext)
        db = OrderDatabaseHelper(applicationContext)

        // One-time hard cache wipe so stale orders and old offers never reappear from local SQLite.
        if (AutomationState.getAppCacheEpoch(applicationContext) != AutomationState.APP_CACHE_EPOCH) {
            try {
                db.clearAllCaches()
                AutomationState.clearTestLog(applicationContext)
                BingwaAccessibilityService.clearFallbackQueue()
                AutomationState.setAppCacheEpoch(applicationContext, AutomationState.APP_CACHE_EPOCH)
            } catch (_: Exception) {
                // Retry on next launch if storage was briefly unavailable
            }
        }

        val rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0B1120"))
        }
        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0B1120"))
        }
        rootContainer.addView(
            webView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        setContentView(rootContainer)

        val extraTopPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            12f,
            resources.displayMetrics
        ).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(
                insets.left,
                insets.top + extraTopPx,
                insets.right,
                insets.bottom
            )
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(rootContainer)

        requestRuntimePermissionsIfNeeded()

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false // Auth tokens use hardware-backed SessionVault + HttpOnly cookies
            allowFileAccess = false
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")

        BingwaAccessibilityService.fallbackListener = { transId, ussdCode, dialogText ->
            val payload = JSONObject().apply {
                put("trans_id", transId)
                put("status", "dialing")
                put("channel", "accessibility_fallback")
                put("sim_slot", AutomationState.getPreferredSimSlot(applicationContext))
                put("execution_line", dispatcher.resolveExecutionLineLabel(AutomationState.getPreferredSimSlot(applicationContext)))
                put("ussd_response", dialogText.take(600))
                put(
                    "message",
                    if (dialogText.isNotBlank()) "USSD dialog ($ussdCode): ${dialogText.take(140)}"
                    else "Accessibility fallback active for $ussdCode"
                )
            }
            emitToJs("window.__onAndroidUssdResult && window.__onAndroidUssdResult(${JSONObject.quote(payload.toString())});")
        }

        val workerBaseUrl = resolveWorkerBaseUrl()
        val allowedHost = workerBaseUrl
            .removePrefix("https://")
            .substringBefore("/")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return true
                return uri.scheme != "https" || (allowedHost.isNotBlank() && uri.host != allowedHost)
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val path = request?.url?.path ?: return null
                if (path == "/app-logo.png" || path == "/logo.png") {
                    return try {
                        val stream = assets.open("www/app-logo.png")
                        WebResourceResponse("image/png", null, stream)
                    } catch (_: Exception) {
                        null
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }
        }

        registerBalanceReceiver()

        val bundledHtml = try {
            assets.open("www/index.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Exception) {
            null
        }

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState)
        } else if (!bundledHtml.isNullOrBlank()) {
            webView.loadDataWithBaseURL(
                "$workerBaseUrl/",
                bundledHtml,
                "text/html",
                "UTF-8",
                null
            )
        } else {
            webView.loadUrl("$workerBaseUrl/admin")
        }

        try {
            ContextCompat.startForegroundService(
                this,
                Intent(this, BingwaForegroundService::class.java)
            )
        } catch (_: Exception) {
            // Avoid crashing if background launch restrictions apply temporarily
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // Intentionally never reload or reset the WebView when returning from notifications/USSD dialogs.
    }

    override fun onPause() {
        super.onPause()
        try {
            CookieManager.getInstance().flush()
        } catch (_: Exception) {
            // ignore
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::webView.isInitialized) {
            webView.saveState(outState)
        }
    }

    override fun onDestroy() {
        BingwaAccessibilityService.fallbackListener = null
        if (balanceReceiverRegistered) {
            try {
                unregisterReceiver(balanceReceiver)
            } catch (_: IllegalArgumentException) {
                // ignore
            }
            balanceReceiverRegistered = false
        }
        super.onDestroy()
    }

    private fun registerBalanceReceiver() {
        if (balanceReceiverRegistered) return
        try {
            ContextCompat.registerReceiver(
                this,
                balanceReceiver,
                IntentFilter(AutomationState.ACTION_BALANCE_UPDATED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            balanceReceiverRegistered = true
        } catch (_: Exception) {
            balanceReceiverRegistered = false
        }
    }

    private fun resolveWorkerBaseUrl(): String {
        val raw = BuildConfig.CF_WORKER_BASE_URL.trim().trimEnd('/')
        return if (raw.startsWith("https://")) raw else BingwaForegroundService.DEFAULT_WORKER_URL
    }

    private fun requestRuntimePermissionsIfNeeded() {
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

    private fun emitToJs(script: String) {
        runOnUiThread {
            if (!isFinishing && ::webView.isInitialized) {
                webView.evaluateJavascript(script, null)
            }
        }
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun isNativeAvailable(): Boolean = true

        @JavascriptInterface
        fun getWorkerBaseUrl(): String = resolveWorkerBaseUrl()

        @JavascriptInterface
        fun saveSession(token: String, phone: String): Boolean {
            val saved = SessionVault.save(applicationContext, token, phone)
            try {
                CookieManager.getInstance().flush()
            } catch (_: Exception) {
                // ignore
            }
            return saved
        }

        @JavascriptInterface
        fun getSession(): String {
            val json = SessionVault.load(applicationContext) ?: return ""
            return json.toString()
        }

        @JavascriptInterface
        fun saveOfflineUnlock(phone: String, password: String): Boolean {
            return SessionVault.saveOfflineCredential(applicationContext, phone, password)
        }

        @JavascriptInterface
        fun unlockOffline(phone: String, password: String): String {
            val unlocked = SessionVault.verifyOfflineCredential(applicationContext, phone, password)
            return unlocked?.toString() ?: ""
        }

        @JavascriptInterface
        fun hasOfflineSession(): Boolean = SessionVault.hasCachedSession(applicationContext)

        @JavascriptInterface
        fun lockSession() {
            SessionVault.lock(applicationContext)
        }

        @Suppress("DEPRECATION")
        @JavascriptInterface
        fun promptDeviceUnlock(): Boolean {
            if (!SessionVault.hasCachedSession(applicationContext)) return false
            val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
            if (!km.isDeviceSecure) {
                val payload = JSONObject().apply {
                    put("ok", false)
                    put("message", "Set a device PIN, pattern, or biometric lock first, or enter your password.")
                }
                emitToJs("window.__onAndroidOfflineUnlock && window.__onAndroidOfflineUnlock(${JSONObject.quote(payload.toString())});")
                return false
            }
            val intent = km.createConfirmDeviceCredentialIntent(
                "Unlock Scanford Zion",
                "Verify your PIN, pattern, or biometric to access offline session."
            ) ?: return false
            runOnUiThread {
                try {
                    deviceUnlockLauncher.launch(intent)
                } catch (_: Exception) {
                    val payload = JSONObject().apply {
                        put("ok", false)
                        put("message", "Unable to open device unlock prompt.")
                    }
                    emitToJs("window.__onAndroidOfflineUnlock && window.__onAndroidOfflineUnlock(${JSONObject.quote(payload.toString())});")
                }
            }
            return true
        }

        @JavascriptInterface
        fun getCachedOffersJson(): String {
            return try {
                db.getCachedOffersJson()
            } catch (_: Exception) {
                "[]"
            }
        }

        @JavascriptInterface
        fun clearSession() {
            SessionVault.clear(applicationContext)
            try {
                CookieManager.getInstance().removeAllCookies(null)
                CookieManager.getInstance().flush()
            } catch (_: Exception) {
                // ignore
            }
        }

        @JavascriptInterface
        fun getAirtimeBalance(): String {
            val raw = AutomationState.getAirtimeBalance(applicationContext)
            return AirtimeBalanceParser.parseNumericString(raw) ?: ""
        }

        @JavascriptInterface
        fun getExecutionLine(): String = dispatcher.resolveExecutionLineLabel(
            AutomationState.getPreferredSimSlot(applicationContext)
        )

        @JavascriptInterface
        fun setAutoFulfillment(enabled: Boolean) {
            AutomationState.setRunning(applicationContext, enabled)
            val svcIntent = Intent(applicationContext, BingwaForegroundService::class.java).apply {
                action = BingwaForegroundService.ACTION_REFRESH_STATE
            }
            try {
                ContextCompat.startForegroundService(applicationContext, svcIntent)
            } catch (_: Exception) {
                // ignore
            }
        }

        @JavascriptInterface
        fun clearLocalHistory(): Boolean {
            return try {
                db.clearDispatchHistory()
                AutomationState.clearTestLog(applicationContext)
                BingwaAccessibilityService.clearFallbackQueue()
                val svcIntent = Intent(applicationContext, BingwaForegroundService::class.java).apply {
                    action = BingwaForegroundService.ACTION_RESET_HISTORY
                }
                ContextCompat.startForegroundService(applicationContext, svcIntent)
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun runTestUssd(offerId: Int, phone: String, simSlot: Int) {
            val safeSim = simSlot.coerceIn(1, 2)
            val offer = db.findCachedOfferById(offerId)
            if (offer == null) {
                val payload = JSONObject().apply {
                    put("trans_id", "TEST_${offerId}_${System.currentTimeMillis()}")
                    put("status", "failed")
                    put("channel", "ussd_single_shot")
                    put("sim_slot", safeSim)
                    put("execution_line", dispatcher.resolveExecutionLineLabel(safeSim))
                    put("ussd_response", "Offer not synced from D1 yet.")
                    put("message", "Offer not found in D1 cache. Reconnect and sync offers first.")
                }
                emitToJs("window.__onAndroidUssdResult && window.__onAndroidUssdResult(${JSONObject.quote(payload.toString())});")
                return
            }
            val normalizedPhone = BingwaOffersCatalog.normalizeKenyanPhone(phone.ifBlank { "0700000000" })
            val dialed = BingwaOffersCatalog.expandUssd(offer.ussdTemplate, normalizedPhone)
            val transId = "TEST_${offer.id}_${System.currentTimeMillis()}"
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ScanfordZion::TestBridgeWakeLock")
            wl.setReferenceCounted(false)
            try {
                wl.acquire(BingwaForegroundService.SHORT_WAKELOCK_MS)
                dispatcher.sendSingleShot(
                    transId = transId,
                    ussdCode = dialed,
                    simSlot = safeSim,
                    allowAccessibilityFallback = true,
                    allowCallFallback = true,
                    callback = object : UssdDispatcher.Callback {
                        override fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String) {
                            try {
                                db.recordTestUssdLog(offer.id, offer.name, safeSim, dialed, responseText, "ok")
                                val payload = JSONObject().apply {
                                    put("trans_id", transId)
                                    put("status", "fulfilled")
                                    put("channel", channel)
                                    put("sim_slot", safeSim)
                                    put("execution_line", executionLine)
                                    put("ussd_response", responseText.take(600))
                                    put("message", "Test OK: $dialed on $executionLine")
                                }
                                emitToJs("window.__onAndroidUssdResult && window.__onAndroidUssdResult(${JSONObject.quote(payload.toString())});")
                            } finally {
                                if (wl.isHeld) wl.release()
                            }
                        }

                        override fun onFailure(
                            transId: String,
                            error: String,
                            triggerAccessibilityFallback: Boolean,
                            executionLine: String
                        ) {
                            try {
                                db.recordTestUssdLog(offer.id, offer.name, safeSim, dialed, error, "failed")
                                val payload = JSONObject().apply {
                                    put("trans_id", transId)
                                    put("status", "failed")
                                    put("channel", if (triggerAccessibilityFallback) "accessibility_fallback" else "ussd_single_shot")
                                    put("sim_slot", safeSim)
                                    put("execution_line", executionLine)
                                    put("ussd_response", error.take(600))
                                    put("message", error)
                                }
                                emitToJs("window.__onAndroidUssdResult && window.__onAndroidUssdResult(${JSONObject.quote(payload.toString())});")
                            } finally {
                                if (wl.isHeld) wl.release()
                            }
                        }
                    }
                )
            } catch (ex: Exception) {
                if (wl.isHeld) wl.release()
                val msg = ex.message ?: "Test USSD error"
                val payload = JSONObject().apply {
                    put("trans_id", transId)
                    put("status", "failed")
                    put("channel", "ussd_single_shot")
                    put("sim_slot", safeSim)
                    put("execution_line", dispatcher.resolveExecutionLineLabel(safeSim))
                    put("ussd_response", msg.take(600))
                    put("message", msg)
                }
                emitToJs("window.__onAndroidUssdResult && window.__onAndroidUssdResult(${JSONObject.quote(payload.toString())});")
            }
        }

        @JavascriptInterface
        fun dispatchQuickUssd(transId: String, ussdCode: String, simSlot: Int, allowFallback: Boolean) {
            val safeSim = simSlot.coerceIn(1, 2)
            val normalizedCode = BingwaOffersCatalog.normalizeUssdForDial(ussdCode, "")
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ScanfordZion::QuickBfWakeLock")
            wl.setReferenceCounted(false)
            try {
                wl.acquire(BingwaForegroundService.SHORT_WAKELOCK_MS)
                dispatcher.sendSingleShot(
                    transId = transId,
                    ussdCode = normalizedCode,
                    simSlot = safeSim,
                    allowAccessibilityFallback = allowFallback,
                    allowCallFallback = true,
                    callback = object : UssdDispatcher.Callback {
                        override fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String) {
                            try {
                                val payload = JSONObject().apply {
                                    put("trans_id", transId)
                                    put("status", "fulfilled")
                                    put("channel", channel)
                                    put("sim_slot", safeSim)
                                    put("execution_line", executionLine)
                                    put("ussd_response", responseText.take(600))
                                    put("message", if (responseText.isNotBlank()) "SIM $safeSim: ${responseText.take(160)}" else "Dispatched on $executionLine")
                                }
                                emitToJs("window.__onAndroidUssdResult && window.__onAndroidUssdResult(${JSONObject.quote(payload.toString())});")
                            } finally {
                                if (wl.isHeld) wl.release()
                            }
                        }

                        override fun onFailure(
                            transId: String,
                            error: String,
                            triggerAccessibilityFallback: Boolean,
                            executionLine: String
                        ) {
                            try {
                                val payload = JSONObject().apply {
                                    put("trans_id", transId)
                                    put("status", "failed")
                                    put("channel", if (triggerAccessibilityFallback) "accessibility_fallback" else "ussd_single_shot")
                                    put("sim_slot", safeSim)
                                    put("execution_line", executionLine)
                                    put("ussd_response", error.take(600))
                                    put("message", error)
                                }
                                emitToJs("window.__onAndroidUssdResult && window.__onAndroidUssdResult(${JSONObject.quote(payload.toString())});")
                            } finally {
                                if (wl.isHeld) wl.release()
                            }
                        }
                    }
                )
            } catch (ex: Exception) {
                if (wl.isHeld) wl.release()
                val msg = ex.message ?: "Dispatch error"
                val payload = JSONObject().apply {
                    put("trans_id", transId)
                    put("status", "failed")
                    put("channel", "ussd_single_shot")
                    put("sim_slot", safeSim)
                    put("execution_line", dispatcher.resolveExecutionLineLabel(safeSim))
                    put("ussd_response", msg.take(600))
                    put("message", msg)
                }
                emitToJs("window.__onAndroidUssdResult && window.__onAndroidUssdResult(${JSONObject.quote(payload.toString())});")
            }
        }

        @JavascriptInterface
        fun refreshAirtimeBalance() {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ScanfordZion::BalanceWakeLock")
            wl.setReferenceCounted(false)
            try {
                wl.acquire(15_000L)
                // Strictly silent *144# query on SIM 1 (0181678731); emit ONLY numeric figure (no raw USSD/promo text).
                dispatcher.sendSingleShot(
                    transId = "AIRTIME_BAL",
                    ussdCode = "*144#",
                    simSlot = 1,
                    allowAccessibilityFallback = false,
                    allowCallFallback = false,
                    callback = object : UssdDispatcher.Callback {
                        override fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String) {
                            try {
                                val numeric = AirtimeBalanceParser.parseNumericString(responseText)
                                val display = AirtimeBalanceParser.parseDisplayString(responseText)
                                if (display != null) {
                                    AutomationState.recordAirtimeBalance(applicationContext, display)
                                }
                                val payload = JSONObject().apply {
                                    put("ok", numeric != null)
                                    if (numeric != null) put("balance", numeric)
                                }
                                emitToJs("window.__onAndroidAirtimeBalance && window.__onAndroidAirtimeBalance(${JSONObject.quote(payload.toString())});")
                            } finally {
                                if (wl.isHeld) wl.release()
                            }
                        }

                        override fun onFailure(
                            transId: String,
                            error: String,
                            triggerAccessibilityFallback: Boolean,
                            executionLine: String
                        ) {
                            try {
                                val cached = AirtimeBalanceParser.parseNumericString(
                                    AutomationState.getAirtimeBalance(applicationContext)
                                )
                                val payload = JSONObject().apply {
                                    put("ok", false)
                                    if (cached != null) put("balance", cached)
                                }
                                emitToJs("window.__onAndroidAirtimeBalance && window.__onAndroidAirtimeBalance(${JSONObject.quote(payload.toString())});")
                            } finally {
                                if (wl.isHeld) wl.release()
                            }
                        }
                    }
                )
            } catch (_: Exception) {
                if (wl.isHeld) wl.release()
                val payload = JSONObject().apply { put("ok", false) }
                emitToJs("window.__onAndroidAirtimeBalance && window.__onAndroidAirtimeBalance(${JSONObject.quote(payload.toString())});")
            }
        }
    }

    companion object {
        private const val REQ_PERMISSIONS = 1731
    }
}

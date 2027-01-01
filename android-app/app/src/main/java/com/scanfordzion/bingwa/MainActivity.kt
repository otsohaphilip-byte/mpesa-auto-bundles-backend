package com.scanfordzion.bingwa

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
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
        try {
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
        } catch (t: Throwable) {
            Log.e(TAG, "deviceUnlockLauncher callback error: ${t.message}", t)
            val errJson = JSONObject().apply {
                put("ok", false)
                put("message", "Unable to complete device unlock.")
            }.toString()
            emitToJs("window.__onAndroidOfflineUnlock && window.__onAndroidOfflineUnlock(${JSONObject.quote(errJson)});")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0B1120"))
        }
        setContentView(rootContainer)

        try {
            WindowCompat.setDecorFitsSystemWindows(window, false)
            WindowCompat.getInsetsController(window, rootContainer).apply {
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Window insets controller fallback: ${t.message}")
        }

        try {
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
        } catch (t: Throwable) {
            Log.w(TAG, "Top inset padding fallback: ${t.message}")
        }

        dispatcher = UssdDispatcher(applicationContext)
        db = OrderDatabaseHelper(applicationContext)

        // One-time hard cache wipe so stale orders and old offers never reappear from local SQLite.
        try {
            if (AutomationState.getAppCacheEpoch(applicationContext) != AutomationState.APP_CACHE_EPOCH) {
                val wiped = db.clearAllCaches()
                AutomationState.clearTestLog(applicationContext)
                BingwaAccessibilityService.clearFallbackQueue()
                if (wiped) {
                    AutomationState.setAppCacheEpoch(applicationContext, AutomationState.APP_CACHE_EPOCH)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Startup cache wipe deferred safely: ${t.message}")
        }

        try {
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
        } catch (t: Throwable) {
            Log.e(TAG, "WebView initialization failed: ${t.message}", t)
            val fallback = TextView(this).apply {
                text = "Scanford Zion could not initialize the display engine. Update Android System WebView and reopen the app."
                setTextColor(Color.WHITE)
                textSize = 15f
                gravity = Gravity.CENTER
                setPadding(48, 48, 48, 48)
            }
            rootContainer.addView(
                fallback,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            return
        }

        try {
            requestRuntimePermissionsIfNeeded()
        } catch (t: Throwable) {
            Log.w(TAG, "Permission prompt skipped safely: ${t.message}")
        }

        try {
            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(webView, true)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "CookieManager init skipped safely: ${t.message}")
        }

        try {
            webView.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = false // Auth tokens use hardware-backed SessionVault + HttpOnly cookies
                allowFileAccess = false
            }
        } catch (t: Throwable) {
            Log.w(TAG, "WebView settings fallback: ${t.message}")
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")

        BingwaAccessibilityService.fallbackListener = { transId, ussdCode, dialogText ->
            try {
                val simSlot = AutomationState.getPreferredSimSlot(applicationContext)
                val execLine = dispatcher.resolveExecutionLineLabel(simSlot)
                val classified = if (dialogText.isBlank()) "manual_review" else UssdResponseClassifier.classify(dialogText)
                val nextStatus = if (classified == "dialing") "dialing" else classified
                if (nextStatus != "dialing") {
                    try {
                        db.updateStatus(
                            transId = transId,
                            status = nextStatus,
                            channel = "accessibility_fallback",
                            lastError = if (nextStatus == "fulfilled") null else dialogText.take(400),
                            executionLine = execLine,
                            ussdResponse = dialogText.take(600)
                        )
                    } catch (_: Throwable) {}
                }
                val payload = JSONObject().apply {
                    put("trans_id", transId)
                    put("status", nextStatus)
                    put("channel", "accessibility_fallback")
                    put("sim_slot", simSlot)
                    put("execution_line", execLine)
                    put("ussd_response", dialogText.take(600))
                    put(
                        "message",
                        when {
                            nextStatus == "failed" -> "USSD error ($ussdCode): ${dialogText.take(140)}"
                            nextStatus == "manual_review" -> "Needs Review ($ussdCode): ${dialogText.ifBlank { "Awaiting confirmation" }.take(140)}"
                            dialogText.isNotBlank() -> "USSD dialog ($ussdCode): ${dialogText.take(140)}"
                            else -> "Accessibility fallback active for $ussdCode"
                        }
                    )
                }
                emitToJs("window.__onAndroidUssdResult && window.__onAndroidUssdResult(${JSONObject.quote(payload.toString())});")
            } catch (t: Throwable) {
                Log.w(TAG, "fallbackListener error: ${t.message}")
            }
        }

        val workerBaseUrl = resolveWorkerBaseUrl()
        val allowedHost = workerBaseUrl
            .removePrefix("https://")
            .substringBefore("/")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                return try {
                    val uri = request?.url ?: return true
                    uri.scheme != "https" || (allowedHost.isNotBlank() && uri.host != allowedHost)
                } catch (_: Throwable) {
                    true
                }
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                return try {
                    val path = request?.url?.path ?: return null
                    if (path == "/app-logo.png" || path == "/logo.png") {
                        val stream = assets.open("www/app-logo.png")
                        WebResourceResponse("image/png", null, stream)
                    } else {
                        super.shouldInterceptRequest(view, request)
                    }
                } catch (_: Throwable) {
                    null
                }
            }
        }

        registerBalanceReceiver()

        val bundledHtml = try {
            assets.open("www/index.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to read bundled HTML: ${t.message}")
            null
        }

        try {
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
        } catch (t: Throwable) {
            Log.e(TAG, "WebView load error: ${t.message}", t)
        }

        try {
            ContextCompat.startForegroundService(
                this,
                Intent(this, BingwaForegroundService::class.java)
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Foreground service start deferred safely: ${t.message}")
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
            try {
                if (!isFinishing && !isDestroyed && ::webView.isInitialized) {
                    webView.evaluateJavascript(script, null)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "emitToJs skipped safely: ${t.message}")
            }
        }
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun isNativeAvailable(): Boolean = true

        @JavascriptInterface
        fun getWorkerBaseUrl(): String = try {
            resolveWorkerBaseUrl()
        } catch (_: Throwable) {
            BingwaForegroundService.DEFAULT_WORKER_URL
        }

        @JavascriptInterface
        fun saveSession(token: String?, phone: String?): Boolean {
            return try {
                val saved = SessionVault.save(applicationContext, token, phone)
                try {
                    CookieManager.getInstance().flush()
                } catch (_: Throwable) {
                    // ignore
                }
                saved
            } catch (t: Throwable) {
                Log.w(TAG, "saveSession error: ${t.message}")
                false
            }
        }

        @JavascriptInterface
        fun getSession(): String {
            return try {
                val json = SessionVault.load(applicationContext) ?: return ""
                json.toString()
            } catch (t: Throwable) {
                Log.w(TAG, "getSession error: ${t.message}")
                ""
            }
        }

        @JavascriptInterface
        fun saveOfflineUnlock(phone: String?, password: String?): Boolean {
            return try {
                SessionVault.saveOfflineCredential(applicationContext, phone, password)
            } catch (t: Throwable) {
                Log.w(TAG, "saveOfflineUnlock error: ${t.message}")
                false
            }
        }

        @JavascriptInterface
        fun unlockOffline(phone: String?, password: String?): String {
            return try {
                val unlocked = SessionVault.verifyOfflineCredential(applicationContext, phone, password)
                unlocked?.toString() ?: ""
            } catch (t: Throwable) {
                Log.w(TAG, "unlockOffline error: ${t.message}")
                ""
            }
        }

        @JavascriptInterface
        fun hasOfflineSession(): Boolean {
            return try {
                SessionVault.hasCachedSession(applicationContext)
            } catch (t: Throwable) {
                Log.w(TAG, "hasOfflineSession error: ${t.message}")
                false
            }
        }

        @JavascriptInterface
        fun lockSession() {
            try {
                SessionVault.lock(applicationContext)
            } catch (t: Throwable) {
                Log.w(TAG, "lockSession error: ${t.message}")
            }
        }

        @Suppress("DEPRECATION")
        @JavascriptInterface
        fun promptDeviceUnlock(): Boolean {
            return try {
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
                    } catch (t: Throwable) {
                        Log.w(TAG, "deviceUnlockLauncher launch error: ${t.message}")
                        val payload = JSONObject().apply {
                            put("ok", false)
                            put("message", "Unable to open device unlock prompt.")
                        }
                        emitToJs("window.__onAndroidOfflineUnlock && window.__onAndroidOfflineUnlock(${JSONObject.quote(payload.toString())});")
                    }
                }
                true
            } catch (t: Throwable) {
                Log.w(TAG, "promptDeviceUnlock error: ${t.message}")
                val payload = JSONObject().apply {
                    put("ok", false)
                    put("message", "Device unlock is unavailable right now. Use your password.")
                }
                emitToJs("window.__onAndroidOfflineUnlock && window.__onAndroidOfflineUnlock(${JSONObject.quote(payload.toString())});")
                false
            }
        }

        @JavascriptInterface
        fun getCachedOffersJson(): String {
            return try {
                db.getCachedOffersJson()
            } catch (t: Throwable) {
                Log.w(TAG, "getCachedOffersJson error: ${t.message}")
                "[]"
            }
        }

        @JavascriptInterface
        fun replaceLocalOffersJson(offersJson: String?): Boolean {
            return try {
                val raw = offersJson.orEmpty().trim()
                if (raw.isEmpty() || raw == "[]") return false
                db.replaceCachedOffers(raw, allowEmpty = false)
                AutomationState.notifyUi(applicationContext)
                true
            } catch (t: Throwable) {
                Log.w(TAG, "replaceLocalOffersJson error: ${t.message}")
                false
            }
        }

        @JavascriptInterface
        fun copyToClipboard(text: String?): Boolean {
            return try {
                val value = text.orEmpty()
                if (value.isEmpty()) return false
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
                cm.setPrimaryClip(ClipData.newPlainText("Scanford Zion Offers JSON", value))
                true
            } catch (t: Throwable) {
                Log.w(TAG, "copyToClipboard error: ${t.message}")
                false
            }
        }

        @JavascriptInterface
        fun shareOffersJson(text: String?): Boolean {
            return try {
                val value = text.orEmpty()
                if (value.isEmpty()) return false
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/json"
                    putExtra(Intent.EXTRA_SUBJECT, "Scanford Zion Offers Catalog (JSON)")
                    putExtra(Intent.EXTRA_TEXT, value)
                }
                val chooser = Intent.createChooser(shareIntent, "Export Offers (JSON)").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(chooser)
                true
            } catch (t: Throwable) {
                Log.w(TAG, "shareOffersJson error: ${t.message}")
                false
            }
        }

        @JavascriptInterface
        fun getLocalOrdersJson(): String {
            return try {
                db.getRecentOrdersJson(100)
            } catch (t: Throwable) {
                Log.w(TAG, "getLocalOrdersJson error: ${t.message}")
                "[]"
            }
        }

        @JavascriptInterface
        fun queueOfflineQuickOrder(
            transId: String?,
            phone: String?,
            amount: Double,
            safaricomCost: Double,
            offerName: String?,
            ussdCode: String?,
            simSlot: Int,
            executionLine: String?
        ): Boolean {
            return try {
                db.saveOfflineQuickOrder(
                    transId = transId.orEmpty(),
                    phone = phone.orEmpty(),
                    amount = amount,
                    safaricomCost = safaricomCost,
                    offerName = offerName.orEmpty(),
                    ussdCode = ussdCode.orEmpty(),
                    simSlot = simSlot,
                    executionLine = executionLine.orEmpty()
                )
            } catch (t: Throwable) {
                Log.w(TAG, "queueOfflineQuickOrder error: ${t.message}")
                false
            }
        }

        @JavascriptInterface
        fun triggerBackgroundSync() {
            try {
                val svcIntent = Intent(applicationContext, BingwaForegroundService::class.java).apply {
                    action = BingwaForegroundService.ACTION_SYNC_NOW
                }
                ContextCompat.startForegroundService(applicationContext, svcIntent)
            } catch (t: Throwable) {
                Log.w(TAG, "triggerBackgroundSync deferred safely: ${t.message}")
            }
        }

        @JavascriptInterface
        fun clearSession() {
            try {
                SessionVault.clear(applicationContext)
                try {
                    CookieManager.getInstance().removeAllCookies(null)
                    CookieManager.getInstance().flush()
                } catch (_: Throwable) {
                    // ignore
                }
            } catch (t: Throwable) {
                Log.w(TAG, "clearSession error: ${t.message}")
            }
        }

        @JavascriptInterface
        fun getAirtimeBalance(): String {
            return try {
                val raw = AutomationState.getAirtimeBalance(applicationContext)
                AirtimeBalanceParser.parseNumericString(raw) ?: ""
            } catch (_: Throwable) {
                ""
            }
        }

        @JavascriptInterface
        fun getExecutionLine(): String {
            return try {
                dispatcher.resolveExecutionLineLabel(
                    AutomationState.getPreferredSimSlot(applicationContext)
                )
            } catch (_: Throwable) {
                "SIM 1 · sub-1 · 0181678731"
            }
        }

        @JavascriptInterface
        fun setAutoFulfillment(enabled: Boolean) {
            try {
                AutomationState.setRunning(applicationContext, enabled)
                val svcIntent = Intent(applicationContext, BingwaForegroundService::class.java).apply {
                    action = BingwaForegroundService.ACTION_REFRESH_STATE
                }
                ContextCompat.startForegroundService(applicationContext, svcIntent)
            } catch (t: Throwable) {
                Log.w(TAG, "setAutoFulfillment error: ${t.message}")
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
                try {
                    ContextCompat.startForegroundService(applicationContext, svcIntent)
                } catch (_: Throwable) {
                    // local history is already cleared
                }
                true
            } catch (t: Throwable) {
                Log.w(TAG, "clearLocalHistory error: ${t.message}")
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
                    customerPhone = normalizedPhone,
                    callback = object : UssdDispatcher.Callback {
                        override fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String) {
                            try {
                                val outcome = UssdResponseClassifier.classify(responseText)
                                db.recordTestUssdLog(offer.id, offer.name, safeSim, dialed, responseText, if (outcome == "fulfilled") "ok" else outcome)
                                val payload = JSONObject().apply {
                                    put("trans_id", transId)
                                    put("status", outcome)
                                    put("channel", channel)
                                    put("sim_slot", safeSim)
                                    put("execution_line", executionLine)
                                    put("ussd_response", responseText.take(600))
                                    put("message", if (outcome == "fulfilled") "Test OK: $dialed on $executionLine" else "Test ${if (outcome == "failed") "FAILED" else "Needs Review"}: ${responseText.take(160)}")
                                }
                                emitToJs("window.__onAndroidUssdResult && window.__onAndroidUssdResult(${JSONObject.quote(payload.toString())});")
                            } finally {
                                if (wl.isHeld) wl.release()
                            }
                        }

                        override fun onNeedsReview(transId: String, responseText: String, channel: String, executionLine: String) {
                            try {
                                db.recordTestUssdLog(offer.id, offer.name, safeSim, dialed, responseText, "manual_review")
                                val payload = JSONObject().apply {
                                    put("trans_id", transId)
                                    put("status", "manual_review")
                                    put("channel", channel)
                                    put("sim_slot", safeSim)
                                    put("execution_line", executionLine)
                                    put("ussd_response", responseText.take(600))
                                    put("message", "Needs Review: ${responseText.take(160)}")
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
            val verbatimCode = BingwaOffersCatalog.normalizeUssdForDial(ussdCode)
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ScanfordZion::QuickBfWakeLock")
            wl.setReferenceCounted(false)
            try {
                wl.acquire(BingwaForegroundService.SHORT_WAKELOCK_MS)
                dispatcher.sendSingleShot(
                    transId = transId,
                    ussdCode = verbatimCode,
                    simSlot = safeSim,
                    allowAccessibilityFallback = allowFallback,
                    allowCallFallback = true,
                    callback = object : UssdDispatcher.Callback {
                        override fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String) {
                            try {
                                val outcome = UssdResponseClassifier.classify(responseText)
                                val err = if (outcome == "fulfilled") null else responseText.take(400)
                                try {
                                    db.updateStatus(
                                        transId = transId,
                                        status = outcome,
                                        channel = channel,
                                        lastError = err,
                                        executionLine = executionLine,
                                        ussdResponse = responseText.take(600)
                                    )
                                } catch (_: Throwable) {}
                                val payload = JSONObject().apply {
                                    put("trans_id", transId)
                                    put("status", outcome)
                                    put("channel", channel)
                                    put("sim_slot", safeSim)
                                    put("execution_line", executionLine)
                                    put("ussd_response", responseText.take(600))
                                    put("message", if (responseText.isNotBlank()) "SIM $safeSim: ${responseText.take(160)}" else "Needs Review — no USSD confirmation received")
                                }
                                emitToJs("window.__onAndroidUssdResult && window.__onAndroidUssdResult(${JSONObject.quote(payload.toString())});")
                            } finally {
                                if (wl.isHeld) wl.release()
                            }
                        }

                        override fun onNeedsReview(transId: String, responseText: String, channel: String, executionLine: String) {
                            try {
                                try {
                                    db.updateStatus(
                                        transId = transId,
                                        status = "manual_review",
                                        channel = channel,
                                        lastError = responseText.take(400),
                                        executionLine = executionLine,
                                        ussdResponse = responseText.take(600)
                                    )
                                } catch (_: Throwable) {}
                                val payload = JSONObject().apply {
                                    put("trans_id", transId)
                                    put("status", "manual_review")
                                    put("channel", channel)
                                    put("sim_slot", safeSim)
                                    put("execution_line", executionLine)
                                    put("ussd_response", responseText.take(600))
                                    put("message", responseText.take(200))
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
                                val nextChannel = if (triggerAccessibilityFallback) "accessibility_fallback" else "ussd_single_shot"
                                try {
                                    db.updateStatus(
                                        transId = transId,
                                        status = "failed",
                                        channel = nextChannel,
                                        lastError = error.take(400),
                                        executionLine = executionLine,
                                        ussdResponse = error.take(600)
                                    )
                                } catch (_: Throwable) {}
                                val payload = JSONObject().apply {
                                    put("trans_id", transId)
                                    put("status", "failed")
                                    put("channel", nextChannel)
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
                val execLine = dispatcher.resolveExecutionLineLabel(safeSim)
                try {
                    db.updateStatus(
                        transId = transId,
                        status = "failed",
                        channel = "ussd_single_shot",
                        lastError = msg.take(400),
                        executionLine = execLine,
                        ussdResponse = msg.take(600)
                    )
                } catch (_: Throwable) {}
                val payload = JSONObject().apply {
                    put("trans_id", transId)
                    put("status", "failed")
                    put("channel", "ussd_single_shot")
                    put("sim_slot", safeSim)
                    put("execution_line", execLine)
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
        private const val TAG = "MainActivity"
        private const val REQ_PERMISSIONS = 1731
    }
}

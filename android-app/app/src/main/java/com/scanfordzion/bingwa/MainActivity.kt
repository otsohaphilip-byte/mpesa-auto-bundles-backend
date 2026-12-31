package com.scanfordzion.bingwa

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject

/**
 * Hybrid host activity loading the self-contained bundled dashboard (assets/www/index.html)
 * under the Cloudflare Worker HTTPS base URL (so Origin matches ALLOWED_ORIGIN with zero CORS issues
 * and bundled icons load offline). Exposes AndroidBridge for live SIM 1 (0181678731) Quick BF
 * dispatch, Test USSD, and silent *144# airtime balance refresh.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var dispatcher: UssdDispatcher
    private lateinit var db: OrderDatabaseHelper

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dispatcher = UssdDispatcher(applicationContext)
        db = OrderDatabaseHelper(applicationContext)
        webView = WebView(this)
        setContentView(webView)

        requestRuntimePermissionsIfNeeded()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false // Keep auth tokens strictly in memory
            allowFileAccess = false
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")

        BingwaAccessibilityService.fallbackListener = { transId, _, dialogText ->
            val payload = JSONObject().apply {
                put("trans_id", transId)
                put("status", "dialing")
                put("channel", "accessibility_fallback")
                put("execution_line", dispatcher.resolveExecutionLineLabel(1))
                put(
                    "message",
                    if (dialogText.isNotBlank()) "USSD dialog opened — Accessibility fallback active"
                    else "Accessibility fallback active"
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

        val bundledHtml = try {
            assets.open("www/index.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Exception) {
            null
        }

        if (!bundledHtml.isNullOrBlank()) {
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

    override fun onDestroy() {
        BingwaAccessibilityService.fallbackListener = null
        super.onDestroy()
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

    private fun parseNumericAirtimeBalance(raw: String): String? {
        val cleaned = raw.replace(",", "")
        val patterns = listOf(
            Regex("""(?:balance|bal)\s*(?:is|:)?\s*(?:ksh|kes)?\s*([0-9]+(?:\.[0-9]{1,2})?)""", RegexOption.IGNORE_CASE),
            Regex("""(?:ksh|kes)\s*([0-9]+(?:\.[0-9]{1,2})?)""", RegexOption.IGNORE_CASE),
            Regex("""([0-9]+(?:\.[0-9]{1,2})?)\s*(?:ksh|kes)""", RegexOption.IGNORE_CASE)
        )
        for (p in patterns) {
            val m = p.find(cleaned)
            if (m != null) return m.groupValues[1]
        }
        return null
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun isNativeAvailable(): Boolean = true

        @JavascriptInterface
        fun getWorkerBaseUrl(): String = resolveWorkerBaseUrl()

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
        fun runTestUssd(offerId: Int, phone: String, simSlot: Int) {
            val safeSim = simSlot.coerceIn(1, 2)
            val offer = BingwaOffersCatalog.findById(offerId) ?: BingwaOffersCatalog.ALL.first()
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
                    allowCallFallback = false,
                    callback = object : UssdDispatcher.Callback {
                        override fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String) {
                            try {
                                db.recordTestUssdLog(offer.id, offer.name, safeSim, dialed, responseText, "ok")
                                val payload = JSONObject().apply {
                                    put("trans_id", transId)
                                    put("status", "fulfilled")
                                    put("channel", channel)
                                    put("execution_line", executionLine)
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
                                    put("execution_line", executionLine)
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
                val payload = JSONObject().apply {
                    put("trans_id", transId)
                    put("status", "failed")
                    put("channel", "ussd_single_shot")
                    put("execution_line", dispatcher.resolveExecutionLineLabel(safeSim))
                    put("message", ex.message ?: "Test USSD error")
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
                    allowCallFallback = false,
                    callback = object : UssdDispatcher.Callback {
                        override fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String) {
                            try {
                                val payload = JSONObject().apply {
                                    put("trans_id", transId)
                                    put("status", "fulfilled")
                                    put("channel", channel)
                                    put("execution_line", executionLine)
                                    put("message", "Dispatched on $executionLine")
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
                                    put("execution_line", executionLine)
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
                val payload = JSONObject().apply {
                    put("trans_id", transId)
                    put("status", "failed")
                    put("channel", "ussd_single_shot")
                    put("execution_line", dispatcher.resolveExecutionLineLabel(safeSim))
                    put("message", ex.message ?: "Dispatch error")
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
                                val numeric = parseNumericAirtimeBalance(responseText)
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
                                val payload = JSONObject().apply { put("ok", false) }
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

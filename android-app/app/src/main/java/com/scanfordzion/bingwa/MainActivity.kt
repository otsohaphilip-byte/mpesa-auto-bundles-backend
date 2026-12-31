package com.scanfordzion.bingwa

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.PowerManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject

/**
 * Hybrid host activity launching the Scanford Zion Bingwa Auto 5-screen dashboard (served from
 * Cloudflare Worker HTTPS origin), exposing AndroidBridge for live SIM 1 (0181678731) Quick BF
 * dispatch and silent *144# airtime balance refresh, and keeping BingwaForegroundService active.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var dispatcher: UssdDispatcher

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dispatcher = UssdDispatcher(applicationContext)
        webView = WebView(this)
        setContentView(webView)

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
                put("message", if (dialogText.isNotBlank()) "USSD dialog opened — Accessibility fallback active" else "Accessibility fallback active")
            }
            emitToJs("window.__onAndroidUssdResult && window.__onAndroidUssdResult(${JSONObject.quote(payload.toString())});")
        }

        val allowedHost = BuildConfig.CF_WORKER_BASE_URL
            .removePrefix("https://")
            .substringBefore("/")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return true
                return uri.scheme != "https" || (allowedHost.isNotBlank() && uri.host != allowedHost)
            }
        }

        val targetUrl = BuildConfig.CF_WORKER_BASE_URL.trim()
        if (targetUrl.startsWith("https://")) {
            webView.loadUrl("$targetUrl/admin")
        } else {
            val html = """
                <html><body style="font-family:sans-serif;padding:24px;color:#0f172a;">
                <h2>Scanford Zion Enterprise</h2>
                <p>Till 1731432 · Shortcode 1260696</p>
                <p>Configure <code>CF_WORKER_BASE_URL</code> during the GitHub Actions APK build to load the remote dashboard.</p>
                </body></html>
            """.trimIndent()
            webView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
        }

        startForegroundService(Intent(this, BingwaForegroundService::class.java))
    }

    override fun onDestroy() {
        BingwaAccessibilityService.fallbackListener = null
        super.onDestroy()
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
            Regex("""(?:ksh|kes)\s*([0-9]+(?:\.[0-9]{1,2})?)""", RegexOption.IGNORE_CASE)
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
        fun getExecutionLine(): String = dispatcher.resolveExecutionLineLabel(1)

        @JavascriptInterface
        fun dispatchQuickUssd(transId: String, ussdCode: String, simSlot: Int, allowFallback: Boolean) {
            val safeSim = simSlot.coerceIn(1, 2)
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ScanfordZion::QuickBfWakeLock")
            wl.setReferenceCounted(false)
            try {
                wl.acquire(BingwaForegroundService.SHORT_WAKELOCK_MS)
                dispatcher.sendSingleShot(
                    transId = transId,
                    ussdCode = ussdCode,
                    simSlot = safeSim,
                    allowAccessibilityFallback = allowFallback,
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
}

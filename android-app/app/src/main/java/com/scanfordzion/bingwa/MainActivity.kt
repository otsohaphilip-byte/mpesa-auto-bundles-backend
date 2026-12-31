package com.scanfordzion.bingwa

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity

/**
 * Hybrid host activity launching the Scanford Zion 5-screen dashboard (served from
 * Cloudflare Worker HTTPS origin) and ensuring BingwaForegroundService is active on startup.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        webView = WebView(this)
        webView.setBackgroundColor(Color.parseColor("#0B1320"))
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false // Keep auth tokens strictly in memory
            allowFileAccess = false
        }

        val targetUrl = BuildConfig.CF_WORKER_BASE_URL.trim().trimEnd('/')
        val allowedHost = targetUrl
            .removePrefix("https://")
            .substringBefore("/")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return true
                return uri.scheme != "https" || (allowedHost.isNotBlank() && uri.host != allowedHost)
            }
        }

        if (targetUrl.startsWith("https://")) {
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

        startForegroundService(Intent(this, BingwaForegroundService::class.java))
    }
}

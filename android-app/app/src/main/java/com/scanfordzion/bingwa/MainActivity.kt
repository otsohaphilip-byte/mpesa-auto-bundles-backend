package com.scanfordzion.bingwa

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity

/**
 * Hybrid host activity launching the Scanford Zion Bingwa Auto 5-screen dashboard (served from
 * Cloudflare Worker HTTPS origin) and ensuring BingwaForegroundService is active on startup.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false // Keep auth tokens strictly in memory
            allowFileAccess = false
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
}

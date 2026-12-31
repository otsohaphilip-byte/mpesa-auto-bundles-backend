package com.scanfordzion.bingwa

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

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
        webView.setBackgroundColor(Color.parseColor("#0B1320"))
        setContentView(webView)

        ViewCompat.setOnApplyWindowInsetsListener(webView) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false // Keep auth tokens strictly in memory
            allowFileAccess = false
        }

        val targetUrl = BuildConfig.CF_WORKER_BASE_URL
            .trim()
            .trimEnd('/')
            .ifBlank { DEFAULT_WORKER_URL }
        val allowedHost = targetUrl
            .removePrefix("https://")
            .substringBefore("/")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return true
                return uri.scheme != "https" || (allowedHost.isNotBlank() && uri.host != allowedHost)
            }
        }

        webView.loadUrl("$targetUrl/admin")
        startForegroundService(Intent(this, BingwaForegroundService::class.java))
    }

    companion object {
        private const val DEFAULT_WORKER_URL = "https://mpesa-auto-bundles-backend.otsohaphilip.workers.dev"
    }
}

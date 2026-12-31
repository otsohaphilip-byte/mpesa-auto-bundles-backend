package com.scanfordzion.bingwa

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Hybrid host activity launching the live Scanford Zion Enterprise dashboard from the Cloudflare
 * Worker HTTPS origin (CF_WORKER_BASE_URL when set, otherwise the default workers.dev origin).
 * Keeps system bar safe-area insets, a dark navy/emerald offline fallback UI, and ensures
 * BingwaForegroundService stays active for offline M-Pesa SMS capture.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var offlineContainer: LinearLayout
    private lateinit var offlineDetailText: TextView
    private lateinit var dashboardUrl: String
    private var mainFrameFailed = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val baseUrl = resolveWorkerBaseUrl()
        val allowedHost = Uri.parse(baseUrl).host.orEmpty()
        dashboardUrl = "$baseUrl/admin"

        val navyBg = ContextCompat.getColor(this, R.color.sze_navy_bg)
        val root = FrameLayout(this).apply {
            setBackgroundColor(navyBg)
        }

        webView = WebView(this).apply {
            setBackgroundColor(navyBg)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = false // Keep auth tokens strictly in memory
            settings.allowFileAccess = false
        }

        offlineContainer = buildOfflineView(baseUrl) {
            loadDashboard()
        }

        root.addView(
            webView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        root.addView(
            offlineContainer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        setContentView(root)

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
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
                    offlineContainer.visibility = View.GONE
                    webView.visibility = View.VISIBLE
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (offlineContainer.visibility != View.VISIBLE && webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        loadDashboard()
        startForegroundService(Intent(this, BingwaForegroundService::class.java))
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
        offlineContainer.visibility = View.GONE
        webView.visibility = View.VISIBLE
        webView.loadUrl(dashboardUrl)
    }

    private fun showOfflineState(reason: String) {
        mainFrameFailed = true
        offlineDetailText.text = reason
        webView.visibility = View.INVISIBLE
        offlineContainer.visibility = View.VISIBLE
    }

    private fun buildOfflineView(baseUrl: String, onRetry: () -> Unit): LinearLayout {
        val navyBg = ContextCompat.getColor(this, R.color.sze_navy_bg)
        val surfaceBg = ContextCompat.getColor(this, R.color.sze_navy_surface)
        val emerald = ContextCompat.getColor(this, R.color.sze_emerald)
        val emeraldBright = ContextCompat.getColor(this, R.color.sze_emerald_bright)
        val textPrimary = ContextCompat.getColor(this, R.color.sze_text_primary)
        val textMuted = Color.parseColor("#94A3B8")

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(28), dp(24), dp(28))
            background = GradientDrawable().apply {
                setColor(surfaceBg)
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.parseColor("#26354D"))
            }
        }

        val iconView = ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher_foreground)
            contentDescription = "Scanford Zion Enterprise"
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        card.addView(iconView, LinearLayout.LayoutParams(dp(84), dp(84)).apply {
            bottomMargin = dp(8)
        })

        val titleView = TextView(this).apply {
            text = "Scanford Zion Enterprise"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        card.addView(titleView)

        val metaView = TextView(this).apply {
            text = "Till 1731432 · Shortcode 1260696"
            setTextColor(emeraldBright)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(16))
        }
        card.addView(metaView)

        val headingView = TextView(this).apply {
            text = "Unable to load live dashboard"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        card.addView(headingView)

        offlineDetailText = TextView(this).apply {
            text = "Check your mobile data or Wi-Fi connection."
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(8))
        }
        card.addView(offlineDetailText)

        val noteView = TextView(this).apply {
            text = "Offline SMS listener and local SQLite order queue remain active in the background.\n$baseUrl"
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(22))
        }
        card.addView(noteView)

        val retryButton = Button(this).apply {
            text = "Retry Connection"
            isAllCaps = false
            setTextColor(Color.parseColor("#042F2E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(24), dp(12), dp(24), dp(12))
            background = GradientDrawable().apply {
                setColor(emerald)
                cornerRadius = dp(12).toFloat()
            }
            setOnClickListener { onRetry() }
        }
        card.addView(
            retryButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(navyBg)
            setPadding(dp(24), dp(24), dp(24), dp(24))
            visibility = View.GONE
            addView(
                card,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    companion object {
        private const val DEFAULT_WORKER_URL = "https://mpesa-auto-bundles-backend.otsohaphilip.workers.dev"
    }
}

package com.scanfordzion.bingwa

import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Accessibility fallback ONLY — scoped strictly to com.android.phone and com.android.server.telecom.
 * Captures raw USSD dialog text (including multi-line replies from rootInActiveWindow) so SIM 1
 * dispatch status and carrier responses log accurately to D1 without touching other apps.
 */
class BingwaAccessibilityService : AccessibilityService() {

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg != "com.android.phone" && pkg != "com.android.server.telecom") return
        val next = fallbackQueue.poll() ?: return

        val eventText = event.text?.joinToString(" ")?.trim().orEmpty()
        val nodeText = try {
            collectNodeText(rootInActiveWindow).trim()
        } catch (_: Exception) {
            ""
        }
        val dialogText = when {
            nodeText.length >= eventText.length && nodeText.isNotBlank() -> nodeText
            else -> eventText
        }.take(600)

        Log.i("BingwaA11yFallback", "Captured USSD dialog for ${next.transId}: ${next.ussdCode} (phone=${next.customerPhone ?: "-"}) -> $dialogText")
        fallbackListener?.invoke(next.transId, next.ussdCode, dialogText)
    }

    private fun collectNodeText(node: AccessibilityNodeInfo?): String {
        if (node == null) return ""
        val sb = StringBuilder()
        val own = node.text?.toString()?.trim().orEmpty()
        if (own.isNotBlank()) sb.append(own).append('\n')
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val childText = collectNodeText(child)
            if (childText.isNotBlank()) sb.append(childText)
            @Suppress("DEPRECATION")
            child.recycle()
        }
        return sb.toString()
    }

    override fun onInterrupt() {
        Log.w("BingwaA11yFallback", "Accessibility fallback interrupted")
    }

    data class FallbackRequest(
        val transId: String,
        val ussdCode: String,
        val customerPhone: String? = null
    )

    companion object {
        private val fallbackQueue = ConcurrentLinkedQueue<FallbackRequest>()
        @Volatile
        var fallbackListener: ((transId: String, ussdCode: String, dialogText: String) -> Unit)? = null

        fun enqueueFallbackDialog(transId: String, ussdCode: String, customerPhone: String? = null) {
            fallbackQueue.offer(FallbackRequest(transId, ussdCode, customerPhone))
        }

        fun clearFallbackQueue() {
            fallbackQueue.clear()
        }
    }
}

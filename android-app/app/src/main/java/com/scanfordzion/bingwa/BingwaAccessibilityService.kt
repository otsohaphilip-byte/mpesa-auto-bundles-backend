package com.scanfordzion.bingwa

import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Accessibility fallback ONLY — used when TelephonyManager.sendUssdRequest() fails or encounters
 * a carrier menu requiring dialog confirmation/dismissal on Redmi 14C / HyperOS.
 */
class BingwaAccessibilityService : AccessibilityService() {

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg != "com.android.phone" && pkg != "com.android.server.telecom") return
        val next = fallbackQueue.poll() ?: return
        val dialogText = event.text?.joinToString(" ")?.trim().orEmpty()
        Log.i("BingwaA11yFallback", "Handling fallback USSD dialog for ${next.first}: ${next.second}")
        fallbackListener?.invoke(next.first, next.second, dialogText)
    }

    override fun onInterrupt() {
        Log.w("BingwaA11yFallback", "Accessibility fallback interrupted")
    }

    companion object {
        private val fallbackQueue = ConcurrentLinkedQueue<Pair<String, String>>()
        @Volatile
        var fallbackListener: ((transId: String, ussdCode: String, dialogText: String) -> Unit)? = null

        fun enqueueFallbackDialog(transId: String, ussdCode: String) {
            fallbackQueue.offer(transId to ussdCode)
        }

        fun clearFallbackQueue() {
            fallbackQueue.clear()
        }
    }
}

package com.scanfordzion.bingwa

import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Accessibility fallback ONLY — strictly scoped to carrier USSD confirmation/result dialogs
 * inside com.android.phone and com.android.server.telecom on Redmi 14C / HyperOS.
 * - Never listens to or inspects WhatsApp, TikTok, launchers, settings, or unrelated apps.
 * - Never performs HOME, RECENTS, or app-switching navigation actions.
 * - Expires stale queued fallbacks after 20s so it never intercepts later manual phone calls.
 */
class BingwaAccessibilityService : AccessibilityService() {

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (!AutomationState.isRunning(applicationContext)) {
            clearFallbackQueue()
            return
        }

        val pkg = event.packageName?.toString().orEmpty()
        if (pkg !in ALLOWED_USSD_PACKAGES) return

        // Drop stale entries before inspecting the window
        pruneExpired()
        val pending = fallbackQueue.peek() ?: return

        val className = event.className?.toString().orEmpty()
        if (IGNORED_CALL_CLASSES.any { className.contains(it, ignoreCase = true) }) {
            return
        }

        val root = rootInActiveWindow ?: return
        try {
            val rootPkg = root.packageName?.toString().orEmpty()
            if (rootPkg !in ALLOWED_USSD_PACKAGES) return

            val eventText = event.text.joinToString(" ") { it?.toString().orEmpty() }
            val windowText = collectNodeText(root, maxNodes = 40)
            val combinedText = "$eventText $windowText".lowercase(Locale.US)

            if (!isUssdDialogWindow(className, combinedText)) {
                return
            }

            // Consume only when we actually observe a matching USSD confirmation/result dialog
            val active = fallbackQueue.poll() ?: return
            val dismissed = clickDialogButton(root, USSD_CONFIRM_OR_DISMISS_LABELS)
            Log.i(
                "BingwaA11yFallback",
                "Scoped USSD dialog handled for ${active.transId} (${active.ussdCode}) buttonClicked=$dismissed"
            )
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }
    }

    private fun isUssdDialogWindow(className: String, combinedLowerText: String): Boolean {
        val looksLikeDialog = className.contains("dialog", ignoreCase = true) ||
            className.contains("alert", ignoreCase = true) ||
            className.contains("ussd", ignoreCase = true) ||
            combinedLowerText.contains("ussd") ||
            combinedLowerText.contains("mmi")
        if (!looksLikeDialog) return false
        return USSD_TEXT_MARKERS.any { combinedLowerText.contains(it) }
    }

    private fun collectNodeText(node: AccessibilityNodeInfo?, maxNodes: Int): String {
        if (node == null || maxNodes <= 0) return ""
        val sb = StringBuilder()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(node)
        var visited = 0
        while (queue.isNotEmpty() && visited < maxNodes) {
            val cur = queue.removeFirst()
            visited++
            cur.text?.let {
                if (it.isNotBlank()) sb.append(it).append(' ')
            }
            cur.contentDescription?.let {
                if (it.isNotBlank()) sb.append(it).append(' ')
            }
            for (i in 0 until cur.childCount) {
                cur.getChild(i)?.let { queue.add(it) }
            }
        }
        return sb.toString()
    }

    private fun clickDialogButton(root: AccessibilityNodeInfo, labels: List<String>): Boolean {
        for (label in labels) {
            val matches = root.findAccessibilityNodeInfosByText(label) ?: continue
            for (node in matches) {
                val nodeText = node.text?.toString()?.trim().orEmpty()
                if (!nodeText.equals(label, ignoreCase = true)) continue
                var target: AccessibilityNodeInfo? = node
                while (target != null && !target.isClickable) {
                    target = target.parent
                }
                if (target != null && target.isClickable && target.isEnabled) {
                    return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
            }
        }
        return false
    }

    override fun onInterrupt() {
        Log.w("BingwaA11yFallback", "Accessibility fallback interrupted")
    }

    data class FallbackDialogTask(
        val transId: String,
        val ussdCode: String,
        val createdAtMs: Long = System.currentTimeMillis()
    )

    companion object {
        private const val FALLBACK_TTL_MS = 20_000L
        private val ALLOWED_USSD_PACKAGES = setOf("com.android.phone", "com.android.server.telecom")
        private val IGNORED_CALL_CLASSES = listOf(
            "InCallActivity",
            "DialtactsActivity",
            "DialerActivity",
            "CallActivity",
            "TelecomActivity"
        )
        private val USSD_TEXT_MARKERS = listOf(
            "ussd",
            "mmi",
            "safaricom",
            "bingwa",
            "airtime",
            "bundle",
            "balance",
            "ksh",
            "running",
            "ok",
            "cancel",
            "dismiss",
            "send"
        )
        private val USSD_CONFIRM_OR_DISMISS_LABELS = listOf("OK", "Dismiss", "Close")
        private val fallbackQueue = ConcurrentLinkedQueue<FallbackDialogTask>()

        fun enqueueFallbackDialog(transId: String, ussdCode: String) {
            pruneExpired()
            fallbackQueue.offer(FallbackDialogTask(transId, ussdCode))
        }

        fun clearFallbackQueue() {
            fallbackQueue.clear()
        }

        private fun pruneExpired() {
            val cutoff = System.currentTimeMillis() - FALLBACK_TTL_MS
            while (true) {
                val head = fallbackQueue.peek() ?: break
                if (head.createdAtMs < cutoff) {
                    fallbackQueue.poll()
                } else {
                    break
                }
            }
        }
    }
}

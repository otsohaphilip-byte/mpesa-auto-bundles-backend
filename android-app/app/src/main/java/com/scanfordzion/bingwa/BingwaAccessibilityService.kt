package com.scanfordzion.bingwa

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.atomic.AtomicReference

/**
 * Visible/guided multi-step USSD menu runner for SIM 1 (sub-1, 0181678731).
 * Reads real carrier dialog windows from com.android.phone / telecom, advances any
 * guided menu steps via ACTION_SET_TEXT + Send/OK, records visible *144# airtime
 * balances, and reports exact carrier success or error text back to the queue consumer.
 */
class BingwaAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        isConnected = true
        Log.i(TAG, "Guided USSD AccessibilityService connected (SIM 1 / sub-1)")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        isConnected = false
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        isConnected = false
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg !in DIALER_PACKAGES) return

        val root = try {
            rootInActiveWindow
        } catch (_: Exception) {
            null
        }
        val eventText = event.text?.joinToString(" ")?.trim().orEmpty()
        val dialogText = buildString {
            if (root != null) collectVisibleText(root, this)
            if (isBlank() && eventText.isNotBlank()) append(eventText)
        }.trim()
        if (dialogText.isBlank()) return

        // Capture visible *144# airtime balance updates if displayed on screen
        if (dialogText.contains("airtime", ignoreCase = true) || dialogText.contains("balance", ignoreCase = true)) {
            val parsedBal = UssdDispatcher.parseAirtimeBalance(dialogText)
            if (parsedBal != null && parsedBal >= 0.0) {
                val iso = AutomationState.recordAirtimeNumeric(applicationContext, parsedBal, dialogText)
                val bIntent = Intent(BingwaForegroundService.ACTION_AIRTIME_RESULT).apply {
                    setPackage(packageName)
                    putExtra(BingwaForegroundService.EXTRA_BALANCE_KES, parsedBal)
                    putExtra(BingwaForegroundService.EXTRA_MESSAGE, "Read from visible *144# menu")
                    putExtra(BingwaForegroundService.EXTRA_CHECKED_ISO, iso)
                }
                sendBroadcast(bIntent)
                val pushIntent = Intent(applicationContext, BingwaForegroundService::class.java).apply {
                    action = BingwaForegroundService.ACTION_PUSH_AIRTIME
                    putExtra(BingwaForegroundService.EXTRA_BALANCE_KES, parsedBal)
                    putExtra(BingwaForegroundService.EXTRA_CHECKED_ISO, iso)
                    putExtra(BingwaForegroundService.EXTRA_MESSAGE, "ussd_144_visible")
                }
                try {
                    startForegroundService(pushIntent)
                } catch (_: Exception) {
                    // ignore if background restricted
                }
            }
        }

        val session = activeSession.get() ?: run {
            fallbackListener?.invoke("", "", dialogText)
            return
        }

        if (dialogText == session.lastDialogText) {
            return
        }
        if (System.currentTimeMillis() - session.lastActionMs < ACTION_DEBOUNCE_MS) {
            return
        }
        val hasInput = root != null && findFirstEditableNode(root) != null
        val lower = dialogText.lowercase()
        val isFailure = FAILURE_KEYWORDS.any { lower.contains(it) }
        val isSuccess = !isFailure && !hasInput && SUCCESS_KEYWORDS.any { lower.contains(it) }

        if (isSuccess) {
            session.lastDialogText = dialogText
            session.lastActionMs = System.currentTimeMillis()
            if (root != null) clickDialogButton(root, POSITIVE_AND_DISMISS_LABELS)
            if (activeSession.compareAndSet(session, null)) {
                Log.i(TAG, "[${session.transId}] Visible USSD SUCCESS: $dialogText")
                session.onSuccess(dialogText.take(300))
            }
            return
        }

        if (isFailure) {
            session.lastDialogText = dialogText
            session.lastActionMs = System.currentTimeMillis()
            if (root != null) clickDialogButton(root, POSITIVE_AND_DISMISS_LABELS)
            if (activeSession.compareAndSet(session, null)) {
                Log.w(TAG, "[${session.transId}] Visible USSD FAILED: $dialogText")
                session.onFailure(dialogText.take(300))
            }
            return
        }

        // Multi-step menu: only advance on a fresh carrier prompt with an EditText and an explicit configured step
        if (root != null && hasInput && session.stepIndex < session.steps.size) {
            val input = findFirstEditableNode(root)
            if (input != null) {
                val replyValue = session.steps[session.stepIndex]
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, replyValue)
                }
                val setOk = input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                if (setOk) {
                    session.lastDialogText = dialogText
                    session.stepIndex += 1
                    session.lastActionMs = System.currentTimeMillis()
                    clickDialogButton(root, SEND_LABELS)
                    Log.i(TAG, "[${session.transId}] Submitted guided USSD step ${session.stepIndex}/${session.steps.size}")
                    return
                }
            }
        }

        session.lastDialogText = dialogText
        fallbackListener?.invoke(session.transId, session.ussdCode, dialogText)
    }

    override fun onInterrupt() {
        Log.w(TAG, "Guided USSD AccessibilityService interrupted")
    }

    private fun collectVisibleText(node: AccessibilityNodeInfo, out: StringBuilder) {
        if (node.className?.toString()?.contains("Button", ignoreCase = true) == true) return
        val txt = node.text?.toString()?.trim()
        if (!txt.isNullOrEmpty() && !out.contains(txt)) {
            if (out.isNotEmpty()) out.append(' ')
            out.append(txt)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectVisibleText(child, out)
        }
    }

    private fun findFirstEditableNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable || node.className?.toString()?.contains("EditText", ignoreCase = true) == true) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findFirstEditableNode(child)
            if (found != null) return found
        }
        return null
    }

    private fun clickDialogButton(root: AccessibilityNodeInfo, labels: List<String>): Boolean {
        val positive = root.findAccessibilityNodeInfosByViewId("android:id/button1")
        if (!positive.isNullOrEmpty()) {
            for (btn in positive) {
                if (btn.isClickable && btn.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
        }
        for (label in labels) {
            val matches = root.findAccessibilityNodeInfosByText(label)
            if (!matches.isNullOrEmpty()) {
                for (btn in matches) {
                    val target = if (btn.isClickable) btn else btn.parent
                    if (target != null && target.isClickable && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        return true
                    }
                }
            }
        }
        return false
    }

    data class GuidedUssdSession(
        val transId: String,
        val ussdCode: String,
        val steps: List<String> = emptyList(),
        var stepIndex: Int = 0,
        var lastActionMs: Long = 0L,
        var lastDialogText: String = "",
        val onSuccess: (responseText: String) -> Unit,
        val onFailure: (errorText: String) -> Unit
    )

    companion object {
        private const val TAG = "BingwaGuidedUssd"
        private const val ACTION_DEBOUNCE_MS = 700L
        private val DIALER_PACKAGES = setOf(
            "com.android.phone",
            "com.android.server.telecom",
            "com.android.dialer",
            "com.google.android.dialer"
        )
        private val SUCCESS_KEYWORDS = listOf(
            "confirmed", "successfully purchased", "successfully bought",
            "successfully subscribed", "successfully activated", "bundle sent",
            "you have bought", "you have purchased", "you have received",
            "transaction successful", "purchase successful", "request processed"
        )
        private val FAILURE_KEYWORDS = listOf(
            "insufficient", "invalid choice", "invalid option", "invalid input",
            "invalid selection", "invalid", "wrong choice", "wrong input",
            "failed", "error", "unable", "try again", "connection problem",
            "mmi code", "cancelled", "canceled", "not enough", "sorry",
            "unavailable", "menu expired", "session expired", "timed out", "timeout"
        )
        private val SEND_LABELS = listOf("Send", "Reply", "OK", "Submit", "Continue")
        private val POSITIVE_AND_DISMISS_LABELS = listOf("OK", "Dismiss", "Close", "Cancel", "Done")

        @Volatile
        var isConnected: Boolean = false

        private val activeSession = AtomicReference<GuidedUssdSession?>(null)

        @Volatile
        var fallbackListener: ((transId: String, ussdCode: String, dialogText: String) -> Unit)? = null

        fun enqueueGuidedSession(session: GuidedUssdSession) {
            activeSession.set(session)
        }

        fun clearIfMatching(transId: String): Boolean {
            val cur = activeSession.get() ?: return false
            return if (cur.transId == transId) {
                activeSession.compareAndSet(cur, null)
            } else {
                false
            }
        }

        fun enqueueFallbackDialog(transId: String, ussdCode: String) {
            Log.i(TAG, "Queued fallback notice for $transId: $ussdCode")
        }

        fun clearFallbackQueue() {
            activeSession.set(null)
        }
    }
}

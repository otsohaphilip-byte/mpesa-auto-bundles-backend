package com.scanfordzion.bingwa

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Primary single-shot Bingwa Flash dispatcher using TelephonyManager.sendUssdRequest() (API 26+)
 * pinned to the selected SIM slot (default SIM 1 · 0181678731).
 *
 * Strict fulfillment tracking:
 * - Never reports FULFILLED on `silent code=-1`, `Invalid choice`, error responses, exceptions,
 *   empty/unconfirmed responses, or ACTION_CALL handoffs.
 * - Reports `onSuccess` ONLY after confirmed carrier success.
 */
class UssdDispatcher(private val context: Context) {

    enum class UssdOutcome {
        FULFILLED,
        NEEDS_REVIEW,
        FAILED
    }

    interface Callback {
        fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String)
        fun onNeedsReview(transId: String, reason: String, channel: String, executionLine: String) {
            onFailure(transId, reason, false, executionLine)
        }
        fun onFailure(transId: String, error: String, triggerAccessibilityFallback: Boolean, executionLine: String)
    }

    @SuppressLint("MissingPermission")
    fun resolveExecutionLineLabel(simSlot: Int): String {
        val safeSlot = 1
        val dialingMsisdn = AutomationState.getDialingMsisdn(context)
        return try {
            val subMgr = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
            val info = subMgr.getActiveSubscriptionInfoForSimSlotIndex(safeSlot - 1)
            if (info != null) {
                val carrier = info.carrierName?.toString()?.trim().takeUnless { it.isNullOrEmpty() } ?: "Safaricom KE"
                "SIM $safeSlot · $dialingMsisdn · sub-${info.subscriptionId} · $carrier"
            } else {
                "SIM $safeSlot · $dialingMsisdn · sub-$safeSlot · Safaricom KE"
            }
        } catch (_: Exception) {
            "SIM $safeSlot · $dialingMsisdn · sub-$safeSlot · Safaricom KE"
        }
    }

    @SuppressLint("MissingPermission")
    fun sendSingleShot(
        transId: String,
        ussdCode: String,
        simSlot: Int,
        allowAccessibilityFallback: Boolean,
        allowCallFallback: Boolean = false,
        callback: Callback
    ) {
        val cleanCode = ussdCode.trim()
        val executionLine = resolveExecutionLineLabel(simSlot)
        if (cleanCode.isBlank() || cleanCode.contains("BF") || !USSD_ONLY_REGEX.matches(cleanCode)) {
            callback.onFailure(transId, "Invalid or unexpanded USSD code ($cleanCode)", false, executionLine)
            return
        }

        val baseTelephony = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        val telephony = resolveSimTelephony(baseTelephony, simSlot)
        val mainHandler = Handler(Looper.getMainLooper())

        try {
            telephony.sendUssdRequest(
                cleanCode,
                object : TelephonyManager.UssdResponseCallback() {
                    override fun onReceiveUssdResponse(
                        telephonyManager: TelephonyManager?,
                        request: String?,
                        response: CharSequence?
                    ) {
                        val text = response?.toString()?.trim().orEmpty()
                        val outcome = classifyUssdResponse(text)
                        Log.i("UssdDispatcher", "[$transId] [$executionLine] USSD outcome=$outcome resp=$text")
                        when (outcome) {
                            UssdOutcome.FULFILLED ->
                                callback.onSuccess(transId, text, "ussd_single_shot", executionLine)
                            UssdOutcome.FAILED ->
                                callback.onFailure(transId, text.ifBlank { "Carrier rejected USSD" }, false, executionLine)
                            UssdOutcome.NEEDS_REVIEW ->
                                callback.onNeedsReview(
                                    transId,
                                    text.ifBlank { "Unconfirmed empty USSD response" },
                                    "ussd_single_shot",
                                    executionLine
                                )
                        }
                    }

                    override fun onReceiveUssdResponseFailed(
                        telephonyManager: TelephonyManager?,
                        request: String?,
                        failureCode: Int
                    ) {
                        val msg = if (failureCode == -1) {
                            "silent code=-1 (carrier did not confirm)"
                        } else {
                            "sendUssdRequest failed (code=$failureCode)"
                        }
                        Log.w("UssdDispatcher", "[$transId] [$executionLine] $msg")
                        if (allowCallFallback && launchActionCall(cleanCode, simSlot)) {
                            callback.onNeedsReview(
                                transId,
                                "Needs Review: $msg — opened dialer fallback ($cleanCode)",
                                "action_call_fallback",
                                executionLine
                            )
                            return
                        }
                        if (allowAccessibilityFallback) {
                            BingwaAccessibilityService.enqueueFallbackDialog(transId, cleanCode)
                        }
                        if (failureCode == -1) {
                            callback.onNeedsReview(transId, msg, "ussd_single_shot", executionLine)
                        } else {
                            callback.onFailure(transId, msg, allowAccessibilityFallback, executionLine)
                        }
                    }
                },
                mainHandler
            )
        } catch (ex: Exception) {
            val msg = ex.message ?: "USSD dispatch exception"
            Log.e("UssdDispatcher", "[$transId] [$executionLine] $msg", ex)
            if (allowCallFallback && launchActionCall(cleanCode, simSlot)) {
                callback.onNeedsReview(
                    transId,
                    "Needs Review: $msg — opened dialer fallback ($cleanCode)",
                    "action_call_fallback",
                    executionLine
                )
            } else {
                callback.onFailure(transId, msg, allowAccessibilityFallback, executionLine)
            }
        }
    }

    /** Fallback dialer execution pinned to SIM slot (default SIM 1) for carriers rejecting sendUssdRequest(). */
    @SuppressLint("MissingPermission")
    fun launchActionCall(ussdCode: String, simSlot: Int = AutomationState.getPreferredSimSlot(context)): Boolean {
        val cleanCode = ussdCode.trim()
        if (cleanCode.length !in 3..40 || !USSD_ONLY_REGEX.matches(cleanCode)) {
            Log.w("UssdDispatcher", "Blocked non-USSD ACTION_CALL URI")
            return false
        }
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) return false
        return try {
            val safeSlot = 1
            val encoded = cleanCode.replace("#", Uri.encode("#"))
            val callIntent = Intent(Intent.ACTION_CALL, Uri.parse("tel:$encoded")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? android.telecom.TelecomManager
                val accounts = telecom?.callCapablePhoneAccounts
                val handle = accounts?.getOrNull(safeSlot - 1)
                if (handle != null) {
                    putExtra(android.telecom.TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
                }
            }
            context.startActivity(callIntent)
            true
        } catch (ex: Exception) {
            Log.w("UssdDispatcher", "ACTION_CALL fallback failed: ${ex.message}")
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun resolveSim1SubscriptionId(): Int? {
        return try {
            val subMgr = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
            subMgr.getActiveSubscriptionInfoForSimSlotIndex(0)?.subscriptionId
        } catch (_: Exception) {
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun resolveSim1PhoneAccount(subId: Int?): PhoneAccountHandle? {
        return try {
            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            val accounts = telecom.callCapablePhoneAccounts
            if (accounts.isEmpty()) return null
            if (subId != null) {
                val match = accounts.firstOrNull { it.id.contains(subId.toString()) }
                if (match != null) return match
            }
            accounts.firstOrNull()
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Launches a visible carrier USSD menu on SIM 1 paired with BingwaAccessibilityService
     * for explicit guided steps and confirmed carrier success/failure capture.
     * Never reports FULFILLED merely because the dialog opened.
     */
    @SuppressLint("MissingPermission")
    fun launchVisibleUssdMenu(
        transId: String,
        ussdCode: String,
        simSlot: Int = 1,
        steps: List<String> = emptyList(),
        callback: Callback
    ) {
        val cleanCode = ussdCode.trim()
        val executionLine = resolveExecutionLineLabel(1)
        if (cleanCode.isBlank() || cleanCode.contains("BF") || !USSD_ONLY_REGEX.matches(cleanCode)) {
            callback.onFailure(transId, "Invalid or unexpanded USSD code ($cleanCode)", false, executionLine)
            return
        }
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            callback.onFailure(transId, "CALL_PHONE permission missing for visible USSD on SIM 1", false, executionLine)
            return
        }

        val subId = resolveSim1SubscriptionId()
        val phoneAccount = resolveSim1PhoneAccount(subId)
        val mainHandler = Handler(Looper.getMainLooper())
        val completed = AtomicBoolean(false)

        val finishSuccess: (String) -> Unit = { response ->
            if (completed.compareAndSet(false, true)) {
                BingwaAccessibilityService.clearIfMatching(transId)
                when (classifyUssdResponse(response)) {
                    UssdOutcome.FULFILLED ->
                        callback.onSuccess(transId, response, "accessibility_fallback", executionLine)
                    UssdOutcome.FAILED ->
                        callback.onFailure(transId, response.ifBlank { "Carrier rejected USSD" }, false, executionLine)
                    UssdOutcome.NEEDS_REVIEW ->
                        callback.onNeedsReview(transId, response.ifBlank { "Unconfirmed carrier USSD reply" }, "accessibility_fallback", executionLine)
                }
            }
        }
        val finishFailure: (String, Boolean) -> Unit = { error, a11yNote ->
            if (completed.compareAndSet(false, true)) {
                BingwaAccessibilityService.clearIfMatching(transId)
                callback.onFailure(transId, error, a11yNote, executionLine)
            }
        }

        if (BingwaAccessibilityService.isConnected) {
            BingwaAccessibilityService.enqueueGuidedSession(
                BingwaAccessibilityService.GuidedUssdSession(
                    transId = transId,
                    ussdCode = cleanCode,
                    steps = steps,
                    onSuccess = { text -> finishSuccess(text) },
                    onFailure = { err -> finishFailure(err, true) }
                )
            )
        }

        val timeoutRunnable = Runnable {
            finishFailure(
                if (BingwaAccessibilityService.isConnected) {
                    "Visible USSD menu timed out after ${VISIBLE_MENU_TIMEOUT_MS / 1000}s on $executionLine"
                } else {
                    "AccessibilityService disabled: opened visible USSD menu ($cleanCode) on $executionLine for manual completion"
                },
                true
            )
        }
        mainHandler.postDelayed(timeoutRunnable, VISIBLE_MENU_TIMEOUT_MS)

        try {
            val dialUri = Uri.parse("tel:" + Uri.encode(cleanCode))
            val callIntent = Intent(Intent.ACTION_CALL, dialUri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra("com.android.phone.extra.slot", 0)
                putExtra("simSlot", 0)
                putExtra("slot", 0)
                putExtra("subscription", subId ?: 1)
                if (phoneAccount != null) {
                    putExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, phoneAccount)
                }
            }
            context.startActivity(callIntent)
            Log.i("UssdDispatcher", "[$transId] [$executionLine] Launched visible USSD menu: $cleanCode (steps=${steps.size}, a11y=${BingwaAccessibilityService.isConnected})")

            if (!BingwaAccessibilityService.isConnected) {
                mainHandler.removeCallbacks(timeoutRunnable)
                finishFailure(
                    "Enable Scanford Zion Accessibility Service for guided multi-step USSD menus (opened $cleanCode visibly on SIM 1)",
                    true
                )
            }
        } catch (ex: Exception) {
            mainHandler.removeCallbacks(timeoutRunnable)
            val msg = "Unable to launch visible USSD menu on SIM 1: ${ex.message ?: ex.javaClass.simpleName}"
            Log.e("UssdDispatcher", "[$transId] [$executionLine] $msg", ex)
            finishFailure(msg, true)
        }
    }

    /** Checks *144# airtime balance on SIM 1, falling back to the visible *144# menu if silent query fails. */
    @SuppressLint("MissingPermission")
    fun checkAirtimeBalance(simSlot: Int = 1, callback: (balanceKes: Double?, message: String) -> Unit) {
        val baseTelephony = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        val telephony = resolveSimTelephony(baseTelephony, 1)
        val mainHandler = Handler(Looper.getMainLooper())
        try {
            telephony.sendUssdRequest(
                "*144#",
                object : TelephonyManager.UssdResponseCallback() {
                    override fun onReceiveUssdResponse(
                        telephonyManager: TelephonyManager?,
                        request: String?,
                        response: CharSequence?
                    ) {
                        val text = response?.toString().orEmpty()
                        val parsed = AirtimeBalanceParser.parseAmount(text)
                        Log.i("UssdDispatcher", "Airtime *144# response: $text (parsed=$parsed)")
                        callback(parsed, text.ifBlank { "Balance checked" })
                    }

                    override fun onReceiveUssdResponseFailed(
                        telephonyManager: TelephonyManager?,
                        request: String?,
                        failureCode: Int
                    ) {
                        Log.w("UssdDispatcher", "*144# direct query failed (code=$failureCode); opening visible *144# menu on SIM 1")
                        launchVisibleUssdMenu(
                            transId = "AIRTIME_144",
                            ussdCode = "*144#",
                            simSlot = 1,
                            callback = object : Callback {
                                override fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String) {
                                    callback(AirtimeBalanceParser.parseAmount(responseText), responseText)
                                }

                                override fun onNeedsReview(transId: String, reason: String, channel: String, executionLine: String) {
                                    callback(AirtimeBalanceParser.parseAmount(reason), reason)
                                }

                                override fun onFailure(transId: String, error: String, triggerAccessibilityFallback: Boolean, executionLine: String) {
                                    callback(null, "Airtime check failed (code=$failureCode): $error")
                                }
                            }
                        )
                    }
                },
                mainHandler
            )
        } catch (ex: Exception) {
            callback(null, ex.message ?: "Unable to check airtime")
        }
    }

    @SuppressLint("MissingPermission")
    private fun resolveSimTelephony(base: TelephonyManager, simSlot: Int): TelephonyManager {
        return try {
            val subMgr = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
            val index = (simSlot - 1).coerceIn(0, 1)
            val info = subMgr.getActiveSubscriptionInfoForSimSlotIndex(index)
            if (info != null) base.createForSubscriptionId(info.subscriptionId) else base
        } catch (_: Exception) {
            base
        }
    }

    companion object {
        const val VISIBLE_MENU_TIMEOUT_MS = 45_000L
        private val USSD_ONLY_REGEX = Regex("""^[*0-9#]+$""")
        private val FAIL_PATTERNS = listOf(
            "invalid choice",
            "invalid input",
            "invalid selection",
            "invalid mmi",
            "invalid code",
            "silent code=-1",
            "code=-1",
            "connection problem",
            "insufficient",
            "not enough airtime",
            "unable to process",
            "try again later",
            "timed out",
            "timeout",
            "wrong option",
            "service unavailable",
            "system busy"
        )
        private val CONFIRM_PATTERNS = listOf(
            "confirmed",
            "successfully",
            "successful",
            "has been sent",
            "you have purchased",
            "you have bought",
            "activated",
            "request processed",
            "thank you"
        )

        fun classifyUssdResponse(responseText: String?): UssdOutcome {
            val lower = responseText?.trim()?.lowercase(Locale.US).orEmpty()
            if (lower.isBlank()) return UssdOutcome.NEEDS_REVIEW
            if (FAIL_PATTERNS.any { lower.contains(it) }) return UssdOutcome.FAILED
            if (CONFIRM_PATTERNS.any { lower.contains(it) }) return UssdOutcome.FULFILLED
            return UssdOutcome.NEEDS_REVIEW
        }
    }
}

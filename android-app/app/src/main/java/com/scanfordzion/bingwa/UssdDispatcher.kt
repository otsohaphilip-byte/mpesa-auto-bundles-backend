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

/**
 * Bingwa Flash USSD dispatcher scoped explicitly to SIM 1 (0181678731 / sub-1) or SIM 2:
 * - Primary: TelephonyManager.sendUssdRequest() (API 26+) capturing raw carrier response.
 * - Fallback (when allowCallFallback = true and silent USSD fails or is blocked on HyperOS/carrier):
 *   foreground-safe visible Intent.ACTION_CALL targeted to the exact SIM PhoneAccountHandle so the
 *   dial executes cleanly without clearing or hijacking the WebView session.
 */
/**
 * Classifies raw carrier USSD responses strictly so failed, invalid, prompt-only,
 * blank, or unconfirmed (`silent code=-1`) sessions are NEVER marked `fulfilled`.
 */
object UssdResponseClassifier {
    private val ERROR_PATTERNS = listOf(
        "invalid choice",
        "invalid option",
        "invalid input",
        "invalid number",
        "invalid code",
        "invalid msisdn",
        "incorrect",
        "unknown application",
        "connection problem",
        "mmi code",
        "not allowed",
        "not registered",
        "unsuccessful",
        "unable to process",
        "cannot process",
        "service unavailable",
        "insufficient",
        "not enough",
        "try again",
        "failed",
        "error",
        "blocked",
        "suspended",
        "expired",
        "cancelled",
        "canceled"
    )

    private val UNCONFIRMED_PATTERNS = listOf(
        "silent code=",
        "call launched",
        "visible sim ",
        "enter phone",
        "enter number",
        "enter msisdn",
        "enter amount",
        "reply with",
        "select option",
        "choose an option",
        "no confirmation"
    )

    fun classify(rawText: String?): String {
        val text = rawText.orEmpty().trim()
        if (text.isEmpty()) return "manual_review"
        val lower = text.lowercase()
        if (ERROR_PATTERNS.any { lower.contains(it) }) return "failed"
        if (UNCONFIRMED_PATTERNS.any { lower.contains(it) }) return "manual_review"
        // Numbered multi-line interactive menus are not confirmed fulfillments
        if (Regex("""(?m)^\s*1[.)]\s+\S+""").containsMatchIn(text)) return "manual_review"
        return "fulfilled"
    }
}

class UssdDispatcher(private val context: Context) {

    interface Callback {
        fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String)
        fun onNeedsReview(transId: String, responseText: String, channel: String, executionLine: String) {
            onFailure(transId, responseText, false, executionLine)
        }
        fun onFailure(transId: String, error: String, triggerAccessibilityFallback: Boolean, executionLine: String)
    }

    @SuppressLint("MissingPermission")
    fun resolveExecutionLineLabel(simSlot: Int): String {
        val safeSlot = simSlot.coerceIn(1, 2)
        val lineHint = if (safeSlot == 1) " · $DEFAULT_AGENT_LINE_SIM1" else ""
        return try {
            val subMgr = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
            val info = subMgr.getActiveSubscriptionInfoForSimSlotIndex(safeSlot - 1)
            if (info != null) {
                val carrier = info.carrierName?.toString()?.trim().takeUnless { it.isNullOrEmpty() } ?: "Safaricom KE"
                "SIM $safeSlot · sub-${info.subscriptionId}$lineHint · $carrier"
            } else {
                "SIM $safeSlot · sub-$safeSlot$lineHint · Safaricom KE"
            }
        } catch (_: Exception) {
            "SIM $safeSlot · sub-$safeSlot$lineHint · Safaricom KE"
        }
    }

    @SuppressLint("MissingPermission")
    fun sendSingleShot(
        transId: String,
        ussdCode: String,
        simSlot: Int,
        allowAccessibilityFallback: Boolean,
        allowCallFallback: Boolean = false,
        customerPhone: String? = null,
        callback: Callback
    ) {
        val safeSlot = simSlot.coerceIn(1, 2)
        val verbatimUssd = BingwaOffersCatalog.normalizeUssdForDial(ussdCode)
        val baseTelephony = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        val telephony = resolveSimTelephony(baseTelephony, safeSlot)
        val executionLine = resolveExecutionLineLabel(safeSlot)
        val mainHandler = Handler(Looper.getMainLooper())

        try {
            telephony.sendUssdRequest(
                verbatimUssd,
                object : TelephonyManager.UssdResponseCallback() {
                    override fun onReceiveUssdResponse(
                        telephonyManager: TelephonyManager?,
                        request: String?,
                        response: CharSequence?
                    ) {
                        val text = response?.toString().orEmpty().trim()
                        val outcome = UssdResponseClassifier.classify(text)
                        Log.i("UssdDispatcher", "[$transId] [$executionLine] USSD ($verbatimUssd) -> $outcome: $text")
                        when (outcome) {
                            "fulfilled" -> callback.onSuccess(transId, text, "ussd_single_shot", executionLine)
                            "manual_review" -> {
                                if (allowAccessibilityFallback) {
                                    BingwaAccessibilityService.enqueueFallbackDialog(transId, verbatimUssd, customerPhone)
                                }
                                callback.onNeedsReview(
                                    transId,
                                    text.ifBlank { "No USSD confirmation received for $verbatimUssd" },
                                    "ussd_single_shot",
                                    executionLine
                                )
                            }
                            else -> callback.onFailure(
                                transId,
                                text.ifBlank { "USSD rejected for $verbatimUssd" },
                                false,
                                executionLine
                            )
                        }
                    }

                    override fun onReceiveUssdResponseFailed(
                        telephonyManager: TelephonyManager?,
                        request: String?,
                        failureCode: Int
                    ) {
                        val msg = "sendUssdRequest failed (code=$failureCode, code_dialed=$verbatimUssd)"
                        Log.w("UssdDispatcher", "[$transId] [$executionLine] $msg")
                        if (allowAccessibilityFallback) {
                            BingwaAccessibilityService.enqueueFallbackDialog(transId, verbatimUssd, customerPhone)
                        }
                        if (allowCallFallback && launchVisibleSimCall(transId, verbatimUssd, safeSlot)) {
                            // Never mark an unconfirmed silent code=-1 visible call launch as Fulfilled!
                            callback.onNeedsReview(
                                transId,
                                "Needs Review — visible SIM $safeSlot call launched for $verbatimUssd (silent code=$failureCode; awaiting confirmation)",
                                if (allowAccessibilityFallback) "accessibility_fallback" else "ussd_single_shot",
                                executionLine
                            )
                            return
                        }
                        callback.onFailure(transId, msg, allowAccessibilityFallback, executionLine)
                    }
                },
                mainHandler
            )
        } catch (ex: Exception) {
            val msg = ex.message ?: "USSD dispatch exception"
            Log.e("UssdDispatcher", "[$transId] [$executionLine] $msg", ex)
            if (allowAccessibilityFallback) {
                BingwaAccessibilityService.enqueueFallbackDialog(transId, verbatimUssd, customerPhone)
            }
            if (allowCallFallback && launchVisibleSimCall(transId, verbatimUssd, safeSlot)) {
                callback.onNeedsReview(
                    transId,
                    "Needs Review — visible SIM $safeSlot call launched for $verbatimUssd ($msg; awaiting confirmation)",
                    if (allowAccessibilityFallback) "accessibility_fallback" else "ussd_single_shot",
                    executionLine
                )
                return
            }
            callback.onFailure(transId, msg, allowAccessibilityFallback, executionLine)
        }
    }

    /**
     * Foreground-safe visible ACTION_CALL dial targeted strictly to the chosen SIM slot.
     * Preserves `*`, `#`, `BF`, and `.` verbatim without rewriting `BF`.
     * Uses FLAG_ACTIVITY_NEW_TASK without clearing the WebView Activity stack or auth state.
     */
    @SuppressLint("MissingPermission")
    fun launchVisibleSimCall(transId: String, ussdCode: String, simSlot: Int): Boolean {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            Log.w("UssdDispatcher", "[$transId] CALL_PHONE permission missing — cannot launch visible USSD dial")
            return false
        }
        val verbatim = BingwaOffersCatalog.normalizeUssdForDial(ussdCode)
        val checkChars = verbatim.replace("BF", "")
        if (verbatim.isBlank() || !Regex("""^[*0-9#]+$""").matches(checkChars)) {
            Log.w("UssdDispatcher", "[$transId] Blocked invalid USSD string for visible dial: $verbatim")
            return false
        }
        return try {
            val safeSlot = simSlot.coerceIn(1, 2)
            val intent = Intent(Intent.ACTION_CALL).apply {
                data = Uri.parse("tel:${Uri.encode(verbatim)}")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra("com.android.phone.extra.slot", safeSlot - 1)
                putExtra("simSlot", safeSlot - 1)
                putExtra("slot_id", safeSlot - 1)
                resolvePhoneAccountHandle(safeSlot)?.let { handle ->
                    putExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
                }
            }
            context.startActivity(intent)
            Log.i("UssdDispatcher", "[$transId] Launched visible SIM $safeSlot dial (verbatim): $verbatim")
            true
        } catch (ex: Exception) {
            Log.e("UssdDispatcher", "[$transId] Visible ACTION_CALL failed: ${ex.message}", ex)
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun resolvePhoneAccountHandle(simSlot: Int): PhoneAccountHandle? {
        return try {
            val subMgr = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
            val info = subMgr.getActiveSubscriptionInfoForSimSlotIndex((simSlot - 1).coerceIn(0, 1)) ?: return null
            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            val handles = telecom.callCapablePhoneAccounts ?: return null
            handles.firstOrNull { handle ->
                val id = handle.id.orEmpty()
                id == info.subscriptionId.toString() || id.contains(info.iccId.orEmpty().takeLast(6).ifBlank { "__none__" })
            } ?: handles.getOrNull((simSlot - 1).coerceIn(0, handles.size - 1))
        } catch (_: Exception) {
            null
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
        const val DEFAULT_AGENT_LINE_SIM1 = "0181678731"
    }
}

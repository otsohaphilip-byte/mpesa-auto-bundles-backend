package com.scanfordzion.bingwa

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log

/**
 * Primary single-shot Bingwa Flash dispatcher using TelephonyManager.sendUssdRequest() (API 26+)
 * with explicit SIM slot selection (default SIM 1 / 0181678731). Falls back to AccessibilityService
 * ONLY on failure or when the carrier responds with a multi-step interactive menu.
 * Also supports silent *144# airtime balance checks.
 */
class UssdDispatcher(private val context: Context) {

    interface Callback {
        fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String)
        fun onFailure(transId: String, error: String, triggerAccessibilityFallback: Boolean, executionLine: String)
    }

    @SuppressLint("MissingPermission")
    fun resolveExecutionLineLabel(simSlot: Int): String {
        val defaultLine = "SIM 1 (0181678731)"
        return try {
            val subMgr = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
            val info = subMgr.getActiveSubscriptionInfoForSimSlotIndex(0)
            if (info != null) {
                val carrier = info.carrierName?.toString()?.trim().takeUnless { it.isNullOrEmpty() } ?: "Safaricom KE"
                "SIM 1 · sub-${info.subscriptionId} · $carrier"
            } else {
                defaultLine
            }
        } catch (_: Exception) {
            defaultLine
        }
    }

    @SuppressLint("MissingPermission")
    fun sendSingleShot(
        transId: String,
        ussdCode: String,
        simSlot: Int,
        allowAccessibilityFallback: Boolean,
        callback: Callback
    ) {
        val baseTelephony = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        val telephony = resolveSimTelephony(baseTelephony, simSlot)
        val executionLine = resolveExecutionLineLabel(simSlot)
        val mainHandler = Handler(Looper.getMainLooper())

        try {
            telephony.sendUssdRequest(
                ussdCode,
                object : TelephonyManager.UssdResponseCallback() {
                    override fun onReceiveUssdResponse(
                        telephonyManager: TelephonyManager?,
                        request: String?,
                        response: CharSequence?
                    ) {
                        val text = response?.toString().orEmpty()
                        Log.i("UssdDispatcher", "[$transId] [$executionLine] USSD OK: $text")
                        callback.onSuccess(transId, text, "ussd_single_shot", executionLine)
                    }

                    override fun onReceiveUssdResponseFailed(
                        telephonyManager: TelephonyManager?,
                        request: String?,
                        failureCode: Int
                    ) {
                        val msg = "sendUssdRequest failed (code=$failureCode)"
                        Log.w("UssdDispatcher", "[$transId] [$executionLine] $msg")
                        if (allowAccessibilityFallback) {
                            BingwaAccessibilityService.enqueueFallbackDialog(transId, ussdCode)
                        }
                        callback.onFailure(transId, msg, allowAccessibilityFallback, executionLine)
                    }
                },
                mainHandler
            )
        } catch (ex: Exception) {
            val msg = ex.message ?: "USSD dispatch exception"
            Log.e("UssdDispatcher", "[$transId] [$executionLine] $msg", ex)
            callback.onFailure(transId, msg, allowAccessibilityFallback, executionLine)
        }
    }

    /** Silently dials *144# on SIM 1 (0181678731) and extracts the KSh airtime balance. */
    @SuppressLint("MissingPermission")
    fun checkAirtimeBalance(simSlot: Int = 1, callback: (balanceKes: Double?, message: String) -> Unit) {
        val baseTelephony = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        val telephony = resolveSimTelephony(baseTelephony, simSlot)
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
                        val parsed = parseAirtimeBalance(text)
                        Log.i("UssdDispatcher", "Airtime *144# response: $text (parsed=$parsed)")
                        callback(parsed, text.ifBlank { "Balance checked" })
                    }

                    override fun onReceiveUssdResponseFailed(
                        telephonyManager: TelephonyManager?,
                        request: String?,
                        failureCode: Int
                    ) {
                        callback(null, "Airtime check failed (code=$failureCode)")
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
            val info = subMgr.getActiveSubscriptionInfoForSimSlotIndex(0)
            if (info != null) base.createForSubscriptionId(info.subscriptionId) else base
        } catch (_: Exception) {
            base
        }
    }

    companion object {
        private val AIRTIME_EXPLICIT_REGEX = Regex(
            """(?:airtime|credit)\s+balance(?:\s+is)?[:\s]*(?:Ksh|KSh|Shs?|KES)?\.?\s*([0-9,]+(?:\.[0-9]{1,2})?)""",
            RegexOption.IGNORE_CASE
        )
        private val BALANCE_REGEX = Regex("""(?:Ksh|KSh|Shs?|KES)\.?\s*([0-9,]+(?:\.[0-9]{1,2})?)""", RegexOption.IGNORE_CASE)
        private val BAL_ALT_REGEX = Regex("""balance(?:\s+is)?[:\s]+([0-9,]+(?:\.[0-9]{1,2})?)""", RegexOption.IGNORE_CASE)

        fun parseAirtimeBalance(responseText: String): Double? {
            val match = AIRTIME_EXPLICIT_REGEX.find(responseText)
                ?: BAL_ALT_REGEX.find(responseText)
                ?: BALANCE_REGEX.find(responseText)
                ?: return null
            return match.groupValues[1].replace(",", "").toDoubleOrNull()
        }
    }
}

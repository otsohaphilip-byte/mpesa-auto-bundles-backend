package com.scanfordzion.bingwa

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Primary single-shot Bingwa Flash dispatcher using TelephonyManager.sendUssdRequest() (API 26+)
 * with explicit SIM slot selection, plus ACTION_CALL dialer fallback when sendUssdRequest fails
 * or is unsupported by the carrier. Falls back to AccessibilityService ONLY on carrier menus.
 */
class UssdDispatcher(private val context: Context) {

    interface Callback {
        fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String)
        fun onFailure(transId: String, error: String, triggerAccessibilityFallback: Boolean, executionLine: String)
    }

    @SuppressLint("MissingPermission")
    fun resolveExecutionLineLabel(simSlot: Int): String {
        val safeSlot = simSlot.coerceIn(1, 2)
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
                        if (allowCallFallback && launchActionCall(ussdCode, simSlot)) {
                            callback.onSuccess(transId, "Dispatched via ACTION_CALL fallback ($ussdCode)", "action_call_fallback", executionLine)
                            return
                        }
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
            if (allowCallFallback && launchActionCall(ussdCode, simSlot)) {
                callback.onSuccess(transId, "Dispatched via ACTION_CALL fallback ($ussdCode)", "action_call_fallback", executionLine)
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
            val safeSlot = simSlot.coerceIn(1, 2)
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
        private val USSD_ONLY_REGEX = Regex("""^[*0-9#]+$""")
    }
}

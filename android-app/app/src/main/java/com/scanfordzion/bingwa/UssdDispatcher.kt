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
class UssdDispatcher(private val context: Context) {

    interface Callback {
        fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String)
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
        callback: Callback
    ) {
        val safeSlot = simSlot.coerceIn(1, 2)
        val normalizedUssd = BingwaOffersCatalog.normalizeUssdForDial(ussdCode, "")
        val baseTelephony = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        val telephony = resolveSimTelephony(baseTelephony, safeSlot)
        val executionLine = resolveExecutionLineLabel(safeSlot)
        val mainHandler = Handler(Looper.getMainLooper())

        try {
            telephony.sendUssdRequest(
                normalizedUssd,
                object : TelephonyManager.UssdResponseCallback() {
                    override fun onReceiveUssdResponse(
                        telephonyManager: TelephonyManager?,
                        request: String?,
                        response: CharSequence?
                    ) {
                        val text = response?.toString().orEmpty().trim()
                        Log.i("UssdDispatcher", "[$transId] [$executionLine] USSD OK ($normalizedUssd): $text")
                        callback.onSuccess(transId, text, "ussd_single_shot", executionLine)
                    }

                    override fun onReceiveUssdResponseFailed(
                        telephonyManager: TelephonyManager?,
                        request: String?,
                        failureCode: Int
                    ) {
                        val msg = "sendUssdRequest failed (code=$failureCode, code_dialed=$normalizedUssd)"
                        Log.w("UssdDispatcher", "[$transId] [$executionLine] $msg")
                        if (allowAccessibilityFallback) {
                            BingwaAccessibilityService.enqueueFallbackDialog(transId, normalizedUssd)
                        }
                        if (allowCallFallback && launchVisibleSimCall(transId, normalizedUssd, safeSlot)) {
                            callback.onSuccess(
                                transId,
                                "Visible SIM $safeSlot call launched for $normalizedUssd (silent code=$failureCode)",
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
                BingwaAccessibilityService.enqueueFallbackDialog(transId, normalizedUssd)
            }
            if (allowCallFallback && launchVisibleSimCall(transId, normalizedUssd, safeSlot)) {
                callback.onSuccess(
                    transId,
                    "Visible SIM $safeSlot call launched for $normalizedUssd ($msg)",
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
     * Uses FLAG_ACTIVITY_NEW_TASK without clearing the WebView Activity stack or auth state.
     */
    @SuppressLint("MissingPermission")
    fun launchVisibleSimCall(transId: String, ussdCode: String, simSlot: Int): Boolean {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            Log.w("UssdDispatcher", "[$transId] CALL_PHONE permission missing — cannot launch visible USSD dial")
            return false
        }
        val normalized = BingwaOffersCatalog.normalizeUssdForDial(ussdCode, "")
        if (!Regex("""^[*0-9#]+$""").matches(normalized)) {
            Log.w("UssdDispatcher", "[$transId] Blocked invalid USSD string for visible dial")
            return false
        }
        return try {
            val safeSlot = simSlot.coerceIn(1, 2)
            val intent = Intent(Intent.ACTION_CALL).apply {
                data = Uri.parse("tel:${Uri.encode(normalized)}")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra("com.android.phone.extra.slot", safeSlot - 1)
                putExtra("simSlot", safeSlot - 1)
                putExtra("slot_id", safeSlot - 1)
                resolvePhoneAccountHandle(safeSlot)?.let { handle ->
                    putExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
                }
            }
            context.startActivity(intent)
            Log.i("UssdDispatcher", "[$transId] Launched visible SIM $safeSlot dial: $normalized")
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

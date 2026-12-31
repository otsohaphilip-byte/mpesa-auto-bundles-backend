package com.scanfordzion.bingwa

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Explicit visible/guided multi-step USSD menu runner locked to SIM 1 (sub-1, 0181678731).
 *
 * - For ALL bundle/offer dispatches: launches the real visible carrier USSD menu via ACTION_CALL
 *   targeted to SIM 1's PhoneAccountHandle, stepped and read by BingwaAccessibilityService, with
 *   a bounded 45s timeout reporting exact carrier/AccessibilityService status or error reasons.
 * - For *144# airtime balance checks: queries *144# on SIM 1 and falls back to the visible *144#
 *   menu if needed so the airtime widget never stays stuck on stale values.
 */
class UssdDispatcher(private val context: Context) {

    interface Callback {
        fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String)
        fun onFailure(transId: String, error: String, triggerAccessibilityFallback: Boolean, executionLine: String)
    }

    @SuppressLint("MissingPermission")
    fun resolveExecutionLineLabel(simSlot: Int = 1): String {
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
     * Primary offer dispatcher: launches the visible multi-step USSD menu on SIM 1 (sub-1, 0181678731)
     * paired with BingwaAccessibilityService to advance steps and capture carrier confirmation/error.
     */
    @SuppressLint("MissingPermission")
    fun launchVisibleUssdMenu(
        transId: String,
        ussdCode: String,
        simSlot: Int = 1,
        steps: List<String> = emptyList(),
        callback: Callback
    ) {
        val executionLine = resolveExecutionLineLabel(1)
        val subId = resolveSim1SubscriptionId()
        val phoneAccount = resolveSim1PhoneAccount(subId)
        val mainHandler = Handler(Looper.getMainLooper())
        val completed = AtomicBoolean(false)

        val finishSuccess: (String) -> Unit = { response ->
            if (completed.compareAndSet(false, true)) {
                BingwaAccessibilityService.clearIfMatching(transId)
                callback.onSuccess(transId, response, "accessibility_fallback", executionLine)
            }
        }
        val finishFailure: (String, Boolean) -> Unit = { error, a11yNote ->
            if (completed.compareAndSet(false, true)) {
                BingwaAccessibilityService.clearIfMatching(transId)
                callback.onFailure(transId, error, a11yNote, executionLine)
            }
        }

        // Register guided session before opening visible carrier USSD dialog
        if (BingwaAccessibilityService.isConnected) {
            BingwaAccessibilityService.enqueueGuidedSession(
                BingwaAccessibilityService.GuidedUssdSession(
                    transId = transId,
                    ussdCode = ussdCode,
                    steps = steps,
                    onSuccess = { text -> finishSuccess(text) },
                    onFailure = { err -> finishFailure(err, true) }
                )
            )
        }

        // Bounded watchdog so a stuck carrier dialog never leaves an order trapped in Dispatching
        val timeoutRunnable = Runnable {
            finishFailure(
                if (BingwaAccessibilityService.isConnected) {
                    "Visible USSD menu timed out after ${VISIBLE_MENU_TIMEOUT_MS / 1000}s on $executionLine"
                } else {
                    "AccessibilityService disabled: opened visible USSD menu ($ussdCode) on $executionLine for manual completion"
                },
                true
            )
        }
        mainHandler.postDelayed(timeoutRunnable, VISIBLE_MENU_TIMEOUT_MS)

        try {
            val dialUri = Uri.parse("tel:" + Uri.encode(ussdCode))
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
            Log.i(TAG, "[$transId] [$executionLine] Launched visible USSD menu: $ussdCode (steps=${steps.size}, a11y=${BingwaAccessibilityService.isConnected})")

            if (!BingwaAccessibilityService.isConnected) {
                mainHandler.removeCallbacks(timeoutRunnable)
                finishFailure(
                    "Enable Scanford Zion Accessibility Service for guided multi-step USSD menus (opened $ussdCode visibly on SIM 1)",
                    true
                )
            }
        } catch (ex: Exception) {
            mainHandler.removeCallbacks(timeoutRunnable)
            val msg = "Unable to launch visible USSD menu on SIM 1: ${ex.message ?: ex.javaClass.simpleName}"
            Log.e(TAG, "[$transId] [$executionLine] $msg", ex)
            finishFailure(msg, true)
        }
    }

    /** Backwards-compatible alias routing offer dispatches through the visible/guided menu runner. */
    fun sendSingleShot(
        transId: String,
        ussdCode: String,
        simSlot: Int = 1,
        allowAccessibilityFallback: Boolean = true,
        callback: Callback
    ) {
        launchVisibleUssdMenu(transId, ussdCode, 1, emptyList(), callback)
    }

    /** Checks *144# airtime balance on SIM 1 (0181678731), falling back to visible *144# if needed. */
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
                        val parsed = parseAirtimeBalance(text)
                        Log.i(TAG, "Airtime *144# response: $text (parsed=$parsed)")
                        callback(parsed, text.ifBlank { "Balance checked" })
                    }

                    override fun onReceiveUssdResponseFailed(
                        telephonyManager: TelephonyManager?,
                        request: String?,
                        failureCode: Int
                    ) {
                        // Fall back to visible *144# menu on SIM 1 so balance can be read via AccessibilityService
                        Log.w(TAG, "*144# direct query failed (code=$failureCode); opening visible *144# menu on SIM 1")
                        launchVisibleUssdMenu(
                            transId = "AIRTIME_144",
                            ussdCode = "*144#",
                            simSlot = 1,
                            callback = object : Callback {
                                override fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String) {
                                    callback(parseAirtimeBalance(responseText), responseText)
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
            val info = subMgr.getActiveSubscriptionInfoForSimSlotIndex(0)
            if (info != null) base.createForSubscriptionId(info.subscriptionId) else base
        } catch (_: Exception) {
            base
        }
    }

    companion object {
        private const val TAG = "UssdDispatcher"
        const val VISIBLE_MENU_TIMEOUT_MS = 45_000L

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

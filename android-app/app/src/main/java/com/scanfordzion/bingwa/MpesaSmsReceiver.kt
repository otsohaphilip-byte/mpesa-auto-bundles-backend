package com.scanfordzion.bingwa

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log

/**
 * Parses offline Safaricom M-Pesa confirmation SMS messages (including compact formats like
 * "ULV9K80JCT Confirmed.Ksh19.00 received from ..." and Till 1731432 receipts), deduplicates
 * by TransID in local SQLite (dedup_transids + local_orders), and queues orders for SIM 1 dispatch.
 *
 * Also parses Safaricom airtime balance / top-up confirmation SMS messages so the airtime
 * balance widget refreshes immediately after top-ups instead of holding a stale value.
 */
class MpesaSmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        try {
            if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
            val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
            val sender = messages.firstOrNull()?.displayOriginatingAddress?.uppercase() ?: ""
            val isMpesa = sender.contains("MPESA") || sender.contains("M-PESA")
            val isSafaricom = sender.contains("SAFARICOM") || sender.contains("144") || sender.contains("100")
            if (!isMpesa && !isSafaricom) return

            val appCtx = context.applicationContext
            val body = messages.joinToString(separator = "") { it.displayMessageBody ?: "" }.trim()
            if (body.isEmpty()) return

            AutomationState.recordSmsHeartbeat(appCtx)

            // 1) Parse direct airtime balance SMS ("Your airtime balance is Ksh 120.50", "Bal: 250.00 KSh", etc.)
            val directBalance = parseAirtimeBalanceSms(body)
                ?: if (AirtimeBalanceParser.isBalanceSms(sender, body)) AirtimeBalanceParser.parseAmount(body) else null
            if (directBalance != null) {
                val iso = AutomationState.recordAirtimeNumeric(appCtx, directBalance, "SMS: $body")
                val resultIntent = Intent(BingwaForegroundService.ACTION_AIRTIME_RESULT).apply {
                    setPackage(appCtx.packageName)
                    putExtra(BingwaForegroundService.EXTRA_BALANCE_KES, directBalance)
                    putExtra(BingwaForegroundService.EXTRA_MESSAGE, "Updated from Safaricom SMS")
                    putExtra(BingwaForegroundService.EXTRA_CHECKED_ISO, iso)
                }
                appCtx.sendBroadcast(resultIntent)
                val pushIntent = Intent(appCtx, BingwaForegroundService::class.java).apply {
                    action = BingwaForegroundService.ACTION_PUSH_AIRTIME
                    putExtra(BingwaForegroundService.EXTRA_BALANCE_KES, directBalance)
                    putExtra(BingwaForegroundService.EXTRA_CHECKED_ISO, iso)
                    putExtra(BingwaForegroundService.EXTRA_MESSAGE, "sms_parsed")
                }
                startServiceSafely(appCtx, pushIntent, "airtime_push")
                Log.i("MpesaSmsReceiver", "Parsed airtime balance from SMS: KSh $directBalance")
            } else if (isAirtimeTopUpSms(body)) {
                // 2) Airtime top-up receipt detected -> trigger *144# balance refresh on SIM 1
                val checkIntent = Intent(appCtx, BingwaForegroundService::class.java).apply {
                    action = BingwaForegroundService.ACTION_CHECK_AIRTIME
                    putExtra(BingwaForegroundService.EXTRA_SIM_SLOT, 1)
                }
                startServiceSafely(appCtx, checkIntent, "airtime_check")
                Log.i("MpesaSmsReceiver", "Airtime top-up SMS detected; triggering *144# check on SIM 1")
                if (!isMpesa) return
            }

            if (!isMpesa) return

            // 3) Parse incoming M-Pesa Till 1731432 receipt with dual C2B/SMS TransID deduplication
            val parsed = parseMpesaSms(body) ?: return
            val db = OrderDatabaseHelper(appCtx)
            val rowId = db.insertIfNew(parsed)
            if (rowId == -1L) {
                Log.i("MpesaSmsReceiver", "Duplicate TransID blocked (C2B/SMS dedup): ${parsed.transId}")
                return
            }

            val svcIntent = Intent(appCtx, BingwaForegroundService::class.java).apply {
                action = BingwaForegroundService.ACTION_PROCESS_ORDER
                putExtra(BingwaForegroundService.EXTRA_TRANS_ID, parsed.transId)
                putExtra(BingwaForegroundService.EXTRA_PHONE, parsed.customerPhone)
                putExtra(BingwaForegroundService.EXTRA_AMOUNT, parsed.amount)
            }
            startServiceSafely(appCtx, svcIntent, "process_order")
        } catch (ex: Exception) {
            // Never let an SMS broadcast exception crash the app process or interrupt the logged-in operator.
            Log.e("MpesaSmsReceiver", "Safe catch in SMS receiver: ${ex.message}", ex)
        }
    }

    private fun startServiceSafely(appCtx: Context, intent: Intent, tag: String) {
        try {
            appCtx.startForegroundService(intent)
        } catch (ex: Exception) {
            // On Android 12+ / HyperOS background restrictions, leave the order queued in SQLite
            // for the running foreground service / next onResume poll instead of crashing.
            Log.w("MpesaSmsReceiver", "Deferred startForegroundService ($tag): ${ex.message}")
        }
    }

    companion object {
        const val TILL_NUMBER = "1731432"

        // Supports both "ULV9K80JCT Confirmed. Ksh 19.00" and compact "ULV9K80JCT Confirmed.Ksh19.00"
        private val TRANS_ID_REGEX = Regex("""^\s*([A-Z0-9]{10})\s+Confirmed\.""", RegexOption.IGNORE_CASE)
        private val AMOUNT_REGEX = Regex("""Ksh\.?\s*([0-9,]+(?:\.[0-9]{1,2})?)""", RegexOption.IGNORE_CASE)
        private val PHONE_REGEX = Regex("""((?:\+?254|0)[17]\d{8})""")
        private val NAME_BEFORE_PHONE_REGEX = Regex("""from\s+([A-Z][A-Z\s'.-]{1,60}?)\s+(?:0|\+?254)[17]\d{8}""", RegexOption.IGNORE_CASE)
        private val NAME_AFTER_PHONE_REGEX = Regex("""(?:0|\+?254)[17]\d{8}\s+([A-Z][A-Z\s'.-]{1,60}?)\s+(?:on|New\s+M-?PESA)""", RegexOption.IGNORE_CASE)
        private val AIRTIME_BALANCE_SMS_REGEX = Regex(
            """(?:your\s+|new\s+|current\s+)?airtime\s+balance(?:\s+is)?[:\s]+(?:Ksh|KSh|KES|Shs?)\.?\s*([0-9,]+(?:\.[0-9]{1,2})?)""",
            RegexOption.IGNORE_CASE
        )
        private val AIRTIME_TOPUP_REGEX = Regex(
            """(?:bought|topped\s*up|recharged|received)\s+(?:Ksh|KSh|KES)\.?\s*[0-9,]+(?:\.[0-9]{1,2})?\s+(?:of\s+)?airtime|airtime\s+of\s+(?:Ksh|KSh|KES)\.?\s*[0-9,]+""",
            RegexOption.IGNORE_CASE
        )

        fun parseAirtimeBalanceSms(body: String): Double? {
            val match = AIRTIME_BALANCE_SMS_REGEX.find(body) ?: return null
            val value = match.groupValues[1].replace(",", "").toDoubleOrNull() ?: return null
            return if (value >= 0.0) value else null
        }

        fun isAirtimeTopUpSms(body: String): Boolean = AIRTIME_TOPUP_REGEX.containsMatchIn(body)

        fun parseMpesaSms(body: String): LocalOrder? {
            val cleaned = body.trim()
            val transMatch = TRANS_ID_REGEX.find(cleaned) ?: return null

            // Ignore outgoing personal transfers / airtime purchases unless explicitly tied to Till 1731432 / Scanford
            val lower = cleaned.lowercase()
            val mentionsTill = cleaned.contains(TILL_NUMBER) || lower.contains("scanford")
            val isIncoming = lower.contains("received") || mentionsTill
            val isOutgoing = lower.contains("you bought") || lower.contains("sent to") || lower.contains("paid to") || lower.contains("withdrawn")
            if (!isIncoming || (isOutgoing && !mentionsTill)) return null

            val amountMatch = AMOUNT_REGEX.find(cleaned) ?: return null
            val phoneMatch = PHONE_REGEX.find(cleaned) ?: return null

            val transId = transMatch.groupValues[1].uppercase()
            val amount = amountMatch.groupValues[1].replace(",", "").toDoubleOrNull() ?: return null
            if (amount <= 0.0) return null
            val phone = normalizeKenyanPhone(phoneMatch.groupValues[1]) ?: return null
            val name = (NAME_BEFORE_PHONE_REGEX.find(cleaned)?.groupValues?.get(1)
                ?: NAME_AFTER_PHONE_REGEX.find(cleaned)?.groupValues?.get(1))
                ?.trim()

            return LocalOrder(
                transId = transId,
                customerPhone = phone,
                customerName = name,
                amount = amount,
                offerName = "Amount KSh $amount",
                ussdCode = null,
                simSlot = 1,
                status = "queued",
                channel = "ussd_single_shot",
                syncState = "pending_sync"
            )
        }

        /** Canonical server storage format: 2547XXXXXXXX or 2541XXXXXXXX */
        fun normalizeKenyanPhone(raw: String): String? {
            var digits = raw.replace(Regex("""\D"""), "")
            digits = when {
                digits.startsWith("0") -> digits.substring(1)
                digits.startsWith("254") -> digits.substring(3)
                else -> digits
            }
            if (!Regex("""^[17]\d{8}$""").matches(digits)) return null
            return "254$digits"
        }

        /** USSD dialing format: 2547->07 and 2541->01 */
        fun formatLocalKenyanPhone(raw: String): String {
            val digits = raw.replace(Regex("""\D"""), "")
            return when {
                digits.startsWith("2547") && digits.length == 12 -> "0${digits.substring(3)}"
                digits.startsWith("2541") && digits.length == 12 -> "0${digits.substring(3)}"
                digits.startsWith("254") && digits.length == 12 -> "0${digits.substring(3)}"
                else -> digits
            }
        }
    }
}
